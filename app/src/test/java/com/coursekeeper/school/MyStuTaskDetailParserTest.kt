package com.coursekeeper.school

import com.coursekeeper.data.sync.ImportedTask
import com.coursekeeper.data.sync.ModuleResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

/**
 * 作业详情页补全（成员 C，2026-12-03）。
 *
 * 课程页只能“发现”作业；到期时间与提交状态在详情页（`mod/assign|assignment/view.php?id=`）。
 * 真实页（D 2026-12-03 样例）有「开放时间 / 截止时间」两列小表与提交区文字。
 */
class MyStuTaskDetailParserTest {

    private val parser = MyStuTaskParser()

    private fun detailPage(due: String, submitted: Boolean = false): String = """
        <html><body id="page-mod-assignment-view">
        <div role="main"><h2>提交-实验-01</h2>
          <div class="box generalbox"><table>
            <tr><td class="c0">开放时间:</td> <td class="c1">2026年11月4日 星期三 11:59</td></tr>
            <tr><td class="c0">截止时间:</td> <td class="c1">$due</td></tr>
          </table></div>
          <h3>提交的作业</h3>
          <div id="userfiles" class="box generalbox nofiles">${if (submitted) "已提交" else "没有提交任何文件"}</div>
        </div></body></html>
    """.trimIndent()

    @Test
    fun detailPageGivesDueTimeAndSubmissionState() {
        val detail = parser.parseTaskDetail(detailPage("2026年11月15日 星期日 23:59"))

        assertEquals(LocalDateTime.of(2026, 11, 15, 23, 59), detail?.dueAt)
        assertEquals("没有提交任何文件 = 未提交", "NOT_SUBMITTED", detail?.schoolSubmission)
    }

    @Test
    fun submittedDetailPageMapsToSubmitted() {
        val detail = parser.parseTaskDetail(detailPage("2026年11月15日 星期日 23:59", submitted = true))

        assertEquals("SUBMITTED", detail?.schoolSubmission)
    }

    @Test
    fun unknownPageIsNotTreatedAsDetail() {
        assertNull(parser.parseTaskDetail("<html><body><p>页面结构变化</p></body></html>"))
    }

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("school/$name")!!.readBytes().decodeToString()

    /**
     * D 2026-12-03 第三次复验的缺口：老模块已提交页只有 `<h3>提交的作业</h3>` + `#userfiles` 文件链接，
     * 没有「已提交」字样；旧解析返回 null，任务一直显示逾期。
     */
    @Test
    fun submittedFileWithoutSubmittedTextStillMapsToSubmitted() {
        val detail = parser.parseTaskDetail(fixture("mystu-detail-submitted-files.html"))

        assertEquals("截止时间仍从日期表取", LocalDateTime.of(2026, 11, 8, 23, 59), detail?.dueAt)
        assertEquals("提交区有文件链接即已提交", "SUBMITTED", detail?.schoolSubmission)
    }

    @Test
    fun unsubmittedSampleHasNoSubmissionFileAndStaysNotSubmitted() {
        val detail = parser.parseTaskDetail(fixture("mystu-detail-unsubmitted.html"))

        assertEquals(LocalDateTime.of(2026, 11, 16, 10, 20), detail?.dueAt)
        assertEquals("没有提交任何文件 = 未提交", "NOT_SUBMITTED", detail?.schoolSubmission)
    }

    /** 草稿状态在提交控件区块内：即使草稿箱有文件链接，也不能当已提交。 */
    @Test
    fun draftPageWithFileLinkStaysDraft() {
        val html = """
            <html><body id="page-mod-assignment-view"><div role="main">
              <div id="dates" class="box generalbox"><table>
                <tr><td class="c0">截止时间:</td> <td class="c1">2026年11月8日 星期日 23:59</td></tr>
              </table></div>
              <table class="submissionstatus"><tr><th>提交状态</th><td>草稿</td></tr></table>
              <div id="userfiles" class="box generalbox"><a href="https://my.stu.edu.cn/courses/campus/pluginfile.php/1/mod_assign/submission/2/draft.docx">draft.docx</a></div>
            </div></body></html>
        """.trimIndent()

        assertEquals("DRAFT", parser.parseTaskDetail(html)?.schoolSubmission)
    }

    /**
     * D 2026-12-04 真实草稿页（作业 309125，证据 `docs/evidence/d-draft-repro-2026-12-04/`）：
     * 「草稿」只在 `<h3>提交草稿</h3>` 与导航树 `p.tree_item`，`#userfiles` 里是
     * `mod_assignment/submission/` 文件链接——旧解析落到文件链接判据，把草稿误判成
     * `SUBMITTED`（P1，会误自动完成）。
     */
    @Test
    fun realDraftPageWithSubmissionFileLinkMapsToDraft() {
        val detail = parser.parseTaskDetail(fixture("mystu-detail-draft-real.html"))

        assertEquals(LocalDateTime.of(2026, 12, 10, 15, 45), detail?.dueAt)
        assertEquals("草稿页的文件链接不能当已提交", "DRAFT", detail?.schoolSubmission)
    }

