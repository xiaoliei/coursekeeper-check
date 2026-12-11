package com.coursekeeper.ai

import com.coursekeeper.agent.TaskWriteWire
import com.coursekeeper.agent.query.QueryCoursesParams
import com.coursekeeper.agent.query.QueryTasksParams
import com.coursekeeper.agent.query.TaskStatusFilter
import com.coursekeeper.data.TaskDraft
import com.coursekeeper.data.ai.ModelAdapter
import com.coursekeeper.data.model.TaskType
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/**
 * C 侧工具目录与 wire 解码（A01 §4.3/§4.4/§4.5，A02）。
 *
 * 红线④（`docs/D-任务写工具说明.md` §七）：`required=true` 的参数**缺参必须报错**，
 * 绝不能静默落成 `null`——`update_task` 是全量替换语义，缺参当 null 等于替用户清空字段。
 * 本解码器把「字段不存在」与「字段显式为 null」严格区分，后者只在 `nullable=true` 时放行。
 */
internal object AgentToolName {
    const val QUERY_COURSES = "query_courses"
    const val QUERY_TASKS = "query_tasks"
    const val CREATE_TASK = "create_task"
    const val UPDATE_TASK = "update_task"
    const val COMPLETE_TASK = "complete_task"
}

/** 解码结果：要么是可执行参数，要么是回告模型的结构化错误（不执行、不预览）。 */
internal sealed interface AgentDecodedCall {
    data class QueryCourses(val params: QueryCoursesParams) : AgentDecodedCall
    data class QueryTasks(val params: QueryTasksParams) : AgentDecodedCall
    data class CreateTask(val draft: TaskDraft) : AgentDecodedCall
    data class UpdateTask(val id: String, val expectedVersion: Long, val draft: TaskDraft) : AgentDecodedCall
    data class CompleteTask(val id: String, val completed: Boolean, val expectedVersion: Long) : AgentDecodedCall
    data class Invalid(val code: String, val message: String) : AgentDecodedCall
}

internal object AgentToolSchemas {

    private val DUE_AT_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern(TaskWriteWire.DUE_AT_FORMAT)

