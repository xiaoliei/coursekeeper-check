package com.coursekeeper.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CBE-01（成员 C，2026-11-25）：导入作业自动关联课程的映射规则。
 *
 * 规则刻意保守：去掉学期标签与末尾教师名 → 规范化 → **完全相等**才命中；
 * 命中 0 条或多条不同课程一律不关联（不猜、不模糊匹配）。
 */
class CourseLinkerTest {

    private val cipher = CourseLinker.Candidate("A01CIP", "应用密码学")
    private val os = CourseLinker.Candidate("A02OS", "操作系统原理")
    private val algorithm = CourseLinker.Candidate("A03ALG", "高级算法")

    private fun resolve(name: String?, courses: List<CourseLinker.Candidate>) =
        CourseLinker.resolve(name, courses)

    @Test
    fun semesterTagAndTrailingTeacherAreStrippedBeforeMatching() {
        assertEquals("A01CIP", resolve("[2026秋] 应用密码学 方若宇", listOf(cipher, os)))
        assertEquals("A02OS", resolve("【2026秋】操作系统原理 吴俊豪", listOf(cipher, os)))
        assertEquals("A03ALG", resolve("（2026秋）高级算法 沈建国", listOf(cipher, os, algorithm)))
    }

    @Test
    fun fullNameWithoutTeacherStillMatches() {
        assertEquals("A01CIP", resolve("[2026秋] 应用密码学", listOf(cipher)))
    }

    @Test
    fun whitespaceWidthAndPunctuationAreNormalized() {
        assertEquals("A01CIP", resolve("［2026秋］应用密码学　方若宇", listOf(cipher)))
        assertEquals("A02OS", resolve("[2026秋] 操作系统原理（双语）", listOf(
            CourseLinker.Candidate("A02OS", "操作系统原理(双语)"),
        )))
    }

    @Test
    fun parenthesizedTeacherIsNotStrippedAndStaysUnlinked() {
        assertNull("括号内教师不剥离：匹配不上就保持未关联，不猜", resolve("[2026秋] 应用密码学（方若宇）", listOf(cipher)))
    }

    @Test
    fun fuzzyNamesAreNeverMatched() {
        assertNull("「高级算法导论」不等于「高级算法」", resolve("[2026秋] 高级算法导论 沈建国", listOf(algorithm)))
        assertNull("「操作系统」不等于「操作系统原理」", resolve("[2026秋] 操作系统 吴俊豪", listOf(os)))
    }

    @Test
    fun sameTitleInTwoCoursesIsAmbiguousAndStaysUnlinked() {
        val duplicated = listOf(
            CourseLinker.Candidate("A01", "应用密码学"),
            CourseLinker.Candidate("B01", "应用密码学"), // 同名不同课（不同学期/编号）
        )
        assertNull("同名不同课不猜，留待用户手动关联", resolve("[2026秋] 应用密码学 方若宇", duplicated))
    }

    @Test
    fun candidatesContradictingEachOtherAreAmbiguous() {
        val courses = listOf(
            CourseLinker.Candidate("A01", "高等数学"),
            CourseLinker.Candidate("A02", "高等数学 上册"),
        )
        // 完整名命中「高等数学 上册」，去教师名后命中「高等数学」：两条不同课程 → 歧义 → 不关联。
        assertNull(resolve("高等数学 上册", courses))
    }

    @Test
    fun unknownOrBlankInputStaysUnlinked() {
        assertNull(resolve(null, listOf(cipher)))
        assertNull(resolve("   ", listOf(cipher)))
        assertNull(resolve("[2026秋] 应用密码学 方若宇", emptyList()))
        assertNull(resolve("[2026秋]", listOf(cipher)))
    }

    @Test
    fun candidatesExposeOnlyDeterministicVariants() {
        assertEquals(
            listOf("应用密码学 方若宇", "应用密码学"),
            CourseLinker.nameCandidates("[2026秋] 应用密码学 方若宇"),
        )
        assertEquals(listOf("应用密码学"), CourseLinker.nameCandidates("[2026秋] 应用密码学"))
    }

    /**
     * A 2026-11-28 的两个构造样例：旧实现把开头任意括号当学期标签、把末段任意当教师名，
     * 于是 `[2026秋] 软件工程 下` 和 `（双语）软件工程 张三` 都会错绑到「软件工程」。
     */
    @Test
    fun courseQualifierAndNonSemesterPrefixAreNotStripped() {
        val software = CourseLinker.Candidate("SE", "软件工程")
        assertNull("“下”是课程限定词，不是教师名：保留全名、宁可不关联", resolve("[2026秋] 软件工程 下", listOf(software)))
        assertNull("“（双语）”不是学期标签：不能剥掉后错绑", resolve("（双语）软件工程 张三", listOf(software)))
        assertNull("“实验”是课程限定词，不是教师名", resolve("[2026秋] 大学物理 实验", listOf(CourseLinker.Candidate("P1", "大学物理"))))
    }

    @Test
    fun realSemesterTagVariantsAreStillStripped() {
        val cipher = CourseLinker.Candidate("A01CIP", "应用密码学")
        listOf(
            "[2026秋] 应用密码学 方若宇",
            "【2026-2027秋】应用密码学 方若宇",
            "（2026秋学期）应用密码学 方若宇",
            "［上学期］应用密码学 方若宇",
            "[第二学期] 应用密码学 方若宇",
        ).forEach { raw ->
            assertEquals(raw, "A01CIP", resolve(raw, listOf(cipher)))
        }
    }

    @Test
    fun multiTeacherNamesAreStillStripped() {
        val software = CourseLinker.Candidate("SE", "软件工程")
        // D 2026-11-29 真机：来源课程名 `[2026秋] 软件工程 杨晓毅/蔡浩` 已验收唯一命中，不能回退。
        assertEquals("SE", resolve("[2026秋] 软件工程 杨晓毅/蔡浩", listOf(software)))
        assertEquals("SE", resolve("[2026秋] 软件工程 杨晓毅、蔡浩", listOf(software)))
        assertEquals("SE", resolve("[2026秋] 软件工程 杨晓毅老师", listOf(software)))
    }

    @Test
    fun teacherShapedLastTokenOnlyWhenItLooksLikeAName() {
        assertTrue(CourseLinker.looksLikeTeacherName("方若宇"))
        assertTrue(CourseLinker.looksLikeTeacherName("蔡浩"))
        assertTrue("“王老师”这种带后缀的单字姓仍算教师名", CourseLinker.looksLikeTeacherName("王老师"))
        assertFalse("单字不像姓名", CourseLinker.looksLikeTeacherName("下"))
        assertFalse("课程限定词不像姓名", CourseLinker.looksLikeTeacherName("实验"))
        assertFalse("含数字的班号不像姓名", CourseLinker.looksLikeTeacherName("2班"))
        assertFalse(CourseLinker.looksLikeTeacherName("John Smith"))
    }
}
