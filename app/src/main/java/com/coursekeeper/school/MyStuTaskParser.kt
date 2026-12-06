package com.coursekeeper.school

import com.coursekeeper.data.TaskDraft
import com.coursekeeper.data.model.TaskType
import com.coursekeeper.data.sync.ImportedTask

/**
 * MYSTU 学习平台（Moodle）作业解析（成员 C，计划书 T05）。
 *
 * 实测页面（`my.stu.edu.cn/courses/campus/my/`，脱敏样例见
 * `app/src/test/resources/school/mystu-dashboard.html`）是 Moodle 的“课程概览”：
 * - 每门课一个 `div.coursebox#course-<id>`，课程标题形如 `[2026秋] 应用密码学 方若宇`；
 * - 作业块有两套模块（D 2026-11-21：`assignment` 老「作业 2.2」与 `assign` 新模块并存）：
 *   - 老：`div.assignment.overview` + `mod/assignment/view.php?id=` + 「截止时间: …」；
 *   - 新：`div.assign.overview` + `mod/assign/view.php?id=` + 「到期日期: …」，
 *     状态带「我的作业：」前缀与「未评分」尾缀；
 * - 块内结构一致：`div.name > a`（标题）、`div.info`（截止/到期时间）、`div.details`（提交状态）。
 *
 * 稳定标识取作业 ID（`view.php?id=`），两模块同规则；缺 ID 的按 `externalId = null` 上交由 E 计数。
 * 解析结果带 [TaskParse.sourceCourseIds]（本页出现的课程块 ID），供适配器做同次同步内的
 * 课程集合并集收敛（D 的兜底：首页快照随缓存波动，可能整课消失）。
 *
 * **不做课程关联**：MYSTU 的课程是另一套 ID 体系（`course/view.php?id=`），与教务课程编号
 * 不能直接对上；按课程名模糊匹配会引入错误关联。但会把源课程标识/名称与提交状态原样透传
 * （CBE-01 / CD-01），由 B/E 约定映射与展示口径后再落库，C 侧不猜测关联。
 */
class MyStuTaskParser : SchoolPageParser {

    override fun parseSchedule(html: String): ScheduleParse =
        ScheduleParse(emptyList(), 0, null, listOf("MYSTU 作业页不含课表"))

