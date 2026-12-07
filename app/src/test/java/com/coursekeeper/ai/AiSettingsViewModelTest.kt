package com.coursekeeper.ai

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import com.coursekeeper.demo.ai.DemoAiBundle
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test

/** Main 调度器与 ViewModel 生命周期均由测试持有，不留下常驻收集协程。 */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class AiViewModelTestBase {
    protected val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private var nextId = 0
    @Before fun installMain() { Dispatchers.setMain(dispatcher) }
    @After fun releaseMain() { store.clear(); Dispatchers.resetMain() }
    protected fun <T : ViewModel> keep(model: T): T = model.also { store.put("vm-${nextId++}", it) }
}

@OptIn(ExperimentalCoroutinesApi::class)
class AiSettingsViewModelTest : AiViewModelTestBase() {
    private class Probes(private val delegate: AiProbePort) : AiProbePort {
        var connections = 0
        var tools = 0
        override suspend fun testConnection(configRevision: Long): AiProbeResult {
            connections++; return delegate.testConnection(configRevision)
        }
        override suspend fun testToolCalling(configRevision: Long): AiProbeResult {
            tools++; return delegate.testToolCalling(configRevision)
        }
    }
    private data class Fixture(val bundle: DemoAiBundle, val vm: AiSettingsViewModel, val probes: Probes)
    private fun TestScope.fixture(model: String = "demo"): Fixture {
        val bundle = DemoAiBundle()
        val probes = Probes(bundle.probePort)
        val vm = keep(AiSettingsViewModel(bundle.configPort, bundle.credentialPort, probes))
        vm.setBaseUrl("https://api.example.com/v1")
        vm.setModelName(model)
        vm.saveConfig(); runCurrent()
        vm.onKeyDraftChanged("sk-private-ABCD")
        vm.saveKey(); runCurrent()
        return Fixture(bundle, vm, probes)
    }
    private fun TestScope.verifyBoth(vm: AiSettingsViewModel) {
        vm.requestProbe(AiProbeKind.CONNECTION)
        vm.confirmConsentAndContinue(); runCurrent()
        vm.requestProbe(AiProbeKind.TOOL_CALLING); runCurrent()
    }

    @Test fun `saving and declining consent send zero probe requests`() = runTest(dispatcher) {
        val (_, vm, probes) = fixture()
        assertEquals(0, probes.connections + probes.tools)
        vm.requestProbe(AiProbeKind.TOOL_CALLING); runCurrent()
        assertEquals(AiProbeKind.TOOL_CALLING, vm.uiState.value.pendingProbeAfterConsent)
        assertEquals(0, probes.connections + probes.tools)
        vm.dismissConsent(); runCurrent()
        assertNull(vm.uiState.value.pendingProbeAfterConsent)
        assertFalse(vm.uiState.value.config.hasConsentedCurrentEndpoint)
        assertEquals(0, probes.connections + probes.tools)
        vm.requestProbe(AiProbeKind.TOOL_CALLING)
        vm.confirmConsentAndContinue(); runCurrent()
        assertEquals(0, probes.connections)
        assertEquals(1, probes.tools)
        assertTrue(vm.uiState.value.toolProbe is ProbeSlotState.Passed)
    }

    @Test fun `connection alone cannot enable agent but both probes can`() = runTest(dispatcher) {
        val (bundle, vm, _) = fixture()
        vm.requestProbe(AiProbeKind.CONNECTION)
        vm.confirmConsentAndContinue(); runCurrent()
        assertTrue(vm.uiState.value.connectionProbe is ProbeSlotState.Passed)
        vm.setEnabled(true); runCurrent()
        assertFalse(bundle.configPort.config.value.enabled)
        vm.requestProbe(AiProbeKind.TOOL_CALLING); runCurrent()
        vm.setEnabled(true); runCurrent()
        assertTrue(bundle.configPort.config.value.enabled)
    }

    @Test fun `model without tool support cannot enable agent`() = runTest(dispatcher) {
        val (bundle, vm, _) = fixture("demo-no-tools")
        verifyBoth(vm)
        assertTrue(vm.uiState.value.connectionProbe is ProbeSlotState.Passed)
        assertEquals(AiProbeErrorCode.TOOL_CALL_UNSUPPORTED,
            (vm.uiState.value.toolProbe as ProbeSlotState.Failed).result.code)
        vm.setEnabled(true); runCurrent()
        assertFalse(bundle.configPort.config.value.enabled)
    }

    @Test fun `host and path changes discard credentials consent and verification`() = runTest(dispatcher) {
        for (url in listOf("https://other.example.com/v1", "https://api.example.com/v2")) {
            val (bundle, vm, _) = fixture()
            verifyBoth(vm); vm.setEnabled(true); runCurrent()
            val old = bundle.configPort.config.value
            assertTrue(old.enabled)
            vm.onKeyDraftChanged("another-private-key")
            vm.setBaseUrl(url)
            assertEquals("", vm.currentKeyDraftForField())
            vm.saveConfig(); runCurrent()
            val current = bundle.configPort.config.value
            assertTrue(current.revision > old.revision)
            assertFalse(current.enabled)
            assertFalse(current.hasUsableCredential)
            assertNull(current.consentedEndpoint)
            assertNull(current.lastVerifiedConnectionRevision)
            assertNull(current.lastVerifiedToolsRevision)
            assertNull(current.maskedKeyHint)
            assertEquals(ProbeSlotState.Idle, vm.uiState.value.connectionProbe)
            assertEquals(ProbeSlotState.Idle, vm.uiState.value.toolProbe)
            assertEquals(AiProbeErrorCode.STALE_CONFIG,
                (bundle.probePort.testConnection(old.revision) as AiProbeResult.Failed).code)
        }
    }

