package com.coursekeeper.school

import com.coursekeeper.data.sync.ImportedTask
import com.coursekeeper.data.sync.ModuleResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * P2 历史作业补抓（成员 C，2026-11-25）：适配器编排。
 *
 * 覆盖：首页 + 缓存课程编号 → 每课索引页补抓、按作业 ID 去重、缓存里“首页已移出”的课程
 * 也能补回；单课失败与结构不符时降级为首页结果；请求数受预算上限约束。
 * 通过注入 [WebViewSchoolAdapter] 的 httpGet 使用固定页面，不依赖真机与网络。
 */
class WebViewSchoolAdapterBackfillTest {

    private val homepage: String = fixture("mystu-dashboard.html")

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("school/$name")!!.readBytes().decodeToString()

    private fun indexPage(
        taskId: String,
        title: String,
        due: String = "2026年11月15日 星期日 23:59",
        status: String = "还未提交",
    ): String = """
        <html><body><table class="generaltable"><tbody>
          <tr class="assign">
            <td class="cell c0"><a href="https://my.stu.edu.cn/courses/campus/mod/assign/view.php?id=$taskId">$title</a></td>
            <td class="cell c1">$due</td>
            <td class="cell c2">$status</td>
          </tr>
        </tbody></table></body></html>
    """.trimIndent()

    private fun adapter(
        known: Set<String> = emptySet(),
        handler: (String) -> HttpReply,
    ): WebViewSchoolAdapter = WebViewSchoolAdapter(
        schoolProvider = { SchoolCatalog.default },
        courseParser = SchoolCatalog.courseParser,
        taskParser = SchoolCatalog.taskParser,
        cookieProvider = { "session=1" },
        knownSourceCourses = { known },
        httpGet = { url, _, _, _ -> handler(url) },
    )

    /** 首页只剩一门课、且首页本身没有作业块：历史作业只能靠索引页补抓（D 的“整课移出首页”场景）。 */
    private fun sparseHomepageFor(courseId: String): String = """
        <div id="course-$courseId" class="box coursebox">
          <h2><a href="course/view.php?id=$courseId">[2026秋] 应用密码学 方若宇</a></h2>
        </div>
    """.trimIndent()

    @Test
    fun indexBackfillAddsAssignmentsThatHomepageNoLongerShows() = runTest {
        val adapter = adapterFor { url ->
            when {
                url == SchoolCatalog.default.taskListUrl -> HttpReply(200, homepage, url)
                // 首页只保留首页快照里的作业；索引页还列着一条已移出首页的历史作业。
                "id=1001" in url -> HttpReply(200, indexPage("500101", "历史作业：实验报告一"), url)
                else -> HttpReply(200, "<html><body>无作业</body></html>", url)
            }
        }

        val result = adapter.fetchTasks() as ModuleResult.Success<ImportedTask>

        val backfilled = result.records.single { it.externalId == "500101" }
        assertEquals("历史作业：实验报告一", backfilled.fields.title)
        assertEquals("1001", backfilled.sourceCourseId)
        assertTrue("首页作业必须保留", result.records.any { it.externalId == "307183" })
        assertEquals("首页课程编号集合不被索引页改写", setOf("1001", "1002", "3001"), result.sourceCourseIds)
    }

    @Test
    fun cachedCourseMissingFromHomepageIsStillBackfilled() = runTest {
        val sparseHomepage = """
            <div id="course-1001" class="box coursebox">
              <h2><a href="course/view.php?id=1001">[2026秋] 应用密码学 方若宇</a></h2>
            </div>
        """.trimIndent()
        val adapter = adapterFor(known = setOf("4001")) { url ->
            when {
                url == SchoolCatalog.default.taskListUrl -> HttpReply(200, sparseHomepage, url)
                "id=4001" in url -> HttpReply(200, indexPage("600001", "整课移出首页的作业"), url)
                else -> HttpReply(200, "<html><body>无作业</body></html>", url)
            }
        }

        val result = adapter.fetchTasks() as ModuleResult.Success<ImportedTask>

        val recovered = result.records.single { it.externalId == "600001" }
        assertEquals("整课移出首页的作业", recovered.fields.title)
        assertEquals("缓存编号作为来源课程透传，合并层照样记账", "4001", recovered.sourceCourseId)
    }

    @Test
    fun failingIndexRequestDegradesToHomepageResult() = runTest {
        val adapter = adapterFor { url ->
            when {
                url == SchoolCatalog.default.taskListUrl -> HttpReply(200, homepage, url)
                else -> throw IOException("索引页暂时不可用")
            }
        }

        val result = adapter.fetchTasks() as ModuleResult.Success<ImportedTask>

        assertEquals("单课失败只跳过该课，不影响首页作业", 7, result.records.size)
        assertTrue(result.records.any { it.externalId == "410001" })
    }

