package com.coursekeeper.ai

import com.coursekeeper.agent.*
import com.coursekeeper.data.TaskDraft
import com.coursekeeper.data.model.RecordSource
import com.coursekeeper.data.model.TaskType
import com.coursekeeper.demo.ai.DemoAiBundle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AgentChatViewModelTest : AiViewModelTestBase() {
    private class Session(private val delegate: AgentSessionPort) : AgentSessionPort by delegate {
        var sends = 0
        val reports = mutableListOf<Pair<String, Boolean>>()
        val bindings = mutableListOf<TaskWriteBinding>()
        override suspend fun send(prompt: String) { sends++; delegate.send(prompt) }
        override suspend fun reportConfirmationOutcome(binding: TaskWriteBinding, outcomeSummary: String, committed: Boolean) {
            bindings += binding; reports += outcomeSummary to committed
            delegate.reportConfirmationOutcome(binding, outcomeSummary, committed)
        }
    }
    private class Confirmation(private val delegate: TaskWriteConfirmationPort) : TaskWriteConfirmationPort by delegate {
        var confirms = 0
        var revokes = 0
        override suspend fun confirm(handle: PendingConfirmationHandle): TaskConfirmOutcome { confirms++; return delegate.confirm(handle) }
        override suspend fun revoke(handle: PendingConfirmationHandle): Boolean { revokes++; return delegate.revoke(handle) }
    }
    private data class Fixture(val bundle: DemoAiBundle, val session: Session, val confirmation: Confirmation, val vm: AgentChatViewModel)
    private suspend fun fixture(enabled: Boolean = true): Fixture {
        val bundle = DemoAiBundle()
        if (enabled) {
            bundle.configPort.saveConfig(AiConfigDraft(AiProtocol.OPENAI_COMPATIBLE_CHAT_COMPLETIONS,
                "https://api.example.com/v1", "demo", ApiKeySaveMode.SESSION_ONLY)).getOrThrow()
            bundle.credentialPort.saveKey(SecretKeyInput("sk-demo-private-ABCD"), ApiKeySaveMode.SESSION_ONLY,
                bundle.configPort.config.value.revision).getOrThrow()
            val config = bundle.configPort.config.value
            bundle.configPort.recordConsent(config.normalizedEndpoint, config.revision).getOrThrow()
            bundle.probePort.testConnection(config.revision)
            bundle.probePort.testToolCalling(config.revision)
            bundle.configPort.setEnabled(true).getOrThrow()
        }
        val session = Session(bundle.sessionPort)
        val confirmation = Confirmation(bundle.confirmationPort)
        return Fixture(bundle, session, confirmation, keep(AgentChatViewModel(session, TaskWriteConfirmationController(confirmation))))
    }

    @Test fun `disabled agent rejects prompt without sending a request`() = runTest(dispatcher) {
        val (_, session, confirmation, vm) = fixture(false)
        assertNull(vm.send("新建作业")); runCurrent()
        assertEquals(0, session.sends)
        assertEquals(0, confirmation.confirms)
        assertNotNull(vm.uiState.value.error)
        assertTrue(session.state.value.messages.isEmpty())
    }

    @Test fun `queries and preview confirmation report a safe receipt to the session`() = runTest(dispatcher) {
        val (bundle, session, confirmation, vm) = fixture()
        val before = bundle.taskGateway.snapshot()
        vm.send("查看课程"); runCurrent()
        assertEquals("query_courses", session.state.value.messages.last().toolTraces.single().toolName)
        vm.send("查看待办"); runCurrent()
        assertEquals("query_tasks", session.state.value.messages.last().toolTraces.single().toolName)
        assertEquals(before, bundle.taskGateway.snapshot())
        vm.send("新建一条作业"); runCurrent()
        val pending = session.state.value.pendingConfirmation!!
        val token = pending.rawPreviewForConfirm().token
        assertEquals(TaskWriteTool.CREATE, pending.modelView.tool)
        assertEquals(before, bundle.taskGateway.snapshot())
        assertTrue(vm.uiState.value.confirmation is TaskWriteConfirmationUiState.AwaitingUser)
        assertFalse(session.state.value.toString().contains(token))
        assertFalse(vm.uiState.value.toString().contains(token))
        assertFalse(vm.uiState.value.toString().contains("新建一条作业"))
        vm.confirmPendingWrite(); runCurrent()
        assertEquals(1, confirmation.confirms)
        assertEquals(listOf(pending.binding), session.bindings)
        assertTrue(session.reports.single().second)
        assertTrue(session.reports.single().first.isNotBlank())
        assertFalse(session.reports.single().first.contains(token))
        assertNull(session.state.value.pendingConfirmation)
        assertEquals(AgentRunPhase.IDLE, session.state.value.phase)
        assertEquals(before.tasks.size + 1, bundle.taskGateway.snapshot().tasks.size)
        assertEquals(RecordSource.AGENT, bundle.taskGateway.snapshot().tasks.last().source)
        assertTrue(vm.uiState.value.confirmation is TaskWriteConfirmationUiState.Succeeded)
        vm.dismissConfirmationResult(); runCurrent()
        assertEquals(TaskWriteConfirmationUiState.Idle, vm.uiState.value.confirmation)
    }

    @Test fun `cancel revokes preview clears pending state and reports no commit`() = runTest(dispatcher) {
        val (bundle, session, confirmation, vm) = fixture()
        val before = bundle.taskGateway.snapshot()
        vm.send("清空截止时间"); runCurrent()
        val pending = session.state.value.pendingConfirmation!!
        assertNull(pending.modelView.changes.single { it.field == "dueAt" }.after)
        vm.cancelPendingWrite(); runCurrent()
        assertEquals(1, confirmation.revokes)
        assertEquals(0, confirmation.confirms)
        assertNull(session.state.value.pendingConfirmation)
        assertFalse(session.reports.single().second)
        assertFalse(session.reports.single().first.contains(pending.rawPreviewForConfirm().token))
        assertEquals(before, bundle.taskGateway.snapshot())
        assertEquals(TaskWriteError.TOKEN_MISMATCH,
            (bundle.taskWriteTools.confirm(pending.rawPreviewForConfirm().token) as TaskWriteResult.Failure).failure.error)
    }

    @Test fun `stop cancels a running demo request and invalidates a pending preview`() = runTest(dispatcher) {
        val (bundle, session, _, vm) = fixture()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val blockedPort = object : AgentSessionPort by session {
            override suspend fun send(prompt: String) {
                entered.complete(Unit); release.await(); session.send(prompt)
            }
        }
        val blockedVm = keep(AgentChatViewModel(blockedPort, TaskWriteConfirmationController(bundle.confirmationPort)))
        val running = blockedVm.send("新建在途作业")!!
        runCurrent()
        assertTrue(entered.isCompleted)
        blockedVm.stop(); runCurrent()
        assertTrue(running.isCancelled)
        release.complete(Unit); runCurrent()
        assertEquals(0, session.sends)
        assertNull(session.state.value.pendingConfirmation)
        vm.send("新建待确认作业"); runCurrent()
        val token = session.state.value.pendingConfirmation!!.rawPreviewForConfirm().token
        vm.stop(); runCurrent()
        assertEquals(AgentRunPhase.CANCELLED, session.state.value.phase)
        assertNull(session.state.value.pendingConfirmation)
        assertFalse(vm.uiState.value.confirmation is TaskWriteConfirmationUiState.AwaitingUser)
        assertEquals(TaskWriteError.TOKEN_MISMATCH, (bundle.taskWriteTools.confirm(token) as TaskWriteResult.Failure).failure.error)
        assertEquals(2, bundle.taskGateway.snapshot().tasks.size)
    }

    @Test fun `config change or disable cancels in flight demo work without publishing a preview`() = runTest(dispatcher) {
        for (disable in listOf(true, false)) {
            val (bundle, session, _, vm) = fixture()
            val before = bundle.taskGateway.snapshot()
            val running = launch(start = CoroutineStart.UNDISPATCHED) { session.send("添加在途任务") }
            assertEquals(AgentRunPhase.WAITING_MODEL, session.state.value.phase)
            if (disable) bundle.configPort.setEnabled(false).getOrThrow()
            else {
                val config = bundle.configPort.config.value
                bundle.configPort.saveConfig(AiConfigDraft(config.protocol, config.baseUrl, "new-model", config.saveMode)).getOrThrow()
            }
            runCurrent()
            assertTrue(running.isCancelled)
            assertNull(session.state.value.pendingConfirmation)
            assertFalse(vm.uiState.value.confirmation is TaskWriteConfirmationUiState.AwaitingUser)
            assertEquals(before, bundle.taskGateway.snapshot())
        }
    }

    @Test fun `late old session or revision handles never open confirmation`() = runTest(dispatcher) {
        val (bundle, session, _, _) = fixture()
        val original = session.state.value
        val preview = (bundle.taskWriteTools.previewCreate(TaskDraft("迟到预览", TaskType.HOMEWORK)) as TaskWritePreviewResult.Ready).preview
        val pending = PendingConfirmationHandle(preview, original.sessionId, original.configRevision)
        val incoming = MutableStateFlow(original)
        val port = object : AgentSessionPort by session { override val state = incoming }
        val controller = TaskWriteConfirmationController(bundle.confirmationPort)
        val vm = keep(AgentChatViewModel(port, controller))
        runCurrent()
        for (next in listOf(original.copy(enabled = false), original.copy(sessionId = "next"),
            original.copy(configRevision = original.configRevision + 1))) {
            incoming.value = next; runCurrent()
            incoming.value = next.copy(pendingConfirmation = pending); runCurrent()
            assertFalse(vm.uiState.value.confirmation is TaskWriteConfirmationUiState.AwaitingUser)
        }
    }

    @Test fun `rate limit and timeout can retry without changing tasks courses or config`() = runTest(dispatcher) {
        for ((prompt, code) in listOf("限流" to AiProbeErrorCode.RATE_LIMITED, "超时" to AiProbeErrorCode.NETWORK_OR_TIMEOUT)) {
            val (bundle, session, confirmation, vm) = fixture()
            val before = bundle.taskGateway.snapshot()
            val config = bundle.configPort.config.value
            vm.send(prompt); runCurrent()
            assertEquals(AgentRunPhase.FAILED, session.state.value.phase)
            assertEquals(code, session.state.value.messages.last().errorCode)
            assertTrue(session.state.value.messages.last().canRetry)
            assertNotNull(vm.retryLastPrompt()); runCurrent()
            assertEquals(2, session.sends)
            assertEquals(0, confirmation.confirms)
            assertNull(session.state.value.pendingConfirmation)
            assertEquals(before, bundle.taskGateway.snapshot())
            assertEquals(config, bundle.configPort.config.value)
            vm.startNewSession(); runCurrent()
            assertEquals(AgentRunPhase.IDLE, session.state.value.phase)
            assertTrue(session.state.value.messages.isEmpty())
        }
    }
}
