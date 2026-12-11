package com.coursekeeper.ai

import com.coursekeeper.agent.TaskWriteGateway
import com.coursekeeper.agent.TaskWriteSnapshot
import com.coursekeeper.agent.TaskWriteTools
import com.coursekeeper.agent.query.AgentQueryPort
import com.coursekeeper.agent.query.CoursesData
import com.coursekeeper.agent.query.QueryCoursesParams
import com.coursekeeper.agent.query.QueryResult
import com.coursekeeper.agent.query.QueryTasksParams
import com.coursekeeper.agent.query.TasksData
import com.coursekeeper.data.DataTestBase
import com.coursekeeper.data.TaskDraft
import com.coursekeeper.data.WriteReceipt
import com.coursekeeper.data.ai.AiConfigPersistence
import com.coursekeeper.data.ai.AiCredentialStore
import com.coursekeeper.data.ai.CredentialKeyProvider
import com.coursekeeper.data.ai.CredentialVault
import com.coursekeeper.data.ai.StoredAiConfig
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * E 的硬门禁（`AiCredentialStore.kt:123`）与 C 的绑定（A01 §7.3 / BLK-2 ③）：
 * 未绑定 `bindRuntimeInvalidator` 时真实环境 `setEnabled(true)` 必须被拒；
 * 绑定后必须放行，且配置变更能驱动会话轮换与闸门按新 revision 重新播种。
 */
class AgentRuntimeBindingTest : DataTestBase() {

    private val directory by lazy { File(context.cacheDir, "byok-bind-${UUID.randomUUID()}").apply { mkdirs() } }
    private val keys = Keys()
    private val persistence = MemoryConfig()
    private val vault by lazy { CredentialVault(File(directory, "credentials"), keys) }

    @After
    fun cleanFiles() {
        directory.deleteRecursively()
    }

    private fun newStore() = AiCredentialStore(persistence, vault)

    private suspend fun verifiedStore(): AiCredentialStore {
        val store = newStore()
        val configured = store.saveConfig(
            AiConfigDraft(
                protocol = AiProtocol.OPENAI_COMPATIBLE_CHAT_COMPLETIONS,
                baseUrl = "https://model.example/v1",
                modelName = "test-model",
                saveMode = ApiKeySaveMode.SESSION_ONLY,
            ),
        ).getOrThrow()
        store.saveKey(SecretKeyInput(KEY), ApiKeySaveMode.SESSION_ONLY, configured.revision).getOrThrow()
        val latest = store.config.value
        store.recordConsent(latest.normalizedEndpoint, latest.revision).getOrThrow()
        store.recordProbeResult(AiProbeKind.CONNECTION, latest.revision, true)
        store.recordProbeResult(AiProbeKind.TOOL_CALLING, latest.revision, true)
        return store
    }

    private class FakeToolsGateway : TaskWriteGateway {
        override suspend fun snapshot() = TaskWriteSnapshot()
        override suspend fun create(draft: TaskDraft, requestId: String) = WriteReceipt("x", 1, true)
        override suspend fun update(id: String, expectedVersion: Long, changes: TaskDraft, requestId: String) =
            WriteReceipt(id, 1, true)
        override suspend fun setCompleted(id: String, completed: Boolean, expectedVersion: Long, requestId: String) =
            WriteReceipt(id, 1, true)
    }

    private class NoQuery : AgentQueryPort {
        override suspend fun queryCourses(params: QueryCoursesParams) =
            QueryResult(data = CoursesData(false, null, null, emptyList()))

        override suspend fun queryTasks(params: QueryTasksParams) = QueryResult(data = TasksData(emptyList()))
    }

    private fun runtimeFor(store: AiCredentialStore): Pair<AgentRuntime, GatedTaskWriteConfirmationPort> {
        val gate = GatedTaskWriteConfirmationPort(TaskWriteTools(FakeToolsGateway()))
        val runtime = AgentRuntime(
            client = AgentCompletion { error("本用例不发起模型调用") },
            config = store.config,
            query = NoQuery(),
            writeTools = TaskWriteTools(FakeToolsGateway()),
            gate = gate,
        )
        return runtime to gate
    }

    @Test
    fun enablingAiIsRejectedUntilRuntimeBindsInvalidator() = runTest {
        val store = verifiedStore()
        val (runtime, _) = runtimeFor(store)
        assertTrue(store.config.value.isCurrentRevisionVerifiedForAgent)

        // 绑定前：E 的硬门禁必须拒绝真实启用。
        assertTrue("未绑定 C 的取消/确认闸门时不能启用", store.setEnabled(true).isFailure)
        assertTrue(!store.config.value.enabled)

        runtime.bindInvalidator(store)

        store.setEnabled(true).getOrThrow()
        assertTrue(store.config.value.enabled)
        // 绑定瞬间会以当前快照回调一次，runtime 必须已经跟上内容版本。
        assertEquals(store.config.value.revision, runtime.state.value.configRevision)
        assertTrue(runtime.state.value.enabled)
    }

    @Test
    fun configChangeRotatesSessionThroughInvalidator() = runTest {
        val store = verifiedStore()
        val (runtime, _) = runtimeFor(store)
        runtime.bindInvalidator(store)
        store.setEnabled(true).getOrThrow()
        val before = runtime.state.value.sessionId

        val latest = store.config.value
        store.saveConfig(
            AiConfigDraft(
                protocol = AiProtocol.OPENAI_COMPATIBLE_CHAT_COMPLETIONS,
                baseUrl = "https://model.example/v2",
                modelName = "other-model",
                saveMode = ApiKeySaveMode.SESSION_ONLY,
            ),
        ).getOrThrow()

        // 改地址会递增 revision 并关闭 AI；会话必须轮换、闸门按新 revision 播种。
        assertTrue(runtime.state.value.sessionId != before)
        assertEquals(store.config.value.revision, runtime.state.value.configRevision)
        assertTrue(!runtime.state.value.enabled)
        assertEquals(latest.revision + 1, runtime.state.value.configRevision)
    }

    private class MemoryConfig : AiConfigPersistence {
        var value = StoredAiConfig(AiConfigSnapshot())
        override suspend fun read() = value
        override suspend fun write(value: StoredAiConfig) {
            this.value = value
        }
    }

    private class Keys : CredentialKeyProvider {
        private var key: SecretKey? = null
        override fun get(create: Boolean): SecretKey =
            key ?: if (create) KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { key = it }
            else error("no key")

        override fun clear() {
            key = null
        }
    }

    private companion object {
        const val KEY = "test-only-synthetic-secret-123456"
    }
}
