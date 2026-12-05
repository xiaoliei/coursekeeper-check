package com.coursekeeper.school

import com.coursekeeper.data.sync.ImportedTask
import com.coursekeeper.data.sync.ModuleResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * feed「已提交」的详情核验（D 2026-12-04 真实草稿页 P1 续）。
 *
 * 背景：309125 的首页 feed 原文是「已提交, 没有评分」，详情页却是「提交草稿」；
 * v1.1 只对 `SUBMITTED` 自动完成，不核验就会把草稿误完成。本文件通过注入 httpGet 锁定：
 * - 真实 309125：feed 已提交 + 详情草稿 → `DRAFT`（不自动完成）；
 * - 详情确认已提交 → 保持 `SUBMITTED`；
 * - 详情抓取失败 → `UNKNOWN`（不保留 SUBMITTED，避免弱网下 P1 复现）；
 * - 非 `SUBMITTED` 的 feed 任务不发详情请求；
 * - 核验请求有独立预算，每次同步 ≤ [WebViewSchoolAdapter] 内部常量 8 次。
 */
class WebViewSchoolAdapterFeedVerifyTest {

    private val feed = fixture("mystu-feed-submitted-draft.html")
    private val draftDetail = fixture("mystu-detail-draft-real.html")
    private val submittedDetail = fixture("mystu-detail-submitted-files.html")

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("school/$name")!!.readBytes().decodeToString()

    private fun adapter(handler: (String) -> HttpReply) = WebViewSchoolAdapter(
        schoolProvider = { SchoolCatalog.default },
        courseParser = SchoolCatalog.courseParser,
        taskParser = SchoolCatalog.taskParser,
        cookieProvider = { "session=1" },
        knownSourceCourses = { emptySet() },
        httpGet = { url, _, _, _ -> handler(url) },
    )

    private fun isDetailUrl(url: String): Boolean =
        ("mod/assign" in url || "mod/assignment" in url) && "view.php?id=" in url

    /** 首页给 feed，详情按用例决定，其余（索引/课程页）回空索引页。 */
    private fun handler(feedHtml: String, detail: (String) -> HttpReply): (String) -> HttpReply = { url ->
        when {
            url == SchoolCatalog.default.taskListUrl -> HttpReply(200, feedHtml, url)
            isDetailUrl(url) -> detail(url)
            else -> HttpReply(200, fixture("mystu-assign-index-empty.html"), url)
        }
    }

    @Test
    fun realDraft309125IsDowngradedFromFeedSubmittedToDraft() = runTest {
        val detailRequests = mutableListOf<String>()
        val adapter = adapter(
            handler(feed) { url ->
                detailRequests += url
                HttpReply(200, draftDetail, url)
            },
        )

        val result = adapter.fetchTasks() as ModuleResult.Success<ImportedTask>

        val task = result.records.single { it.externalId == "309125" }
        assertEquals("feed「已提交, 没有评分」+ 详情「提交草稿」→ DRAFT", "DRAFT", task.schoolSubmission)
        assertEquals("只核验 SUBMITTED 的那一条", 1, detailRequests.size)
        assertEquals("核验用详情页地址来自 feed 锚点", 1, detailRequests.count { "id=309125" in it })
        assertTrue(
            "另一条未提交作业不请求详情",
            detailRequests.none { "id=307183" in it },
        )
    }

    @Test
    fun feedSubmittedConfirmedByDetailStaysSubmitted() = runTest {
        val adapter = adapter(handler(feed) { url -> HttpReply(200, submittedDetail, url) })

        val result = adapter.fetchTasks() as ModuleResult.Success<ImportedTask>

        assertEquals(
            "详情确认已提交：状态不变",
            "SUBMITTED",
            result.records.single { it.externalId == "309125" }.schoolSubmission,
        )
    }

    @Test
    fun detailFailureDegradesFeedSubmittedToUnknown() = runTest {
        val adapter = adapter(handler(feed) { url -> HttpReply(404, "not found", url) })

        val result = adapter.fetchTasks() as ModuleResult.Success<ImportedTask>

        assertEquals(
            "抓不到详情就不保留 SUBMITTED（否则弱网下 P1 复现）",
            "UNKNOWN",
            result.records.single { it.externalId == "309125" }.schoolSubmission,
        )
    }