    /**
     * 每课作业索引页（`mod/assign/index.php?id=<课程ID>`，C 2026-11-25 P2；2026-12-03 按真实页校准）。
     *
     * 首页只列“需要留意”的作业，已提交或截止较早的整条移出，首次导入前也没缓存过。
     * 索引页按课程列本学期的全部作业，因此补抓它可覆盖“首页不再展示”的历史作业。
     *
     * 识别方式（D 2026-11-29 真实页证据）：
     * - 行：表格里含 `mod/assign(ment)?/view.php?id=` 链接的行，链接文本为标题，稳定 ID 取 `id=`；
     * - 列：优先按表头语义取「作业名 / 到期日期 / 提交状态」列，表头认不出时退回“行内日期+状态关键词”；
     * - 详情地址：行内 `view.php` href 一并放进 `detailUrls`，供适配器对索引页的「已提交」做详情核验；
     * - 课程名：调用方（首页 feed）没给名字时，从面包屑的 `course/view.php` 链接回退（2026-12-06 P2）；
     * - 空页：真实页 `该课程中没有作业` 是**正常 0 条**（该课确实没新模块作业），必须与
     *   “结构变了、解析不出来”区分，否则补抓会因空页提前停止（见 [TaskParse.structureRecognized]）。
     */
    override fun parseTaskIndex(html: String, courseId: String, courseName: String?): TaskParse {
        val header = indexColumns(html)
        val tasks = mutableListOf<ImportedTask>()
        val detailUrls = LinkedHashMap<String, String>()
        // MYSTU 独有课（不在教务课表/首页 feed）调用方没有课程名可传；索引页面包屑自带课程全名，
        // 用它回退，新导入的任务才不会丢显示用的来源课程名（D 2026-12-06 P2）。
        val sourceName = courseName?.takeIf { it.isNotBlank() } ?: indexCourseName(html)
        for (row in INDEX_ROW.findAll(html)) {
            val rowHtml = row.value
            val anchor = INDEX_LINK.find(rowHtml) ?: continue
            val detailUrl = anchor.groupValues[1].takeIf { it.isNotBlank() }
            val externalId = anchor.groupValues[2].takeIf { it.isNotBlank() } ?: continue
            val titleText = plainText(anchor.groupValues[3]).trim()
            val title = cleanTitle(titleText).take(MAX_TITLE_LENGTH)
            if (title.isBlank()) continue
            // 索引页一科一张表，一行一条作业：优先按表头定位日期/状态列，认不出再用行内文本。
            val cells = rowCells(rowHtml)
            val titleCell = if (titleText.isBlank()) -1 else cells.indexOfFirst { it.contains(titleText) }
            if (detailUrl != null) detailUrls.putIfAbsent(externalId, detailUrl)
            tasks += ImportedTask(
                externalId = externalId,
                fields = TaskDraft(
                    title = title,
                    type = typeOf(title),
                    dueAt = DueDates.parse(dueTextOf(cells, titleCell, header, rowHtml, anchor.value)),
                ),
                // 与首页一致：不猜跨系统课程关联，只透传来源课程（CBE-01 的映射在 E 的合并层）。
                courseExternalId = null,
                sourceCourseId = courseId,
                sourceCourseName = sourceName,
                schoolSubmission = submissionOf(statusTextOf(cells, titleCell, header, rowHtml, anchor.value)),
            )
        }
        val recognized = tasks.isNotEmpty() || looksLikeAssignmentIndex(html)
        val warnings = when {
            tasks.isNotEmpty() -> emptyList()
            // 正常空页（“该课程中没有作业”）不是解析失败，只是这门课没有可补抓的作业。
            recognized -> listOf("作业索引页显示该课程 0 条作业")
            else -> listOf("作业索引页未找到作业行（结构可能与首页不同）")
        }
        return TaskParse(
            tasks = tasks,
            missingIdentity = 0,
            warnings = warnings,
            sourceCourseIds = setOfNotNull(courseId.takeIf { it.isNotBlank() }),
            structureRecognized = recognized,
            detailUrls = detailUrls,
        )
    }

    /** 索引页表头语义列：只认「到期/截止」与「提交状态」，认不出返回 null，不按固定下标猜。 */
    private data class IndexColumns(val due: Int?, val status: Int?)

    private fun indexColumns(html: String): IndexColumns? {
        for (row in INDEX_ROW.findAll(html)) {
            if (!row.value.contains("<th", ignoreCase = true)) continue
            val texts = rowCells(row.value)
            if (texts.size < 2) continue
            val due = texts.indexOfFirst { DUE_HEADER.containsMatchIn(it) }
            val status = texts.indexOfFirst { STATUS_HEADER.containsMatchIn(it) }
            if (due >= 0 || status >= 0) return IndexColumns(due.takeIf { it >= 0 }, status.takeIf { it >= 0 })
        }
        return null
    }

    /**
     * 索引页自己的课程名：`<title>` 只有「作业」，但面包屑里有一条 `course/view.php` 链接，
     * 其 title/锚文本就是课程全名（真实页见 `mystu-assign-index-advanced.html`）。
     * 调用方（首页 feed）没给出名字时用它回退；面包屑没有课程链接就返回 null，不猜。
     */
    private fun indexCourseName(html: String): String? {
        val breadcrumb = BREADCRUMB.find(html)?.groupValues?.get(1) ?: return null
        for (anchor in ANCHOR.findAll(breadcrumb)) {
            val attrs = anchor.groupValues[1]
            if (!COURSE_VIEW_HREF.containsMatchIn(attrs)) continue
            val title = TITLE_ATTR.find(attrs)?.groupValues?.get(1)
            val name = title ?: plainText(anchor.groupValues[2])
            return cleanTitle(name).take(MAX_TITLE_LENGTH).takeIf { it.isNotBlank() }
        }
        return null
    }