    /** 草稿标记隔离：只有 `<h3>提交草稿</h3>`、没有导航树时也判 DRAFT。 */
    @Test
    fun draftHeadingAloneMapsToDraft() {
        val html = """
            <html><body id="page-mod-assignment-view"><div role="main">
              <div id="dates" class="box generalbox"><table>
                <tr><td class="c0">截止时间:</td> <td class="c1">2026年12月10日 星期四 15:45</td></tr>
              </table></div>
              <h3>提交草稿</h3>
              <div id="userfiles" class="box generalbox"><a href="https://my.stu.edu.cn/courses/campus/pluginfile.php/0/mod_assignment/submission/0/draft.docx">draft.docx</a></div>
            </div></body></html>
        """.trimIndent()

        assertEquals("DRAFT", parser.parseTaskDetail(html)?.schoolSubmission)
    }

    /** 草稿标记隔离：只有导航树 `p.tree_item` 的「提交草稿」、没有 h3 时也判 DRAFT。 */
    @Test
    fun draftTreeItemAloneMapsToDraft() {
        val html = """
            <html><body id="page-mod-assignment-view"><div role="main">
              <div id="dates" class="box generalbox"><table>
                <tr><td class="c0">截止时间:</td> <td class="c1">2026年12月10日 星期四 15:45</td></tr>
              </table></div>
              <div id="userfiles" class="box generalbox"><a href="https://my.stu.edu.cn/courses/campus/pluginfile.php/0/mod_assignment/submission/0/draft.docx">draft.docx</a></div>
              <div class="block_tree_box"><p class="tree_item branch"><span>提交草稿</span></p></div>
            </div></body></html>
        """.trimIndent()

        assertEquals("DRAFT", parser.parseTaskDetail(html)?.schoolSubmission)
    }

    /**
     * D 2026-12-03 第四轮 P3：已提交页面的帮助文案里可能恰好出现「草稿」。
     * 正文 `<p>` 不参与判定；h3/导航树只认静态标签「提交草稿」，裸「草稿」不算。
     */
    @Test
    fun draftWordInBodyHelpTextDoesNotOverrideSubmittedFile() {
        val html = """
            <html><body id="page-mod-assignment-view"><div role="main">
              <div id="dates" class="box generalbox"><table>
                <tr><td class="c0">截止时间:</td> <td class="c1">2026年11月8日 星期日 23:59</td></tr>
              </table></div>
              <p>提示：已提交的作业不能保存为草稿。</p>
              <div id="userfiles" class="box generalbox"><a href="https://my.stu.edu.cn/courses/campus/pluginfile.php/1/mod_assignment/submission/3/report.docx">report.docx</a></div>
            </div></body></html>
        """.trimIndent()

        assertEquals("SUBMITTED", parser.parseTaskDetail(html)?.schoolSubmission)
    }

    /** P2 守卫（双路质检 2026-12-04）：h3 里的「实验报告草稿要求」不是静态标签「提交草稿」。 */
    @Test
    fun draftWordInHeadingIsNotDraftLabel() {
        val html = """
            <html><body id="page-mod-assignment-view"><div role="main">
              <div id="dates" class="box generalbox"><table>
                <tr><td class="c0">截止时间:</td> <td class="c1">2026年12月10日 星期四 15:45</td></tr>
              </table></div>
              <h3>实验报告草稿要求</h3>
              <div id="userfiles" class="box generalbox"><a href="https://my.stu.edu.cn/courses/campus/pluginfile.php/0/mod_assignment/submission/0/report.docx">report.docx</a></div>
            </div></body></html>
        """.trimIndent()

        assertEquals("SUBMITTED", parser.parseTaskDetail(html)?.schoolSubmission)
    }

    /** P2 守卫（双路质检 2026-12-04）：导航树的同周活动名「开题报告草稿」不是草稿状态。 */
    @Test
    fun draftWordInTreeItemActivityIsNotDraftLabel() {
        val html = """
            <html><body id="page-mod-assignment-view"><div role="main">
              <div id="dates" class="box generalbox"><table>
                <tr><td class="c0">截止时间:</td> <td class="c1">2026年12月10日 星期四 15:45</td></tr>
              </table></div>
              <div id="userfiles" class="box generalbox"><a href="https://my.stu.edu.cn/courses/campus/pluginfile.php/0/mod_assignment/submission/0/report.docx">report.docx</a></div>
              <p class="tree_item leaf"><span>开题报告草稿</span></p>
            </div></body></html>
        """.trimIndent()

        assertEquals("SUBMITTED", parser.parseTaskDetail(html)?.schoolSubmission)
    }

