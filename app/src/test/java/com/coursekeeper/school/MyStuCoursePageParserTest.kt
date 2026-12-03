package com.coursekeeper.school

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

/**
 * 课程页活动兜底解析（成员 C，2026-12-03）。
 *
 * 起因：老模块 `mod/assignment` 的索引页在部分课程上报 Moodle 源码错误
 * （`get_all_sections() is removed`，D 2026-12-03 真机），但同样的作业在课程页区块里正常列出。
 * 课程页没有结构化的到期列与提交状态：到期只从标题解析，状态留空（不把未知当未提交）。
 */
class MyStuCoursePageParserTest {

    private val parser = MyStuTaskParser()

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("school/$name")!!.readBytes().decodeToString()

    private fun parse(html: String) =
        parser.parseCoursePage(html, courseId = "38486", courseName = "[2026秋] 应用密码学 方若宇")

    @Test
    fun activitiesOnCoursePageBecomeTasksWithDueDateFromTitle() {
        val result = parse(fixture("mystu-course-page-activities.html"))

        assertEquals("新老模块活动都取", 3, result.tasks.size)
        assertEquals(listOf("810001", "810002", "810003"), result.tasks.map { it.externalId })

        val first = result.tasks.first { it.externalId == "810001" }
        assertEquals("标题里的“截止时间…”要剥掉", "提交-实验-01", first.fields.title)
        assertEquals(
            "截止时间从标题解析（全角冒号 23：59）",
            LocalDateTime.of(2026, 11, 15, 23, 59),
            first.fields.dueAt,
        )
        assertNull("课程页不提供提交状态：留空，不猜未提交", first.schoolSubmission)
        assertEquals("38486", first.sourceCourseId)
        assertTrue(result.warnings.isEmpty())
        assertTrue(result.structureRecognized)
    }

    @Test
    fun activityWithoutDueInTitleKeepsDueEmpty() {
        val task = parse(fixture("mystu-course-page-activities.html"))
            .tasks
            .first { it.externalId == "810003" }

        assertNull("标题里没有截止时间就留空", task.fields.dueAt)
        assertEquals("新模块作业（标题里没有截止时间）", task.fields.title)
    }

    @Test
    fun coursePageWithoutActivitiesIsRecognizedButEmpty() {
        val html = """
            <html><body id="page-course-view-topics">
            <div class="course-content"><ul class="weeks"><li id="section-1" class="section main clearfix">
            <div class="content"><h3 class="sectionname"><span>9月21日 - 9月27日</span></h3></div></li></ul></div>
            </body></html>
        """.trimIndent()

        val result = parse(html)

        assertTrue(result.tasks.isEmpty())
        assertTrue("认得出课程页骨架 → 正常空，不当结构失败", result.structureRecognized)
    }

    @Test
    fun courseNameFallsBackToPageTitleWhenCallerHasNone() {
        // D 2026-12-03：应用密码学不在首页 feed，补抓时没有课程名，CBE-01 无从映射。
        val result = parser.parseCoursePage(
            fixture("mystu-course-page-activities.html"), courseId = "38486", courseName = null,
        )

        assertEquals("课程页标题里的课程名用于关联", "应用密码学", result.tasks.first().sourceCourseName)
        assertTrue(result.tasks.all { it.sourceCourseName == "应用密码学" })
    }

    @Test
    fun explicitCourseNameWinsOverPageTitle() {
        val result = parse(fixture("mystu-course-page-activities.html"))

        assertEquals("[2026秋] 应用密码学 方若宇", result.tasks.first().sourceCourseName)
    }

    @Test
    fun unknownPageIsNotTreatedAsRecognizedCoursePage() {
        val result = parse("<html><body><p>页面结构变化</p></body></html>")

        assertTrue(result.tasks.isEmpty())
        assertEquals(false, result.structureRecognized)
    }
}