    /** 模型侧工具注册表：只读两个 + 三个 `preview*`；`confirm` 永不注册（红线⑥）。 */
    fun definitions(): List<ModelAdapter.ToolDefinition> = listOf(
        ModelAdapter.ToolDefinition(
            AgentToolName.QUERY_COURSES,
            "查询本机课程与排课。回答“今天/本周/第几周有什么课”“某门课在哪上”。只读。",
            schema(
                props = mapOf(
                    "date" to stringProp("绝对日期 yyyy-MM-dd；与 week 互斥"),
                    "week" to integerProp("教学周（正整数）；与 date 互斥"),
                    "keyword" to stringProp("课程名片段，忽略大小写"),
                ),
            ),
        ),
        ModelAdapter.ToolDefinition(
            AgentToolName.QUERY_TASKS,
            "查询本机任务（含 id 与 version，写入前必须先用它取到这两个值）。只读。",
            schema(
                props = mapOf(
                    "status" to enumProp(listOf("PENDING", "COMPLETED", "ALL"), "默认 PENDING"),
                    "type" to enumProp(TaskWriteWire.TASK_TYPE_VALUES, "任务类型"),
                    "dueFrom" to stringProp("截止日期下限 yyyy-MM-dd（含当天）"),
                    "dueTo" to stringProp("截止日期上限 yyyy-MM-dd（含当天）"),
                    "courseKeyword" to stringProp("课程名片段"),
                    "keyword" to stringProp("任务名片段"),
                ),
            ),
        ),
        ModelAdapter.ToolDefinition(
            AgentToolName.CREATE_TASK,
            "生成新建任务的写入预览；用户点确认后才会真正保存。不会直接写库。",
            schema(
                required = listOf("title", "type"),
                props = mapOf(
                    "title" to stringProp("任务名称，1~${TaskWriteWire.TITLE_MAX_LENGTH} 字"),
                    "type" to enumProp(TaskWriteWire.TASK_TYPE_VALUES, "任务类型"),
                    "dueAt" to stringProp("截止时间 ${TaskWriteWire.DUE_AT_FORMAT}；不传表示暂无截止"),
                    "courseId" to stringProp("关联课程 id；不传表示不关联"),
                ),
            ),
        ),
        ModelAdapter.ToolDefinition(
            AgentToolName.UPDATE_TASK,
            "生成修改任务的写入预览（全量替换：四个字段都要传，null 表示清空）。不会直接写库。",
            schema(
                required = listOf("id", "expectedVersion", "title", "type", "dueAt", "courseId"),
                props = mapOf(
                    "id" to stringProp("任务 id，须来自 query_tasks"),
                    "expectedVersion" to integerProp("调用方手里的版本，须来自 query_tasks"),
                    "title" to stringProp("新任务名称（全量替换）"),
                    "type" to enumProp(TaskWriteWire.TASK_TYPE_VALUES, "新任务类型（全量替换）"),
                    "dueAt" to stringProp("新截止时间 ${TaskWriteWire.DUE_AT_FORMAT}；null 表示清空截止"),
                    "courseId" to stringProp("新关联课程 id；null 表示解除关联"),
                ),
            ),
        ),
        ModelAdapter.ToolDefinition(
            AgentToolName.COMPLETE_TASK,
            "生成“标记完成/恢复待办”的写入预览。不会直接写库。",
            schema(
                required = listOf("id", "completed", "expectedVersion"),
                props = mapOf(
                    "id" to stringProp("任务 id，须来自 query_tasks"),
                    "completed" to booleanProp("true 标记完成；false 恢复待办"),
                    "expectedVersion" to integerProp("调用方手里的版本，须来自 query_tasks"),
                ),
            ),
        ),
    )

    /** 解析并校验一次工具调用；任何异常输入都转成 [AgentDecodedCall.Invalid]，不抛出。 */
    fun decode(name: String, argumentsJson: String): AgentDecodedCall {
        val args = try {
            JSONObject(argumentsJson.ifBlank { "{}" })
        } catch (_: JSONException) {
            return invalid("invalid_arguments", "工具参数不是合法 JSON 对象，请按工具定义重新调用。")
        }
        return try {
            when (name) {
                AgentToolName.QUERY_COURSES -> decodeQueryCourses(args)
                AgentToolName.QUERY_TASKS -> decodeQueryTasks(args)
                AgentToolName.CREATE_TASK -> decodeCreate(args)
                AgentToolName.UPDATE_TASK -> decodeUpdate(args)
                AgentToolName.COMPLETE_TASK -> decodeComplete(args)
                else -> throw DecodeFailure(invalid("unknown_tool", "没有名为 $name 的工具。"))
            }
        } catch (failure: DecodeFailure) {
            failure.call
        }
    }

    // ---------- 各工具 ----------

    private fun decodeQueryCourses(args: JSONObject): AgentDecodedCall.QueryCourses {
        rejectUnknownKeys(args, setOf("date", "week", "keyword"))
        val date = optionalDate(args, "date")
        val week = optionalPositiveInt(args, "week")
        if (date != null && week != null) {
            throw DecodeFailure(invalid("conflicting_arguments", "date 与 week 只能给一个，请拆分后再查。"))
        }
        return AgentDecodedCall.QueryCourses(
            QueryCoursesParams(date = date, week = week, keyword = optionalString(args, "keyword")),
        )
    }