    /** 一行的单元格纯文本；索引页表格是平的，不处理单元格内嵌表格。 */
    private fun rowCells(rowHtml: String): List<String> =
        rowHtml.split(CELL_START).drop(1).map { plainText(it.substringBefore("</td>").substringBefore("</th>")) }

    /**
     * 到期日期原文：表头给了「到期/截止」列就用该列（列为空表示平台没填，不用别处日期顶替）；
     * 否则在标题以外的单元格里找日期，优先带“截止/到期”字样的那个，最后退回整行文本（旧行为）。
     */
    private fun dueTextOf(
        cells: List<String>,
        titleCell: Int,
        header: IndexColumns?,
        rowHtml: String,
        anchorHtml: String,
    ): String {
        header?.due?.let { index -> if (index in cells.indices) return cells[index] }
        val candidates = cells.withIndex().filter { (index, text) ->
            index != titleCell && text.isNotBlank() && DueDates.parse(text) != null
        }
        return candidates.firstOrNull { DUE_LABEL.containsMatchIn(it.value) }?.value
            ?: candidates.firstOrNull()?.value
            ?: plainText(rowHtml.replace(anchorHtml, " "))
    }

    /** 提交状态原文：同上，表头给了「状态/提交」列就用该列，否则找行内**短格且命中状态词**的单元格。 */
    private fun statusTextOf(
        cells: List<String>,
        titleCell: Int,
        header: IndexColumns?,
        rowHtml: String,
        anchorHtml: String,
    ): String {
        header?.status?.let { index -> if (index in cells.indices) return cells[index] }
        // 真实索引页的表头可能两列都叫「作业」（作业名 + 提交状态），只能靠内容判断：
        // 状态格是“没有作业/已提交/未提交”这类短短语；标题很长且常含“提交入口”，不能只用关键词判（2026-12-03 真机）。
        return cells.withIndex().firstOrNull { (index, text) ->
            index != titleCell && text.length <= MAX_STATUS_TEXT_LENGTH && STATUS_HINT.containsMatchIn(text)
        }?.value ?: plainText(rowHtml.replace(anchorHtml, " "))
    }

    /** 是否是“作业索引页”本身（含 0 行空页）：用于区分正常空页与结构不符（D 2026-11-29）。 */
    private fun looksLikeAssignmentIndex(html: String): Boolean =
        INDEX_PAGE_MARKERS.any { it.containsMatchIn(html) }

