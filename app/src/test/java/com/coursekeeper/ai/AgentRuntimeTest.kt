package com.coursekeeper.ai

import com.coursekeeper.agent.TaskWriteGateway
import com.coursekeeper.agent.TaskWriteSnapshot
import com.coursekeeper.agent.TaskWriteTools
import com.coursekeeper.agent.query.AgentQueryPort
import com.coursekeeper.agent.query.CoursesData
import com.coursekeeper.agent.query.QueryCoursesParams
import com.coursekeeper.agent.query.QueryResult
import com.coursekeeper.agent.query.QueryTasksParams
import com.coursekeeper.agent.query.TaskItem
import com.coursekeeper.agent.query.TasksData
import com.coursekeeper.data.TaskDraft
import com.coursekeeper.data.WriteReceipt
import com.coursekeeper.data.ai.ModelAdapter
import com.coursekeeper.data.model.TaskType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRuntimeTest {

    // ---------- 解码红线④（缺参 ≠ null） ----------

    @Test
    fun updateTaskMissingDueAtIsRejectedNotTreatedAsNull() {
        val args = """{"id":"t1","expectedVersion":1,"title":"新标题","type":"HOMEWORK","courseId":null}"""
        val decoded = AgentToolSchemas.decode(AgentToolName.UPDATE_TASK, args)
        assertTrue(decoded is AgentDecodedCall.Invalid)
        val invalid = decoded as AgentDecodedCall.Invalid
        assertEquals("missing_parameter", invalid.code)
        assertTrue("错误必须点名 dueAt", invalid.message.contains("dueAt"))
    }

    @Test
    fun updateTaskExplicitNullDueAtClearsIt() {
        val args = """{"id":"t1","expectedVersion":1,"title":"新标题","type":"HOMEWORK","dueAt":null,"courseId":null}"""
        val decoded = AgentToolSchemas.decode(AgentToolName.UPDATE_TASK, args)
        assertTrue(decoded is AgentDecodedCall.UpdateTask)
        assertNull((decoded as AgentDecodedCall.UpdateTask).draft.dueAt)
    }

    @Test
    fun createTaskRejectsUnknownParameterMissingFieldAndBadEnum() {
        assertEquals(
            "unknown_parameter",
            (AgentToolSchemas.decode(AgentToolName.CREATE_TASK, """{"title":"a","type":"HOMEWORK","danger":1}""")
                as AgentDecodedCall.Invalid).code,
        )
        assertEquals(
            "invalid_type",
            (AgentToolSchemas.decode(AgentToolName.CREATE_TASK, """{"title":"a","type":"NOPE"}""")
                as AgentDecodedCall.Invalid).code,
        )
        assertEquals(
            "missing_parameter",
            (AgentToolSchemas.decode(AgentToolName.CREATE_TASK, """{"type":"HOMEWORK"}""")
                as AgentDecodedCall.Invalid).code,
        )
    }

    @Test
    fun confirmIsNeverRegisteredAsTool() {
        val names = AgentToolSchemas.definitions().map { it.name }
        assertEquals(5, names.size)
        assertFalse("confirm 绝不能注册给模型", names.any { it.contains("confirm") })
    }

    // ---------- 调度 ----------

    private class FakeQuery : AgentQueryPort {
        override suspend fun queryCourses(params: QueryCoursesParams) =
            QueryResult(data = CoursesData(false, null, null, emptyList()))

        override suspend fun queryTasks(params: QueryTasksParams): QueryResult<TasksData> = QueryResult(
            data = TasksData(
                listOf(TaskItem("task-1", 3, "交实验报告", "LAB_REPORT", "2026-12-10T15:45", null, "软件工程", false)),
            ),
        )
    }

    private class FakeGateway : TaskWriteGateway {
        var writes = 0
        override suspend fun snapshot() = TaskWriteSnapshot(
            tasks = listOf(
                com.coursekeeper.data.model.TaskRecord(
                    id = "task-1",
                    title = "交实验报告",
                    type = TaskType.LAB_REPORT,
                    dueAt = java.time.LocalDateTime.of(2026, 12, 10, 15, 45),
                    version = 3,
                ),
            ),
        )
        override suspend fun create(draft: TaskDraft, requestId: String): WriteReceipt {
            writes++
            return WriteReceipt("new-id", 1, true)
        }

        override suspend fun update(id: String, expectedVersion: Long, changes: TaskDraft, requestId: String): WriteReceipt {
            writes++
            return WriteReceipt(id, expectedVersion + 1, true)
        }

        override suspend fun setCompleted(id: String, completed: Boolean, expectedVersion: Long, requestId: String): WriteReceipt {
            writes++
            return WriteReceipt(id, expectedVersion + 1, true)
        }
    }

    private class Harness(vararg results: ModelAdapter.CompletionResult, limits: AgentLimits = AgentLimits()) {
        val state = MutableStateFlow(verifiedSnapshot())
        val requests = mutableListOf<AgentCompletionRequest>()
        private val queue = ArrayDeque(results.toList())
        val gateway = FakeGateway()
        val tools = TaskWriteTools(gateway)
        val gate = GatedTaskWriteConfirmationPort(tools)
        val runtime = AgentRuntime(
            client = AgentCompletion { request ->
                requests += request
                queue.removeFirstOrNull()
                    ?: error("没有为第 ${requests.size} 次模型调用准备返回值")
            },
            config = state,
            query = FakeQuery(),
            writeTools = tools,
            gate = gate,
            limits = limits,
        )

        /** 真实装配里由 E 的 invalidator 首次回调完成；测试显式同步一次闸门种子。 */
        suspend fun syncGate() = runtime.onConfigOrEnabledChanged(state.value.revision, state.value.enabled)
    }

    private fun answer(text: String) = ModelAdapter.CompletionResult.Success(
        ModelAdapter.Completion(text, emptyList(), TokenUsage(10, 5, 15)),
    )

    private fun toolCall(id: String, name: String, args: String) = ModelAdapter.CompletionResult.Success(
        ModelAdapter.Completion(null, listOf(ModelAdapter.ToolCallRequest(id, name, args)), null),
    )

    @Test
    fun toolResultIsFedBackAndAnswerComesFromSecondRequest() = runTest {
        val h = Harness(
            toolCall("c1", AgentToolName.QUERY_TASKS, """{"status":"PENDING"}"""),
            answer("你有一条截止 12/10 的实验报告。"),
        )
        h.syncGate()

        h.runtime.send("我这周还有什么作业")

        assertEquals(2, h.requests.size)
        val second = h.requests[1].messages
        val assistant = second[second.size - 2]
        val tool = second.last()
        assertEquals("assistant", assistant.role)
        assertEquals(listOf("c1"), assistant.toolCalls.map { it.id })
        assertEquals("tool", tool.role)
        assertEquals("c1", tool.toolCallId)
        assertTrue(tool.content.contains("task-1"))

        val state = h.runtime.state.value
        assertEquals(AgentRunPhase.IDLE, state.phase)
        assertEquals(2, state.modelRequestCountInRun)
        assertEquals(1, state.toolRoundCountInRun)
        assertTrue(state.messages.last().content.contains("实验报告"))
        assertFalse("状态摘要不能带出凭证", state.toString().contains("token"))
    }

    @Test
    fun missingParameterIsReportedToModelAndNoPreviewIsIssued() = runTest {
        val h = Harness(
            toolCall("c1", AgentToolName.UPDATE_TASK, """{"id":"task-1","expectedVersion":3,"title":"x","type":"HOMEWORK"}"""),
            answer("参数不完整，已停止修改。"),
        )
        h.syncGate()

        h.runtime.send("把那条作业的截止改掉")

        val state = h.runtime.state.value
        assertNull(state.pendingConfirmation)
        assertEquals(0, h.gateway.writes)
        val toolMessage = h.requests[1].messages.last()
        assertEquals("tool", toolMessage.role)
        assertTrue(toolMessage.content.contains("missing_parameter"))
    }

    @Test
    fun writeToolOnlyIssuesPreviewAndRealWriteHappensAfterConfirm() = runTest {
        val h = Harness(
            toolCall("c1", AgentToolName.COMPLETE_TASK, """{"id":"task-1","completed":true,"expectedVersion":3}"""),
        )
        h.syncGate()

        h.runtime.send("把交实验报告标记完成")

        val previewState = h.runtime.state.value
        assertEquals(AgentRunPhase.AWAITING_CONFIRMATION, previewState.phase)
        val handle = previewState.pendingConfirmation!!
        assertEquals(0, h.gateway.writes)
        assertFalse(handle.toString().contains(handle.rawPreviewForConfirm().token))

        val outcome = h.gate.confirm(handle)
        assertTrue(outcome is TaskConfirmOutcome.Committed)
        assertEquals(1, h.gateway.writes)

        h.runtime.reportConfirmationOutcome(handle.binding, "已标记完成", true)
        assertEquals(AgentRunPhase.IDLE, h.runtime.state.value.phase)
        assertNull(h.runtime.state.value.pendingConfirmation)
    }

    @Test
    fun stalePreviewIsAbortedAfterConfigChange() = runTest {
        val h = Harness(
            toolCall("c1", AgentToolName.COMPLETE_TASK, """{"id":"task-1","completed":true,"expectedVersion":3}"""),
        )
        h.syncGate()
        h.runtime.send("完成它")
        val handle = h.runtime.state.value.pendingConfirmation!!
        val before = h.runtime.state.value.sessionId

        h.state.value = verifiedSnapshot(revision = 2)
        h.runtime.onConfigOrEnabledChanged(2, true)

        assertNotEquals(before, h.runtime.state.value.sessionId)
        assertTrue(h.gate.confirm(handle) is TaskConfirmOutcome.AbortedBeforeCommit)
        assertEquals(0, h.gateway.writes)
    }

    @Test
    fun moreThanTwoToolCallsInOneRoundFails() = runTest {
        val calls = listOf(
            ModelAdapter.ToolCallRequest("c1", AgentToolName.QUERY_TASKS, "{}"),
            ModelAdapter.ToolCallRequest("c2", AgentToolName.QUERY_COURSES, "{}"),
            ModelAdapter.ToolCallRequest("c3", AgentToolName.QUERY_TASKS, "{}"),
        )
        val h = Harness(ModelAdapter.CompletionResult.Success(ModelAdapter.Completion(null, calls, null)))
        h.syncGate()

        h.runtime.send("查很多东西")

        val state = h.runtime.state.value
        assertEquals(AgentRunPhase.FAILED, state.phase)
        assertTrue(state.lastError!!.contains("上限"))
        assertEquals(1, h.requests.size)
    }

    @Test
    fun modelRequestBudgetStopsRunAtFive() = runTest {
        val results = Array(6) { toolCall("c$it", AgentToolName.QUERY_TASKS, """{"status":"ALL"}""") }
        val h = Harness(*results)
        h.syncGate()

        h.runtime.send("一直查")

        val state = h.runtime.state.value
        assertEquals(AgentRunPhase.FAILED, state.phase)
        assertTrue(state.lastError!!.contains("上限"))
        assertEquals(5, h.requests.size)
    }

    @Test
    fun cancelMarksCancelledAndKeepsNoBusyPhase() = runTest {
        val tools = TaskWriteTools(FakeGateway())
        val gate = GatedTaskWriteConfirmationPort(tools)
        val config = MutableStateFlow(verifiedSnapshot())
        val runtime = AgentRuntime(
            client = AgentCompletion { kotlinx.coroutines.awaitCancellation() },
            config = config,
            query = FakeQuery(),
            writeTools = tools,
            gate = gate,
        )
        runtime.onConfigOrEnabledChanged(config.value.revision, true)
        val started = CompletableDeferred<Unit>()
        val job = launch {
            started.complete(Unit)
            runtime.send("会卡住的问题")
        }
        started.await()
        while (runtime.state.value.phase != AgentRunPhase.WAITING_MODEL) yield()
        job.cancel()
        job.join()

        assertEquals(AgentRunPhase.CANCELLED, runtime.state.value.phase)
        assertNull(runtime.state.value.activeRunId)
    }

    @Test
    fun startNewSessionClearsMessagesAndRotatesSessionId() = runTest {
        val h = Harness(answer("好的。"))
        h.syncGate()
        h.runtime.send("你好")
        val before = h.runtime.state.value
        assertTrue(before.messages.isNotEmpty())

        h.runtime.startNewSession("user")

        val after = h.runtime.state.value
        assertNotEquals(before.sessionId, after.sessionId)
        assertTrue(after.messages.isEmpty())
        assertEquals(AgentRunPhase.IDLE, after.phase)
    }

    @Test
    fun firstRequestCarriesEachPromptExactlyOnce() = runTest {
        val h = Harness(answer("好的。"))
        h.syncGate()

        h.runtime.send("你好")

        val messages = h.requests.single().messages
        assertEquals(1, messages.count { it.role == "user" && it.content == "你好" })
        assertEquals("user", messages.last().role)
    }

    @Test
    fun truncationSetsStatusHintAndKeepsLatestPrompt() = runTest {
        val h = Harness(answer("第一轮"), answer("第二轮"), limits = AgentLimits(maxContextMessages = 2))
        h.syncGate()

        h.runtime.send("第一个问题")
        assertNull(h.runtime.state.value.statusHint)

        h.runtime.send("第二个问题")

        val hint = h.runtime.state.value.statusHint
        assertTrue("截断时必须给出可解释提示", hint != null && hint.contains("省略"))
        val last = h.requests.last().messages
        assertEquals("user", last.last().role)
        assertEquals("第二个问题", last.last().content)
    }

    @Test
    fun cancelledRunDoesNotBlockNextSend() = runTest {
        var calls = 0
        val tools = TaskWriteTools(FakeGateway())
        val gate = GatedTaskWriteConfirmationPort(tools)
        val config = MutableStateFlow(verifiedSnapshot())
        val runtime = AgentRuntime(
            client = AgentCompletion {
                calls++
                if (calls == 1) kotlinx.coroutines.awaitCancellation() else answer("第二轮正常")
            },
            config = config,
            query = FakeQuery(),
            writeTools = tools,
            gate = gate,
        )
        runtime.onConfigOrEnabledChanged(config.value.revision, true)

        val job = launch { runtime.send("会取消的问题") }
        while (runtime.state.value.phase != AgentRunPhase.WAITING_MODEL) yield()
        job.cancel()
        job.join()
        assertEquals(AgentRunPhase.CANCELLED, runtime.state.value.phase)

        // 取消后 activeJob 必须已清空，否则这里会被“上一条消息仍在处理中”拦下。
        runtime.send("再问一次")
        assertEquals(AgentRunPhase.IDLE, runtime.state.value.phase)
        assertTrue(runtime.state.value.messages.last().content.contains("第二轮正常"))
    }
}

private fun verifiedSnapshot(revision: Long = 1L) = AiConfigSnapshot(
    revision = revision,
    enabled = true,
    baseUrl = "https://model.example/v1",
    normalizedEndpoint = "https://model.example/v1/chat/completions",
    targetHost = "model.example",
    modelName = "test-model",
    saveMode = ApiKeySaveMode.SESSION_ONLY,
    credentialStatus = CredentialStatus.SESSION_ONLY,
    consentedEndpoint = "https://model.example/v1/chat/completions",
    lastVerifiedConnectionRevision = revision,
    lastVerifiedToolsRevision = revision,
)
