package com.coursekeeper.ai

import com.coursekeeper.agent.TaskWriteError
import com.coursekeeper.agent.TaskWriteResult
import com.coursekeeper.demo.ai.DemoAiBundle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AiFeatureHostTest : AiViewModelTestBase() {
    private val hosts = mutableListOf<AiFeatureHost>()
    private fun host(factory: () -> AiFeatureRuntime) = AiFeatureHost(true, factory).also { hosts += it }
    /** close 的吊销作业跑在测试调度器上，便于确定性断言。 */
    private fun hostOnTestDispatcher(factory: () -> AiFeatureRuntime) =
        AiFeatureHost(true, factory, dispatcher).also { hosts += it }
    @After fun closeHosts() { hosts.forEach { it.close() } }

    /** 把 demo 配置走到「已验证且启用」，后续发送才会产生确认预览。 */
    private fun TestScope.enableDemoRuntime(runtime: AiFeatureRuntime) {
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
    }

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

    /** R11（A01）：关闭宿主必须作废在途预览凭证，且不产生任何写入。 */
    @Test fun `close revokes pending preview tokens with zero writes`() = runTest(dispatcher) {
        val bundle = DemoAiBundle()
        val host = hostOnTestDispatcher { AiFeatureRuntime.fromDemoBundle(bundle) }
        val runtime = host.ensureRuntime()
        enableDemoRuntime(runtime)
        runtime.chatViewModel.send("新建任务"); runCurrent()
        val pending = runtime.sessionPort.state.value.pendingConfirmation!!

        host.close(); runCurrent()

        assertTrue(
            "关闭后闸门拒绝确认",
            runtime.confirmationPort.confirm(pending) is TaskConfirmOutcome.AbortedBeforeCommit,
        )
        assertEquals(
            "凭证已被吊销（绕过闸门也写不进去）",
            TaskWriteError.TOKEN_MISMATCH,
            (bundle.taskWriteTools.confirm(pending.rawPreviewForConfirm().token) as TaskWriteResult.Failure).failure.error,
        )
        assertEquals("close 后 0 写入", 2, bundle.taskGateway.snapshot().tasks.size)
    }

    /** R11（A01）：已提交的回执不受 close 影响（凭证表与回执是两套状态）。 */
    @Test fun `close keeps a committed receipt and its stored task`() = runTest(dispatcher) {
        val bundle = DemoAiBundle()
        val host = hostOnTestDispatcher { AiFeatureRuntime.fromDemoBundle(bundle) }
        val runtime = host.ensureRuntime()
        enableDemoRuntime(runtime)

        runtime.chatViewModel.send("新建任务"); runCurrent()
        runtime.chatViewModel.confirmPendingWrite(); runCurrent()
        assertTrue(runtime.chatViewModel.uiState.value.confirmation is TaskWriteConfirmationUiState.Succeeded)
        assertEquals(3, bundle.taskGateway.snapshot().tasks.size)

        host.close(); runCurrent()

        assertTrue(
            "已提交回执保留",
            runtime.chatViewModel.uiState.value.confirmation is TaskWriteConfirmationUiState.Succeeded,
        )
        assertEquals("已写入的任务不受 close 影响", 3, bundle.taskGateway.snapshot().tasks.size)
    }

    /**
     * P2（A 复核）：close 的吊销作业抛异常不能崩应用——关闭路径的清理失败不该反向崩溃；
     * 闸门随宿主关闭，未吊销的凭证 5 分钟内自然过期。
     */
    @Test fun `close survives a throwing invalidation`() = runTest(dispatcher) {
        val bundle = DemoAiBundle()
        val throwingPort = object : TaskWriteConfirmationPort {
            override suspend fun confirm(handle: PendingConfirmationHandle) = bundle.confirmationPort.confirm(handle)
            override suspend fun revoke(handle: PendingConfirmationHandle) = bundle.confirmationPort.revoke(handle)
            override suspend fun invalidateAll(newEnabled: Boolean, newSessionId: String, newConfigRevision: Long) {
                throw IllegalStateException("模拟关闭清理失败")
            }
        }
        val host = hostOnTestDispatcher {
            AiFeatureRuntime.fromPorts(
                configPort = bundle.configPort,
                credentialPort = bundle.credentialPort,
                probePort = bundle.probePort,
                sessionPort = bundle.sessionPort,
                confirmationPort = throwingPort,
            )
        }
        val runtime = host.ensureRuntime()
        enableDemoRuntime(runtime)
        assertTrue(host.aiEnabled.value)
        runtime.chatViewModel.send("新建任务"); runCurrent()

        host.close(); runCurrent() // 异常被吞掉即通过；逃逸会由测试调度器判失败

        assertFalse("关闭后开关归零", host.aiEnabled.value)
        assertEquals("关闭路径不产生写入", 2, bundle.taskGateway.snapshot().tasks.size)
        host.close() // 幂等，不重复清理
    }
}