    /**
     * 课程页的活动列表（`course/view.php?id=`，C 2026-12-03，D 真机证据）。
     *
     * 老模块索引页在部分课程上报 Moodle 源码错误（`get_all_sections() is removed`），
     * 但同样的作业在课程页区块里正常列出，所以新模块索引页 0 条时改抓课程页兜底。
     *
     * 只取 `mod/assign(ment)/view.php?id=` 活动链接；课程页没有结构化的到期列，
     * 截止时间从活动标题里解析（老师常写成 `…-截止时间 2026.11.15 23：59`），解析不出就留空；
     * 课程页不提供提交状态 → null（不把“未知”当“未提交”）。
     */
    override fun parseCoursePage(html: String, courseId: String, courseName: String?): TaskParse {
        val tasks = mutableListOf<ImportedTask>()
        val seen = LinkedHashSet<String>()
        val detailUrls = LinkedHashMap<String, String>()
        // 首页没出现的课没有名字可传（D 2026-12-03：应用密码学的作业补回来后因 sourceCourseName=null
        // 无法走 CBE-01 关联）。课程页标题自带课程名（`<title>课程：应用密码学</title>`），优先用调用方给的。
        val sourceName = courseName ?: courseNameOf(html)
        for (match in ACTIVITY_LINK.findAll(html)) {
            val detailUrl = match.groupValues[1]
            val externalId = match.groupValues[2].takeIf { it.isNotBlank() } ?: continue
            // 活动标题里常带 `accesshide` 的模块标签（如“作业 (2.2)”），先剥掉再取文本。
            val text = plainText(match.groupValues[3].replace(ACCESS_HIDE, " "))
            if (text.isBlank()) continue
            val title = cleanTitle(text).take(MAX_TITLE_LENGTH)
            if (title.isBlank() || !seen.add(externalId)) continue
            detailUrls[externalId] = detailUrl
            tasks += ImportedTask(
                externalId = externalId,
                fields = TaskDraft(title = title, type = typeOf(title), dueAt = DueDates.parse(text)),
                courseExternalId = null,
                sourceCourseId = courseId,
                sourceCourseName = sourceName,
                // 课程页不显示提交状态：留空，交给“未知就不自动完成”的既有口径。
                schoolSubmission = null,
                // 只是“发现”历史作业：不给已有任务覆盖截止/状态（合并层据此跳过更新）。
                fieldsComplete = false,
            )
        }
        val recognized = tasks.isNotEmpty() || looksLikeCoursePage(html)
        val warnings = when {
            tasks.isNotEmpty() -> emptyList()
            recognized -> listOf("课程页没有作业活动")
            else -> listOf("课程页结构无法识别")
        }
        return TaskParse(
            tasks = tasks,
            missingIdentity = 0,
            warnings = warnings,
            sourceCourseIds = setOfNotNull(courseId.takeIf { it.isNotBlank() }),
            structureRecognized = recognized,
            detailUrls = detailUrls,
        )
    }

    /**
     * 作业详情页：`开放时间 / 截止时间` 是一张两列小表（D 2026-12-03 样例），
     * 提交区文字可判「没有提交任何文件 / 已提交 / 草稿」。只取这两项，页面没有就留 null。
     *
     * 2026-12-03 补（D 第三次复验的样例）：老模块 `assignment` 已提交时提交区只列文件，
     * **没有「已提交」字样**（`<h3>提交的作业</h3>` + `#userfiles` 里的
     * `pluginfile.php/.../mod_assignment/submission/...` 链接），旧逻辑会判 null → 任务一直显示逾期。
     * 现在把「提交区存在提交文件链接」也判为 `SUBMITTED`。
     *
     * 2026-12-03 再补（D 第四轮 P3）：`草稿` 不再整页匹配，只在**提交控件区块**
     * （`#userfiles` / 提交状态区）里匹配——避免已提交页面的帮助文案恰好出现「草稿」被误判。
     * 判定顺序不变（未提交 → 草稿 → 文件链接 → 已提交）。
     *
     * 2026-12-04 补（D 真实草稿页复现 P1，样例 `309125`）：真实草稿页的「草稿」只在
     * `<h3>提交草稿</h3>` 与导航树 `p.tree_item` 里，`#userfiles` 中是
     * `mod_assignment/submission/` 文件链接——只按提交控件区块判定会落到文件链接判据、
     * 误判 `SUBMITTED`（导致误自动完成）。因此草稿范围补上 `<h3>` 与导航树，但**只认静态标签
     * 「提交草稿」**：导航树同时列周次/活动名，裸「草稿」会误伤已提交页（见 [DRAFT_LABEL]）；
     * 判序仍不变。
     */
    override fun parseTaskDetail(html: String): TaskDetail? {
        if (!DETAIL_PAGE_MARKERS.any { it.containsMatchIn(html) }) return null
        val text = plainText(html)
        val due = DUE_CELL.find(html)?.groupValues?.get(1)?.let { DueDates.parse(plainText(it)) }
            ?: DueDates.parse(text)
        val submissionText = submissionAreaText(html)
        val hasDraftLabel = hasDraftLabel(html)
        val status = when {
            "没有提交任何文件" in text || "未提交" in text || "没有作业" in text -> "NOT_SUBMITTED"
            // 草稿优先于文件链接：提交控件区块按「草稿」宽匹配；h3/导航树只认静态标签「提交草稿」。
            "草稿" in submissionText || hasDraftLabel -> "DRAFT"
            // 老模块提交后只有文件列表、没有「已提交」字样（D 的“报告一”样例）。
            SUBMISSION_FILE.containsMatchIn(html) -> "SUBMITTED"
            "已提交" in text -> "SUBMITTED"
            else -> null
        }
        return TaskDetail(dueAt = due, schoolSubmission = status)
    }