    @Test
    fun pendingFeedTasksDoNotTriggerDetailVerification() = runTest {
        val pendingOnlyFeed = """
            <div id="course-1001" class="box coursebox">
              <h2><a href="https://my.stu.edu.cn/courses/campus/course/view.php?id=1001">[2026秋] 待交课程</a></h2>
              <div class="assignment overview">
                <div class="name"><a href="https://my.stu.edu.cn/courses/campus/mod/assign/view.php?id=700001">待交作业</a></div>
                <div class="info">截止时间: 2026年12月10日 星期四 15:45</div>
                <div class="details">还未提交</div>
              </div>
            </div>
        """.trimIndent()
        val detailRequests = mutableListOf<String>()
        val adapter = adapter(
            handler(pendingOnlyFeed) { url ->
                detailRequests += url
                HttpReply(200, draftDetail, url)
            },
        )

        val result = adapter.fetchTasks() as ModuleResult.Success<ImportedTask>

        val task = result.records.single { it.externalId == "700001" }
        assertEquals("非 SUBMITTED 状态照旧", "NOT_SUBMITTED", task.schoolSubmission)
        assertTrue("非 SUBMITTED 的 feed 任务不发详情请求", detailRequests.isEmpty())
    }

    @Test
    fun verificationRequestsAreCappedAtEightPerSync() = runTest {
        val nineSubmitted = buildString {
            append("""<div id="course-1001" class="box coursebox">""")
            append("""<h2><a href="https://my.stu.edu.cn/courses/campus/course/view.php?id=1001">[2026秋] 大课</a></h2>""")
            repeat(9) { index ->
                append(
                    """<div class="assignment overview">""" +
                        """<div class="name"><a href="https://my.stu.edu.cn/courses/campus/mod/assign/view.php?id=60$index">作业$index</a></div>""" +
                        """<div class="info">截止时间: 2026年12月10日 星期四 15:45</div>""" +
                        """<div class="details">已提交</div></div>""",
                )
            }
            append("</div>")
        }
        val detailRequests = mutableListOf<String>()
        val adapter = adapter(
            handler(nineSubmitted) { url ->
                detailRequests += url
                HttpReply(200, submittedDetail, url)
            },
        )

        val result = adapter.fetchTasks() as ModuleResult.Success<ImportedTask>

        assertEquals("核验预算独立、上限 8 次", 8, detailRequests.size)
        assertEquals("核验通过的保持 SUBMITTED", 8, result.records.count { it.schoolSubmission == "SUBMITTED" })
        assertEquals("超出预算的降级 UNKNOWN，不自动完成", 1, result.records.count { it.schoolSubmission == "UNKNOWN" })
    }

    /**
     * D 2026-12-04 质检 P2-2：固定顺序下尾部任务永远轮不到。游标按上次停下的位置轮转，
     * 第二轮先核验上一轮记 `UNKNOWN` 的那条，最终所有任务都能被覆盖。
     */
    @Test
    fun verificationCursorRotatesAcrossSyncsSoTailIsNotStarved() = runTest {
        val nineSubmitted = feedOf(
            (0 until 9).map { index -> "60$index" to "作业$index" },
        )
        val adapter = adapter(handler(nineSubmitted) { url -> HttpReply(200, submittedDetail, url) })

        val first = adapter.fetchTasks() as ModuleResult.Success<ImportedTask>
        val starved = first.records.single { it.schoolSubmission == "UNKNOWN" }
        assertEquals("第一轮尾部第 9 条没拿到预算", "608", starved.externalId)

        val second = adapter.fetchTasks() as ModuleResult.Success<ImportedTask>

        assertEquals(
            "第二轮从上一轮停下的位置开始，尾部任务不再饿死",
            "SUBMITTED",
            second.records.single { it.externalId == "608" }.schoolSubmission,
        )
        assertEquals("第二轮仍有 8 条核验通过", 8, second.records.count { it.schoolSubmission == "SUBMITTED" })
        assertEquals("第二轮轮到的是另一条尾部", "607", second.records.single { it.schoolSubmission == "UNKNOWN" }.externalId)
    }

