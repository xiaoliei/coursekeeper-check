package com.coursekeeper.school

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

/**
 * P2 历史作业补抓（成员 C，2026-11-25）：每课作业索引页解析。
 *
 * 样例 [mystu-assign-index.html] 按 Moodle 4.x `mod/assign/index.php` 的标准表格结构编写，
 * 老 `assignment` 模块混排。解析只看“行内 `view.php?id=` 链接”，因此类名/列顺序不是契约；
 * 真实页面结构不同则返回 0 条 + 警告，适配器跳过该课，不会误导入。
 */
class MyStuTaskIndexParserTest {

    private val parser = MyStuTaskParser()

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("school/$name")!!.readBytes().decodeToString()

    private fun parse(html: String) = parser.parseTaskIndex(html, courseId = "1001", courseName = "[2026秋] 应用密码学 方若宇")

    @Test
    fun allIndexRowsWithStableViewIdsAreParsedWithDueDateAndStatus() {
        val result = parse(fixture("mystu-assign-index.html"))

        assertEquals("两条新模块 + 一条老模块；index.php 行缺稳定 ID 不计入", 3, result.tasks.size)
        assertEquals(listOf("500001", "500002", "500003"), result.tasks.map { it.externalId })

        val submitted = result.tasks.first { it.externalId == "500001" }
        assertEquals("实验报告一", submitted.fields.title)
        assertEquals(LocalDateTime.of(2026, 10, 12, 23, 59), submitted.fields.dueAt)
        assertEquals("已提交应归一为 SUBMITTED，供 D v1.1 自动完成", "SUBMITTED", submitted.schoolSubmission)

        val pending = result.tasks.first { it.externalId == "500002" }
        assertEquals("实验报告二", pending.fields.title)
        // 索引页的 00:00 不能退化成默认 23:59。
        assertEquals(LocalDateTime.of(2026, 11, 2, 0, 0), pending.fields.dueAt)
        assertEquals("NOT_SUBMITTED", pending.schoolSubmission)

        val legacy = result.tasks.first { it.externalId == "500003" }
        assertEquals("老 assignment 模块同规则", "老模块作业：课程设计", legacy.fields.title)
        assertEquals("SUBMITTED", legacy.schoolSubmission)
    }

    /**
     * D 2026-12-06 最终候选包 P2：高级算法是 MYSTU 独有课，首页 feed 没有课程名，
     * 索引页 `<title>` 只有「作业」，但面包屑的 `course/view.php` 链接带课程全名。
     * 解析必须用它回退，否则新导入/重复导入的任务会丢来源课程名，任务卡显示「未关联课程」。
     */
    @Test
    fun realAdvancedIndexSuppliesCourseNameWhenCallerHasNone() {
        val result = parser.parseTaskIndex(
            fixture("mystu-assign-index-advanced.html"),
            courseId = "38282",
            courseName = null,
        )

        assertEquals("真实索引页 4 行", 4, result.tasks.size)
        assertEquals(
            "面包屑课程链接的 title 作为来源课程名",
            "[2026秋] 高级算法原理实践 廖海泳/陈银冬",
            result.tasks.first().sourceCourseName,
        )
        assertTrue(
            "同一课程的所有行都带同一个名字",
            result.tasks.all { it.sourceCourseName == "[2026秋] 高级算法原理实践 廖海泳/陈银冬" },
        )
    }

    @Test
    fun explicitCourseNameStillWinsOverIndexBreadcrumb() {
        val result = parser.parseTaskIndex(
            fixture("mystu-assign-index-advanced.html"),
            courseId = "38282",
            courseName = "[2026秋] 调用方传入的名称",
        )

        assertEquals("[2026秋] 调用方传入的名称", result.tasks.first().sourceCourseName)
    }

    /** 面包屑里没有课程链接时保持 null（不拿页面标题「作业」当课程名，也不猜）。 */
    @Test
    fun indexWithoutCourseBreadcrumbLeavesSourceNameNull() {
        val html = """
            <html><body><table class="generaltable">
              <tr><td><a href="https://my.stu.edu.cn/courses/campus/mod/assign/view.php?id=900099">无面包屑作业</a></td>
                  <td>已提交</td></tr>
            </table></body></html>
        """.trimIndent()

        val result = parser.parseTaskIndex(html, courseId = "1001", courseName = null)

        assertNull(result.tasks.single().sourceCourseName)
    }

