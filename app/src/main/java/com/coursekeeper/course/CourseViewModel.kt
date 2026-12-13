package com.coursekeeper.course

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.coursekeeper.data.CourseDraft
import com.coursekeeper.data.DataError
import com.coursekeeper.data.DataException
import com.coursekeeper.data.ScheduleDraft
import com.coursekeeper.data.model.DataSnapshot
import com.coursekeeper.data.model.PeriodRecord
import com.coursekeeper.data.model.RecordSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.TemporalAdjusters

/** 未配置节次表时的默认节次数（与《课程与周次规则》一致）。 */
const val DEFAULT_PERIOD_COUNT = 13

/**
 * 新建学期时表单的默认起始日：今天所在周的周一。
 *
 * 只在“还没有学期”时使用；已有学期必须回填保存值，否则只改周数/节次也会把起始日
 * 改成今天，导致教学周整体平移（B-01）。
 */
fun defaultSemesterStartsOn(today: LocalDate): LocalDate =
    today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

/** 编辑课程时用的完整视图：课程字段 + 它的全部排课（不只当前周）。 */
data class CourseSummary(
    val id: String,
    val title: String,
    val teacher: String?,
    val source: RecordSource,
    val version: Long,
    val schedules: List<ScheduleDraft>,
)

/**
 * 课表页状态（成员 B）。
 *
 * `selectedWeek` 始终是实际展示的周；`currentWeek` 是今天所在的教学周，
 * 两者不同即表示用户正在翻看其他周。
 */
data class CourseUiState(
    val loading: Boolean = true,
    val phase: CoursePhase = CoursePhase.NO_SEMESTER,
    val semesterId: String? = null,
    val semesterName: String = "",
    val semesterVersion: Long? = null,
    /** 学期第 1 周的周一（已保存值）；为空表示还没设置过学期。 */
    val semesterStartsOn: LocalDate? = null,
    val weekCount: Int = 0,
    val currentWeek: Int? = null,
    val selectedWeek: Int = 1,
    val weekLabel: String = "",
    val days: Map<Int, List<CourseEntry>> = emptyMap(),
    val conflicts: List<CourseConflict> = emptyList(),
    val courses: List<CourseSummary> = emptyList(),
    /** 本学期节次表；空表表示只显示节次号（未设置具体时刻）。 */
    val periods: List<PeriodRecord> = emptyList(),
    /** 今日列表 / 整周网格（本周、上周、下周共用网格）。 */
    val viewMode: CourseViewMode = CourseViewMode.WEEK,
    /** 今天是星期几（1..7，1=周一）：今日列表与周网格“今天”列高亮都用它。 */
    val todayDay: Int = 1,
    /** 所展示周的周一至周日具体日期；学期未配置或周次越界时为空表。 */
    val weekDates: List<LocalDate> = emptyList(),
    val error: String? = null,
) {
    val entryCount: Int get() = days.values.sumOf { it.size }
    /**
     * 可录入的节次上限：至少 13 节（规则默认），配置了更多节次时按已配置的最大节次。
     * 只填了部分节次的时刻表不应把后面的节次判为非法（C 复核 O-1）。
     */
    val periodCount: Int get() = maxOf(DEFAULT_PERIOD_COUNT, periods.maxOfOrNull { it.number } ?: 0)
    val isEmptyWeek: Boolean get() = entryCount == 0
    val isCurrentWeek: Boolean get() = currentWeek != null && selectedWeek == currentWeek
    val canGoPrevious: Boolean get() = weekCount > 0 && selectedWeek > 1
    val canGoNext: Boolean get() = weekCount > 0 && selectedWeek < weekCount
    val hasSemester: Boolean get() = semesterId != null
    /** 今日列表的数据源：展示周必须就是今天所在的教学周。 */
    val todayEntries: List<CourseEntry> get() = if (isCurrentWeek) days[todayDay].orEmpty() else emptyList()
}

/**
 * 课表页 ViewModel（成员 B，第 3–4 步）。
 *
 * - 读：订阅 E 的一致性快照，经 [CourseService] 投影成周课表；
 * - 写：经 [CourseWriter] 委托 Repository，版本冲突按 E 的错误码转成人话；
 * - 不缓存业务数据，翻周只改一个周号，切回“本周”即跟随系统当前周。
 */