    /** 提交控件区块的纯文本：`#userfiles` 与提交状态表/块；「草稿」在这里仍按宽匹配。 */
    private fun submissionAreaText(html: String): String =
        SUBMISSION_AREA.flatMap { pattern -> pattern.findAll(html).map { it.value } }
            .joinToString(" ")
            .let(::plainText)

    /**
     * h3 / 导航树里是否有**草稿状态标签**：「提交草稿」「保存草稿」「草稿（未发送）」等。
     * 导航树会列周次、活动名与已提交文件名，用裸「草稿」包含匹配会被
     * 「开题报告草稿」「提交草稿说明」之类误伤，故这里只认整节点等于状态标签（允许括号备注）。
     */
    private fun hasDraftLabel(html: String): Boolean =
        DRAFT_LABEL.any { pattern ->
            pattern.findAll(html).any { DRAFT_LABEL_TEXT.matches(plainText(it.value)) }
        }

    /** 课程页骨架：`course-content` 区块容器或 course-view 页面 id。 */
    private fun looksLikeCoursePage(html: String): Boolean =
        COURSE_PAGE_MARKERS.any { it.containsMatchIn(html) }

    /** 课程页标题里的课程名（`<title>课程：应用密码学</title>`）；取不到返回 null，由调用方保持未关联。 */
    private fun courseNameOf(html: String): String? =
        COURSE_PAGE_TITLE.find(html)
            ?.groupValues?.get(1)
            ?.let { plainText(it).take(MAX_TITLE_LENGTH) }
            ?.takeIf { it.isNotBlank() }

    override fun parseTasks(html: String): TaskParse {
        val warnings = mutableListOf<String>()
        val tasks = mutableListOf<ImportedTask>()
        val detailUrls = LinkedHashMap<String, String>()
        var missingIdentity = 0

        val chunks = courseChunks(html)
        for (chunk in chunks) {
            for (match in ASSIGNMENT.findAll(chunk.html)) {
                val body = match.groupValues[1]
                val details = match.groupValues[2]
                val rawTitle = NAME_ANCHOR.find(body)?.groupValues?.get(1) ?: continue
                val title = cleanTitle(rawTitle).take(MAX_TITLE_LENGTH)
                if (title.isBlank()) continue

                val externalId = ASSIGNMENT_ID.find(body)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
                if (externalId == null) {
                    missingIdentity++
                    warnings += "「$title」缺少作业 ID，已暂缓导入"
                } else {
                    // 详情页地址只给适配器核验用（feed 的「已提交」可能与详情页矛盾，D 2026-12-04）。
                    // 同一页重复 ID 时保留第一条，与适配器多页合并的首页优先口径一致。
                    NAME_HREF.find(body)?.groupValues?.get(1)?.let { detailUrls.putIfAbsent(externalId, it) }
                }
                val info = INFO.find(body)?.groupValues?.get(1).orEmpty()
                tasks += ImportedTask(
                    externalId = externalId,
                    fields = TaskDraft(
                        title = title,
                        type = typeOf(title),
                        dueAt = DueDates.parse(info),
                    ),
                    // 教务课程编号与 MYSTU 课程 ID 不同源，不能直接当成已解析的关联。
                    courseExternalId = null,
                    sourceCourseId = chunk.id,
                    sourceCourseName = chunk.name,
                    schoolSubmission = submissionOf(details),
                )
            }
        }

        if (tasks.isEmpty() && warnings.isEmpty()) {
            warnings += "页面未找到作业列表（可能未登录或页面结构变化）"
        }
        return TaskParse(
            tasks = tasks,
            missingIdentity = missingIdentity,
            warnings = warnings,
            sourceCourseIds = chunks.mapNotNull { it.id }.toSet(),
            detailUrls = detailUrls,
        )
    }