    @Test
    fun unrecognizedIndexStructureStopsAfterTwoMissesInsteadOfWastingRequests() = runTest {
        val requestedIndex = mutableListOf<String>()
        val adapter = adapterFor { url ->
            when {
                url == SchoolCatalog.default.taskListUrl -> HttpReply(200, homepage, url)
                else -> {
                    requestedIndex += url
                    HttpReply(200, "<html><body>页面结构变化</body></html>", url)
                }
            }
        }

        val result = adapter.fetchTasks() as ModuleResult.Success<ImportedTask>

        assertEquals("首页结果原样返回", 7, result.records.size)
        assertEquals("连续两门课都解析不到作业行后停止，避免白耗请求", 2, requestedIndex.size)
    }

    /**
     * D 2026-11-29 真机：本轮补抓只发 2 个请求就停，正是被两门「该课程中没有作业」的 0 行页打断——
     * 有作业的课（排在其后）永远轮不到。正常空页不计入连续失败，后续课程必须照常抓。
     */
    @Test
    fun emptyIndexPagesDoNotStopBackfill() = runTest {
        val requestedIndex = mutableListOf<String>()
        val emptyPage = fixture("mystu-assign-index-empty.html")
        val adapter = adapterFor { url ->
            when {
                url == SchoolCatalog.default.taskListUrl -> HttpReply(200, homepage, url)
                "id=1001" in url || "id=1002" in url -> {
                    requestedIndex += url
                    HttpReply(200, emptyPage, url)
                }
                "id=3001" in url -> {
                    requestedIndex += url
                    HttpReply(200, indexPage("800001", "只有第三门课才有的历史作业"), url)
                }
                else -> HttpReply(404, "not found", url)
            }
        }

        val result = adapter.fetchTasks() as ModuleResult.Success<ImportedTask>

        assertTrue("两门空页之后仍抓到第三门课", result.records.any { it.externalId == "800001" })
        assertEquals("三门课都发过请求，空页没有提前结束补抓", 3, requestedIndex.count { "mod/assign/index.php" in it })
    }

    /**
     * 课程页兜底（C 2026-12-03，D 真机证据）：新模块索引页 0 条时，老模块作业在课程页区块里，
     * 而 `mod/assignment/index.php` 在部分课程上报 Moodle 源码错误。
     * 课程页只“发现”作业，缺到期/状态时再按详情页补全（每次同步限量）。
     */
    @Test
    fun coursePageIsFetchedWhenNewModuleIndexIsEmpty() = runTest {
        val requested = mutableListOf<String>()
        val detail = """
            <html><body id="page-mod-assignment-view"><div role="main">
            <div class="box generalbox"><table>
              <tr><td class="c0">开放时间:</td> <td class="c1">2026年11月4日 星期三 11:59</td></tr>
              <tr><td class="c0">截止时间:</td> <td class="c1">2026年11月15日 星期日 23:59</td></tr>
            </table></div>
            <div id="userfiles" class="box generalbox nofiles">没有提交任何文件</div>
            </div></body></html>
        """.trimIndent()
        val adapter = adapterFor { url ->
            when {
                url == SchoolCatalog.default.taskListUrl -> HttpReply(200, sparseHomepageFor("1001"), url)
                "course/view.php" in url -> {
                    requested += url
                    HttpReply(200, fixture("mystu-course-page-activities.html"), url)
                }
                "mod/assign" in url && "view.php" in url -> {
                    requested += url
                    HttpReply(200, detail, url)
                }
                else -> {
                    requested += url
                    HttpReply(200, fixture("mystu-assign-index-empty.html"), url)
                }
            }
        }

        val result = adapter.fetchTasks() as ModuleResult.Success<ImportedTask>

        val legacy = result.records.filter { it.externalId == "810001" || it.externalId == "810002" }
        assertEquals("课程页里的老模块作业入库", 2, legacy.size)
        val first = legacy.first { it.externalId == "810001" }
        assertEquals("提交-实验-01", first.fields.title)
        assertEquals("详情页补回的截止时间", java.time.LocalDateTime.of(2026, 11, 15, 23, 59), first.fields.dueAt)
        assertEquals("NOT_SUBMITTED", first.schoolSubmission)
        assertFalse("补全型来源：合并层只补已知字段，不清空已有值", first.fieldsComplete)
        assertTrue("兜底走课程页", requested.any { "course/view.php" in it })
        assertFalse("不再请求已损坏的老模块索引页", requested.any { "mod/assignment/index.php" in it })
        assertEquals("索引页 1 + 课程页 1 + 详情页 3（三个活动）", 5, requested.size)
        assertEquals("每个活动各 1 次详情页请求", 3, requested.count { "mod/assign" in it && "view.php?id=" in it })
    }

    @Test
    fun coursePageIsSkippedWhenNewModuleIndexAlreadyHasTasks() = runTest {
        val requested = mutableListOf<String>()
        val adapter = adapterFor { url ->
            when {
                url == SchoolCatalog.default.taskListUrl -> HttpReply(200, sparseHomepageFor("1001"), url)
                else -> {
                    requested += url
                    HttpReply(200, indexPage("820001", "新模块作业"), url)
                }
            }
        }

        val result = adapter.fetchTasks() as ModuleResult.Success<ImportedTask>

        assertTrue(result.records.any { it.externalId == "820001" })
        assertEquals("新模块页有作业时不再多打一次课程页", 1, requested.size)
        assertFalse(requested.any { "course/view.php" in it })
    }