    /**
     * D 2026-12-04 质检 P2-4：草稿状态标签并不总是「提交草稿」。本校/主题可能写成
     * 「保存草稿」「提交草稿（未发送）」；只要整节点是状态标签（可带括号备注），仍要判 `DRAFT`，
     * 不能因为文件链接落到 `SUBMITTED`。
     */
    @Test
    fun draftLabelVariantsWithFileLinkStayDraft() {
        fun page(label: String) = """
            <html><body id="page-mod-assignment-view"><div role="main">
              <div id="dates" class="box generalbox"><table>
                <tr><td class="c0">截止时间:</td> <td class="c1">2026年12月10日 星期四 15:45</td></tr>
              </table></div>
              <h3>$label</h3>
              <div id="userfiles" class="box generalbox"><a href="https://my.stu.edu.cn/courses/campus/pluginfile.php/0/mod_assignment/submission/0/report.docx">report.docx</a></div>
            </div></body></html>
        """.trimIndent()

        assertEquals("保存草稿", "DRAFT", parser.parseTaskDetail(page("保存草稿"))?.schoolSubmission)
        assertEquals("提交草稿（未发送）", "DRAFT", parser.parseTaskDetail(page("提交草稿（未发送）"))?.schoolSubmission)
    }

    /** 括号备注只在状态标签内：活动名里的「草稿」仍不能被当成草稿状态。 */
    @Test
    fun draftVariantGuardDoesNotMatchActivityTitles() {
        val html = """
            <html><body id="page-mod-assignment-view"><div role="main">
              <div id="dates" class="box generalbox"><table>
                <tr><td class="c0">截止时间:</td> <td class="c1">2026年12月10日 星期四 15:45</td></tr>
              </table></div>
              <div id="userfiles" class="box generalbox"><a href="https://my.stu.edu.cn/courses/campus/pluginfile.php/0/mod_assignment/submission/0/report.docx">report.docx</a></div>
              <p class="tree_item leaf"><span>提交草稿说明（附件）</span></p>
            </div></body></html>
        """.trimIndent()

        assertEquals("SUBMITTED", parser.parseTaskDetail(html)?.schoolSubmission)
    }

    /** 适配器：课程页发现的作业缺到期/状态时，按详情页补全，并把结果用于创建/更新。 */
    @Test
    fun adapterEnrichesCoursePageTaskFromDetailPage() = runTest {
        val requested = mutableListOf<String>()
        val adapter = WebViewSchoolAdapter(
            schoolProvider = { SchoolCatalog.default },
            courseParser = SchoolCatalog.courseParser,
            taskParser = SchoolCatalog.taskParser,
            cookieProvider = { "session=1" },
            knownSourceCourses = { emptySet() },
            httpGet = { url, _, _, _ ->
                requested += url
                when {
                    url == SchoolCatalog.default.taskListUrl -> HttpReply(200, sparseHomepage(), url)
                    "course/view.php" in url -> HttpReply(200, coursePage(), url)
                    "view.php?id=810001" in url -> HttpReply(200, detailPage("2026年11月15日 星期日 23:59"), url)
                    else -> HttpReply(200, "<html><body><p>该课程中没有作业</p></body></html>", url)
                }
            },
        )

        val result = adapter.fetchTasks() as ModuleResult.Success<ImportedTask>

        val task = result.records.single { it.externalId == "810001" }
        assertEquals("详情页补回的截止时间", LocalDateTime.of(2026, 11, 15, 23, 59), task.fields.dueAt)
        assertEquals("NOT_SUBMITTED", task.schoolSubmission)
        assertFalse("补全型来源仍不覆盖已有任务的未知字段", task.fieldsComplete)
        assertTrue(requested.any { "view.php?id=810001" in it })
    }

    private fun sparseHomepage(): String = """
        <div id="course-1001" class="box coursebox">
          <h2><a href="course/view.php?id=1001">[2026秋] 应用密码学 方若宇</a></h2>
        </div>
    """.trimIndent()

    private fun coursePage(): String = """
        <html><body id="page-course-view-topics">
        <div class="course-content"><ul class="weeks"><li id="section-1" class="section main clearfix">
        <div class="content"><ul class="section img-text">
          <li class="activity assignment modtype_assignment" id="module-810001">
            <div class="activityinstance">
              <a href="https://my.stu.edu.cn/courses/campus/mod/assignment/view.php?id=810001">
                <span class="instancename">提交-实验-01<span class="accesshide"> 作业 (2.2)</span></span>
              </a>
            </div>
          </li>
        </ul></div></li></ul></div>
        </body></html>
    """.trimIndent()
}