    private fun decodeQueryTasks(args: JSONObject): AgentDecodedCall.QueryTasks {
        rejectUnknownKeys(args, setOf("status", "type", "dueFrom", "dueTo", "courseKeyword", "keyword"))
        val status = optionalString(args, "status")?.let { raw ->
            TaskStatusFilter.entries.firstOrNull { it.name == raw.uppercase() }
                ?: throw DecodeFailure(invalid("invalid_status", "status 只能是 PENDING / COMPLETED / ALL。"))
        } ?: TaskStatusFilter.PENDING
        val type = optionalString(args, "type")?.let { raw ->
            TaskType.entries.firstOrNull { it.name == raw.uppercase() }
                ?: throw DecodeFailure(invalid("invalid_type", "type 只能是 ${TaskWriteWire.TASK_TYPE_VALUES.joinToString()}。"))
        }
        return AgentDecodedCall.QueryTasks(
            QueryTasksParams(
                status = status,
                type = type,
                dueFrom = optionalDate(args, "dueFrom"),
                dueTo = optionalDate(args, "dueTo"),
                courseKeyword = optionalString(args, "courseKeyword"),
                keyword = optionalString(args, "keyword"),
            ),
        )
    }

    private fun decodeCreate(args: JSONObject): AgentDecodedCall.CreateTask {
        rejectUnknownKeys(args, setOf("title", "type", "dueAt", "courseId"))
        val title = requiredText(args, "title")
        val type = requiredTaskType(args)
        val dueAt = optionalDateTime(args, "dueAt")
        val courseId = optionalString(args, "courseId")
        return AgentDecodedCall.CreateTask(TaskDraft(title = title, type = type, dueAt = dueAt, courseId = courseId))
    }

    /** update_task：四个 draft 字段必须全部出现；出现但为 null 才是“清空”。 */
    private fun decodeUpdate(args: JSONObject): AgentDecodedCall.UpdateTask {
        rejectUnknownKeys(args, setOf("id", "expectedVersion", "title", "type", "dueAt", "courseId"))
        val id = requiredText(args, "id")
        val version = requiredLong(args, "expectedVersion")
        val title = requiredText(args, "title")
        val type = requiredTaskType(args)
        val dueAt = requiredNullableDateTime(args, "dueAt")
        val courseId = requiredNullableText(args, "courseId")
        val draft = TaskDraft(title = title, type = type, dueAt = dueAt, courseId = courseId)
        return AgentDecodedCall.UpdateTask(id = id, expectedVersion = version, draft = draft)
    }

    private fun decodeComplete(args: JSONObject): AgentDecodedCall.CompleteTask {
        rejectUnknownKeys(args, setOf("id", "completed", "expectedVersion"))
        val id = requiredText(args, "id")
        val completed = requiredBoolean(args, "completed")
        val version = requiredLong(args, "expectedVersion")
        return AgentDecodedCall.CompleteTask(id = id, completed = completed, expectedVersion = version)
    }

    // ---------- 校验原语（失败一律抛 DecodeFailure） ----------

    private class DecodeFailure(val call: AgentDecodedCall.Invalid) : Exception(call.code)

    private fun invalid(code: String, message: String) = AgentDecodedCall.Invalid(code, message)

    private fun missing(param: String): Nothing = throw DecodeFailure(
        invalid("missing_parameter", "缺少必填参数 $param；缺参不会被当成 null，请显式传值（要清空请传 null）。"),
    )

    private fun badParam(param: String, reason: String): Nothing =
        throw DecodeFailure(invalid("invalid_" + param.lowercase(), "参数 $param 无效：$reason"))

    private fun rejectUnknownKeys(args: JSONObject, allowed: Set<String>) {
        val unknown = args.keys().asSequence().filterNot { it in allowed }.toList()
        if (unknown.isNotEmpty()) {
            throw DecodeFailure(invalid("unknown_parameter", "不认识的参数：${unknown.joinToString()}；请只用工具定义里的参数。"))
        }
    }

    private fun requiredText(args: JSONObject, param: String): String {
        if (!args.has(param)) missing(param)
        if (args.isNull(param)) badParam(param, "不能为 null。")
        return args.optString(param).trim().ifEmpty { badParam(param, "不能为空。") }
    }

    private fun requiredNullableText(args: JSONObject, param: String): String? {
        if (!args.has(param)) missing(param)
        if (args.isNull(param)) return null
        return args.optString(param).trim()
    }