    private data class CourseChunk(val id: String?, val name: String?, val html: String)

    /** 按课程块切分，避免作业 ID 跨课程串台；同时带上课程块的源标识与名称。 */
    private fun courseChunks(html: String): List<CourseChunk> {
        val matches = COURSE_BOX.findAll(html).toList()
        if (matches.isEmpty()) return listOf(CourseChunk(null, null, html))
        return matches.mapIndexed { index, match ->
            val start = match.range.first
            val end = if (index + 1 < matches.size) matches[index + 1].range.first else html.length
            val chunk = html.substring(start, end)
            CourseChunk(
                id = match.groupValues[1].ifBlank { null },
                name = COURSE_NAME.find(chunk)?.groupValues?.get(1)?.let(::plainText)?.takeIf { it.isNotBlank() },
                html = chunk,
            )
        }
    }

    /**
     * 索引页/概览的提交状态原文 → 归一化值（CD-01）。只做文本映射，不推断平台规则：
     * 判断“是否算完成、要不要从待办移出”仍由 D/E 按约定决定。
     * 新模块状态带「我的作业：」前缀与「未评分」尾缀（D 2026-11-21），归一前先清洗。
     * 本校索引页把“未提交”写成「没有作业」（2026-12-03 真机样例），按未提交归一。
     */
    private fun submissionOf(detailsHtml: String): String? {
        var text = plainText(detailsHtml)
        if (text.isBlank()) return null
        text = text.removePrefix("我的作业：").removePrefix("我的作业:").trim()
        text = text.replace(GRADE_SUFFIX, "").trim()
        return when {
            text.isBlank() -> null
            "草稿" in text -> "DRAFT"
            "重新提交" in text -> "REOPENED"
            "还未提交" in text || "未提交" in text || "没有作业" in text -> "NOT_SUBMITTED"
            "已提交" in text -> "SUBMITTED"
            else -> "UNKNOWN"
        }
    }

    private fun plainText(fragment: String): String =
        MiniHtml.unescape(fragment.replace(TAG, " ")).replace('\u00A0', ' ').trim()

    /** 标题里常带“-截止时间 2026.11.15 23：59”，去掉，截止时间以 div.info 为准。 */
    private fun cleanTitle(raw: String): String =
        raw.replace(TITLE_SUFFIX, "").trim()

    private fun typeOf(title: String): TaskType = when {
        "实验" in title || "报告" in title -> TaskType.LAB_REPORT
        "社团" in title || "俱乐部" in title -> TaskType.CLUB
        "实习" in title || "兼职" in title -> TaskType.WORK
        else -> TaskType.HOMEWORK
    }