    /**
     * D 2026-12-04 质检 P2-1：索引页的「已提交」此前不核验。索引行现在带 `detailUrls`，
     * 补抓合并后与 feed 走同一轮详情核验；草稿不会因为索引页写「已提交」而被自动完成。
     */
    @Test
    fun indexPageSubmittedIsDowngradedByDetailVerification() = runTest {
        val pendingFeed = """
            <div id="course-1001" class="box coursebox">
              <h2><a href="https://my.stu.edu.cn/courses/campus/course/view.php?id=1001">[2026秋] 软件工程</a></h2>
              <div class="assignment overview">
                <div class="name"><a href="https://my.stu.edu.cn/courses/campus/mod/assignment/view.php?id=700000">首页作业</a></div>
                <div class="info">截止时间: 2026年12月10日 星期四 15:45</div>
                <div class="details">还未提交</div>
              </div>
            </div>
        """.trimIndent()
        val index = """
            <html><body id="page-mod-assign-index"><table class="generaltable">
              <thead><tr><th>作业名</th><th>到期日期</th><th>提交状态</th></tr></thead>
              <tbody><tr>
                <td><a href="https://my.stu.edu.cn/courses/campus/mod/assign/view.php?id=700009">索引页草稿</a></td>
                <td>2026年12月10日 星期四 15:45</td>
                <td>已提交</td>
              </tr></tbody>
            </table></body></html>
        """.trimIndent()
        val detailRequests = mutableListOf<String>()
        val adapter = adapter(
            handler(pendingFeed) { url ->
                detailRequests += url
                HttpReply(200, draftDetail, url)
            }.let { base ->
                { url: String ->
                    if ("index.php" in url) HttpReply(200, index, url) else base(url)
                }
            },
        )

        val result = adapter.fetchTasks() as ModuleResult.Success<ImportedTask>

        val task = result.records.single { it.externalId == "700009" }
        assertEquals("索引页「已提交」+ 详情草稿 → DRAFT，不自动完成", "DRAFT", task.schoolSubmission)
        assertTrue("索引页任务也要发详情核验", detailRequests.any { "id=700009" in it })
    }

    /**
     * 「大量作业核验」：20 条 `SUBMITTED` 超过单轮 8 次预算，靠轮转在 3 轮同步内全部覆盖；
     * 单轮未覆盖的任务只会暂记 `UNKNOWN`（不自动完成），不会丢任务或重复入库。
     */
    @Test
    fun manySubmittedTasksAreCoveredAcrossThreeSyncs() = runTest {
        val twenty = feedOf((0 until 20).map { index -> "71${100 + index}" to "作业$index" })
        val requested = linkedSetOf<String>()
        val adapter = adapter(
            handler(twenty) { url ->
                requested += url.substringAfter("id=")
                HttpReply(200, submittedDetail, url)
            },
        )

        repeat(3) { adapter.fetchTasks() }

        assertEquals("三轮轮转覆盖全部 20 条", 20, requested.size)
        assertTrue("每条都实际核验过", (0 until 20).all { "71${100 + it}" in requested })
    }

    private fun feedOf(assignments: List<Pair<String, String>>): String = buildString {
        append("""<div id="course-1001" class="box coursebox">""")
        append("""<h2><a href="https://my.stu.edu.cn/courses/campus/course/view.php?id=1001">[2026秋] 大课</a></h2>""")
        for ((id, title) in assignments) {
            append(
                """<div class="assignment overview">""" +
                    """<div class="name"><a href="https://my.stu.edu.cn/courses/campus/mod/assign/view.php?id=$id">$title</a></div>""" +
                    """<div class="info">截止时间: 2026年12月10日 星期四 15:45</div>""" +
                    """<div class="details">已提交</div></div>""",
            )
        }
        append("</div>")
    }
}
