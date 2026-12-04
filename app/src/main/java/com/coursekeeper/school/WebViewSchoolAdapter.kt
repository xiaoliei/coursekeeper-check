package com.coursekeeper.school

import com.coursekeeper.data.sync.ImportedCourse
import com.coursekeeper.data.sync.ImportedTask
import com.coursekeeper.data.sync.ModuleResult
import com.coursekeeper.data.sync.SchoolAdapter
import com.coursekeeper.data.sync.SessionState
import com.coursekeeper.data.sync.SyncFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * C 的学校适配器（计划书 T05）：实现 E 的 [SchoolAdapter] 契约。
 *
 * - Cookie 来自 WebView 的 CookieManager（登录弹层写入），不落业务表、不进日志；
 * - 会话检测只访问门户页，不拉业务数据（E：节流窗口内也检测过期）；
 * - 课表与作业分别拉取、分别解析，模块级失败互不影响（计划书 T06 部分成功）；
 * - 解析失败映射 PARSE_ERROR、网络失败映射 OFFLINE，重试策略由 SyncCoordinator 统一控制。
 *
 * 2026-11-25（C）新增两项 P2/CBE-01 能力：
 * - [backfillTaskIndex]：用 E 的跨同步课程编号补抓每课作业索引页，覆盖首页已移出的历史作业；
 * - [httpGet] 可注入，使补抓流程能在 JVM 单测里用固定页面验证，不必依赖真机。
 */