    @Test fun `save mode migrates existing key in both directions`() = runTest(dispatcher) {
        val (bundle, vm, _) = fixture()
        val hint = bundle.configPort.config.value.maskedKeyHint
        for ((mode, status) in listOf(
            ApiKeySaveMode.ENCRYPTED_PERSISTENT to CredentialStatus.ENCRYPTED_SAVED,
            ApiKeySaveMode.SESSION_ONLY to CredentialStatus.SESSION_ONLY,
        )) {
            val oldRevision = bundle.configPort.config.value.revision
            vm.setSaveMode(mode); vm.saveConfig(); runCurrent()
            val current = bundle.configPort.config.value
            assertEquals(mode, current.saveMode)
            assertEquals(status, current.credentialStatus)
            assertEquals(hint, current.maskedKeyHint)
            assertTrue(current.revision > oldRevision)
            verifyBoth(vm)
            assertTrue(bundle.configPort.config.value.isCurrentRevisionVerifiedForAgent)
        }
    }

    @Test fun `secret is wiped even on revision conflict and never printed`() = runTest(dispatcher) {
        val (bundle, vm, _) = fixture()
        val raw = "sk-do-not-log-this-XYZ1"
        val secret = SecretKeyInput(raw)
        assertFalse(secret.toString().contains(raw))
        assertTrue(bundle.credentialPort.saveKey(secret, ApiKeySaveMode.SESSION_ONLY, -1).isFailure)
        assertTrue(secret.isBlank())
        assertEquals("", secret.peekForAuth())
        secret.wipe()
        val revision = vm.uiState.value.keyDraftRevision
        vm.onKeyDraftChanged(raw)
        assertTrue(vm.uiState.value.keyDraftRevision > revision)
        assertFalse(vm.uiState.value.toString().contains(raw))
        vm.setSaveMode(ApiKeySaveMode.ENCRYPTED_PERSISTENT)
        vm.saveKey(); runCurrent()
        assertEquals(CredentialStatus.ENCRYPTED_SAVED, bundle.configPort.config.value.credentialStatus)
        assertEquals("", vm.currentKeyDraftForField())
        assertFalse(bundle.configPort.config.value.toString().contains(raw))
        assertFalse(vm.uiState.value.toString().contains(raw))
        val current = bundle.configPort.config.value
        assertTrue(bundle.configPort.recordConsent(current.normalizedEndpoint, current.revision - 1).isFailure)
    }

    @Test fun `invalid drafts never persist and missing key never probes`() = runTest(dispatcher) {
        val bundle = DemoAiBundle()
        val probes = Probes(bundle.probePort)
        val vm = keep(AiSettingsViewModel(bundle.configPort, bundle.credentialPort, probes))
        vm.setBaseUrl("http://jw.stu.edu.cn"); vm.setModelName("demo")
        assertNull(vm.saveConfig())
        assertNotNull(vm.uiState.value.error)
        vm.setBaseUrl("https://api.example.com"); vm.setModelName(" ")
        assertNull(vm.saveConfig())
        assertEquals(0L, bundle.configPort.config.value.revision)
        assertNull(vm.saveKey())
        vm.setModelName("demo"); vm.saveConfig(); runCurrent()
        assertNull(vm.saveKey())
        vm.requestProbe(AiProbeKind.CONNECTION); runCurrent()
        assertEquals(0, probes.connections + probes.tools)
        assertEquals(AiProbeErrorCode.MISSING_KEY, (vm.uiState.value.connectionProbe as ProbeSlotState.Failed).result.code)
    }

    @Test fun `independent cancellation and late probe results cannot verify changed config`() = runTest(dispatcher) {
        val (bundle, _, _) = fixture()
        val config = bundle.configPort.config.value
        bundle.configPort.recordConsent(config.normalizedEndpoint, config.revision).getOrThrow()
        val connection = CompletableDeferred<Unit>()
        val tools = CompletableDeferred<Unit>()
        val probe = object : AiProbePort {
            override suspend fun testConnection(configRevision: Long): AiProbeResult = withContext(NonCancellable) {
                connection.await(); AiProbeResult.Passed(AiProbeKind.CONNECTION, configRevision, 0, summary = "通过")
            }
            override suspend fun testToolCalling(configRevision: Long): AiProbeResult = withContext(NonCancellable) {
                tools.await(); AiProbeResult.Passed(AiProbeKind.TOOL_CALLING, configRevision, 0, summary = "通过")
            }
        }
        val vm = keep(AiSettingsViewModel(bundle.configPort, bundle.credentialPort, probe))
        vm.requestProbe(AiProbeKind.CONNECTION); vm.requestProbe(AiProbeKind.TOOL_CALLING); runCurrent()
        vm.cancelProbe(AiProbeKind.CONNECTION)
        assertEquals(ProbeSlotState.Cancelled, vm.uiState.value.connectionProbe)
        assertEquals(ProbeSlotState.Running, vm.uiState.value.toolProbe)
        vm.setBaseUrl("https://api.example.com/v2"); vm.saveConfig(); runCurrent()
        connection.complete(Unit); tools.complete(Unit); runCurrent()
        assertFalse(vm.uiState.value.connectionProbe is ProbeSlotState.Passed)
        assertFalse(vm.uiState.value.toolProbe is ProbeSlotState.Passed)
        assertFalse(bundle.configPort.config.value.isCurrentRevisionVerifiedForAgent)
    }
}
