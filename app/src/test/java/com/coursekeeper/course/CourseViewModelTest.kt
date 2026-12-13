package com.coursekeeper.course

import com.coursekeeper.data.CourseDraft
import com.coursekeeper.data.DataError
import com.coursekeeper.data.DataException
import com.coursekeeper.data.ScheduleDraft
import com.coursekeeper.data.WriteReceipt
import com.coursekeeper.data.model.CourseRecord
import com.coursekeeper.data.model.DataSnapshot
import com.coursekeeper.data.model.PeriodRecord
import com.coursekeeper.data.model.RecordSource
import com.coursekeeper.data.model.ScheduleRecord
import com.coursekeeper.data.model.SemesterRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/**
 * 课表页 ViewModel 单测（成员 B）。
 *
 * 覆盖：初始周、翻周、未设学期、学期设置、保存/删除与版本冲突文案。
 * 用假实现替换 Repository，避免依赖 Room/Robolectric。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CourseViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val now = LocalDateTime.of(2026, 11, 10, 10, 0)

    private val semester = SemesterRecord("s1", "秋季", LocalDate.of(2026, 9, 7), 20)
    private val course = CourseRecord("c1", "数据结构", semesterId = "s1")
    private val schedule = ScheduleRecord(
        id = "sch1", courseId = "c1", dayOfWeek = 2, startPeriod = 1, endPeriod = 2,
        weeks = WeekText.parse("9-10").weeks, location = "A101",
    )

    private fun snapshot(
        semesters: List<SemesterRecord> = listOf(semester),
        scheduled: Boolean = true,
    ) = DataSnapshot(
        semesters = semesters,
        courses = if (scheduled) listOf(course) else emptyList(),
        schedules = if (scheduled) listOf(schedule) else emptyList(),
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel(
        snapshots: MutableStateFlow<DataSnapshot>,
        writer: CourseWriter = FakeWriter(snapshots),
        nowProvider: () -> LocalDateTime = { now },
        ticks: Flow<Unit> = flowOf(Unit),
    ) = CourseViewModel(FakeService(now), writer, snapshots, nowProvider, ticks)

    @Test
    fun courseDetailsKeepSourceEvenForIdenticalTitles() = runTest {
        val synced = course.copy(id = "sync", source = RecordSource.SYNC)
        val model = viewModel(MutableStateFlow(snapshot().copy(courses = listOf(course, synced))))
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect { } }
        advanceUntilIdle()

        assertEquals(
            mapOf(course.id to RecordSource.MANUAL, synced.id to RecordSource.SYNC),
            model.uiState.value.courses.associate { it.id to it.source },
        )
    }

    @Test
    fun `初始显示当前教学周与本周课程`() = runTest {
        val snapshots = MutableStateFlow(snapshot())
        val model = viewModel(snapshots)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect { } }
        advanceUntilIdle()

        val state = model.uiState.value
        assertEquals(CoursePhase.READY, state.phase)
        assertEquals(10, state.currentWeek)
        assertEquals(10, state.selectedWeek)
        assertEquals(1, state.entryCount)
        assertTrue(state.isCurrentWeek)
        assertEquals(1, state.courses.size)
    }

    @Test
    fun `翻到下一周再回到本周`() = runTest {
        val snapshots = MutableStateFlow(snapshot())
        val model = viewModel(snapshots)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect { } }
        advanceUntilIdle()

        model.nextWeek()
        advanceUntilIdle()
        assertEquals(11, model.uiState.value.selectedWeek)
        assertEquals(0, model.uiState.value.entryCount)

        model.goCurrentWeek()
        advanceUntilIdle()
        assertEquals(10, model.uiState.value.selectedWeek)
        assertEquals(1, model.uiState.value.entryCount)
    }

    @Test
    fun `页签切换今日上周下周`() = runTest {
        val snapshots = MutableStateFlow(snapshot())
        val model = viewModel(snapshots)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect { } }
        advanceUntilIdle()

        // now = 2026-11-10 周二，第 10 周；排课在周二 1-2 节、周次 9-10。
        model.selectTab(CourseTab.NEXT_WEEK)
        advanceUntilIdle()
        assertEquals(11, model.uiState.value.selectedWeek)
        assertEquals(CourseViewMode.WEEK, model.uiState.value.viewMode)
        assertEquals(0, model.uiState.value.entryCount)

        model.selectTab(CourseTab.PREV_WEEK)
        advanceUntilIdle()
        assertEquals(9, model.uiState.value.selectedWeek)
        assertEquals(1, model.uiState.value.entryCount)

        model.selectTab(CourseTab.TODAY)
        advanceUntilIdle()
        assertEquals(CourseViewMode.TODAY, model.uiState.value.viewMode)
        assertEquals(10, model.uiState.value.selectedWeek)
        assertEquals(2, model.uiState.value.todayDay)
        assertEquals(1, model.uiState.value.todayEntries.size)
        assertTrue(model.uiState.value.weekDates.size == 7)
        assertEquals(LocalDate.of(2026, 11, 9), model.uiState.value.weekDates.first())
    }

    @Test
    fun `最后一周点下周不会越界`() = runTest {
        // 第 10 周就是本学期最后一周（weekCount = 10）
        val snapshots = MutableStateFlow(
            snapshot(semesters = listOf(SemesterRecord("s1", "秋季", LocalDate.of(2026, 9, 7), 10))),
        )
        val model = viewModel(snapshots)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect { } }
        advanceUntilIdle()
        assertEquals(10, model.uiState.value.currentWeek)

        model.selectTab(CourseTab.NEXT_WEEK)
        advanceUntilIdle()
        assertEquals(10, model.uiState.value.selectedWeek)
        assertTrue(!model.uiState.value.canGoNext)
    }

    @Test
    fun `已有学期回填保存的起始日`() = runTest {
        val snapshots = MutableStateFlow(snapshot())
        val model = viewModel(snapshots)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect { } }
        advanceUntilIdle()

        assertEquals(LocalDate.of(2026, 9, 7), model.uiState.value.semesterStartsOn)
    }

    @Test
    fun `只改周数时起始日保持不变`() = runTest {
        val snapshots = MutableStateFlow(snapshot())
        val writer = FakeWriter(snapshots)
        val model = viewModel(snapshots, writer)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect { } }
        advanceUntilIdle()

        var result: String? = "未回调"
        // 界面打开时回填的就是 2026-09-07；这里模拟“只把周数改成 18”
        model.configureSemester(LocalDate.of(2026, 9, 7), 18, emptyList()) { result = it }
        advanceUntilIdle()

        assertNull(result)
        assertEquals(LocalDate.of(2026, 9, 7), model.uiState.value.semesterStartsOn)
        assertEquals(18, model.uiState.value.weekCount)
    }

    @Test
    fun `新建学期默认起始日为今天所在周的周一`() {
        assertEquals(LocalDate.of(2026, 11, 9), defaultSemesterStartsOn(LocalDate.of(2026, 11, 12)))
        assertEquals(LocalDate.of(2026, 11, 9), defaultSemesterStartsOn(LocalDate.of(2026, 11, 9)))
        assertEquals(LocalDate.of(2026, 11, 9), defaultSemesterStartsOn(LocalDate.of(2026, 11, 15)))
    }

    @Test
    fun `跨零点后今日列表按新日期刷新`() = runTest {
        // now = 11-10 周二 23:59；tick 触发时 11-11 周三 00:01
        var current = LocalDateTime.of(2026, 11, 10, 23, 59)
        val ticks = MutableSharedFlow<Unit>(replay = 1, extraBufferCapacity = 1)
        ticks.tryEmit(Unit)
        val snapshots = MutableStateFlow(snapshot())
        val model = viewModel(snapshots, nowProvider = { current }, ticks = ticks)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect { } }
        advanceUntilIdle()

        assertEquals(2, model.uiState.value.todayDay)
        assertEquals(1, model.uiState.value.todayEntries.size)

        current = LocalDateTime.of(2026, 11, 11, 0, 1)
        ticks.emit(Unit)
        advanceUntilIdle()

        assertEquals(3, model.uiState.value.todayDay)
        assertEquals(0, model.uiState.value.todayEntries.size)
        assertEquals(10, model.uiState.value.currentWeek)
    }

    @Test
    fun `跨周后本周页签跟随新教学周`() = runTest {
        // 周日 2026-11-15 23:59 在第 10 周；跨到周一 11-16 00:01 应为第 11 周
        var current = LocalDateTime.of(2026, 11, 15, 23, 59)
        val ticks = MutableSharedFlow<Unit>(replay = 1, extraBufferCapacity = 1)
        ticks.tryEmit(Unit)
        val snapshots = MutableStateFlow(snapshot())
        val model = viewModel(snapshots, nowProvider = { current }, ticks = ticks)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect { } }
        advanceUntilIdle()

        model.selectTab(CourseTab.THIS_WEEK)
        advanceUntilIdle()
        assertEquals(10, model.uiState.value.selectedWeek)

        current = LocalDateTime.of(2026, 11, 16, 0, 1)
        ticks.emit(Unit)
        advanceUntilIdle()

        assertEquals(11, model.uiState.value.currentWeek)
        assertEquals(11, model.uiState.value.selectedWeek)
        assertTrue(model.uiState.value.isCurrentWeek)
    }

    @Test
    fun `只填了部分节次时刻时仍可创建后面的节次`() = runTest {
        val periods = listOf(
            PeriodRecord("s1", 1, LocalTime.of(8, 0), LocalTime.of(8, 45)),
            PeriodRecord("s1", 2, LocalTime.of(8, 55), LocalTime.of(9, 40)),
        )
        val snapshots = MutableStateFlow(
            DataSnapshot(
                semesters = listOf(semester),
                periods = periods,
                courses = listOf(course),
                schedules = listOf(schedule),
            ),
        )
        val writer = FakeWriter(snapshots)
        val model = viewModel(snapshots, writer)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect { } }
        advanceUntilIdle()

        var result: String? = null
        model.saveCourse(
            existing = null,
            draft = CourseDraft(
                title = "下午的课",
                semesterId = "s1",
                schedules = listOf(ScheduleDraft(4, 3, 4, WeekText.parse("1-16").weeks)),
            ),
        ) { result = it }
        advanceUntilIdle()

        assertNull(result)
        assertEquals(1, writer.created)
    }

    @Test
    fun `边界周不能继续翻`() = runTest {
        val snapshots = MutableStateFlow(snapshot())
        val model = viewModel(snapshots)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect { } }
        advanceUntilIdle()

        repeat(30) {
            model.nextWeek()
            advanceUntilIdle()
        }
        assertEquals(20, model.uiState.value.selectedWeek)
        assertTrue(!model.uiState.value.canGoNext)

        repeat(30) {
            model.previousWeek()
            advanceUntilIdle()
        }
        assertEquals(1, model.uiState.value.selectedWeek)
        assertTrue(!model.uiState.value.canGoPrevious)
    }

    @Test
    fun `未设学期时是 NO_SEMESTER`() = runTest {
        val snapshots = MutableStateFlow(snapshot(semesters = listOf(SemesterRecord("s1", "秋季", null, 20))))
        val model = viewModel(snapshots)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect { } }
        advanceUntilIdle()

        val state = model.uiState.value
        assertEquals(CoursePhase.NO_SEMESTER, state.phase)
        assertNull(state.semesterId)
        assertEquals(0, state.weekCount)
        assertEquals(0, state.entryCount)
    }

    @Test
    fun `设置学期成功后进入 READY`() = runTest {
        val snapshots = MutableStateFlow(snapshot(semesters = listOf(SemesterRecord("s1", "秋季", null, 20))))
        val model = viewModel(snapshots)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect { } }
        advanceUntilIdle()
        assertEquals(CoursePhase.NO_SEMESTER, model.uiState.value.phase)

        var result: String? = "未回调"
        model.configureSemester(LocalDate.of(2026, 9, 7), 20, emptyList()) { result = it }
        advanceUntilIdle()

        assertNull(result)
        assertEquals(CoursePhase.READY, model.uiState.value.phase)
        assertEquals(10, model.uiState.value.currentWeek)
    }

    @Test
    fun `保存学期时一并写入节次时间`() = runTest {
        val snapshots = MutableStateFlow(snapshot(semesters = listOf(SemesterRecord("s1", "秋季", null, 20))))
        val writer = FakeWriter(snapshots)
        val model = viewModel(snapshots, writer)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect { } }
        advanceUntilIdle()

        val periods = listOf(
            PeriodRecord("", 1, LocalTime.of(8, 0), LocalTime.of(8, 45)),
            PeriodRecord("", 2, LocalTime.of(8, 55), LocalTime.of(9, 40)),
        )
        var result: String? = "未回调"
        model.configureSemester(LocalDate.of(2026, 9, 7), 20, periods) { result = it }
        advanceUntilIdle()

        assertNull(result)
        assertEquals(2, writer.lastPeriods?.size)
        // 入学时应盖上当前学期 id，否则 E 的 saveSemester 会判 INVALID_RECORD
        assertTrue(writer.lastPeriods!!.all { it.semesterId == "semester-default" })
        assertEquals(2, model.uiState.value.periods.size)
        // 节次上限固定至少 13 节：只填了两节时刻不应把后面的节次判为非法（O-1）
        assertEquals(13, model.uiState.value.periodCount)
    }

    @Test
    fun `节次时间非法被拦下 不调用写侧`() = runTest {
        val snapshots = MutableStateFlow(snapshot())
        val writer = FakeWriter(snapshots)
        val model = viewModel(snapshots, writer)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect { } }
        advanceUntilIdle()

        val periods = listOf(PeriodRecord("", 1, LocalTime.of(9, 0), LocalTime.of(8, 0)))
        var result: String? = null
        model.configureSemester(LocalDate.of(2026, 9, 7), 20, periods) { result = it }
        advanceUntilIdle()

        assertEquals("每节的结束时间必须晚于开始时间", result)
        assertNull(writer.lastPeriods)
    }

    @Test
    fun `结束节超过本学期节次数被拦下`() = runTest {
        val snapshots = MutableStateFlow(snapshot())
        val writer = FakeWriter(snapshots)
        val model = viewModel(snapshots, writer)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect { } }
        advanceUntilIdle()

        var result: String? = null
        model.saveCourse(
            existing = null,
            draft = CourseDraft(
                title = "越界课程",
                semesterId = "s1",
                schedules = listOf(ScheduleDraft(3, 1, DEFAULT_PERIOD_COUNT + 1, WeekText.parse("1-16").weeks)),
            ),
        ) { result = it }
        advanceUntilIdle()

        assertTrue(result!!.contains("超出本学期节次数"))
        assertEquals(0, writer.created)
    }

    @Test
    fun `保存课程把草稿交给写侧`() = runTest {
        val snapshots = MutableStateFlow(snapshot())
        val writer = FakeWriter(snapshots)
        val model = viewModel(snapshots, writer)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect { } }
        advanceUntilIdle()

        var result: String? = "未回调"
        model.saveCourse(
            existing = null,
            draft = CourseDraft(
                title = " 操作系统 ",
                semesterId = "s1",
                schedules = listOf(ScheduleDraft(3, 3, 4, WeekText.parse("1-16").weeks, location = "B202")),
            ),
        ) { result = it }
        advanceUntilIdle()

        assertNull(result)
        assertEquals("操作系统", writer.lastDraft?.title)
        assertEquals(1, writer.created)
    }

    @Test
    fun `空标题被拦下 不调用写侧`() = runTest {
        val snapshots = MutableStateFlow(snapshot())
        val writer = FakeWriter(snapshots)
        val model = viewModel(snapshots, writer)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect { } }
        advanceUntilIdle()

        var result: String? = null
        model.saveCourse(null, CourseDraft("   ", semesterId = "s1")) { result = it }
        advanceUntilIdle()

        assertEquals("请填写课程名称", result)
        assertEquals(0, writer.created)
    }

    @Test
    fun `版本冲突转成人话`() = runTest {
        val snapshots = MutableStateFlow(snapshot())
        val writer = FakeWriter(snapshots).apply { failWith = DataError.VERSION_CONFLICT }
        val model = viewModel(snapshots, writer)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect { } }
        advanceUntilIdle()

        var result: String? = null
        model.deleteCourse(model.uiState.value.courses.first()) { result = it }
        advanceUntilIdle()

        assertEquals("内容已被修改，请刷新后重试", result)
    }

    @Test
    fun `删除课程调用写侧并移除课程`() = runTest {
        val snapshots = MutableStateFlow(snapshot())
        val writer = FakeWriter(snapshots)
        val model = viewModel(snapshots, writer)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect { } }
        advanceUntilIdle()

        var result: String? = "未回调"
        model.deleteCourse(model.uiState.value.courses.first()) { result = it }
        advanceUntilIdle()

        assertNull(result)
        assertEquals(1, writer.deleted)
        assertEquals(0, model.uiState.value.courses.size)
    }

    private class FakeService(val now: LocalDateTime) : CourseService {
        override val state: Flow<CourseState> = emptyFlow()
        override fun project(snapshot: DataSnapshot, now: LocalDateTime) = CourseProjector.project(snapshot, now)
        override fun timetable(snapshot: DataSnapshot, weekNo: Int) =
            CourseProjector.timetable(snapshot, weekNo, now.toLocalDate())
        override fun conflicts(snapshot: DataSnapshot, weekNo: Int) =
            CourseProjector.conflicts(snapshot, weekNo, now.toLocalDate())
        override fun weekOf(snapshot: DataSnapshot, date: LocalDate) = CourseProjector.weekOf(snapshot, date)
        override suspend fun stateNow() = CourseProjector.project(DataSnapshot(), now)
    }

    private class FakeWriter(
        private val snapshots: MutableStateFlow<DataSnapshot>,
        var failWith: DataError? = null,
    ) : CourseWriter {
        var created = 0
        var deleted = 0
        var lastDraft: CourseDraft? = null
        var lastPeriods: List<PeriodRecord>? = null

        override suspend fun createCourse(draft: CourseDraft, requestId: String?): WriteReceipt {
            failWith?.let { throw DataException(it) }
            created++
            lastDraft = draft
            snapshots.value = snapshots.value.copy(
                courses = snapshots.value.courses + CourseRecord("new", draft.title, semesterId = draft.semesterId),
            )
            return WriteReceipt("new", 1, true)
        }

        override suspend fun updateCourse(
            id: String,
            expectedVersion: Long,
            draft: CourseDraft,
            requestId: String?,
        ): WriteReceipt {
            failWith?.let { throw DataException(it) }
            lastDraft = draft
            return WriteReceipt(id, expectedVersion + 1, true)
        }

        override suspend fun deleteCourse(id: String, expectedVersion: Long, requestId: String?): WriteReceipt {
            failWith?.let { throw DataException(it) }
            deleted++
            snapshots.value = snapshots.value.copy(
                courses = snapshots.value.courses.filterNot { it.id == id },
                schedules = snapshots.value.schedules.filterNot { it.courseId == id },
            )
            return WriteReceipt(id, expectedVersion + 1, true)
        }

        override suspend fun configureSemester(
            semesterId: String,
            name: String,
            startsOn: LocalDate,
            weekCount: Int,
            periods: List<PeriodRecord>,
            expectedVersion: Long?,
        ): WriteReceipt {
            failWith?.let { throw DataException(it) }
            lastPeriods = periods
            snapshots.value = snapshots.value.copy(
                semesters = listOf(SemesterRecord(semesterId, name, startsOn, weekCount)),
                periods = periods,
            )
            return WriteReceipt(semesterId, 1, true)
        }
    }
}