    private companion object {
        const val MAX_TITLE_LENGTH = 60

        /** 状态格的文本上限：标题常含“提交入口”且远超该长度，用它把标题排除在状态候选外。 */
        const val MAX_STATUS_TEXT_LENGTH = 12

        /** 课程块，捕获 MYSTU 课程 ID（`course/view.php?id=` 同源）。 */
        val COURSE_BOX = Regex("""<div id="course-(\d+)"[^>]*>""")
        /** 课程标题锚文本，形如 `[2026秋] 应用密码学 方若宇`，作为源课程名称透传。 */
        val COURSE_NAME = Regex("""<h2[^>]*>.*?<a[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
        /**
         * 作业块兼容两套 Moodle 模块（D 2026-11-21，P1）：老 `assignment` 与新 `assign`。
         * 注意「assign overview」是「assignment overview」的前缀，用可选组区分。
         * 第 2 组捕获 `div.details` 的状态原文。
         */
        val ASSIGNMENT = Regex(
            """<div class="assign(?:ment)? overview">(.*?)<div class="details">(.*?)</div>""",
            RegexOption.DOT_MATCHES_ALL,
        )
        /** 作业稳定 ID：两模块同为 `view.php?id=`；`index.php` 链接没有作业 ID，按 null 上交。 */
        val ASSIGNMENT_ID = Regex("""mod/assign(?:ment)?/view\.php\?id=(\d+)""")
        val NAME_ANCHOR = Regex("""<div class="name">.*?<a[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
        /**
         * 作业名链接的 href（详情页地址）。独立于 [NAME_ANCHOR]：个别页面锚点可能缺 href，
         * 那时标题照常解析、只是没有详情地址可核验，不能因此丢掉整条作业。
         * Moodle 真实页的锚点形如 `<a title="作业 (2.2)" href="…view.php?id=307183">`。
         */
        val NAME_HREF = Regex("""<div class="name">.*?<a[^>]*href="([^"]+)"""", RegexOption.DOT_MATCHES_ALL)
        val INFO = Regex("""<div class="info">(.*?)</div>""", RegexOption.DOT_MATCHES_ALL)
        val TITLE_SUFFIX = Regex("""\s*[-－—]?\s*截止时间\s*[:：]?\s*\d{4}.*$""")
        /** 新模块状态尾缀「未评分」只描述评分状态，与提交状态无关，归一前剥掉。 */
        val GRADE_SUFFIX = Regex("""[,，、]?\s*未评分\s*$""")
        val TAG = Regex("<[^>]*>")

        // ---- 作业索引页（P2 历史作业补抓，C 2026-11-25）----

        /** 索引页的一行；一行一条作业，跨行内容用 DOT_MATCHES_ALL 一并读取。 */
        val INDEX_ROW = Regex("""<tr[^>]*>.*?</tr>""", RegexOption.DOT_MATCHES_ALL)
        /** 索引页单元格（`<td>`/`<th>`），用于按表头语义取列而不是按固定下标。 */
        val CELL_START = Regex("""<t[dh][^>]*>""", RegexOption.IGNORE_CASE)
        /** 表头语义：到期日期列（`到期日期`、`截止时间`）。 */
        val DUE_HEADER = Regex("""到期|截止""")
        /** 表头语义：提交状态列（`提交状态`、`状态`）。 */
        val STATUS_HEADER = Regex("""状态|提交""")
        /** 行内日期前的截止语义标签（一行同时含“开放时间/截止时间”时以截止为准）。 */
        val DUE_LABEL = Regex("""截止|到期""")
        /** 表头认不出状态列时的行内状态词表（真实页把“未提交”写成“没有作业”）。 */
        val STATUS_HINT = Regex("""提交|没有作业|未交|草稿|评分|完成""")
        /** 作业索引页骨架标记：真实页 body id + 标题 + 空页提示 + Moodle 表格类名。 */
        val INDEX_PAGE_MARKERS = listOf(
            Regex("""id="page-mod-assign(?:ment)?-index""""),
            Regex("""该课程中没有作业"""),
            Regex("""generaltable"""),
            Regex("""<h2[^>]*>\s*作业\s*</h2>"""),
        )
        /**
         * 行内作业链接：第 1 组是详情页地址，第 2 组是稳定作业 ID，第 3 组是链接文本（标题）。
         * 与首页同一规则，兼容老 `assignment` 与新 `assign` 两套模块；`index.php` 链接不算。
         */
        val INDEX_LINK = Regex(
            """<a[^>]*href=["']([^"']*mod/assign(?:ment)?/view\.php\?id=(\d+))["'][^>]*>(.*?)</a>""",
            RegexOption.DOT_MATCHES_ALL,
        )
        /** 索引页面包屑：`<div class="breadcrumb">…course/view.php?id=…</div>`，用于回退课程名。 */
        val BREADCRUMB = Regex(
            """<div[^>]*class="[^"]*breadcrumb[^"]*"[^>]*>(.*?)</div>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        /** 面包屑内的链接：第 1 组是属性、第 2 组是锚内 HTML。 */
        val ANCHOR = Regex(
            """<a([^>]*)>(.*?)</a>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        /** 判定「课程链接」而非分类链接：`course/view.php?id=` 只出现在当前课程。 */
        val COURSE_VIEW_HREF = Regex("""course/view\.php\?id=\d+""")
        /** 锚点 title 属性，真实页课程名在 `title` 里。 */
        val TITLE_ATTR = Regex("""title=["']([^"']*)["']""")

        // ---- 课程页活动列表（兜底路径，C 2026-12-03）----

        /**
         * 课程页活动链接：第 1 组是详情页地址、第 2 组是作业实例 ID、第 3 组是链接内 HTML
         * （标题在 `span.instancename` 里）。
         */
        val ACTIVITY_LINK = Regex(
            """<a[^>]*href=["']([^"']*mod/assign(?:ment)?/view\.php\?id=(\d+))["'][^>]*>(.*?)</a>""",
            RegexOption.DOT_MATCHES_ALL,
        )
        /** 活动标题里的模块标签（`作业 (2.2)` 等），不是标题的一部分。 */
        val ACCESS_HIDE = Regex("""<span class="accesshide[^"]*"[^>]*>.*?</span>""", RegexOption.DOT_MATCHES_ALL)
        /** 课程页骨架标记。 */
        val COURSE_PAGE_MARKERS = listOf(
            Regex("""class="course-content""""),
            Regex("""id="page-course-view"""),
        )
        /** 课程页标题：Moodle 的 `<title>课程：[2026秋] 应用密码学 方若宇</title>`；无前缀时整段都当课程名。 */
        val COURSE_PAGE_TITLE = Regex(
            """<title[^>]*>\s*(?:课程\s*[:：]\s*)?(.*?)</title>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )

        // ---- 作业详情页（补全到期与提交状态，C 2026-12-03）----

        /** 详情页「截止时间」标签格：`<td class="c0">截止时间:</td><td class="c1">2026年11月15日 星期日 23:59</td>`。 */
        val DUE_CELL = Regex(
            """截止时间[:：]?\s*</td>\s*<td[^>]*>(.*?)</td>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        /** 详情页骨架：提交区 / 时间表 / 提交记录任一存在。 */
        val DETAIL_PAGE_MARKERS = listOf(
            Regex("""id="userfiles""""),
            Regex("""截止时间"""),
            Regex("""提交的作业"""),
        )
        /** 提交区里的已提交文件链接（老 `assignment` 与新 `assign` 两套路径）。 */
        val SUBMISSION_FILE = Regex("""pluginfile\.php/[^"']*/mod_assign(?:ment)?/submission/""")
        /** 提交控件区块：`#userfiles` 与提交状态表/块；「草稿」在这里仍按宽匹配。 */
        val SUBMISSION_AREA = listOf(
            Regex("""<div[^>]*id="userfiles"[^>]*>.*?</div>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)),
            Regex(
                """<(?:table|div)[^>]*class="[^"]*submissionstatus[^"]*"[^>]*>.*?</(?:table|div)>""",
                setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
            ),
        )
        /**
         * h3 / 导航树的草稿静态标签：整节点匹配「提交草稿」「保存草稿」「草稿（未发送）」等。
         * 导航树会列周次/活动名（如「开题报告草稿」），包含匹配会把已提交页误判 DRAFT；
         * `#userfiles` 的懒惰匹配受嵌套限制，所以这两类节点用独立正则。
         */
        val DRAFT_LABEL = listOf(
            Regex("""<h3[^>]*>(.*?)</h3>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)),
            Regex(
                """<p[^>]*class="[^"]*tree_item[^"]*"[^>]*>(.*?)</p>""",
                setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
            ),
        )

        /** 草稿状态标签：动作前缀（提交/保存）+ 草稿，可带括号备注；不匹配活动名里的「草稿」。 */
        val DRAFT_LABEL_TEXT = Regex("""^(?:提交|保存)?\s*草稿(?:\s*[（(][^）)]{0,20}[）)])?$""")
    }
}