class CourseViewModel(
    private val service: CourseService,
    private val writer: CourseWriter,
    private val snapshots: Flow<DataSnapshot>,
    private val now: () -> LocalDateTime = { LocalDateTime.now() },
    /**
     * 时间驱动：App 持续停留时也要跨过零点/课间更新“今天”和周次。
     * 默认每分钟重算一次；测试可传入受控 Flow。
     */
    private val ticks: Flow<Unit> = flow {
        while (true) {
            emit(Unit)
            delay(60_000)
        }
    },
) : ViewModel() {

    /** null = 跟随当前教学周；非空 = 用户正在看某一周。 */
    private val selectedWeek = MutableStateFlow<Int?>(null)

    /** 今日列表 / 整周网格；顶部“今日 / 本周 / 上周 / 下周”切换。 */
    private val viewMode = MutableStateFlow(CourseViewMode.WEEK)

    val uiState: StateFlow<CourseUiState> =
        combine(snapshots, selectedWeek, viewMode, ticks) { snapshot, week, mode, _ ->
            build(snapshot, week, mode, now())
        }
            .catch { emit(CourseUiState(loading = false, error = "课程数据读取失败，请重试")) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CourseUiState())

    fun previousWeek() {
        val current = uiState.value
        if (!current.canGoPrevious) return
        val target = current.selectedWeek - 1
        selectedWeek.value = if (target == current.currentWeek) null else target
    }

    fun nextWeek() {
        val current = uiState.value
        if (!current.canGoNext) return
        val target = current.selectedWeek + 1
        selectedWeek.value = if (target == current.currentWeek) null else target
    }

    fun goCurrentWeek() {
        // null = 跟随当前教学周；跨周（周日→周一）时自动跟到新周
        selectedWeek.value = null
    }

    /**
     * 顶部页签：今日 / 本周 / 上周 / 下周。
     * 周次目标一律相对“今天所在的教学周”计算；“今日”同时切回当前周跟随。
     */
    fun selectTab(tab: CourseTab) {
        viewMode.value = if (tab == CourseTab.TODAY) CourseViewMode.TODAY else CourseViewMode.WEEK
        val weekCount = uiState.value.weekCount
        val lastWeek = maxOf(1, weekCount)
        val base = (uiState.value.currentWeek ?: uiState.value.selectedWeek).coerceIn(1, lastWeek)
        val currentWeek = uiState.value.currentWeek
        val target = when (tab) {
            CourseTab.TODAY, CourseTab.THIS_WEEK -> null
            CourseTab.PREV_WEEK -> (base - 1).coerceAtLeast(1)
            // 最后一周点“下周”保持在最后一周，避免选中一个不存在周次后页签高亮与内容不一致
            CourseTab.NEXT_WEEK -> (base + 1).coerceAtMost(lastWeek)
        }
        // 目标就是当前周时回到“跟随”，跨周后自动跟到新周（C 复核 B-1）
        selectedWeek.value = if (target != null && target == currentWeek) null else target
    }

    /** 学期起始日 + 节次表补录；成功后课表周次与节次时刻立即生效。 */
    fun configureSemester(
        startsOn: LocalDate,
        weekCount: Int,
        periods: List<PeriodRecord>,
        onResult: (String?) -> Unit,
    ) = viewModelScope.launch {
        if (weekCount !in 1..64) {
            onResult(ERROR_WEEK_COUNT)
            return@launch
        }
        val periodsError = validatePeriods(periods)
        if (periodsError != null) {
            onResult(periodsError)
            return@launch
        }
        val current = uiState.value
        val id = current.semesterId ?: DEFAULT_SEMESTER_ID
        safely(onResult) {
            writer.configureSemester(
                semesterId = id,
                name = current.semesterName.ifBlank { "本学期" },
                startsOn = startsOn,
                weekCount = weekCount,
                periods = periods.map { it.copy(semesterId = id) },
                expectedVersion = current.semesterVersion,
            )
        }
    }

    /** [existing] 为空 = 新增课程；非空 = 按用户打开时看到的版本提交。 */
    fun saveCourse(existing: CourseSummary?, draft: CourseDraft, onResult: (String?) -> Unit) =
        viewModelScope.launch {
            val title = draft.title.trim()
            if (title.isEmpty()) {
                onResult("请填写课程名称")
                return@launch
            }
            if (title.length > 60) {
                onResult("课程名称过长（≤60 字）")
                return@launch
            }
            val limit = uiState.value.periodCount
            val overflow = draft.schedules.firstOrNull { it.endPeriod > limit }
            if (overflow != null) {
                onResult("第 ${overflow.dayOfWeek} 天的排课超出本学期节次数（共 $limit 节）")
                return@launch
            }
            safely(onResult) {
                if (existing == null) {
                    writer.createCourse(draft.copy(title = title))
                } else {
                    writer.updateCourse(existing.id, existing.version, draft.copy(title = title))
                }
            }
        }

    fun deleteCourse(course: CourseSummary, onResult: (String?) -> Unit) = viewModelScope.launch {
        safely(onResult) { writer.deleteCourse(course.id, course.version) }
    }

    private fun build(snapshot: DataSnapshot, requestedWeek: Int?, mode: CourseViewMode, at: LocalDateTime): CourseUiState {
        val state = service.project(snapshot, at)
        val semester = state.semester
        val weekCount = semester?.weekCount ?: 0
        val week = (requestedWeek ?: state.weekNo ?: 1).coerceIn(1, maxOf(1, weekCount))
        val timetable = if (semester == null) WeekTimetable(week, emptyMap()) else service.timetable(snapshot, week)
        val conflicts = if (semester == null) emptyList() else service.conflicts(snapshot, week)
        val courseSummaries = (if (semester == null) emptyList() else snapshot.coursesOf(semester.id))
            .map { course ->
                CourseSummary(
                    id = course.id,
                    title = course.title,
                    teacher = course.teacher,
                    source = course.source,
                    version = course.version,
                    schedules = snapshot.schedules
                        .filter { it.courseId == course.id }
                        .map { schedule ->
                            ScheduleDraft(
                                dayOfWeek = schedule.dayOfWeek,
                                startPeriod = schedule.startPeriod,
                                endPeriod = schedule.endPeriod,
                                weeks = schedule.weeks,
                                location = schedule.location,
                                teacher = schedule.teacher,
                            )
                        },
                )
            }
        return CourseUiState(
            loading = false,
            phase = state.phase,
            semesterId = semester?.id,
            semesterName = semester?.name.orEmpty(),
            semesterVersion = snapshot.semesters.firstOrNull { it.id == semester?.id }?.version,
            semesterStartsOn = semester?.startsOn,
            weekCount = weekCount,
            currentWeek = state.weekNo,
            selectedWeek = week,
            weekLabel = weekLabel(snapshot, semester, week),
            days = timetable.days,
            conflicts = conflicts,
            courses = courseSummaries,
            periods = snapshot.periods
                .filter { semester != null && it.semesterId == semester.id }
                .sortedBy { it.number },
            viewMode = mode,
            todayDay = at.dayOfWeek.value,
            weekDates = weekDates(snapshot, semester?.id, week),
        )
    }

    /** 展示周的周一至周日日期，供周网格表头与“今日”副标题使用。 */
    private fun weekDates(snapshot: DataSnapshot, semesterId: String?, week: Int): List<LocalDate> {
        if (semesterId == null) return emptyList()
        val record = snapshot.semesters.firstOrNull { it.id == semesterId } ?: return emptyList()
        val range = WeekCalculator.weekRange(record, week) ?: return emptyList()
        return List(7) { range.start.plusDays(it.toLong()) }
    }

    /** 节次表校验：编号唯一从 1 起、每节结束晚于开始；空表合法（只显示节次号）。 */
    private fun validatePeriods(periods: List<PeriodRecord>): String? {
        if (periods.isEmpty()) return null
        if (periods.map { it.number }.toSet().size != periods.size) return "节次编号重复"
        if (periods.any { it.number < 1 }) return "节次编号需从 1 开始"
        if (periods.any { !it.startsAt.isBefore(it.endsAt) }) return "每节的结束时间必须晚于开始时间"
        return null
    }

    private fun weekLabel(snapshot: DataSnapshot, semester: SemesterInfo?, week: Int): String {
        if (semester == null) return ""
        val record = snapshot.semesters.firstOrNull { it.id == semester.id } ?: return ""
        val range = WeekCalculator.weekRange(record, week) ?: return ""
        val start = range.start
        val end = range.endInclusive
        return "${start.monthValue} 月 ${start.dayOfMonth} 日 - ${end.monthValue} 月 ${end.dayOfMonth} 日"
    }

    private suspend fun safely(onResult: (String?) -> Unit, block: suspend () -> Unit) {
        try {
            block()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: DataException) {
            onResult(mapError(error.code))
            return
        } catch (_: Exception) {
            onResult(WRITE_FAILED)
            return
        }
        onResult(null)
    }

    private fun mapError(code: DataError): String = when (code) {
        DataError.VERSION_CONFLICT -> "内容已被修改，请刷新后重试"
        DataError.COURSE_NOT_FOUND -> "课程不存在，请刷新后重试"
        DataError.COURSE_DELETE_FORBIDDEN -> code.userMessage
        DataError.INVALID_RECORD -> "数据格式不正确，请检查后重试"
        DataError.TASK_NOT_FOUND -> "任务不存在，请刷新后重试"
        DataError.EMPTY_TITLE -> "请填写课程名称"
        DataError.TITLE_TOO_LONG -> "课程名称过长（≤60 字）"
        DataError.REQUEST_ID_REUSED -> "请求已提交过，请勿重复操作"
        DataError.SYNC_IDENTITY_CONFLICT -> "同步数据冲突，请重新同步"
    }

    private companion object {
        const val DEFAULT_SEMESTER_ID = "semester-default"
        const val WRITE_FAILED = "保存失败，请重试"
        const val ERROR_WEEK_COUNT = "学期周数需在 1—64 之间"
    }
}
