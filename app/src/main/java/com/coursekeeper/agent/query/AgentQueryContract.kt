package com.coursekeeper.agent.query

import com.coursekeeper.data.model.DataSnapshot
import com.coursekeeper.data.model.TaskType
import java.time.LocalDate

/**
 * B 侧只读查询工具契约（A02）。
 *
 * 对应 `docs/B-A02-只读查询契约-v0.1.md` 与 A01 §4.4：
 * - 只读、无副作用、可重复调用；
 * - `id` / `version` 原样取自 Room，供 D 的写工具使用；
 * - 返回给模型的字段严格限定在白名单内。
 */
interface AgentQueryPort {
    suspend fun queryCourses(params: QueryCoursesParams): QueryResult<CoursesData>
    suspend fun queryTasks(params: QueryTasksParams): QueryResult<TasksData>
}

/** 快照来源；生产环境接 E 的仓储，测试可直接给内存快照。 */
fun interface SnapshotSource {
    suspend fun load(): DataSnapshot
}

data class QueryResult<T>(
    val data: T? = null,
    val ambiguity: QueryAmbiguity? = null,
    val error: QueryError? = null,
) {
    val isSuccess: Boolean get() = data != null && ambiguity == null && error == null
}

data class QueryError(val code: String, val message: String) {
    companion object {
        const val INVALID_ARGUMENT = "INVALID_ARGUMENT"
        const val NO_DATA_SNAPSHOT = "NO_DATA_SNAPSHOT"
    }
}

data class QueryAmbiguity(
    val code: String,
    val message: String,
    val candidateIds: List<String> = emptyList(),
    val candidateTitles: List<String> = emptyList(),
) {
    companion object {
        const val NO_SEMESTER = "NO_SEMESTER"
        const val DATE_OUTSIDE_TERM = "DATE_OUTSIDE_TERM"
        const val WEEK_OUT_OF_RANGE = "WEEK_OUT_OF_RANGE"
        const val DUPLICATE_COURSE = "DUPLICATE_COURSE"
        const val DUPLICATE_TITLE = "DUPLICATE_TITLE"
    }
}

// ---------- query_courses ----------

data class QueryCoursesParams(
    /** 绝对日期；与 [week] 互斥。 */
    val date: LocalDate? = null,
    /** 教学周（正整数）；与 [date] 互斥。 */
    val week: Int? = null,
    /** 课程名片段，忽略大小写。 */
    val keyword: String? = null,
)

data class CoursesData(
    val semesterConfigured: Boolean,
    val semesterStartDate: LocalDate?,
    val currentWeek: Int?,
    val courses: List<CourseItem>,
)

data class CourseItem(
    val courseId: String,
    val title: String,
    val teacher: String?,
    val schedules: List<ScheduleItem>,
)

data class ScheduleItem(
    val scheduleId: String,
    val dayOfWeek: Int,
    val startPeriod: Int,
    val endPeriod: Int,
    val location: String?,
    /** 位图的十进制字符串：JSON number 无法安全表示 64 位。 */
    val weeksMask: String,
    val weeksText: String,
)

// ---------- query_tasks ----------

enum class TaskStatusFilter { PENDING, COMPLETED, ALL }

data class QueryTasksParams(
    val status: TaskStatusFilter = TaskStatusFilter.PENDING,
    val type: TaskType? = null,
    /** 含当天 00:00。 */
    val dueFrom: LocalDate? = null,
    /** 含当天 23:59。 */
    val dueTo: LocalDate? = null,
    val courseKeyword: String? = null,
    val keyword: String? = null,
)

data class TasksData(val tasks: List<TaskItem>)

data class TaskItem(
    /** Room `TaskRecord.id`，原样透传，D 的写工具直接用。 */
    val id: String,
    /** Room `TaskRecord.version`，原样透传。 */
    val version: Long,
    val title: String,
    val type: String,
    /** `yyyy-MM-ddTHH:mm` 或 null（截止待定）。 */
    val dueAt: String?,
    val courseId: String?,
    val courseName: String?,
    val completed: Boolean,
)
