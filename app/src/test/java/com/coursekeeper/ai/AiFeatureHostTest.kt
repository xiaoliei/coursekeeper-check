package com.coursekeeper.ai

import com.coursekeeper.agent.TaskWriteError
import com.coursekeeper.agent.TaskWriteResult
import com.coursekeeper.demo.ai.DemoAiBundle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AiFeatureHostTest : AiViewModelTestBase() {
    private val hosts = mutableListOf<AiFeatureHost>()
    private fun host(factory: () -> AiFeatureRuntime) = AiFeatureHost(true, factory).also { hosts += it }
    @After fun closeHosts() { hosts.forEach { it.close() } }

    @Test fun `construction does not create runtime and starts disabled`() {
        var calls = 0
        val host = host { calls++; error("启动期不应创建 AI 运行时") }
        assertEquals(0, calls)
        assertFalse(host.aiEnabled.value)
        host.close()
        assertEquals(0, calls)
    }

    @Test fun `quick disable before opening AI never invokes factory`() {
        var calls = 0
        val host = host { calls++; error("快捷关闭不应初始化 AI") }
        repeat(3) { host.quickDisableAi() }
        assertEquals(0, calls)
        assertFalse(host.aiEnabled.value)
    }

    @Test fun `opening more than once reuses the same runtime`() = runTest(dispatcher) {
        var calls = 0
        val host = host { calls++; AiFeatureRuntime.fromDemoBundle() }
        val first = host.ensureRuntime()
        repeat(3) { assertSame(first, host.ensureRuntime()) }
        runCurrent()
        assertEquals(1, calls)
        assertFalse(host.aiEnabled.value)
    }

    @Test fun `quick disable updates shell revokes preview and rejects further messages`() = runTest(dispatcher) {
        lateinit var bundle: DemoAiBundle
        val host = host { bundle = DemoAiBundle(); AiFeatureRuntime.fromDemoBundle(bundle) }
        val runtime = host.ensureRuntime()
        val settings = runtime.settingsViewModel
        settings.setBaseUrl("https://api.example.com/v1")
        settings.setModelName("demo")
        settings.saveConfig(); runCurrent()
        settings.onKeyDraftChanged("sk-demo-private-ABCD")
        settings.saveKey(); runCurrent()
        settings.requestProbe(AiProbeKind.CONNECTION)
        settings.confirmConsentAndContinue(); runCurrent()
        settings.requestProbe(AiProbeKind.TOOL_CALLING); runCurrent()
        settings.setEnabled(true); runCurrent()
        assertTrue(host.aiEnabled.value)
        assertTrue(runtime.configPort.config.value.isCurrentRevisionVerifiedForAgent)

        runtime.chatViewModel.send("新建任务"); runCurrent()
        val pending = runtime.sessionPort.state.value.pendingConfirmation!!
        assertTrue(runtime.chatViewModel.uiState.value.confirmation is TaskWriteConfirmationUiState.AwaitingUser)
        host.quickDisableAi(); runCurrent()
        assertFalse(host.aiEnabled.value)
        assertFalse(runtime.sessionPort.state.value.enabled)
        assertNull(runtime.sessionPort.state.value.pendingConfirmation)
        assertFalse(runtime.chatViewModel.uiState.value.confirmation is TaskWriteConfirmationUiState.AwaitingUser)
        assertTrue(runtime.confirmationPort.confirm(pending) is TaskConfirmOutcome.AbortedBeforeCommit)
        assertEquals(TaskWriteError.TOKEN_MISMATCH,
            (bundle.taskWriteTools.confirm(pending.rawPreviewForConfirm().token) as TaskWriteResult.Failure).failure.error)
        val before = runtime.sessionPort.state.value
        assertNull(runtime.chatViewModel.send("再次新建任务")); runCurrent()
        assertEquals(before, runtime.sessionPort.state.value)
        assertNotNull(runtime.chatViewModel.uiState.value.error)
        assertEquals(2, bundle.taskGateway.snapshot().tasks.size)
    }

    @Test fun `close wipes private drafts and releases viewmodel collectors`() = runTest(dispatcher) {
        val bundle = DemoAiBundle()
        val host = host { AiFeatureRuntime.fromDemoBundle(bundle) }
        val runtime = host.ensureRuntime()
        runCurrent()
        runtime.settingsViewModel.onKeyDraftChanged("sk-sensitive-unsaved")
        assertTrue(runtime.settingsViewModel.uiState.value.hasKeyDraft)
        host.close(); host.close(); runCurrent()
        assertEquals("", runtime.settingsViewModel.currentKeyDraftForField())
        assertFalse(runtime.settingsViewModel.uiState.value.hasKeyDraft)
        assertFalse(host.aiEnabled.value)
        val oldRevision = runtime.settingsViewModel.uiState.value.config.revision
        bundle.configPort.saveConfig(AiConfigDraft(AiProtocol.OPENAI_COMPATIBLE_CHAT_COMPLETIONS,
            "https://api.example.com/v1", "demo", ApiKeySaveMode.SESSION_ONLY)).getOrThrow()
        runCurrent()
        assertTrue(bundle.configPort.config.value.revision > oldRevision)
        assertEquals(oldRevision, runtime.settingsViewModel.uiState.value.config.revision)
    }
}
