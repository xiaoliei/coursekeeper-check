package com.coursekeeper.agent.query

import com.coursekeeper.course.WeekText
import com.coursekeeper.data.model.CourseRecord
import com.coursekeeper.data.model.DataSnapshot
import com.coursekeeper.data.model.RecordSource
import com.coursekeeper.data.model.ScheduleRecord
import com.coursekeeper.data.model.SemesterRecord
import com.coursekeeper.data.model.TaskRecord
import com.coursekeeper.data.model.TaskType
import java.time.LocalDate
import java.time.LocalDateTime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** B 的 A02 只读查询工具单测：只读快照 + 纯函数，不依赖 Room/Robolectric。 */
class AgentQueryToolsTest {

    private val semester = SemesterRecord("s1", "秋季", LocalDate.of(2026, 9, 7), 20)
    private val now = LocalDate.of(2026, 11, 10) // 第 10 周，周二

    private val dataCourse = CourseRecord("c1", "数据结构", semesterId = "s1", teacher = "张老师")
    private val mathCourse = CourseRecord("c2", "高等数学", semesterId = "s1")
    private val otherDay = CourseRecord("c3", "大学英语", semesterId = "s1")
    private val syncUnbound = CourseRecord("c4", "高级算法", source = RecordSource.SYNC)
    private val manualUnbound = CourseRecord("c5", "手工课", source = RecordSource.MANUAL)

    private val schedules = listOf(
        ScheduleRecord("sch1", "c1", 2, 1, 2, WeekText.parse("9-10").weeks, location = "A101"),
        ScheduleRecord("sch2", "c2", 2, 3, 4, WeekText.parse("1-16").weeks, location = "B202"),
        ScheduleRecord("sch3", "c3", 3, 1, 2, WeekText.parse("1-16").weeks, location = "C303"),
    )

    private val tasks = listOf(
        TaskRecord("t1", "实验报告", TaskType.HOMEWORK, LocalDateTime.of(2026, 11, 10, 10, 30, 45), version = 7),
        TaskRecord("t2", "已完成的作业", TaskType.HOMEWORK, LocalDateTime.of(2026, 11, 9, 9, 0), completedAt = LocalDateTime.of(2026, 11, 9, 12, 0)),
        TaskRecord("t3", "待定截止", TaskType.CLUB),
        TaskRecord("t4", "同名任务", TaskType.OTHER, LocalDateTime.of(2026, 11, 12, 8, 0)),
        TaskRecord("t5", "同名任务", TaskType.OTHER, LocalDateTime.of(2026, 11, 12, 9, 0)),
        TaskRecord("t6", "学校作业", TaskType.WORK, LocalDateTime.of(2026, 11, 11, 8, 0), sourceCourseName = "高级算法原理实践"),
    )

    private fun snapshot(
        semesters: List<SemesterRecord> = listOf(semester),
        courses: List<CourseRecord> = listOf(dataCourse, mathCourse, otherDay, syncUnbound, manualUnbound),
    ) = DataSnapshot(
        semesters = semesters,
        courses = courses,
        schedules = schedules,
        tasks = tasks,
    )

    @Test
    fun sameCourseNameNeedsDateButUnfilteredListKeepsBoth() = runBlocking {
        val port = tools(snapshot(courses = listOf(dataCourse, otherDay.copy(title = dataCourse.title))))
        assertEquals(2, port.queryCourses(QueryCoursesParams()).data!!.courses.size)
        val question = port.queryCourses(QueryCoursesParams(keyword = "数据")).ambiguity!!
        assertEquals(QueryAmbiguity.DUPLICATE_COURSE, question.code)
        assertEquals(setOf("c1", "c3"), question.candidateIds.toSet())
        val result = port.queryCourses(QueryCoursesParams(keyword = "数据", date = now))
        assertEquals("c1", result.data!!.courses.single().courseId)
    }

