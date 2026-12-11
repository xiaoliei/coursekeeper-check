package com.coursekeeper.ai

import androidx.lifecycle.ViewModelStore
import com.coursekeeper.agent.RepositoryTaskWriteGateway
import com.coursekeeper.agent.TaskWriteTool
import com.coursekeeper.agent.TaskWriteTools
import com.coursekeeper.agent.query.AgentQueryTools
import com.coursekeeper.agent.query.SnapshotSource
import com.coursekeeper.data.DataTestBase
import com.coursekeeper.data.ai.AiCredentialStore
import com.coursekeeper.data.ai.CredentialKeyProvider
import com.coursekeeper.data.ai.CredentialVault
import com.coursekeeper.data.ai.ModelAdapter
import com.coursekeeper.data.ai.PreferenceAiConfigPersistence
import com.coursekeeper.data.model.RecordSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

@OptIn(ExperimentalCoroutinesApi::class)
class AiRealWiringIntegrationTest : DataTestBase() {
    @get:Rule val files = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()
    private val viewModels = ViewModelStore()
    private var nextViewModel = 0
    private var persistenceJob: Job? = null
    private val credentialDirectory get() = File(files.root, "credentials")
    private val keys = object : CredentialKeyProvider {
        private var key: SecretKey? = null

        override fun get(create: Boolean): SecretKey = key ?: if (create) {
            KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { key = it }
        } else error("测试加密密钥不存在")

        override fun clear() { key = null }
    }

    @Before fun installMain() { Dispatchers.setMain(dispatcher) }

