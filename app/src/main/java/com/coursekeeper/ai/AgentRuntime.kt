package com.coursekeeper.ai

import com.coursekeeper.agent.TaskWriteBinding
import com.coursekeeper.agent.TaskWritePreviewResult
import com.coursekeeper.agent.TaskWriteTool
import com.coursekeeper.agent.TaskWriteTools
import com.coursekeeper.agent.TaskWriteWire
import com.coursekeeper.agent.query.AgentQueryPort
import com.coursekeeper.agent.query.CoursesData
import com.coursekeeper.agent.query.QueryAmbiguity
import com.coursekeeper.agent.query.TaskItem
import com.coursekeeper.agent.query.TasksData
import com.coursekeeper.data.ai.AiCredentialStore
import com.coursekeeper.data.ai.ModelAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.Clock
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

/** 一次模型调用的入参；把 F 的 `ModelAdapter` 收敛成可替换的窄函数，便于单测。 */
internal data class AgentCompletionRequest(
    val endpoint: String,
    val configRevision: Long,
    val model: String,
    val messages: List<ModelAdapter.Message>,
    val tools: List<ModelAdapter.ToolDefinition>,
    val maxTokens: Int,
)

internal fun interface AgentCompletion {
    suspend fun complete(request: AgentCompletionRequest): ModelAdapter.CompletionResult
}

/** A01 §2.2 冻结初值；改动需同步文档。 */
internal data class AgentLimits(
    val maxModelRequests: Int = 5,
    val maxToolRounds: Int = 4,
    val maxToolCallsPerRound: Int = 2,
    val maxContextMessages: Int = 12,
    val maxContextChars: Int = 12_000,
    val maxTokens: Int = 2048,
)

/**
 * 真实对话调度（C，A01 §4.3）：协程调度、工具轮次与调用上限、wire 解码红线、
 * 预览句柄只经本地确认 UI；模型永远拿不到 `confirm` 与裸 token。
 *
 * 线程模型：状态写入都在 [mutex] 内；网络与工具调用在锁外执行，
 * 回写前用 `sessionId / configRevision / activeRunId` 做 stale-run 守卫。
 */
