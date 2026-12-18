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
import com.coursekeeper.data.model.*
import com.coursekeeper.agent.query.AgentQueryTools
import java.time.LocalDate
import org.json.JSONObject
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

    @Test
    fun systemPromptRequiresPlainTextAndReadableCandidates() = runTest {
        val h = Harness(answer("好的。"))
        h.syncGate()
        h.runtime.send("你好")

        val prompt = h.requests.single().messages.first()
        assertEquals("system", prompt.role)
        assertTrue(prompt.content.contains("Markdown"))
        assertTrue(prompt.content.contains("表格"))
        assertTrue(prompt.content.contains("纯文本"))
        assertTrue(prompt.content.contains("确认"))
        assertTrue(prompt.content.contains("编号列表"))
        assertTrue(prompt.content.contains("标题｜截止｜课程"))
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

    internal class FakeGateway : TaskWriteGateway {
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

    private class Harness(vararg results: ModelAdapter.CompletionResult, limits: AgentLimits = AgentLimits(), query: AgentQueryPort = FakeQuery()) {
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
            query = query,
            writeTools = tools,
            gate = gate,
            limits = limits,
        )

        /** 真实装配里由 E 的 invalidator 首次回调完成；测试显式同步一次闸门种子。 */
        suspend fun syncGate() = runtime.onConfigOrEnabledChanged(state.value.revision, state.value.enabled)
    }

    @Test
    fun realQueriesExposeOnlyWhitelistedToolFields() = runTest {
        val day = LocalDate.of(2026, 9, 7)
        val snapshot = DataSnapshot(
            semesters = listOf(SemesterRecord("term", "秋季", day, 16)),
            courses = listOf(CourseRecord("c", "示例课", "term", "教师", externalId = "hidden-account")),
            schedules = listOf(ScheduleRecord("s", "c", 1, 1, 2, 7L, location = "A1")),
            tasks = listOf(TaskRecord("t", "练习", TaskType.HOMEWORK, day.atTime(23, 59, 59),
                courseId = "c", version = 9, schoolSubmission = "<html>private</html>", sourceCourseId = "hidden-id")),
        )
        val h = Harness(
            toolCall("a", AgentToolName.QUERY_COURSES, """{"week":1,"keyword":"示例"}"""),
            toolCall("b", AgentToolName.QUERY_TASKS, """{"dueFrom":"2026-09-07","dueTo":"2026-09-07","keyword":"练"}"""),
            answer("已查询"),
            query = AgentQueryTools({ snapshot }, { day }),
        )
        h.syncGate()
        h.runtime.send("列出本周示例课和今天的练习")
        assertEquals(3, h.requests.size)
        val payloads = h.requests.last().messages.filter { it.role == "tool" }.map { it.content }
        assertEquals(2, payloads.size)
        assertFalse(payloads.any { "hidden-" in it || "<html>" in it || "private" in it })
        fun JSONObject.checkKeys(vararg names: String) = assertEquals(names.toSet(), keys().asSequence().toSet())
        val courses = JSONObject(payloads.first())
        courses.checkKeys("semesterConfigured", "semesterStartDate", "currentWeek", "courses")
        val course = courses.getJSONArray("courses").getJSONObject(0)
        course.checkKeys("courseId", "title", "teacher", "schedules")
        val slot = course.getJSONArray("schedules").getJSONObject(0)
        slot.checkKeys("scheduleId", "dayOfWeek", "startPeriod", "endPeriod", "location", "weeksMask", "weeksText")
        assertEquals("7", slot.get("weeksMask"))
        assertEquals("1-3", slot.getString("weeksText"))
        val tasks = JSONObject(payloads.last())
        tasks.checkKeys("tasks")
        val task = tasks.getJSONArray("tasks").getJSONObject(0)
        task.checkKeys("id", "version", "title", "type", "dueAt", "courseId", "courseName", "completed")
        assertEquals("t", task.getString("id"))
        assertEquals(9L, task.getLong("version"))
        assertEquals("2026-09-07T23:59", task.getString("dueAt"))
    }

    @Test
    fun missingSemesterStopsAtQuestionAndNewSessionClearsIt() = runTest {
        val h = Harness(
            toolCall("q", AgentToolName.QUERY_COURSES, """{"week":1}"""),
            toolCall("w", AgentToolName.COMPLETE_TASK, """{"id":"task-1","completed":true,"expectedVersion":3}"""),
            query = AgentQueryTools({ DataSnapshot() }),
        )
        h.syncGate()
        h.runtime.send("第一周有什么课")
        assertEquals(AgentRunPhase.CLARIFYING, h.runtime.state.value.phase)
        assertEquals(1, h.requests.size)
        assertTrue(h.runtime.state.value.messages.last().content.contains("学期"))
        h.runtime.startNewSession(null)
        h.runtime.send("完成任务")
        assertEquals(AgentRunPhase.AWAITING_CONFIRMATION, h.runtime.state.value.phase)
        assertEquals(0, h.gateway.writes)
    }

    @Test
    fun invalidCalendarArgumentsReturnToolErrorsWithoutPreview() = runTest {
        for (args in listOf("""{"date":"2026-02-30"}""", """{"week":0}""")) {
            val h = Harness(toolCall("q", AgentToolName.QUERY_COURSES, args), answer("请检查日期或周次"))
            h.syncGate()
            h.runtime.send("查询课程")
            val reply = h.requests[1].messages.last()
            assertEquals("tool", reply.role)
            assertTrue(JSONObject(reply.content).has("error"))
            assertNull(h.runtime.state.value.pendingConfirmation)
            assertEquals(0, h.gateway.writes)
        }
    }

    @Test
    fun courseClarificationResolvesWithDateAndReturnsToIdle() = runTest {
        val day = LocalDate.of(2026, 9, 7)
        val snapshot = DataSnapshot(
            semesters = listOf(SemesterRecord("term", "秋季", day, 16)),
            courses = listOf(CourseRecord("a", "数学", "term", "甲"), CourseRecord("b", "数学", "term", "乙")),
            schedules = listOf(ScheduleRecord("s1", "a", 1, 1, 2, 1L), ScheduleRecord("s2", "b", 2, 1, 2, 1L)),
        )
        val h = Harness(
            toolCall("q", AgentToolName.QUERY_COURSES, """{"keyword":"数学"}"""),
            toolCall("r", AgentToolName.QUERY_COURSES, """{"keyword":"数学","date":"2026-09-07"}"""),
            answer("周一是甲老师的数学课"),
            query = AgentQueryTools({ snapshot }, { day }),
        )
        h.syncGate()
        h.runtime.send("数学是谁教的")
        assertEquals(AgentRunPhase.CLARIFYING, h.runtime.state.value.phase)
        assertEquals(1, h.requests.size)
        h.runtime.send("9月7日那门")
        val rows = JSONObject(h.requests.last().messages.last().content).getJSONArray("courses")
        assertEquals(1, rows.length())
        assertEquals("a", rows.getJSONObject(0).getString("courseId"))
        assertEquals(AgentRunPhase.IDLE, h.runtime.state.value.phase)
        assertEquals(0, h.gateway.writes)
    }

    @Test
    fun r11LateResponseCannotCrossConfigurationBoundary() = runTest {
        val config = MutableStateFlow(verifiedSnapshot())
        val gateway = FakeGateway()
        val tools = TaskWriteTools(gateway)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val runtime = AgentRuntime(
            client = AgentCompletion { request ->
                if (request.configRevision == 1L) {
                    started.complete(Unit)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { release.await() }
                    answer("旧响应")
                } else {
                    assertFalse(request.messages.any { it.content.contains("旧问题") })
                    answer("新响应")
                }
            },
            config = config, query = FakeQuery(), writeTools = tools, gate = GatedTaskWriteConfirmationPort(tools),
        )
        val old = launch { runtime.send("旧问题") }
        started.await()
        val session = runtime.state.value.sessionId
        config.value = verifiedSnapshot(2)
        runtime.onConfigOrEnabledChanged(2, true)
        assertNotEquals(session, runtime.state.value.sessionId)
        runtime.send("新问题")
        release.complete(Unit)
        old.join()
        assertEquals(listOf("新问题", "新响应"), runtime.state.value.messages.map { it.content })
        assertNull(runtime.state.value.pendingConfirmation)
        assertEquals(0, gateway.writes)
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
    fun onlyRetryableModelFailuresOfferRetry() = runTest {
        val h = Harness(
            ModelAdapter.CompletionResult.Failure(
                AiProbeErrorCode.NETWORK_OR_TIMEOUT, "连接模型服务超时，请检查网络后重试", retryable = true,
            ),
            ModelAdapter.CompletionResult.Failure(
                AiProbeErrorCode.QUOTA_EXCEEDED, "服务账户额度不足，请前往服务商处理", retryable = false,
            ),
        )
        h.syncGate()

        h.runtime.send("第一条")
        assertTrue(h.runtime.state.value.messages.last().canRetry)

        h.runtime.send("第二条")
        assertFalse(h.runtime.state.value.messages.last().canRetry)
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

class ClarificationRoomTest : com.coursekeeper.data.DataTestBase() {
    @Test
    fun duplicateThenDateThenConfirmChangesOnlyChosenTask() = runTest {
        val day = LocalDate.of(2026, 12, 16)
        val first = repository.createTask(draft("报告").copy(dueAt = day.atTime(12, 0)))
        val other = repository.createTask(draft("报告").copy(dueAt = day.plusDays(1).atTime(18, 0)))
        val query = AgentQueryTools({ repository.snapshot() }, { day })
        val tools = TaskWriteTools(com.coursekeeper.agent.RepositoryTaskWriteGateway(repository))
        val gate = GatedTaskWriteConfirmationPort(tools)
        val config = MutableStateFlow(verifiedSnapshot())
        fun call(name: String, args: String) = ModelAdapter.ToolCallRequest("call-" + name, name, args)
        fun complete(id: String, version: Long) = call(AgentToolName.COMPLETE_TASK,
            JSONObject().put("id", id).put("expectedVersion", version).put("completed", true).toString())
        val byDate = call(AgentToolName.QUERY_TASKS,
            """{"keyword":"报告","dueFrom":"2026-12-16","dueTo":"2026-12-16"}""")
        var step = 0
        val runtime = AgentRuntime(
            client = AgentCompletion { request ->
                val calls = when (++step) {
                    1 -> listOf(complete(other.id, other.version),
                        call(AgentToolName.QUERY_TASKS, """{"keyword":"报告"}"""))
                    2 -> listOf(complete(first.id, first.version))
                    3, 5 -> listOf(byDate)
                    4 -> listOf(complete(other.id, other.version))
                    6 -> {
                        val rows = JSONObject(request.messages.last().content).getJSONArray("tasks")
                        assertEquals(1, rows.length())
                        val row = rows.getJSONObject(0)
                        listOf(complete(row.getString("id"), row.getLong("version")))
                    }
                    else -> error("unexpected model request")
                }
                ModelAdapter.CompletionResult.Success(ModelAdapter.Completion(null, calls, null))
            },
            config = config, query = query, writeTools = tools, gate = gate,
        )
        runtime.onConfigOrEnabledChanged(config.value.revision, true)
        val before = repository.snapshot().tasks.associateBy { it.id }
        for (prompt in listOf("完成报告", "继续", "16日截止的报告")) {
            runtime.send(prompt)
            assertEquals(AgentRunPhase.CLARIFYING, runtime.state.value.phase)
            assertNull(runtime.state.value.pendingConfirmation)
            assertEquals(before, repository.snapshot().tasks.associateBy { it.id })
            val question = runtime.state.value.messages.last().content
            assertTrue(question.contains("1. 报告｜截止 2026-12-16 12:00｜未关联课程"))
            assertTrue(question.contains("2. 报告｜截止 2026-12-17 18:00｜未关联课程"))
            assertFalse("候选列表不得把内部任务 id 展示给用户", question.contains(first.id) || question.contains(other.id))
        }
        runtime.send("只完成12月16日的报告")
        assertEquals(AgentRunPhase.AWAITING_CONFIRMATION, runtime.state.value.phase)
        assertEquals(before, repository.snapshot().tasks.associateBy { it.id })
        val handle = requireNotNull(runtime.state.value.pendingConfirmation)
        assertTrue(gate.confirm(handle) is TaskConfirmOutcome.Committed)
        runtime.reportConfirmationOutcome(handle.binding, "已完成", true)
        assertEquals(AgentRunPhase.IDLE, runtime.state.value.phase)
        val rows = query.queryTasks(QueryTasksParams(status = com.coursekeeper.agent.query.TaskStatusFilter.ALL))
            .data!!.tasks.associateBy { it.id }
        assertTrue(rows.getValue(first.id).completed)
        assertEquals(first.version + 1, rows.getValue(first.id).version)
        assertEquals(before[other.id], repository.getTask(other.id))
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