    @After fun releaseMain() {
        try {
            viewModels.clear()
            runBlocking { persistenceJob?.cancelAndJoin() }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun encryptedSettingsRestoreAndSessionOnlyKeyDoesNotSurviveRestart() = runTest(dispatcher) {
        val first = openStore()
        configure(settings(first), ApiKeySaveMode.ENCRYPTED_PERSISTENT)
        assertEquals(CredentialStatus.ENCRYPTED_SAVED, first.config.value.credentialStatus)
        assertTrue(first.config.value.hasConsentedCurrentEndpoint)
        assertEquals(1, credentialDirectory.listFiles().orEmpty().size)
        assertNoPlaintextOnDisk()

        val restored = openStore()
        val restoredSettings = settings(restored)
        val snapshot = restored.awaitReady()
        val ui = restoredSettings.uiState.first { it.config.credentialStatus == CredentialStatus.ENCRYPTED_SAVED }
        assertEquals(BASE_URL, ui.draft.baseUrl)
        assertEquals(MODEL_NAME, ui.draft.modelName)
        assertEquals(ApiKeySaveMode.ENCRYPTED_PERSISTENT, ui.draft.saveMode)
        assertTrue(snapshot.hasConsentedCurrentEndpoint)
        assertTrue(ui.maskedKeyHint?.isNotBlank() == true)
        assertFalse(ui.maskedKeyHint.orEmpty().contains(SYNTHETIC_KEY))
        assertFalse(snapshot.toString().contains(SYNTHETIC_KEY))
        assertFalse(ui.toString().contains(SYNTHETIC_KEY))
        assertTrue(restoredSettings.currentKeyDraftForField().isEmpty())
        requireNotNull(restored.authProvider.resolveForEndpoint(snapshot.normalizedEndpoint, snapshot.revision)).use {
            assertFalse(it.toString().contains(SYNTHETIC_KEY))
        }

        restoredSettings.setSaveMode(ApiKeySaveMode.SESSION_ONLY)
        requireNotNull(restoredSettings.saveConfig()).join()
        assertEquals(CredentialStatus.SESSION_ONLY, restored.config.value.credentialStatus)
        assertTrue(credentialDirectory.listFiles().orEmpty().isEmpty())
        val restarted = openStore()
        val restartedSettings = settings(restarted)
        val afterRestart = restarted.awaitReady()
        val restartedUi = restartedSettings.uiState.first { it.config.revision == afterRestart.revision }
        assertEquals(ApiKeySaveMode.SESSION_ONLY, restartedUi.draft.saveMode)
        assertEquals(CredentialStatus.MISSING, restartedUi.config.credentialStatus)
        assertFalse(restartedUi.config.enabled)
        assertNoPlaintextOnDisk()
    }

    @Test fun corruptCiphertextReportsRecoveryFailureAndPreservesManualTask() = runTest(dispatcher) {
        repository.createTask(draft("保留手工任务"))
        val original = repository.snapshot().tasks.single()
        assertEquals(RecordSource.MANUAL, original.source)
        val first = openStore()
        configure(settings(first), ApiKeySaveMode.ENCRYPTED_PERSISTENT)
        credentialDirectory.listFiles().orEmpty().single().writeBytes(byteArrayOf(1, 2, 3))

        val restarted = openStore()
        val restartedSettings = settings(restarted)
        val snapshot = restarted.awaitReady()
        val ui = restartedSettings.uiState.first { it.config.credentialStatus == CredentialStatus.RECOVERY_FAILED }
        assertTrue(ui.config.recoveryErrorMessage?.isNotBlank() == true)
        assertFalse(ui.config.recoveryErrorMessage.orEmpty().contains(SYNTHETIC_KEY))
        assertFalse(ui.config.enabled)
        assertNull(restarted.authProvider.resolveForEndpoint(snapshot.normalizedEndpoint, snapshot.revision))
        assertEquals(listOf(original), repository.snapshot().tasks)
    }

    @Test fun realQueryAndWritePortsCommitOnlyOnConfirmationAndQuickDisableRevokesPreview() = runTest(dispatcher) {
        repository.createTask(draft("查询应返回的手工任务"))
        val original = repository.snapshot().tasks
        val store = openStore()
        val tools = TaskWriteTools(RepositoryTaskWriteGateway(repository))
        val gate = GatedTaskWriteConfirmationPort(tools)
        val requests = mutableListOf<AgentCompletionRequest>()
        val replies = ArrayDeque(listOf(
            toolCall("query", AgentToolName.QUERY_TASKS, """{"status":"PENDING"}"""),
            toolCall("create", AgentToolName.CREATE_TASK, """{"title":"助手新建任务","type":"HOMEWORK"}"""),
        ))
        val session = AgentRuntime(
            client = AgentCompletion { request ->
                requests += request
                replies.removeFirst()
            },
            config = store.config,
            query = AgentQueryTools(SnapshotSource { repository.snapshot() }),
            writeTools = tools,
            gate = gate,
        )
        session.bindInvalidator(store)
        val host = AiFeatureHost(isDemoMode = false, runtimeFactory = {
            AiFeatureRuntime.fromPorts(store, store, LocalProbes(store), session, gate)
        }, closeDispatcher = dispatcher)
        try {
            val runtime = host.ensureRuntime()
            assertSame(session, runtime.sessionPort)
            assertSame(gate, runtime.confirmationPort)
            val settings = runtime.settingsViewModel
            configure(settings, ApiKeySaveMode.SESSION_ONLY)
            settings.requestProbe(AiProbeKind.TOOL_CALLING)
            val tested = settings.uiState.first { it.toolProbe is ProbeSlotState.Passed || it.toolProbe is ProbeSlotState.Failed }
            assertTrue(tested.toolProbe is ProbeSlotState.Passed)
            assertTrue(store.config.value.isCurrentRevisionVerifiedForAgent)
            requireNotNull(settings.setEnabled(true)).join()
            runCurrent()
            assertTrue(host.aiEnabled.value)

            val chat = runtime.chatViewModel
            requireNotNull(chat.send("查询待办并新建一条任务")).join()
            runCurrent()
            val create = (chat.uiState.value.confirmation as TaskWriteConfirmationUiState.AwaitingUser).handle
            assertEquals(TaskWriteTool.CREATE, create.modelView.tool)
            val queryResult = requests[1].messages.single { it.toolCallId == "query" }
            assertTrue(queryResult.content.contains(original.single().id))
            assertEquals(original, repository.snapshot().tasks)
            chat.confirmPendingWrite().join()
            runCurrent()
            val committed = chat.uiState.value.confirmation as TaskWriteConfirmationUiState.Succeeded
            val afterCreate = repository.snapshot().tasks
            assertEquals(original.size + 1, afterCreate.size)
            val created = afterCreate.single { it.id == committed.receipt.id }
            assertEquals("助手新建任务", created.title)
            assertEquals(RecordSource.AGENT, created.source)

            replies.add(toolCall("complete", AgentToolName.COMPLETE_TASK,
                """{"id":"${created.id}","completed":true,"expectedVersion":${created.version}}"""))
            requireNotNull(chat.send("完成刚才新建的任务")).join()
            runCurrent()
            val complete = (chat.uiState.value.confirmation as TaskWriteConfirmationUiState.AwaitingUser).handle
            assertEquals(TaskWriteTool.COMPLETE, complete.modelView.tool)
            assertEquals(afterCreate, repository.snapshot().tasks)
            host.quickDisableAi()
            host.aiEnabled.first { !it }
            runCurrent()
            assertFalse(host.aiEnabled.value)
            assertNull(session.state.value.pendingConfirmation)
            assertTrue(chat.uiState.value.confirmation is TaskWriteConfirmationUiState.Aborted)
            assertTrue(gate.confirm(complete) is TaskConfirmOutcome.AbortedBeforeCommit)
            assertFalse(gate.revoke(complete))
            chat.confirmPendingWrite().join()
            assertEquals(afterCreate, repository.snapshot().tasks)

            val previewTokens = listOf(create, complete).map { handle ->
                val token = handle.rawPreviewForConfirm().token
                assertFalse(handle.toString().contains(token))
                assertFalse(handle.modelView.toString().contains(token))
                token
            }
            assertTrue(replies.isEmpty())
            for (secret in previewTokens + SYNTHETIC_KEY) {
                assertFalse(requests.any { it.toString().contains(secret) })
            }
            assertNoPlaintextOnDisk(previewTokens)
        } finally {
            host.close()
            runCurrent()
        }
    }

    @Test fun unopenedProductionHostDoesNotCreateRuntimeEvenWhenQuickDisabled() {
        var calls = 0
        val host = AiFeatureHost(isDemoMode = false, runtimeFactory = {
            calls++
            error("未打开 AI 时不应创建运行时")
        })
        try {
            assertEquals(0, calls)
            host.quickDisableAi()
            assertEquals(0, calls)
            assertFalse(host.aiEnabled.value)
        } finally {
            host.close()
        }
    }

    private suspend fun openStore(): AiCredentialStore {
        persistenceJob?.cancelAndJoin()
        val job = SupervisorJob().also { persistenceJob = it }
        val persistence = PreferenceAiConfigPersistence.open(
            File(files.root, "config.preferences_pb"), CoroutineScope(Dispatchers.IO + job),
        )
        return AiCredentialStore(persistence, CredentialVault(credentialDirectory, keys))
    }

    private fun settings(store: AiCredentialStore) = AiSettingsViewModel(store, store, LocalProbes(store)).also {
        viewModels.put("settings-${nextViewModel++}", it)
    }

    private suspend fun configure(settings: AiSettingsViewModel, mode: ApiKeySaveMode) {
        settings.setBaseUrl(BASE_URL)
        settings.setModelName(MODEL_NAME)
        settings.setSaveMode(mode)
        requireNotNull(settings.saveConfig()).join()
        settings.onKeyDraftChanged(SYNTHETIC_KEY)
        requireNotNull(settings.saveKey()).join()
        assertTrue(settings.currentKeyDraftForField().isEmpty())
        settings.requestProbe(AiProbeKind.CONNECTION)
        requireNotNull(settings.confirmConsentAndContinue()).join()
        settings.uiState.first { it.connectionProbe is ProbeSlotState.Passed || it.connectionProbe is ProbeSlotState.Failed }
            .also { assertTrue(it.connectionProbe is ProbeSlotState.Passed) }
    }

    private fun assertNoPlaintextOnDisk(previewTokens: List<String> = emptyList()) {
        files.root.walkTopDown().filter { it.isFile }.forEach { file ->
            val contents = file.readBytes().toString(Charsets.UTF_8)
            assertFalse("凭据明文出现在 ${file.name}", (previewTokens + SYNTHETIC_KEY).any { contents.contains(it) })
        }
    }

    private class LocalProbes(private val store: AiCredentialStore) : AiProbePort {
        override suspend fun testConnection(configRevision: Long) = pass(AiProbeKind.CONNECTION, configRevision)
        override suspend fun testToolCalling(configRevision: Long) = pass(AiProbeKind.TOOL_CALLING, configRevision)

        private suspend fun pass(kind: AiProbeKind, revision: Long): AiProbeResult.Passed {
            check(store.recordProbeResult(kind, revision, true))
            return AiProbeResult.Passed(kind, revision, latencyMs = 0, summary = "本地测试通过")
        }
    }

    private fun toolCall(id: String, name: String, args: String) = ModelAdapter.CompletionResult.Success(
        ModelAdapter.Completion(null, listOf(ModelAdapter.ToolCallRequest(id, name, args)), null),
    )

    private companion object {
        const val BASE_URL = "https://model.example/v1"
        const val MODEL_NAME = "integration-model"
        const val SYNTHETIC_KEY = "synthetic-integration-key-123456"
    }
}