    @Test
    fun visibleCandidatesAreBoundedButLaterDatesRemainSelectable() = runBlocking {
        val rows = (1..11).map { TaskRecord("id-$it", "报告", TaskType.HOMEWORK, now.plusDays(it.toLong()).atTime(12, 0)) }
        val port = tools(snapshot().copy(tasks = rows))
        val question = port.queryTasks(QueryTasksParams(keyword = "报告")).ambiguity!!
        assertFalse(question.message.contains("2026-11-21"))
        assertTrue(question.message.contains("前 10 条"))
        assertTrue("id-11" in question.candidateIds)
        assertEquals("id-11", port.queryTasks(QueryTasksParams(keyword = "报告", dueFrom = now.plusDays(11))).data!!.tasks.single().id)
    }

    @Test
    fun r03SameSnapshotMatchesTimetableWeekAndConflict() = runBlocking {
        val snap = snapshot().copy(schedules = schedules.map {
            if (it.id == "sch2") it.copy(startPeriod = 2) else it
        })
        val port = tools(snap)
        for (date in listOf(now, now.plusWeeks(1))) {
            val week = requireNotNull(com.coursekeeper.course.CourseProjector.weekOf(snap, date))
            val manual = com.coursekeeper.course.CourseProjector.timetable(snap, week, date)
            val byDate = port.queryCourses(QueryCoursesParams(date = date)).data!!
            val byWeek = port.queryCourses(QueryCoursesParams(week = week)).data!!
            fun CoursesData.ids() = courses.flatMap { it.schedules }.map { it.scheduleId }.sorted()
            assertEquals(manual.days[date.dayOfWeek.value].orEmpty().map { it.scheduleId }.sorted(), byDate.ids())
            assertEquals(manual.days.values.flatten().map { it.scheduleId }.sorted(), byWeek.ids())
            assertEquals(if (date == now) 1 else 0, com.coursekeeper.course.CourseProjector.conflicts(snap, week, date).size)
        }
    }

    private fun tools(snapshot: DataSnapshot = snapshot()) =
        AgentQueryTools({ snapshot }, { now })

    @Test
    fun `按日期返回该周该天的课程且只保留命中排课`() = runBlocking {
        val result = tools().queryCourses(QueryCoursesParams(date = LocalDate.of(2026, 11, 10)))

        assertTrue(result.isSuccess)
        val data = result.data!!
        assertEquals(2, data.courses.size) // 数据结构（9-10 周）、高等数学（1-16 周）；英语是周三
        val dataStructures = data.courses.first { it.courseId == "c1" }
        assertEquals(1, dataStructures.schedules.size)
        assertEquals("sch1", dataStructures.schedules.first().scheduleId)
        assertEquals(10, data.currentWeek)
        assertEquals(LocalDate.of(2026, 9, 7), data.semesterStartDate)
    }

    @Test
    fun `未设学期时返回全部课程并标记未配置`() = runBlocking {
        val result = tools(snapshot(semesters = emptyList()))
            .queryCourses(QueryCoursesParams())

        assertTrue(result.isSuccess)
        val data = result.data!!
        assertFalse(data.semesterConfigured)
        assertNull(data.currentWeek)
        assertEquals(5, data.courses.size)
    }

    @Test
    fun `未设学期按日期查询返回澄清而不是猜`() = runBlocking {
        val result = tools(snapshot(semesters = emptyList()))
            .queryCourses(QueryCoursesParams(date = LocalDate.of(2026, 11, 10)))

        assertEquals(QueryAmbiguity.NO_SEMESTER, result.ambiguity?.code)
        assertNull(result.data)
    }

    @Test
    fun `日期在学期外返回 DATE_OUTSIDE_TERM`() = runBlocking {
        val result = tools().queryCourses(QueryCoursesParams(date = LocalDate.of(2026, 9, 1)))
        assertEquals(QueryAmbiguity.DATE_OUTSIDE_TERM, result.ambiguity?.code)
    }