    private fun requiredLong(args: JSONObject, param: String): Long {
        if (!args.has(param)) missing(param)
        if (args.isNull(param)) badParam(param, "不能为 null。")
        val parsed = when (val value = args.opt(param)) {
            is Number -> value.toLong()
            is String -> value.trim().toLongOrNull()
            else -> null
        }
        if (parsed == null || parsed < 0) badParam(param, "必须是非负整数。")
        return parsed
    }

    private fun requiredBoolean(args: JSONObject, param: String): Boolean {
        if (!args.has(param)) missing(param)
        if (args.isNull(param)) badParam(param, "不能为 null。")
        return when (val value = args.opt(param)) {
            is Boolean -> value
            is String -> when {
                value.equals("true", true) -> true
                value.equals("false", true) -> false
                else -> badParam(param, "必须是 true 或 false。")
            }
            else -> badParam(param, "必须是 true 或 false。")
        }
    }

    private fun requiredTaskType(args: JSONObject): TaskType {
        val raw = requiredText(args, "type")
        return TaskType.entries.firstOrNull { it.name == raw.uppercase() }
            ?: badParam("type", "只能是 ${TaskWriteWire.TASK_TYPE_VALUES.joinToString()}。")
    }

    /** update 用：必须出现；null = 清空；字符串必须能按 wire 格式解析。 */
    private fun requiredNullableDateTime(args: JSONObject, param: String): LocalDateTime? {
        if (!args.has(param)) missing(param)
        if (args.isNull(param)) return null
        return parseDateTime(args.optString(param)) ?: badParam(param, "格式应为 ${TaskWriteWire.DUE_AT_FORMAT}。")
    }

    private fun optionalString(args: JSONObject, param: String): String? =
        if (!args.has(param) || args.isNull(param)) null else args.optString(param).trim().ifBlank { null }

    private fun optionalPositiveInt(args: JSONObject, param: String): Int? {
        if (!args.has(param) || args.isNull(param)) return null
        val parsed = when (val value = args.opt(param)) {
            is Number -> value.toInt()
            is String -> value.trim().toIntOrNull()
            else -> null
        }
        if (parsed == null || parsed <= 0) badParam(param, "必须是正整数。")
        return parsed
    }

    private fun optionalDate(args: JSONObject, param: String): LocalDate? {
        if (!args.has(param) || args.isNull(param)) return null
        return try {
            LocalDate.parse(args.optString(param).trim())
        } catch (_: DateTimeParseException) {
            badParam(param, "格式应为 yyyy-MM-dd。")
        }
    }

    private fun optionalDateTime(args: JSONObject, param: String): LocalDateTime? {
        if (!args.has(param) || args.isNull(param)) return null
        return parseDateTime(args.optString(param)) ?: badParam(param, "格式应为 ${TaskWriteWire.DUE_AT_FORMAT}。")
    }

    private fun parseDateTime(raw: String): LocalDateTime? = try {
        LocalDateTime.parse(raw.trim(), DUE_AT_FORMATTER)
    } catch (_: DateTimeParseException) {
        null
    }

    // ---------- JSON Schema 拼装 ----------

    private fun schema(required: List<String> = emptyList(), props: Map<String, JSONObject>): String =
        JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().apply { props.forEach { (name, schema) -> put(name, schema) } })
            .put("required", JSONArray(required))
            .put("additionalProperties", false)
            .toString()

    private fun stringProp(description: String): JSONObject =
        JSONObject().put("type", "string").put("description", description)

    private fun integerProp(description: String): JSONObject =
        JSONObject().put("type", "integer").put("description", description)

    private fun booleanProp(description: String): JSONObject =
        JSONObject().put("type", "boolean").put("description", description)

    private fun enumProp(values: List<String>, description: String): JSONObject =
        JSONObject().put("type", "string").put("description", description).put("enum", JSONArray(values))
}