    @Test
    fun blankCallerNameFallsBackToIndexBreadcrumb() {
        val result = parser.parseTaskIndex(
            fixture("mystu-assign-index-advanced.html"),
            courseId = "38282",
            courseName = "",
        )

        assertEquals("[2026秋] 高级算法原理实践 廖海泳/陈银冬", result.tasks.first().sourceCourseName)
    }

    @Test
    fun sourceCourseIdentityIsCarriedForLinkerAndDedup() {
        val result = parse(fixture("mystu-assign-index.html"))

        assertTrue("索引页结果带来源课程，合并层才能去重并交给 CBE-01 映射",
            result.tasks.all { it.sourceCourseId == "1001" && it.sourceCourseName!!.contains("应用密码学") })
        assertTrue("不猜跨系统课程关联，交给 E 的合并层按规则解析",
            result.tasks.all { it.courseExternalId == null })
        assertEquals(setOf("1001"), result.sourceCourseIds)
        assertEquals(0, result.missingIdentity)
        assertTrue(result.warnings.isEmpty())
    }

    /**
     * D 2026-12-04 质检 P2：索引页的「已提交」也要能核验。行内 `view.php` href 必须随
     * `detailUrls` 上交，适配器才能在补抓合并后对 `SUBMITTED` 逐条过详情页。
     */
    @Test
    fun indexRowsExposeDetailUrlsForSubmittedVerification() {
        val result = parse(fixture("mystu-assign-index.html"))

        assertEquals(
            "https://my.stu.edu.cn/courses/campus/mod/assign/view.php?id=500001",
            result.detailUrls["500001"],
        )
        assertEquals(
            "https://my.stu.edu.cn/courses/campus/mod/assign/view.php?id=500002",
            result.detailUrls["500002"],
        )
        assertEquals(
            "老模块同规则：详情地址也要能核验",
            "https://my.stu.edu.cn/courses/campus/mod/assignment/view.php?id=500003",
            result.detailUrls["500003"],
        )
    }

    @Test
    fun pageWithoutAssignmentRowsYieldsWarningInsteadOfGuessing() {
        val result = parse("<html><body><p>没有作业</p></body></html>")

        assertTrue(result.tasks.isEmpty())
        assertTrue(result.warnings.single().contains("未找到作业行"))
        assertEquals("无行时仍上报课程编号，不误报缺标识", 0, result.missingIdentity)
        assertFalse("认不出结构：不能当成“确实没有作业”，补抓要按失败计数", result.structureRecognized)
    }

    @Test
    fun loginPageIsNotMistakenForAnEmptyIndex() {
        val result = parse("<html><body><form><input type=\"password\"></form></body></html>")

        assertTrue(result.tasks.isEmpty())
        assertTrue(result.warnings.isNotEmpty())
        assertFalse(result.structureRecognized)
    }

    /**
     * D 2026-11-29 真机样例：`mod/assign/index.php` 显示「该课程中没有作业」（HTML 骨架见 fixture）。
     * 该课确实没有新模块作业，但页面本身是认得出的索引页——补抓必须继续跑后面的课，
     * 否则有作业的课永远轮不到（这正是本轮要修的空页提前停止）。
     */
    @Test
    fun realEmptyIndexPageIsRecognizedAsNormalZeroRows() {
        val result = parse(fixture("mystu-assign-index-empty.html"))

        assertTrue(result.tasks.isEmpty())
        assertTrue("正常空页要标记为结构已识别", result.structureRecognized)
        assertEquals("空页不是“结构可能不同”，提示要能区分", "作业索引页显示该课程 0 条作业", result.warnings.single())
        assertEquals(setOf("1001"), result.sourceCourseIds)
    }