    @Test
    fun `周次越界返回 WEEK_OUT_OF_RANGE`() = runBlocking {
        val result = tools().queryCourses(QueryCoursesParams(week = 21))
        assertEquals(QueryAmbiguity.WEEK_OUT_OF_RANGE, result.ambiguity?.code)
    }

    @Test
    fun `日期与周次同时给出返回参数错误`() = runBlocking {
        val result = tools().queryCourses(
            QueryCoursesParams(date = LocalDate.of(2026, 11, 10), week = 10),
        )
        assertEquals(QueryError.INVALID_ARGUMENT, result.error?.code)
    }

    @Test
    fun `周次以位图字符串返回`() = runBlocking {
        val result = tools().queryCourses(QueryCoursesParams(date = LocalDate.of(2026, 11, 10)))
        val schedule = result.data!!.courses.first { it.courseId == "c1" }.schedules.first()
        assertEquals("768", schedule.weeksMask) // 第 9、10 周
        assertEquals("9-10", schedule.weeksText)
    }

    @Test
    fun `关键词忽略大小写且空白视为不过滤`() = runBlocking {
        val hit = tools().queryCourses(QueryCoursesParams(keyword = "数据"))
        assertEquals(listOf("c1"), hit.data!!.courses.map { it.courseId })

        val blank = tools().queryCourses(QueryCoursesParams(keyword = "   "))
        assertEquals(4, blank.data!!.courses.size) // 学期内 3 门 + 未绑定同步课
    }

    @Test
    fun `任务按状态与类型过滤`() = runBlocking {
        val pending = tools().queryTasks(QueryTasksParams())
        assertTrue(pending.data!!.tasks.all { !it.completed })
        assertFalse(pending.data!!.tasks.any { it.id == "t2" })

        val completed = tools().queryTasks(QueryTasksParams(status = TaskStatusFilter.COMPLETED))
        assertEquals(listOf("t2"), completed.data!!.tasks.map { it.id })

        val homework = tools().queryTasks(QueryTasksParams(type = TaskType.HOMEWORK))
        assertEquals(listOf("t1"), homework.data!!.tasks.map { it.id })
    }

    @Test
    fun `截止日期过滤排除截止待定`() = runBlocking {
        val result = tools().queryTasks(
            QueryTasksParams(dueFrom = LocalDate.of(2026, 11, 10), dueTo = LocalDate.of(2026, 11, 10)),
        )
        assertEquals(listOf("t1"), result.data!!.tasks.map { it.id })
    }

    @Test
    fun `dueAt 截到分钟且 version 原样透传`() = runBlocking {
        val task = tools().queryTasks(QueryTasksParams(keyword = "实验")).data!!.tasks.single()
        assertEquals("2026-11-10T10:30", task.dueAt)
        assertEquals(7L, task.version)
    }

    @Test
    fun `同标题多条任务返回 DUPLICATE_TITLE 候选`() = runBlocking {
        val result = tools().queryTasks(QueryTasksParams(keyword = "同名"))
        assertEquals(QueryAmbiguity.DUPLICATE_TITLE, result.ambiguity?.code)
        assertEquals(listOf("t4", "t5"), result.ambiguity!!.candidateIds)
    }

    @Test
    fun `课程关键词回退学校课程名`() = runBlocking {
        val result = tools().queryTasks(QueryTasksParams(courseKeyword = "高级算法"))
        val task = result.data!!.tasks.single()
        assertEquals("t6", task.id)
        assertEquals("高级算法原理实践", task.courseName)
    }

    @Test
    fun `空结果不是错误`() = runBlocking {
        val result = tools().queryTasks(QueryTasksParams(keyword = "不存在的任务"))
        assertTrue(result.isSuccess)
        assertTrue(result.data!!.tasks.isEmpty())
    }

    @Test
    fun `快照读取失败返回 NO_DATA_SNAPSHOT`() = runBlocking {
        val failing = AgentQueryTools({ error("db down") }, { now })
        assertEquals(QueryError.NO_DATA_SNAPSHOT, failing.queryCourses(QueryCoursesParams()).error?.code)
    }
}