class WebViewSchoolAdapter(
    private val schoolProvider: () -> SchoolInfo,
    private val courseParser: SchoolPageParser = TableSchoolPageParser(),
    private val taskParser: SchoolPageParser = courseParser,
    private val cookieProvider: (String) -> String? = { url ->
        android.webkit.CookieManager.getInstance().getCookie(url)
    },
    /** 调试诊断用：非空时把每次拉到的原始页面存到该目录（仅本机留存，不外发）。 */
    private val debugDumpDir: java.io.File? = null,
    /**
     * E 的跨同步课程编号读取（`repository.knownSourceCourseIds`）。补抓历史作业时与本次首页
     * 课程取并集；默认空集合表示不补抓，行为与旧版一致。
     */
    private val knownSourceCourses: suspend (String) -> Set<String> = { emptySet() },
    /** 可注入的 GET（生产为 [SchoolHttp.get]）：便于 JVM 单测用固定页面验证，不改变请求策略。 */
    private val httpGet: suspend (url: String, cookie: String?, connectTimeout: Int, readTimeout: Int) -> HttpReply =
        { url, cookie, connectTimeout, readTimeout ->
            SchoolHttp.get(url, cookie, connectTimeout, readTimeout)
        },
) : SchoolAdapter {

    /** 核验轮转游标：跨同步保留（进程内），预算耗尽后下一轮从上次停下的后一位开始。 */
    private val verifyCursor = AtomicInteger(0)

    override val schoolId: String get() = schoolProvider().id

    override suspend fun checkSession(): SessionState = withContext(Dispatchers.IO) {
        val school = schoolProvider()
        try {
            val reply = httpGet(school.portalUrl, cookieProvider(school.portalUrl),
                SchoolRule.CONNECT_TIMEOUT_MILLIS, SchoolRule.READ_TIMEOUT_MILLIS)
            // 会话失效时教务会把请求重定向到 SSO 登录页；HttpURLConnection 已跟随跳转，
            // 最终主机不再是门户，直接判过期（比只看响应体更可靠）。
            if (SchoolRule.hostOf(reply.finalUrl) != SchoolRule.hostOf(school.portalUrl)) {
                SessionState.EXPIRED
            } else {
                SchoolRule.classify(reply.code, reply.body)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: IOException) {
            // 网络层失败按离线上报；其他异常向上传播，由协调器按远端错误记录。
            SessionState.OFFLINE
        }
    }

    override suspend fun fetchCourses(): ModuleResult<ImportedCourse> =
        fetch(schoolProvider().scheduleUrl) { body -> courseParser.parseSchedule(body).toCourseSyncResult() }

    override suspend fun fetchTasks(): ModuleResult<ImportedTask> {
        val school = schoolProvider()
        val url = school.taskListUrl
            ?: return ModuleResult.Failure(SyncFailure.PARSE_ERROR)
        // 整个 tasks 模块的软预算：E 的协调器在 30s 取消模块，快照/补抓/核验各自 6–10s
        // 叠加会顶到上限（D 2026-12-04 质检 P2）。从取首页前开始计时，后续步骤只减不增。
        val syncDeadline = System.nanoTime() + TASK_FETCH_BUDGET_MS * 1_000_000
        return fetch(url) { body ->
            val homepage = convergeTaskPages(url, taskParser.parseTasks(body), syncDeadline)
            // 先补抓再核验：索引页/课程页新发现的 `SUBMITTED` 也要过详情页（D P2：索引页未核验）。
            val parsed = backfillTaskIndex(school, homepage, syncDeadline)
            val verified = verifySubmitted(school, parsed, syncDeadline)
            // 未登录时 MYSTU 会返回登录页或空壳：同样是“0 条 + 警告”，必须报失败，
            // 否则会显示“作业同步成功、0 条作业”。
            if (verified.tasks.isEmpty() && verified.warnings.isNotEmpty()) {
                error(verified.warnings.joinToString("；"))
            }
            ModuleResult.Success(verified.tasks, sourceCourseIds = verified.sourceCourseIds)
        }
    }

    /**
     * 对状态为 `SUBMITTED` 的任务做详情页核验（D 2026-12-04 P1/P2）。
     *
     * 首页 feed 与补抓索引页的提交状态都可能是「已提交」，详情页却写「提交草稿」；
     * v1.1 只对 `SUBMITTED` 自动完成，若照单全收会把草稿误完成。因此 feed 与补抓结果合并后，
     * 对每条 `SUBMITTED` 再抓一次详情页：
     * - 详情 `DRAFT` → `DRAFT`；`SUBMITTED` → 保持；`NOT_SUBMITTED` → `NOT_SUBMITTED`（详情权威）；
     * - 详情抓不到 / 状态未知 / 没有详情地址 / 预算耗尽 → `UNKNOWN`（不自动完成，下轮同步再试）。
     *
     * 预算独立于补抓详情页（[TASK_VERIFY_MAX_REQUESTS] 次/每个适配器实例；同步失败重试会重新计），
     * 不吃课程页与补抓的名额；非 `SUBMITTED` 的任务不发详情请求。
     *
     * 核验顺序按 [verifyCursor] **轮转**：`SUBMITTED` 超过预算或慢网时，尾部任务本轮记 `UNKNOWN`，
     * 下一轮从上次停下的位置先核验，避免固定顺序下尾部永远饿死（D 2026-12-04 质检 P2）。
     * 已经完成的本地任务仍会占名额——适配器拿不到任务库状态，这一层过滤只能由合并层保证安全。
     */
    private suspend fun verifySubmitted(school: SchoolInfo, page: TaskParse, syncDeadline: Long): TaskParse {
        val candidates = page.tasks.withIndex().filter { (_, task) -> task.schoolSubmission == "SUBMITTED" }
        if (candidates.isEmpty()) return page
        // 核验整体时间预算：8 次各自 4s 最坏 32s；6s 后未核验的记 UNKNOWN，且不越过模块总预算。
        val deadline = minOf(System.nanoTime() + TASK_VERIFY_BUDGET_MS * 1_000_000, syncDeadline)
        val budget = DetailRequestBudget(TASK_VERIFY_MAX_REQUESTS)
        val start = Math.floorMod(verifyCursor.get(), candidates.size)
        val ordered = candidates.drop(start) + candidates.take(start)
        val replaced = HashMap<Int, ImportedTask>(candidates.size)
        var unverified = 0
        var advance = 0
        ordered.forEachIndexed { position, (index, task) ->
            val url = task.externalId?.let { page.detailUrls[it] }
            if (url == null) {
                // 没有详情地址永远核验不了；不占预算，也不推进游标（否则会挡住后面的任务）。
                unverified++
                replaced[index] = task.copy(schoolSubmission = "UNKNOWN")
                return@forEachIndexed
            }
            if (System.nanoTime() > deadline || !budget.take()) {
                unverified++
                replaced[index] = task.copy(schoolSubmission = "UNKNOWN")
                return@forEachIndexed
            }
            advance = position + 1
            when (fetchTaskDetail(school, url)?.schoolSubmission) {
                "DRAFT" -> replaced[index] = task.copy(schoolSubmission = "DRAFT")
                "SUBMITTED" -> replaced[index] = task
                "NOT_SUBMITTED" -> replaced[index] = task.copy(schoolSubmission = "NOT_SUBMITTED")
                else -> {
                    unverified++
                    replaced[index] = task.copy(schoolSubmission = "UNKNOWN")
                }
            }
        }
        // 游标推进到最后一次真正发过请求的位置（按当前候选集取模，避免长期累加溢出）；
        // 任务增删后仍按同一位置继续轮转。
        verifyCursor.set((start + advance) % candidates.size)
        val tasks = page.tasks.mapIndexed { index, task -> replaced[index] ?: task }
        if (unverified == 0) return page.copy(tasks = tasks)
        return page.copy(
            tasks = tasks,
            warnings = page.warnings + "已提交作业的详情核验未完成（$unverified 条），暂不自动完成",
        )
    }

    /**
     * D 2026-11-21 兜底：MYSTU 首页快照随平台缓存波动，可能整门课消失/重现。
     * 同一次同步内再抓一页与已有课程块 ID 集合取并集，仍有新增才继续（≤[TASK_SNAPSHOT_MAX_PAGES]
     * 次封顶），集合不再新增即停。附加抓取失败/超时降级为已有结果，不影响主流程；
     * 打开时全量拉取的口径不变，不引入轮询。
     */
    private suspend fun convergeTaskPages(url: String, first: TaskParse, syncDeadline: Long): TaskParse {
        var pages = listOf(first)
        var ids = first.sourceCourseIds
        for (attempt in 2..TASK_SNAPSHOT_MAX_PAGES) {
            // 快照重抓也给模块总预算让路：剩余不足时直接停止，不发起注定跨过 deadline 的请求。
            val remainingMs = (syncDeadline - System.nanoTime()) / 1_000_000
            if (remainingMs <= 0) break
            val next = withTimeoutOrNull(minOf(TASK_SNAPSHOT_TIMEOUT_MS, remainingMs)) { refetchPage(url) } ?: break
            pages += next
            val union = ids + next.sourceCourseIds
            if (union.size == ids.size) break // 课程集合不再新增：页面稳定
            ids = union
        }
        return mergeTaskPages(pages)
    }

    private suspend fun refetchPage(url: String): TaskParse? = try {
        val reply = httpGet(url, cookieProvider(url),
            SchoolRule.CONNECT_TIMEOUT_MILLIS, SchoolRule.READ_TIMEOUT_MILLIS)
        dumpForDebug(url, reply.body)
        if (reply.code in 200..299 && !SchoolRule.looksLikeLoginPage(reply.body)) {
            taskParser.parseTasks(reply.body)
        } else null
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: IOException) {
        null
    }

    /**
     * P2 历史作业补抓（C 2026-11-25；2026-12-03 按 D 真机证据修编排）。
     *
     * 首页只展示“需要留意”的作业：已提交或截止较早的作业会整条移出首页，首次导入前
     * 也未缓存过，于是永远补不回来。E 的 `school_course_cache` 跨同步保存了见过的课程块编号，
     * 这里对「本次首页课程 ∪ 历史课程」逐课抓一次索引页（`mod/assign/index.php?id=`），
     * 按作业 ID 去重后与首页结果合并。
     *
     * 边界：
     * - 预算 [TASK_INDEX_MAX_COURSES] 门课 / [TASK_INDEX_BUDGET_MS] 总时长，单课超时
     *   [TASK_INDEX_REQUEST_TIMEOUT_MS]；仍属“打开时全量拉取”，不引入后台轮询；
     * - 单课失败只跳过该课；**只有“页面结构认不出”才计入连续失败**，正常 0 行空页
     *   （真实页原文“该课程中没有作业”）不计入，否则两门没作业的课就能把有作业的课挤出队列
     *   （D 2026-11-29 真机：2 个请求后停止、0 导入）；
     * - 新模块索引页 0 条且预算尚余时，再抓**课程页**（[SchoolInfo.coursePageUrlTemplate]）兜底：
     *   老模块作业的索引页在部分课程上报 Moodle 源码错误（`get_all_sections() is removed`，
     *   D 2026-12-03 真机），但同样的作业在课程页区块里正常列出（C 2026-12-03 改为课程页兜底）；
     * - 合并顺序首页优先，同一作业 ID 不会被索引页覆盖，重复同步结果稳定。
     */
    private suspend fun backfillTaskIndex(school: SchoolInfo, homepage: TaskParse, syncDeadline: Long): TaskParse {
        val template = school.taskIndexUrlTemplate ?: return homepage
        val coursePageTemplate = school.coursePageUrlTemplate
        val known = runCatching { knownSourceCourses(school.id) }.getOrDefault(emptySet())
        val namesByCourse = homepage.tasks.mapNotNull { task ->
            val id = task.sourceCourseId
            val name = task.sourceCourseName
            if (id != null && name != null) id to name else null
        }.toMap()
        val courseIds = (homepage.sourceCourseIds + known)
            .filter(::isCourseId)
            .distinct()
            // 本次首页没出现的课程优先：历史作业最可能藏在“整课被首页移出”的情况里。
            .sortedBy { if (it in homepage.sourceCourseIds) 1 else 0 }
            .take(TASK_INDEX_MAX_COURSES)
        if (courseIds.isEmpty()) return homepage

        val deadline = minOf(System.nanoTime() + TASK_INDEX_BUDGET_MS * 1_000_000, syncDeadline)
        if (System.nanoTime() > deadline) return homepage
        // 详情页请求是整次同步共享的预算（D 2026-12-03：按“每课 4 次”会随课数放大到 11 次以上，
        // 与文档“每次同步 ≤4”不符）；单课再限 4 次，避免一门课吃掉所有名额。
        val detailBudget = DetailRequestBudget(TASK_DETAIL_MAX_REQUESTS_PER_SYNC)
        var missStreak = 0
        val extra = mutableListOf<ImportedTask>()
        val extraDetails = LinkedHashMap<String, String>()
        for (courseId in courseIds) {
            if (System.nanoTime() > deadline) break
            val primary = fetchTaskIndex(template, courseId, namesByCourse[courseId]) ?: continue
            val found = primary.tasks.toMutableList()
            // 索引页的详情地址必须随补抓结果一起合并，否则「已提交」核验拿不到地址（D P2-1）。
            val extraDetailUrls = LinkedHashMap<String, String>()
            extraDetailUrls.putAll(primary.detailUrls)
            if (primary.tasks.isEmpty() && primary.structureRecognized && coursePageTemplate != null &&
                System.nanoTime() <= deadline
            ) {
                // 新模块索引页明确 0 条：老模块作业不在此页，改抓课程页区块（索引页在部分课程上报错）。
                fetchCoursePage(school, coursePageTemplate, courseId, namesByCourse[courseId], deadline, detailBudget)
                    ?.let {
                        found += it.tasks
                        it.detailUrls.forEach { (id, url) -> extraDetailUrls.putIfAbsent(id, url) }
                    }
            }
            if (found.isEmpty()) {
                // 结构认不出才拦；正常空页说明这门课确实没有可补的作业，继续下一门。
                if (!primary.structureRecognized && ++missStreak >= TASK_INDEX_MISS_TOLERANCE) break
                continue
            }
            missStreak = 0
            extra += found
            extraDetails.putAll(extraDetailUrls)
        }
        if (extra.isEmpty()) return homepage
        return mergeTaskPages(
            listOf(homepage, TaskParse(extra, missingIdentity = 0, warnings = emptyList(),
                sourceCourseIds = homepage.sourceCourseIds, detailUrls = extraDetails)),
        )
    }

    private suspend fun fetchTaskIndex(template: String, courseId: String, courseName: String?): TaskParse? =
        fetchCoursePageLike(template, courseId) { body -> taskParser.parseTaskIndex(body, courseId, courseName) }

    /** 课程页兜底（C 2026-12-03）：老模块索引页报错时，作业仍在课程页区块里。 */
    private suspend fun fetchCoursePage(
        school: SchoolInfo,
        template: String,
        courseId: String,
        courseName: String?,
        deadline: Long,
        detailBudget: DetailRequestBudget,
    ): TaskParse? {
        val page = fetchCoursePageLike(template, courseId) { body ->
            taskParser.parseCoursePage(body, courseId, courseName)
        } ?: return null
        return enrichFromDetail(school, page, deadline, detailBudget)
    }

    /**
     * 课程页只能“发现”作业：没有到期日程与提交状态。对缺字段的活动按详情页补全
     * （D 2026-12-03 样例：详情页有「开放时间/截止时间」表与提交区文字）。
     *
     * 预算：每次同步最多 [TASK_DETAIL_MAX_REQUESTS_PER_SYNC] 次详情请求（多课合计），
     * 单课最多 [TASK_DETAIL_MAX_REQUESTS_PER_COURSE] 次，且不越过补抓总 deadline；
     * 补不到的字段保持 null，任务仍以 `fieldsComplete=false` 上交（只用于发现，不覆盖已有字段）。
     */
    private suspend fun enrichFromDetail(
        school: SchoolInfo,
        page: TaskParse,
        deadline: Long,
        detailBudget: DetailRequestBudget,
    ): TaskParse {
        if (page.detailUrls.isEmpty()) return page
        var budget = TASK_DETAIL_MAX_REQUESTS_PER_COURSE
        val enriched = page.tasks.map { task ->
            val id = task.externalId
            val url = id?.let { page.detailUrls[it] }
            if (url == null || budget <= 0 || System.nanoTime() > deadline || !detailBudget.take()) return@map task
            budget--
            val detail = fetchTaskDetail(school, url) ?: return@map task
            val dueAt = task.fields.dueAt ?: detail.dueAt
            val status = task.schoolSubmission ?: detail.schoolSubmission
            if (dueAt == null && status == null) task
            else task.copy(
                fields = task.fields.copy(dueAt = dueAt),
                schoolSubmission = status,
                // 仍是“补全型”来源：合并层只补已知字段，不用空值覆盖已有任务的截止/状态。
                fieldsComplete = false,
            )
        }
        return page.copy(tasks = enriched)
    }

    /** 单条作业详情页（`mod/assign|assignment/view.php?id=`）：只补到期与提交状态。 */
    private suspend fun fetchTaskDetail(school: SchoolInfo, url: String): TaskDetail? = try {
        // 只接受本校业务页面（MYSTU 与门户不是同一主机，按作业页所在主机校验）。
        if (SchoolRule.hostOf(url) != SchoolRule.hostOf(school.taskListUrl ?: school.portalUrl)) {
            null
        } else {
            val reply = withTimeoutOrNull(TASK_INDEX_REQUEST_TIMEOUT_MS) {
                httpGet(url, cookieProvider(url), TASK_INDEX_CONNECT_TIMEOUT_MS, TASK_INDEX_READ_TIMEOUT_MS)
            } ?: return null
            dumpForDebug(url, reply.body)
            if (reply.code !in 200..299 || SchoolRule.looksLikeLoginPage(reply.body)) null
            else taskParser.parseTaskDetail(reply.body)
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    /**
     * 每课一次请求的通用取页：`{id}` 替换、超时、登录页/非 2xx 视为失败（返回 null，跳过该课），
     * 调试构建落盘，解析交给调用方。索引页与课程页共用，保持同一套预算与降级口径。
     */
    private suspend fun fetchCoursePageLike(
        template: String,
        courseId: String,
        parse: (String) -> TaskParse,
    ): TaskParse? {
        val url = template.replace(COURSE_ID_PLACEHOLDER, courseId)
        return try {
            val reply = withTimeoutOrNull(TASK_INDEX_REQUEST_TIMEOUT_MS) {
                httpGet(url, cookieProvider(url), TASK_INDEX_CONNECT_TIMEOUT_MS, TASK_INDEX_READ_TIMEOUT_MS)
            } ?: return null
            dumpForDebug(url, reply.body)
            if (reply.code !in 200..299 || SchoolRule.looksLikeLoginPage(reply.body)) return null
            parse(reply.body)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }

    /** 课程块编号只作为索引页 URL 参数使用，必须是纯数字，避免拼接任意地址。 */
    private fun isCourseId(value: String): Boolean =
        value.isNotBlank() && value.all { it in '0'..'9' }

    /** 多页快照合并：按 externalId 去重（同 ID 保留首页内容），缺 ID 条目按标题+截止+课程折叠。 */
    internal fun mergeTaskPages(pages: List<TaskParse>): TaskParse {
        if (pages.size == 1) return pages.single()
        val byId = LinkedHashMap<String, ImportedTask>()
        val unidentified = LinkedHashMap<String, ImportedTask>()
        val warnings = LinkedHashSet<String>()
        val ids = LinkedHashSet<String>()
        val detailUrls = LinkedHashMap<String, String>()
        for (page in pages) {
            warnings += page.warnings
            ids += page.sourceCourseIds
            // 详情地址按页序合并：首页先到先得，补抓页只补首页没有的作业（D 2026-12-04 P1：
            // 此前整体丢弃，feed 的 SUBMITTED 核验拿不到地址）。
            for ((id, url) in page.detailUrls) detailUrls.putIfAbsent(id, url)
            for (task in page.tasks) {
                val id = task.externalId
                if (id != null) byId.putIfAbsent(id, task)
                else {
                    val key = "${task.fields.title}|${task.fields.dueAt}|${task.sourceCourseId}"
                    unidentified.putIfAbsent(key, task)
                }
            }
        }
        return TaskParse(
            tasks = byId.values + unidentified.values,
            missingIdentity = unidentified.size,
            warnings = warnings.toList(),
            sourceCourseIds = ids,
            detailUrls = detailUrls,
        )
    }

    private suspend fun <T> fetch(url: String, parse: suspend (String) -> ModuleResult<T>): ModuleResult<T> =
        withContext(Dispatchers.IO) {
            try {
                val reply = httpGet(url, cookieProvider(url),
                    SchoolRule.CONNECT_TIMEOUT_MILLIS, SchoolRule.READ_TIMEOUT_MILLIS)
                dumpForDebug(url, reply.body)
                when {
                    reply.code == 401 || reply.code == 403 ||
                        SchoolRule.looksLikeLoginPage(reply.body) -> ModuleResult.Failure(SyncFailure.EXPIRED)
                    reply.code !in 200..299 -> ModuleResult.Failure(SyncFailure.REMOTE_ERROR)
                    else -> try {
                        parse(reply.body)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        ModuleResult.Failure(SyncFailure.PARSE_ERROR)
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: IOException) {
                ModuleResult.Failure(SyncFailure.OFFLINE, retryable = true)
            }
        }

    /** 仅当传入 debugDumpDir 时生效：保存原始响应，便于离线复现解析问题。 */
    private fun dumpForDebug(url: String, body: String) {
        val dir = debugDumpDir ?: return
        runCatching {
            dir.mkdirs()
            val stamp = java.time.format.DateTimeFormatter.ofPattern("HHmmss-SSS")
                .withZone(java.time.ZoneId.systemDefault()).format(java.time.Instant.now())
            val name = url.substringAfterLast('/').substringBefore('?').ifBlank { "page" }
            java.io.File(dir, "$name-$stamp.html").writeText(body)
        }
    }
}

internal fun ScheduleParse.toCourseSyncResult(): ModuleResult<ImportedCourse> =
    if (courses.isEmpty() || skippedCourses != 0 || warnings.isNotEmpty()) {
        ModuleResult.Failure(SyncFailure.PARSE_ERROR)
    } else {
        ModuleResult.Success(courses, completeSnapshot = true)
    }

private const val TASK_SNAPSHOT_MAX_PAGES = 3
private const val TASK_SNAPSHOT_TIMEOUT_MS = 10_000L

// P2 历史作业补抓的请求预算（C 2026-11-25）：每课 1 请求，总时长留在 E 的 30s 模块超时内。
private const val TASK_INDEX_MAX_COURSES = 12
private const val TASK_INDEX_MISS_TOLERANCE = 2
private const val TASK_INDEX_BUDGET_MS = 6_000L
// 课程页只“发现”作业；补全到期/状态的详情页请求单独限量：
// 整次同步最多 12 次（跨课合计），单课最多 4 次，避免请求数随课数放大。
private const val TASK_DETAIL_MAX_REQUESTS_PER_SYNC = 12
private const val TASK_DETAIL_MAX_REQUESTS_PER_COURSE = 4
// feed/索引页「已提交」的详情核验另设独立预算（D 2026-12-04 P1/P2）：不吃课程页/补抓的名额。
private const val TASK_VERIFY_MAX_REQUESTS = 8
// 核验的整体时间预算：最坏 8×4s 会顶到 30s 模块超时，6s 后未核验的记 UNKNOWN。
private const val TASK_VERIFY_BUDGET_MS = 6_000L
// 整个 tasks 模块的软预算（D 2026-12-04 质检 P2）：首页 + 快照 + 补抓 + 核验合计不跨过 24s，
// 给 E 的 30s 模块超时留出在途请求（单请求读取 4s）的余量；只在请求之间检查，不是硬上限。
private const val TASK_FETCH_BUDGET_MS = 24_000L
private const val TASK_INDEX_REQUEST_TIMEOUT_MS = 4_000L
private const val TASK_INDEX_CONNECT_TIMEOUT_MS = 3_000
private const val TASK_INDEX_READ_TIMEOUT_MS = 4_000
private const val COURSE_ID_PLACEHOLDER = "{id}"

/** 整次同步共享的详情页请求预算：跨课合计，用完即止（先判 deadline 再取名额）。 */
private class DetailRequestBudget(private var remaining: Int) {
    fun take(): Boolean = if (remaining > 0) { remaining--; true } else false
}