    /**
     * A 的构造样例（2026-11-28）：一行同时含“开放时间”和“截止时间”，旧实现把整行丢给
     * DueDates.parse 取首个日期，会拿到开放时间。现在按表头语义取「到期日期」列。
     */
    @Test
    fun dueDateColumnWinsOverOtherDateColumns() {
        val html = """
            <html><body>
            <table class="generaltable">
              <thead><tr>
                <th class="header c0" scope="col">作业名</th>
                <th class="header c1" scope="col">开放时间</th>
                <th class="header c2" scope="col">到期日期</th>
                <th class="header c3" scope="col">提交状态</th>
              </tr></thead>
              <tbody>
                <tr class="assign">
                  <td class="cell c0"><a href="https://my.stu.edu.cn/courses/campus/mod/assign/view.php?id=700001">实验报告四</a></td>
                  <td class="cell c1">2026年11月01日 00:00</td>
                  <td class="cell c2">2026年11月30日 星期一 23:59</td>
                  <td class="cell c3">还未提交</td>
                </tr>
              </tbody>
            </table>
            </body></html>
        """.trimIndent()

        val task = parse(html).tasks.single()

        assertEquals(LocalDateTime.of(2026, 11, 30, 23, 59), task.fields.dueAt)
        assertEquals("NOT_SUBMITTED", task.schoolSubmission)
    }

    /** 表头认不出时退回行内文本，但仍以“截止/到期”标签之后的日期为准，不取开放时间。 */
    @Test
    fun dueLabelWinsWhenHeaderIsMissing() {
        val html = """
            <html><body><table>
              <tr class="assign">
                <td><a href="https://my.stu.edu.cn/courses/campus/mod/assign/view.php?id=700002">课程设计</a></td>
                <td>开放时间 2026-11-01 00:00 截止时间 2026-11-30 23:59 还未提交</td>
              </tr>
            </table></body></html>
        """.trimIndent()

        val task = parse(html).tasks.single()

        assertEquals(LocalDateTime.of(2026, 11, 30, 23, 59), task.fields.dueAt)
        assertEquals("NOT_SUBMITTED", task.schoolSubmission)
    }

    /** 到期日期列为空（平台没填）时不拿成绩/开放时间列顶替，宁可没有截止时间。 */
    @Test
    fun emptyDueColumnDoesNotBorrowAnotherDate() {
        val html = """
            <html><body>
            <table class="generaltable">
              <thead><tr>
                <th>作业名</th><th>开放时间</th><th>到期日期</th><th>提交状态</th>
              </tr></thead>
              <tbody>
                <tr>
                  <td><a href="https://my.stu.edu.cn/courses/campus/mod/assign/view.php?id=700003">随堂练习</a></td>
                  <td>2026年09月01日 00:00</td>
                  <td>-</td>
                  <td>已提交</td>
                </tr>
              </tbody>
            </table>
            </body></html>
        """.trimIndent()

        val task = parse(html).tasks.single()

        assertNull("没有到期日期就留空，不猜", task.fields.dueAt)
        assertEquals("SUBMITTED", task.schoolSubmission)
    }

    /**
     * 真实带作业索引页（2026-12-03 真机，脱敏见 fixture `mystu-assign-index-rows.html`）：
     * 表头两列都叫「作业」，状态原文是「没有作业」，到期时间是 00:00。
     * 旧实现会把含“提交入口”的标题当状态格，还会把「没有作业」判成 UNKNOWN。
     */
    @Test
    fun realIndexPageWithRowsKeepsDueTimeAndReadsSchoolStatusWording() {
        val result = parse(fixture("mystu-assign-index-rows.html"))

        assertEquals("4 行全部解析", 4, result.tasks.size)
        assertEquals(listOf("500201", "500202", "500203", "500204"), result.tasks.map { it.externalId })
        assertTrue("结构已识别", result.structureRecognized)

        val midterm = result.tasks.first { it.externalId == "500201" }
        assertEquals("中期检查 1-21组视频提交入口 张三老师", midterm.fields.title)
        assertEquals("到期列 00:00 不能退化成 23:59", LocalDateTime.of(2026, 9, 26, 0, 0), midterm.fields.dueAt)
        assertEquals("本校写法「没有作业」= 未提交，不能把标题里的“提交入口”当状态", "NOT_SUBMITTED", midterm.schoolSubmission)

        val finalReport = result.tasks.first { it.externalId == "500203" }
        assertEquals(LocalDateTime.of(2026, 10, 26, 0, 0), finalReport.fields.dueAt)
        assertEquals("NOT_SUBMITTED", finalReport.schoolSubmission)
        assertTrue(result.warnings.isEmpty())
    }
}
