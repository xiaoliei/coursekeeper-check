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
}
