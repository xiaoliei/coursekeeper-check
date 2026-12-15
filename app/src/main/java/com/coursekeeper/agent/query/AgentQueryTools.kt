package com.coursekeeper.agent.query

import com.coursekeeper.course.WeekCalculator
import com.coursekeeper.course.coursesOf
import com.coursekeeper.data.model.CourseRecord
import com.coursekeeper.data.model.DataSnapshot
import com.coursekeeper.data.model.ScheduleRecord
import com.coursekeeper.data.model.ScheduleWeeks
import com.coursekeeper.data.model.SemesterRecord
import com.coursekeeper.data.model.TaskRecord
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.CancellationException

/**
 * `query_courses` / `query_tasks` 的只读实现（成员 B，A02）。
 *
 * 只读 [DataSnapshot]：不注入写接口、不缓存跨请求结果、不感知会话。
 * 日期/周次/冲突等确定性计算复用既有纯函数，不在这里复制算法。
 */
class AgentQueryTools(
    private val snapshots: SnapshotSource,
    private val today: () -> LocalDate = { LocalDate.now() },
) : AgentQueryPort {

    override suspend fun queryCourses(params: QueryCoursesParams): QueryResult<CoursesData> {
        if (params.date != null && params.week != null) {
            return QueryResult(error = QueryError(QueryError.INVALID_ARGUMENT, "date 与 week 不能同时指定"))
        }
        if (params.week != null && params.week < 1) {
            return QueryResult(error = QueryError(QueryError.INVALID_ARGUMENT, "week 必须是正整数"))
        }

        val snapshot = loadOrNull() ?: return snapshotError()
        val now = today()
        val semester = WeekCalculator.activeSemester(snapshot.semesters, now)
            ?: WeekCalculator.latestConfiguredSemester(snapshot.semesters)
        val start = semester?.let { WeekCalculator.startMonday(it) }
        val semesterConfigured = semester != null && start != null
        val currentWeek = if (semester != null) WeekCalculator.currentWeek(semester, now) else null

        // 带日期/周次查询时，必须先有可用学期；否则交给 C 澄清（不猜）
        if (params.date != null || params.week != null) {
            if (!semesterConfigured) {
                return QueryResult(
                    ambiguity = QueryAmbiguity(
                        QueryAmbiguity.NO_SEMESTER,
                        "还没有设置学期起始日，无法按日期或周次查询课程",
                    ),
                )
            }
        }

        var weekFilter: Int? = params.week
        var dayFilter: Int? = null
        params.date?.let { date ->
            val week = semester!!.let { WeekCalculator.currentWeek(it, date) }
            if (week == null) {
                return QueryResult(
                    ambiguity = QueryAmbiguity(
                        QueryAmbiguity.DATE_OUTSIDE_TERM,
                        "${date} 不在本学期教学周内",
                    ),
                )
            }
            weekFilter = week
            dayFilter = date.dayOfWeek.value
        }
        if (weekFilter != null && semester != null && weekFilter > semester.weekCount) {
            return QueryResult(
                ambiguity = QueryAmbiguity(
                    QueryAmbiguity.WEEK_OUT_OF_RANGE,
                    "第 $weekFilter 周超出本学期 ${semester.weekCount} 周",
                ),
            )
        }

        val keyword = params.keyword?.trim()?.takeIf { it.isNotEmpty() }
        val base = if (semesterConfigured) snapshot.coursesOf(semester!!.id) else snapshot.courses
        val courses = base
            .filter { keyword == null || it.title.contains(keyword, ignoreCase = true) }
            .map { course ->
                val schedules = snapshot.schedules
                    .filter { it.courseId == course.id }
                    .filter { schedule ->
                        when {
                            weekFilter != null && dayFilter != null ->
                                schedule.dayOfWeek == dayFilter &&
                                    ScheduleWeeks.contains(schedule.weeks, weekFilter)
                            weekFilter != null -> ScheduleWeeks.contains(schedule.weeks, weekFilter)
                            else -> true
                        }
                    }
                    .sortedWith(compareBy({ it.dayOfWeek }, { it.startPeriod }))
                    .map { it.toItem() }
                CourseItem(course.id, course.title, course.teacher, schedules)
            }
            .filter { weekFilter == null || it.schedules.isNotEmpty() }
            .sortedBy { it.title }

        if (keyword != null) {
            val duplicates = courses.groupBy { it.title }.values.filter { it.size > 1 }.flatten()
            if (duplicates.isNotEmpty()) {
                val labels = duplicates.take(MAX_VISIBLE).joinToString("、") {
                    it.title + "（" + (it.teacher ?: "教师未填") + "）"
                }
                return QueryResult(ambiguity = QueryAmbiguity(
                    QueryAmbiguity.DUPLICATE_COURSE,
                    "共 ${duplicates.size} 门同名课程，$labels。请补充上课日期或教学周以缩小范围。",
                    duplicates.map { it.courseId }, duplicates.map { it.title },
                ))
            }
        }

        return QueryResult(
            data = CoursesData(
                semesterConfigured = semesterConfigured,
                semesterStartDate = start,
                currentWeek = currentWeek,
                courses = courses,
            ),
        )
    }

    override suspend fun queryTasks(params: QueryTasksParams): QueryResult<TasksData> {
        if (params.dueFrom != null && params.dueTo != null && params.dueFrom > params.dueTo) {
            return QueryResult(error = QueryError(QueryError.INVALID_ARGUMENT, "dueFrom 不能晚于 dueTo"))
        }

        val snapshot = loadOrNull() ?: return snapshotError()
        val keyword = params.keyword?.trim()?.takeIf { it.isNotEmpty() }
        val courseKeyword = params.courseKeyword?.trim()?.takeIf { it.isNotEmpty() }
        val courseTitles = snapshot.courses.associate { it.id to it.title }

        val matched = snapshot.tasks.filter { task ->
            val completed = task.completedAt != null
            val statusOk = when (params.status) {
                TaskStatusFilter.ALL -> true
                TaskStatusFilter.PENDING -> !completed
                TaskStatusFilter.COMPLETED -> completed
            }
            if (!statusOk) return@filter false
            if (params.type != null && task.type != params.type) return@filter false

            val due = task.dueAt
            val dueOk = when {
                params.dueFrom == null && params.dueTo == null -> true
                due == null -> false
                params.dueFrom != null && due.toLocalDate() < params.dueFrom -> false
                params.dueTo != null && due.toLocalDate() > params.dueTo -> false
                else -> true
            }
            if (!dueOk) return@filter false

            if (keyword != null && !task.title.contains(keyword, ignoreCase = true)) return@filter false
            if (courseKeyword != null) {
                val name = courseTitles[task.courseId] ?: task.sourceCourseName
                if (name == null || !name.contains(courseKeyword, ignoreCase = true)) return@filter false
            }
            true
        }.sortedWith(compareBy<TaskRecord>({ it.dueAt == null }, { it.dueAt }, { it.title }))

        // 同标题多条：模型说“把实验报告标记完成”时无法确定是哪一条，交给 C 澄清
        if (keyword != null) {
            val duplicates = matched.groupBy { it.title }.filterValues { it.size > 1 }
            if (duplicates.isNotEmpty()) {
                val dupTasks = duplicates.values.flatten().sortedWith(
                    compareBy<TaskRecord>({ it.dueAt == null }, { it.dueAt }),
                )
                val labels = dupTasks.take(MAX_VISIBLE).mapIndexed { index, task ->
                    val name = courseTitles[task.courseId] ?: task.sourceCourseName ?: "未关联课程"
                    val due = task.dueAt?.format(DisplayTime) ?: "待定"
                    "${index + 1}. ${task.title}｜截止 $due｜$name"
                }.joinToString("\n")
                val hint = if (dupTasks.size > MAX_VISIBLE) "\n仅列前 $MAX_VISIBLE 条。" else ""
                return QueryResult(
                    ambiguity = QueryAmbiguity(
                        QueryAmbiguity.DUPLICATE_TITLE,
                        "共 ${dupTasks.size} 条同标题任务，请补充课程名或截止日期后重试：\n$labels$hint",
                        candidateIds = dupTasks.map { it.id },
                        candidateTitles = dupTasks.map { it.title },
                    ),
                )
            }
        }

        return QueryResult(
            data = TasksData(
                tasks = matched.map { task ->
                    TaskItem(
                        id = task.id,
                        version = task.version,
                        title = task.title,
                        type = task.type.name,
                        dueAt = task.dueAt?.let {
                            it.truncatedTo(ChronoUnit.MINUTES).format(WireTime)
                        },
                        courseId = task.courseId,
                        courseName = courseTitles[task.courseId] ?: task.sourceCourseName,
                        completed = task.completedAt != null,
                    )
                },
            ),
        )
    }

    private suspend fun loadOrNull(): DataSnapshot? = try {
        snapshots.load()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private fun <T> snapshotError(): QueryResult<T> =
        QueryResult(error = QueryError(QueryError.NO_DATA_SNAPSHOT, "读取本地数据失败，请稍后重试"))

    private fun ScheduleRecord.toItem() = ScheduleItem(
        scheduleId = id,
        dayOfWeek = dayOfWeek,
        startPeriod = startPeriod,
        endPeriod = endPeriod,
        location = location,
        weeksMask = weeks.toString(),
        weeksText = ScheduleWeeks.format(weeks),
    )

    companion object {
        private const val MAX_VISIBLE = 10
        private val WireTime: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")
        private val DisplayTime: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    }
}