internal class AgentRuntime(
    private val client: AgentCompletion,
    private val config: StateFlow<AiConfigSnapshot>,
    private val query: AgentQueryPort,
    private val writeTools: TaskWriteTools,
    /** 与 `AiFeatureRuntime.fromPorts` 共享的同一个闸门实例（R08）。 */
    val gate: TaskWriteConfirmationPort,
    private val limits: AgentLimits = AgentLimits(),
    private val clock: Clock = Clock.systemDefaultZone(),
    private val sessionIdFactory: () -> String = { "agent-" + UUID.randomUUID() },
    private val messageIdFactory: () -> String = { "msg-" + UUID.randomUUID() },
) : AgentSessionPort {

    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(
        AgentSessionState(
            sessionId = sessionIdFactory(),
            configRevision = config.value.revision,
            enabled = config.value.enabled,
        ),
    )
    override val state: StateFlow<AgentSessionState> = mutableState.asStateFlow()

    // 只在 mutex 内读写。新会话或配置切换时清除，取消单轮不解除澄清。
    private var pendingQuestion: QueryAmbiguity? = null
    private var activeJob: Job? = null

    /** 装配时调用：把 E 的配置/凭据变更接到本会话（不绑这条，`setEnabled(true)` 会被拒绝）。 */
    suspend fun bindInvalidator(store: AiCredentialStore) {
        store.bindRuntimeInvalidator { snapshot ->
            onConfigOrEnabledChanged(snapshot.revision, snapshot.enabled)
        }
    }

    override suspend fun onConfigOrEnabledChanged(configRevision: Long, enabled: Boolean) {
        mutex.withLock {
            val current = state.value
            if (current.configRevision == configRevision && current.enabled == enabled) {
                // 应用重启后配置仍是“已启用”：会话不变，但闸门必须重新播种，
                // 否则重启后第一笔确认会因闸门默认关闭被 AbortedBeforeCommit（D 复核备注 #2）。
                gate.invalidateAll(enabled, current.sessionId, configRevision)
                return
            }
            activeJob?.cancel()
            val newSessionId = sessionIdFactory()
            // 先作废在途预览再切会话：迟到确认因 sessionId/revision 失配被拒（0 写入）。
            gate.invalidateAll(enabled, newSessionId, configRevision)
            pendingQuestion = null
            mutableState.value = AgentSessionState(
                sessionId = newSessionId,
                configRevision = configRevision,
                enabled = enabled,
            )
        }
    }

    override suspend fun startNewSession(reason: String?) = reset(clearMessages = true)

    override suspend fun cancelCurrentRun() = reset(clearMessages = false)

    override suspend fun reportConfirmationOutcome(
        binding: TaskWriteBinding,
        outcomeSummary: String,
        committed: Boolean,
    ) {
        mutex.withLock {
            val current = state.value
            if (current.pendingConfirmation?.binding != binding) return
            mutableState.value = current.copy(
                pendingConfirmation = null,
                phase = AgentRunPhase.IDLE,
                statusHint = null,
                messages = current.messages + notice(outcomeSummary),
            )
        }
    }

    override suspend fun send(prompt: String) {
        val text = prompt.trim()
        if (text.isEmpty()) return
        val ownerJob = currentCoroutineContext()[Job]
        val start = mutex.withLock {
            val snapshot = config.value
            val current = state.value
            check(current.enabled) { "AI 未启用" }
            check(snapshot.isCurrentRevisionVerifiedForAgent) { "当前配置未通过连接与工具验证" }
            check(current.phase !in BUSY_PHASES) { "上一条消息仍在处理中" }
            val runId = "run-" + UUID.randomUUID()
            activeJob = ownerJob
            val nextMessages = current.messages + message(AgentMessageRole.USER, text)
            // 上下文按本轮（含刚追加的这条用户消息）截断；截断时给 UI 一个可解释的状态提示。
            val (history, truncated) = historyWire(nextMessages)
            mutableState.value = current.copy(
                activeRunId = runId,
                phase = AgentRunPhase.WAITING_MODEL,
                messages = nextMessages,
                pendingConfirmation = null,
                lastError = null,
                statusHint = if (truncated) truncationHint() else null,
                modelRequestCountInRun = 0,
                toolRoundCountInRun = 0,
            )
            Run(
                sessionId = current.sessionId,
                configRevision = snapshot.revision,
                runId = runId,
                endpoint = snapshot.normalizedEndpoint,
                model = snapshot.modelName,
                history = history,
                question = pendingQuestion,
            )
        }

        var issued: PendingConfirmationHandle? = null
        try {
            issued = runLoop(start, text)
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) {
                issued?.let { runCatching { gate.revoke(it) } }
                mutex.withLock {
                    val current = state.value
                    if (current.activeRunId == start.runId) {
                        mutableState.value = current.copy(
                            phase = AgentRunPhase.CANCELLED,
                            activeRunId = null,
                            pendingConfirmation = null,
                            statusHint = null,
                        )
                    }
                }
            }
            throw cancel
        } finally {
            // 协程已取消时 mutex.lock 会立刻抛 CancellationException，必须用 NonCancellable 收敛，
            // 否则 activeJob 残留会让下一次 send 误判“上一条消息仍在处理中”。
            withContext(NonCancellable) {
                mutex.withLock { if (activeJob === ownerJob) activeJob = null }
            }
        }
    }

    // ---------- 主循环 ----------

    private data class Run(
        val question: QueryAmbiguity?,
        val sessionId: String,
        val configRevision: Long,
        val runId: String,
        val endpoint: String,
        val model: String,
        /** 已按上限截断的对话上下文（末条即本轮用户消息）。 */
        val history: List<ModelAdapter.Message>,
    )

    /** 返回已发出的预览句柄（若有），供取消路径回收。 */
    private suspend fun runLoop(start: Run, prompt: String): PendingConfirmationHandle? {
        val tools = AgentToolSchemas.definitions()
        var target: TaskItem? = null
        var courseResolved = false
        var courseId: String? = null
        fun resolved(): Boolean {
            val question = start.question ?: return true
            return when (question.code) {
                QueryAmbiguity.DUPLICATE_TITLE -> target?.id in question.candidateIds
                QueryAmbiguity.DUPLICATE_COURSE -> courseId in question.candidateIds
                else -> courseResolved
            }
        }
        val wire = ArrayList<ModelAdapter.Message>()
        wire.add(ModelAdapter.Message("system", systemPrompt()))
        wire.addAll(start.history)
        // 历史里已经包含本轮用户消息（send 先落库再截断），避免同一句话发两遍。
        if (wire.lastOrNull()?.let { it.role != "user" || it.content != prompt } != false) {
            wire.add(ModelAdapter.Message("user", prompt))
        }

        var modelRequests = 0
        var toolRounds = 0
        var autoRetried = false

        while (true) {
            if (modelRequests >= limits.maxModelRequests) {
                return finishFailure(start, "已达单次提问的模型调用上限（${limits.maxModelRequests} 次）", null)
            }
            modelRequests++
            publishCounters(start, modelRequests, toolRounds)

            when (val result = client.complete(AgentCompletionRequest(
                endpoint = start.endpoint,
                configRevision = start.configRevision,
                model = start.model,
                messages = wire.toList(),
                tools = tools,
                maxTokens = limits.maxTokens,
            ))) {
                is ModelAdapter.CompletionResult.Failure -> {
                    if (result.autoRetry && !autoRetried && modelRequests < limits.maxModelRequests) {
                        autoRetried = true
                        continue
                    }
                    return finishFailure(start, result.userMessage, result.code, result.retryable)
                }

                is ModelAdapter.CompletionResult.Success -> {
                    val completion = result.completion
                    if (completion.toolCalls.isEmpty()) {
                        publishAnswer(start, completion.content.orEmpty(), completion.usage, resolved())
                        return null
                    }
                    if (completion.toolCalls.size > limits.maxToolCallsPerRound) {
                        return finishFailure(
                            start,
                            "模型一轮要调用 ${completion.toolCalls.size} 个工具，超过上限（${limits.maxToolCallsPerRound} 个），请拆分问题",
                            null,
                        )
                    }
                    toolRounds++
                    if (toolRounds > limits.maxToolRounds) {
                        return finishFailure(start, "工具调用轮次超过上限（${limits.maxToolRounds} 轮）", null)
                    }

                    // 先原样回填 assistant 的工具调用回合，再追加工具结果（OpenAI 工具协议要求）。
                    wire.add(ModelAdapter.Message(
                        role = "assistant",
                        content = completion.content.orEmpty(),
                        toolCalls = completion.toolCalls,
                    ))
                    publishPhase(start, AgentRunPhase.RUNNING_TOOLS)

                    // 同批先读后写，防止写调用排在歧义查询前面。
                    val calls = completion.toolCalls.map { it to AgentToolSchemas.decode(it.name, it.argumentsJson) }
                    for ((call, decoded) in calls.sortedBy { (_, action) ->
                        if (action is AgentDecodedCall.QueryCourses || action is AgentDecodedCall.QueryTasks) 0 else 1
                    }) {
                        when (decoded) {
                            is AgentDecodedCall.QueryCourses -> {
                                val result = runCatchingTool { query.queryCourses(decoded.params) }
                                result?.ambiguity?.let { return clarify(start, it) }
                                courseId = result?.data?.courses?.singleOrNull()?.courseId
                                courseResolved = result?.data != null && (decoded.params.date != null || decoded.params.week != null)
                                wire.add(toolMessage(call.id, result?.data?.let(::coursesJson)
                                    ?: errorJson(result?.error?.code ?: "tool_failed", result?.error?.message ?: "课程查询失败，请稍后重试。")))
                            }

                            is AgentDecodedCall.QueryTasks -> {
                                val result = runCatchingTool { query.queryTasks(decoded.params) }
                                result?.ambiguity?.let { return clarify(start, it) }
                                target = result?.data?.tasks?.singleOrNull()
                                wire.add(toolMessage(call.id, result?.data?.let(::tasksJson)
                                    ?: errorJson(result?.error?.code ?: "tool_failed", result?.error?.message ?: "任务查询失败，请稍后重试。")))
                            }

                            is AgentDecodedCall.Invalid ->
                                wire.add(toolMessage(call.id, errorJson(decoded.code, decoded.message)))

                            is AgentDecodedCall.CreateTask,
                            is AgentDecodedCall.UpdateTask,
                            is AgentDecodedCall.CompleteTask -> {
                                start.question?.let { question ->
                                    val matches = when (question.code) {
                                        QueryAmbiguity.DUPLICATE_TITLE -> when (decoded) {
                                            is AgentDecodedCall.UpdateTask -> decoded.id == target?.id && decoded.expectedVersion == target?.version
                                            is AgentDecodedCall.CompleteTask -> decoded.id == target?.id && decoded.expectedVersion == target?.version
                                            else -> false
                                        }
                                        QueryAmbiguity.DUPLICATE_COURSE -> when (decoded) {
                                            is AgentDecodedCall.CreateTask -> decoded.draft.courseId == courseId
                                            is AgentDecodedCall.UpdateTask -> decoded.draft.courseId == courseId
                                            else -> false
                                        }
                                        else -> courseResolved
                                    }
                                    if (!resolved() || !matches) return clarify(start, question)
                                }
                                when (val preview = previewOf(decoded)) {
                                    is TaskWritePreviewResult.Ready -> {
                                        val handle = PendingConfirmationHandle(
                                            preview = preview.preview,
                                            sessionId = start.sessionId,
                                            configRevision = start.configRevision,
                                        )
                                        publishPreview(start, handle, decoded)
                                        return handle
                                    }

                                    is TaskWritePreviewResult.Rejected ->
                                        wire.add(toolMessage(call.id, errorJson(
                                            TaskWriteWire.wireError(preview.failure.error),
                                            preview.failure.detail,
                                        )))

                                    null -> Unit
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun previewOf(decoded: AgentDecodedCall): TaskWritePreviewResult? = when (decoded) {
        is AgentDecodedCall.CreateTask -> writeTools.previewCreate(decoded.draft)
        is AgentDecodedCall.UpdateTask -> writeTools.previewUpdate(decoded.id, decoded.expectedVersion, decoded.draft)
        is AgentDecodedCall.CompleteTask -> writeTools.previewComplete(decoded.id, decoded.completed, decoded.expectedVersion)
        else -> null
    }

    // ---------- 状态写入 ----------

    private suspend fun publishCounters(start: Run, requests: Int, rounds: Int) {
        mutex.withLock {
            val current = state.value
            if (!isCurrent(start, current)) return
            mutableState.value = current.copy(
                phase = AgentRunPhase.WAITING_MODEL,
                modelRequestCountInRun = requests,
                toolRoundCountInRun = rounds,
            )
        }
    }

    private suspend fun publishPhase(start: Run, phase: AgentRunPhase) {
        mutex.withLock {
            val current = state.value
            if (!isCurrent(start, current)) return
            mutableState.value = current.copy(phase = phase)
        }
    }

    private suspend fun publishAnswer(start: Run, text: String, usage: TokenUsage?, resolved: Boolean) = mutex.withLock {
        val current = state.value
        if (!isCurrent(start, current)) return@withLock
        if (resolved) pendingQuestion = null
        mutableState.value = current.copy(
            phase = if (resolved) AgentRunPhase.IDLE else AgentRunPhase.CLARIFYING,
            activeRunId = null,
            lastError = null,
            // 保留本轮“上下文已截断”提示，下一次 send 时才重置。
            messages = current.messages + message(
                role = AgentMessageRole.ASSISTANT,
                content = text.ifBlank { "（模型没有返回内容）" },
                usage = usage,
                usageMissing = usage?.isAvailable != true,
            ),
        )
    }

    private suspend fun clarify(start: Run, question: QueryAmbiguity): PendingConfirmationHandle? {
        mutex.withLock {
            val current = state.value
            if (!isCurrent(start, current)) return null
            // 未解决的重名任务不能被一次无关的课程歧义覆盖。
            pendingQuestion = start.question?.takeIf { it.code == QueryAmbiguity.DUPLICATE_TITLE } ?: question
            mutableState.value = current.copy(
                phase = AgentRunPhase.CLARIFYING, activeRunId = null, pendingConfirmation = null,
                messages = current.messages + message(AgentMessageRole.ASSISTANT, question.message),
            )
        }
        return null
    }

    private suspend fun publishPreview(start: Run, handle: PendingConfirmationHandle, decoded: AgentDecodedCall) {
        mutex.withLock {
            val current = state.value
            if (!isCurrent(start, current)) return
            pendingQuestion = null
            val tool = when (decoded) {
                is AgentDecodedCall.CreateTask -> TaskWriteTool.CREATE
                is AgentDecodedCall.UpdateTask -> TaskWriteTool.UPDATE
                else -> TaskWriteTool.COMPLETE
            }
            mutableState.value = current.copy(
                phase = AgentRunPhase.AWAITING_CONFIRMATION,
                activeRunId = null,
                pendingConfirmation = handle,
                lastError = null,
                messages = current.messages + message(
                    role = AgentMessageRole.ASSISTANT,
                    content = "已生成写入预览，核对无误后点「确认写入」；只有你点确认才会真正保存。",
                    traces = listOf(AgentToolTrace(tool.wireName, "已生成待确认预览")),
                ),
            )
        }
    }

    private suspend fun finishFailure(
        start: Run,
        message: String,
        code: AiProbeErrorCode?,
        retryable: Boolean = false,
    ): PendingConfirmationHandle? {
        mutex.withLock {
            val current = state.value
            if (!isCurrent(start, current)) return null
            mutableState.value = current.copy(
                phase = AgentRunPhase.FAILED,
                activeRunId = null,
                lastError = message,
                messages = current.messages + message(
                    role = AgentMessageRole.ASSISTANT,
                    content = message,
                    errorCode = code,
                    // 仅 F 标记为“用户手动重试有意义”的失败才展示重试入口（A01 §2.2）：
                    // 额度不足/鉴权失败/地址或协议错误不能靠重试解决。
                    canRetry = retryable,
                ),
            )
        }
        return null
    }

    private suspend fun reset(clearMessages: Boolean) {
        mutex.withLock {
            activeJob?.cancel()
            val current = state.value
            if (clearMessages) pendingQuestion = null
            val newSessionId = sessionIdFactory()
            gate.invalidateAll(current.enabled, newSessionId, current.configRevision)
            mutableState.value = current.copy(
                sessionId = newSessionId,
                activeRunId = null,
                pendingConfirmation = null,
                phase = if (clearMessages) AgentRunPhase.IDLE else AgentRunPhase.CANCELLED,
                messages = if (clearMessages) emptyList() else current.messages,
                statusHint = null,
                lastError = null,
                modelRequestCountInRun = 0,
                toolRoundCountInRun = 0,
            )
        }
    }

    private fun isCurrent(start: Run, current: AgentSessionState): Boolean =
        current.enabled &&
            current.sessionId == start.sessionId &&
            current.configRevision == start.configRevision &&
            current.activeRunId == start.runId

    // ---------- 上下文 ----------

    /** 取最近若干条上下文；第二个返回值表示是否因条数/字数上限而发生截断。 */
    private fun historyWire(messages: List<AgentMessage>): Pair<List<ModelAdapter.Message>, Boolean> {
        val picked = ArrayList<ModelAdapter.Message>()
        var chars = 0
        var dropped = false
        for (item in messages.asReversed()) {
            if (picked.size >= limits.maxContextMessages) { dropped = true; break }
            if (chars + item.content.length > limits.maxContextChars && picked.isNotEmpty()) { dropped = true; break }
            val role = when (item.role) {
                AgentMessageRole.USER -> "user"
                AgentMessageRole.ASSISTANT -> "assistant"
                AgentMessageRole.SYSTEM_NOTICE -> "user"
            }
            val content = if (item.role == AgentMessageRole.SYSTEM_NOTICE) "系统提示：${item.content}" else item.content
            picked.add(ModelAdapter.Message(role, content))
            chars += content.length
        }
        return picked.asReversed() to dropped
    }

    private fun truncationHint(): String =
        "较早的对话已省略，仅把最近 ${limits.maxContextMessages} 条上下文发给模型"

    private fun systemPrompt(): String {
        val date = LocalDateTime.now(clock).format(DateTimeFormatter.ofPattern("yyyy-MM-dd"))
        return buildString {
            appendLine("你是「课程任务管家」应用内的助手，只处理用户本机的课程、课表与任务。")
            appendLine("今天是 $date（本地时间）。")
            appendLine("规则：")
            appendLine("1. 只使用提供的工具获取数据；没有任何工具能读学校账号、密码或教务 Cookie，也不要询问这些信息。")
            appendLine("2. 任务 id 与 version 必须来自 query_tasks 的真实返回，禁止编造或猜测。")
            appendLine("3. 新建/修改/完成任务只能调用 create_task / update_task / complete_task 生成预览，真正保存由用户点确认。")
            appendLine("4. 日期或任务存在歧义时，先向用户澄清，不要自行假设。收到用户补充后必须按补充条件重新查询唯一目标，不能沿用旧版本。")
            appendLine("5. 已生成预览后不要重复调用写工具，等用户确认或取消。")
            appendLine("6. 用简体中文回答，简洁，不超过 200 字。")
            appendLine("7. 回复必须是纯文本：不要使用 Markdown、表格、分隔线、标题、代码块或加粗等格式符号。")
            appendLine("8. 能直接生成写入预览时，直接调用写工具让用户确认，不要用文字复述预览或让用户回复确认。")
            appendLine("9. 需要用户澄清时，用「1. 标题｜截止｜课程」的编号列表列出可读候选，不要展示任务 id 或 version，也不要替用户选择。")
        }
    }

    // ---------- 工具结果编码 ----------

    private suspend fun <T> runCatchingTool(block: suspend () -> T): T? = try {
        block()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    private fun coursesJson(data: CoursesData): String = JSONObject()
        .put("semesterConfigured", data.semesterConfigured)
        .put("semesterStartDate", data.semesterStartDate?.toString())
        .put("currentWeek", data.currentWeek)
        .put("courses", JSONArray().apply {
            data.courses.forEach { course ->
                put(JSONObject()
                    .put("courseId", course.courseId)
                    .put("title", course.title)
                    .put("teacher", course.teacher)
                    .put("schedules", JSONArray().apply {
                        course.schedules.forEach { slot ->
                            put(JSONObject()
                                .put("scheduleId", slot.scheduleId)
                                .put("dayOfWeek", slot.dayOfWeek)
                                .put("startPeriod", slot.startPeriod)
                                .put("endPeriod", slot.endPeriod)
                                .put("location", slot.location)
                                .put("weeksMask", slot.weeksMask)
                                .put("weeksText", slot.weeksText))
                        }
                    }))
            }
        })
        .toString()

    private fun tasksJson(data: TasksData): String = JSONObject()
        .put("tasks", JSONArray().apply {
            data.tasks.forEach { task ->
                put(JSONObject()
                    .put("id", task.id)
                    .put("version", task.version)
                    .put("title", task.title)
                    .put("type", task.type)
                    .put("dueAt", task.dueAt)
                    .put("courseId", task.courseId)
                    .put("courseName", task.courseName)
                    .put("completed", task.completed))
            }
        })
        .toString()

    private fun errorJson(code: String, message: String): String =
        JSONObject().put("error", code).put("message", message).toString()

    private fun toolMessage(callId: String, payload: String): ModelAdapter.Message =
        ModelAdapter.Message(role = "tool", content = payload, toolCallId = callId)

    // ---------- 消息构造 ----------

    private fun message(
        role: AgentMessageRole,
        content: String,
        traces: List<AgentToolTrace> = emptyList(),
        usage: TokenUsage? = null,
        usageMissing: Boolean = false,
        errorCode: AiProbeErrorCode? = null,
        canRetry: Boolean = false,
    ) = AgentMessage(
        id = messageIdFactory(),
        role = role,
        content = content,
        toolTraces = traces,
        usage = usage,
        usageMissingHint = usageMissing,
        errorCode = errorCode,
        canRetry = canRetry,
    )

    private fun notice(content: String) = message(AgentMessageRole.SYSTEM_NOTICE, content)

    private companion object {
        val BUSY_PHASES = setOf(
            AgentRunPhase.WAITING_MODEL,
            AgentRunPhase.RUNNING_TOOLS,
            AgentRunPhase.AWAITING_CONFIRMATION,
            AgentRunPhase.COMMITTING,
        )
    }
}