    @Test
    fun indexRequestsAreCappedByCourseBudget() = runTest {
        val requestedIndex = mutableListOf<String>()
        val known = (1..30).map { "7$it" }.toSet()
        val adapter = adapterFor(known = known) { url ->
            when {
                url == SchoolCatalog.default.taskListUrl -> HttpReply(200, homepage, url)
                else -> {
                    requestedIndex += url
                    val courseId = url.substringAfter("id=")
                    HttpReply(200, indexPage("9$courseId", "补抓-$courseId"), url)
                }
            }
        }

        val result = adapter.fetchTasks() as ModuleResult.Success<ImportedTask>

        assertEquals("每课 1 请求、最多 12 门课", 12, requestedIndex.size)
        assertEquals("补抓结果已进入作业列表", 12, result.records.count { it.externalId?.startsWith("9") == true })
    }

    /**
     * D 2026-12-03 复验缺口（请求预算口径）：详情补全原先是“每门课 ≤4 次”，D 账号一轮实测 11 次，
     * 与文档“每次同步 ≤4”不符，且会随课数放大。现在单课 ≤4、整次同步共享 12 次。
     */
    @Test
    fun detailRequestsAreCappedPerCourse() = runTest {
        val requested = mutableListOf<String>()
        val adapter = adapterFor { url ->
            when {
                url == SchoolCatalog.default.taskListUrl -> HttpReply(200, sparseHomepageFor("1001"), url)
                "course/view.php" in url -> HttpReply(200, coursePageWithActivities("1001", 6), url)
                "view.php" in url -> {
                    requested += url
                    HttpReply(200, detailPage(), url)
                }
                else -> HttpReply(200, fixture("mystu-assign-index-empty.html"), url)
            }
        }

        adapter.fetchTasks()

        assertEquals("单课最多 4 次详情请求", 4, requested.size)
    }

    @Test
    fun detailRequestsShareOneBudgetAcrossCourses() = runTest {
        val requestedDetails = mutableListOf<String>()
        val known = (1..12).map { "10$it" }.toSet()
        val adapter = adapterFor(known = known) { url ->
            when {
                url == SchoolCatalog.default.taskListUrl -> HttpReply(200, sparseHomepageFor("1001"), url)
                "course/view.php" in url ->
                    HttpReply(200, coursePageWithActivities(url.substringAfter("id="), 6), url)
                "view.php" in url -> {
                    requestedDetails += url
                    HttpReply(200, detailPage(), url)
                }
                else -> HttpReply(200, fixture("mystu-assign-index-empty.html"), url)
            }
        }

        adapter.fetchTasks()

        assertEquals("整次同步跨课合计最多 12 次详情请求", 12, requestedDetails.size)
    }

    /** 课程页活动列表（6 条），用于验证详情请求预算；标题/结构同真实页。 */
    private fun coursePageWithActivities(courseId: String, count: Int): String = buildString {
        append("""<html><head><title>课程：补抓课</title></head>""")
        append("""<body id="page-course-view-topics"><div class="course-content"><ul class="weeks">""")
        append("""<li id="section-1" class="section main clearfix"><ul class="section img-text">""")
        repeat(count) { index ->
            append(
                """<li class="activity assign modtype_assign"><div class="activityinstance">""" +
                    """<a href="https://my.stu.edu.cn/courses/campus/mod/assign/view.php?id=9${courseId}0$index"""" +
                    """ class="aalink"><span class="instancename">作业$index<span class="accesshide"> 作业</span>""" +
                    """</span></a></div></li>""",
            )
        }
        append("""</ul></li></ul></div></body></html>""")
    }

    private fun detailPage(): String = """
        <html><body id="page-mod-assign-view"><div role="main">
        <div class="box generalbox"><table>
          <tr><td class="c0">截止时间:</td> <td class="c1">2026年11月15日 星期日 23:59</td></tr>
        </table></div>
        <div id="userfiles" class="box generalbox nofiles">没有提交任何文件</div>
        </div></body></html>
    """.trimIndent()

    @Test
    fun homepageWinsWhenIndexRepeatsTheSameAssignment() = runTest {
        val adapter = adapterFor { url ->
            when {
                url == SchoolCatalog.default.taskListUrl -> HttpReply(200, homepage, url)
                // 索引页把首页已有的 307183 再列一次，且标题/状态不同。
                "id=1001" in url -> HttpReply(200, indexPage("307183", "索引页标题", status = "已提交"), url)
                else -> HttpReply(200, "<html><body>无作业</body></html>", url)
            }
        }

        val result = adapter.fetchTasks() as ModuleResult.Success<ImportedTask>

        val task = result.records.single { it.externalId == "307183" }
        assertEquals("同 ID 保留首页内容，不给 E 上交自相矛盾的数据", "提交-实验-01", task.fields.title)
    }

    /** 与 [adapter] 同构但不带默认参数名的别名，避免测试正文里重复写空 map。 */
    private fun adapterFor(known: Set<String> = emptySet(), handler: (String) -> HttpReply) =
        adapter(known, handler)
}
