package com.coursekeeper.ai

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.coursekeeper.agent.RepositoryTaskWriteGateway
import com.coursekeeper.agent.TaskWriteGateway
import com.coursekeeper.agent.TaskWriteSnapshot
import com.coursekeeper.agent.TaskWriteTools
import com.coursekeeper.agent.query.AgentQueryTools
import com.coursekeeper.agent.query.SnapshotSource
import com.coursekeeper.data.CourseKeeperRepository
import com.coursekeeper.data.TaskDraft
import com.coursekeeper.data.WriteReceipt
import com.coursekeeper.data.ai.AiConfigPersistence
import com.coursekeeper.data.ai.AiCredentialStore
import com.coursekeeper.data.ai.CredentialKeyProvider
import com.coursekeeper.data.ai.CredentialVault
import com.coursekeeper.data.ai.ModelAdapter
import com.coursekeeper.data.ai.StoredAiConfig
import com.coursekeeper.data.local.CourseKeeperDatabase
import com.coursekeeper.data.model.TaskType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * C 的 R08 / R12 真机验收（2026-12-14，REDMI K80 / Android 17 / API 37）。
 *
 * 网络使用设备内 [MockWebServer] + `okhttp-tls` 临时证书：走真实 HTTPS/JSON 与真实
 * `ModelAdapter`，证书/私钥只在内存中生成，不落盘、不提交，也不修改任何生产信任配置。
 * 数据库为真实 Room（内存库），写工具、闸门、凭据库与运行时均为生产实现。
 */
@RunWith(AndroidJUnit4::class)
class R08R12CoreDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val harnesses = mutableListOf<Harness>()

    @After
    fun tearDown() {
        harnesses.forEach { it.close() }
        harnesses.clear()
    }

    // ---------- R08：等待模型 / 等待确认 / 提交前关闭 AI ----------

    @Test
    fun r08ClosingAiWhileWaitingForModelCancelsRunWithZeroWrites() = runBlocking {
        val h = newHarness()
        h.server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val job = launch(Dispatchers.Default) { h.runtime.send("r08-等待模型") }
        withTimeout(5_000) {
            while (h.runtime.state.value.phase != AgentRunPhase.WAITING_MODEL || h.server.requestCount == 0) delay(20)
        }

        h.store.setEnabled(false).getOrThrow()
        withTimeout(5_000) { job.join() }

        assertFalse(h.store.config.value.enabled)
        assertFalse(h.runtime.state.value.enabled)
        assertFalse(h.runtime.state.value.phase == AgentRunPhase.WAITING_MODEL)
        assertFalse(h.runtime.state.value.phase == AgentRunPhase.RUNNING_TOOLS)
        assertNull(h.runtime.state.value.pendingConfirmation)
        assertTrue(h.repository.snapshot().tasks.isEmpty())
        assertEquals(0, h.gatewayWrites())
    }

    @Test
    fun r08ClosingAiWhileWaitingForConfirmationAbortsWithZeroWrites() = runBlocking {
        val h = newHarness()
        val task = h.repository.createTask(TaskDraft("R08 等待确认", TaskType.HOMEWORK, dueAt = null, courseId = null))
        h.server.enqueue(toolCallResponse("complete_task", JSONObject()
            .put("id", task.id).put("completed", true).put("expectedVersion", 1L).toString()))

        h.runtime.send("把 R08 等待确认标记完成")

        val awaiting = h.runtime.state.value
        assertEquals(AgentRunPhase.AWAITING_CONFIRMATION, awaiting.phase)
        val handle = awaiting.pendingConfirmation
        assertNotNull(handle)
        assertNull(h.repository.getTask(task.id)?.completedAt)
        h.controller.show(handle!!)

        h.store.setEnabled(false).getOrThrow()
        h.controller.onInvalidated()

        val outcome = h.gate.confirm(handle)
        assertTrue(outcome is TaskConfirmOutcome.AbortedBeforeCommit)
        assertTrue(h.controller.state.value is TaskWriteConfirmationUiState.Aborted)
        assertNull(h.repository.getTask(task.id)?.completedAt)
        assertEquals(1L, h.repository.getTask(task.id)?.version)
        assertEquals(0, h.gatewayWrites())
    }

    @Test
    fun r08ClosingAiDuringCommitWaitsAndKeepsCommittedResult() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        lateinit var h: Harness
        h = newHarness(wrapGateway = { real ->
            object : TaskWriteGateway {
                override suspend fun snapshot(): TaskWriteSnapshot = real.snapshot()
                override suspend fun create(draft: TaskDraft, requestId: String): WriteReceipt = real.create(draft, requestId)
                override suspend fun update(id: String, expectedVersion: Long, changes: TaskDraft, requestId: String): WriteReceipt =
                    real.update(id, expectedVersion, changes, requestId)
                override suspend fun setCompleted(id: String, completed: Boolean, expectedVersion: Long, requestId: String): WriteReceipt {
                    entered.complete(Unit)
                    release.await()
                    return real.setCompleted(id, completed, expectedVersion, requestId)
                }
            }
        })
        val task = h.repository.createTask(TaskDraft("R08 提交中", TaskType.HOMEWORK, dueAt = null, courseId = null))
        h.server.enqueue(toolCallResponse("complete_task", JSONObject()
            .put("id", task.id).put("completed", true).put("expectedVersion", 1L).toString()))
        h.runtime.send("把 R08 提交中标记完成")
        val handle = h.runtime.state.value.pendingConfirmation!!
        h.controller.show(handle)

        val confirmJob = launch(Dispatchers.Default) { h.controller.confirm() }
        withTimeout(5_000) { entered.await() }
        val disableJob = launch(Dispatchers.Default) { h.store.setEnabled(false).getOrThrow() }
        delay(200)
        assertTrue("关闭 AI 必须等待已经取得提交锁的写入完成", disableJob.isActive)

        release.complete(Unit)
        withTimeout(5_000) { confirmJob.join() }
        withTimeout(5_000) { disableJob.join() }
        h.controller.onInvalidated()

        val saved = h.repository.getTask(task.id)
        assertNotNull("已进入提交的写入必须保留", saved?.completedAt)
        assertEquals(2L, saved?.version)
        assertTrue(h.controller.state.value is TaskWriteConfirmationUiState.Succeeded)
        assertFalse(h.store.config.value.enabled)
        assertEquals(1, h.gatewayWrites())
    }

    // ---------- R12：usage、缺失标注、超时/额度/限流与上限 ----------

    @Test
    fun r12UsageIsKeptAndMissingUsageIsMarked() = runBlocking {
        val h = newHarness()
        h.server.enqueue(messageResponse("用量回复", TokenUsage(11, 7, 18)))
        h.server.enqueue(messageResponse("无用量回复"))

        h.runtime.send("r12-usage")
        val withUsage = h.runtime.state.value.messages.last()
        assertEquals("用量回复", withUsage.content)
        assertEquals(TokenUsage(11, 7, 18), withUsage.usage)
        assertFalse(withUsage.usageMissingHint)
        assertEquals(AgentRunPhase.IDLE, h.runtime.state.value.phase)

        h.runtime.send("r12-no-usage")
        val withoutUsage = h.runtime.state.value.messages.last()
        assertEquals("无用量回复", withoutUsage.content)
        assertNull(withoutUsage.usage)
        assertTrue(withoutUsage.usageMissingHint)
        assertEquals(2, h.server.requestCount)
    }

    @Test
    fun r12TimeoutFailsTheTurnWithoutWriting() = runBlocking {
        val h = newHarness(readTimeoutMs = 400)
        h.server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

        h.runtime.send("r12-timeout")

        val state = h.runtime.state.value
        assertEquals(AgentRunPhase.FAILED, state.phase)
        assertEquals("连接模型服务超时，请检查网络后重试", state.messages.last().content)
        assertEquals(AiProbeErrorCode.NETWORK_OR_TIMEOUT, state.messages.last().errorCode)
        assertTrue(state.messages.last().canRetry)
        assertEquals(1, h.server.requestCount)
        assertTrue(h.repository.snapshot().tasks.isEmpty())
        assertEquals(0, h.gatewayWrites())
    }

    @Test
    fun r12QuotaExceededFailsTheTurnAndDoesNotRetry() = runBlocking {
        val h = newHarness()
        h.server.enqueue(errorResponse(402, "insufficient_quota", "insufficient quota"))

        h.runtime.send("r12-quota")

        val state = h.runtime.state.value
        assertEquals(AgentRunPhase.FAILED, state.phase)
        assertEquals("服务账户额度不足，请前往服务商处理", state.messages.last().content)
        assertEquals(AiProbeErrorCode.QUOTA_EXCEEDED, state.messages.last().errorCode)
        assertFalse(state.messages.last().canRetry)
        assertEquals(1, h.server.requestCount)
        assertTrue(h.repository.snapshot().tasks.isEmpty())
    }

    @Test
    fun r12RateLimitAutoRetriesOnceThenStops() = runBlocking {
        val h = newHarness()
        h.server.enqueue(errorResponse(429, null, "rate limit reached"))
        h.server.enqueue(errorResponse(429, null, "rate limit reached"))

        h.runtime.send("r12-ratelimit")

        val state = h.runtime.state.value
        assertEquals(AgentRunPhase.FAILED, state.phase)
        assertEquals("请求被限流，请稍后重试", state.messages.last().content)
        assertEquals(AiProbeErrorCode.RATE_LIMITED, state.messages.last().errorCode)
        assertEquals(2, h.server.requestCount)
        assertEquals(2, state.modelRequestCountInRun)
        assertTrue(h.repository.snapshot().tasks.isEmpty())
    }

    @Test
    fun r12ModelRequestBudgetStopsAtFive() = runBlocking {
        val h = newHarness()
        // 首次 429 允许自动重试一次，随后 4 轮工具调用；再进入循环时已用满 5 次模型请求。
        h.server.enqueue(errorResponse(429, null, "rate limit reached"))
        repeat(4) { h.server.enqueue(toolCallResponse("query_tasks", JSONObject().put("status", "ALL").toString(), "call-$it")) }

        h.runtime.send("r12-five-requests")

        val state = h.runtime.state.value
        assertEquals(AgentRunPhase.FAILED, state.phase)
        assertTrue(state.messages.last().content.contains("模型调用上限（5 次）"))
        assertEquals(5, h.server.requestCount)
        assertEquals(5, state.modelRequestCountInRun)
        assertTrue(h.repository.snapshot().tasks.isEmpty())
    }

    @Test
    fun r12ToolRoundBudgetStopsAtFour() = runBlocking {
        val h = newHarness()
        repeat(5) { h.server.enqueue(toolCallResponse("query_tasks", JSONObject().put("status", "ALL").toString(), "call-$it")) }

        h.runtime.send("r12-four-rounds")

        val state = h.runtime.state.value
        assertEquals(AgentRunPhase.FAILED, state.phase)
        assertTrue(state.messages.last().content.contains("工具调用轮次超过上限（4 轮）"))
        assertEquals(5, h.server.requestCount)
        assertTrue(h.repository.snapshot().tasks.isEmpty())
    }

    // ---------- harness ----------

    @Test
    fun r11ConsentPayloadAndConfigIsolation() = runBlocking {
        val h = newHarness(verifyConsent = true)
        val task = h.repository.createTask(TaskDraft("虚构任务", TaskType.HOMEWORK, null, null))
        h.server.enqueue(toolCallResponse("query_tasks", "{}"))
        h.server.enqueue(messageResponse("查询完成"))
        h.runtime.send("列出待办")
        assertEquals(2, h.server.requestCount)
        val initial = requireNotNull(h.server.takeRequest(3, TimeUnit.SECONDS))
        assertFalse(initial.body.readUtf8().contains("虚构任务"))
        val request = requireNotNull(h.server.takeRequest(3, TimeUnit.SECONDS))
        assertNull(request.getHeader("Cookie"))
        val body = request.body.readUtf8()
        assertFalse(body.contains("synthetic-r08r12-key"))
        val messages = JSONObject(body).getJSONArray("messages")
        val tool = messages.getJSONObject(messages.length() - 1)
        assertEquals("tool", tool.getString("role"))
        val row = JSONObject(tool.getString("content")).getJSONArray("tasks").getJSONObject(0)
        assertEquals(task.id, row.getString("id"))
        assertEquals(setOf("id", "version", "title", "type", "completed"), row.keys().asSequence().toSet())

        val old = h.runtime.state.value.sessionId
        h.server.enqueue(messageResponse("迟到回复").setBodyDelay(1, TimeUnit.SECONDS))
        val job = launch(Dispatchers.Default) { h.runtime.send("旧配置的问题") }
        requireNotNull(h.server.takeRequest(4, TimeUnit.SECONDS))
        h.store.saveConfig(AiConfigDraft(AiProtocol.OPENAI_COMPATIBLE_CHAT_COMPLETIONS,
            "https://localhost:${h.server.port}/v1", "changed-model", ApiKeySaveMode.SESSION_ONLY)).getOrThrow()
        withTimeout(5_000) { job.join() }
        delay(1100)
        assertFalse(old == h.runtime.state.value.sessionId)
        assertTrue(h.runtime.state.value.messages.isEmpty())
        assertNull(h.runtime.state.value.pendingConfirmation)
        assertEquals(0, h.gatewayWrites())
        Unit
    }

    private suspend fun newHarness(
        readTimeoutMs: Long = 5_000,
        verifyConsent: Boolean = false,
        wrapGateway: ((TaskWriteGateway) -> TaskWriteGateway)? = null,
    ): Harness {
        val heldCertificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverCertificates = HandshakeCertificates.Builder().heldCertificate(heldCertificate).build()
        val clientCertificates = HandshakeCertificates.Builder().addTrustedCertificate(heldCertificate.certificate).build()
        val server = MockWebServer().also {
            it.useHttps(serverCertificates.sslSocketFactory(), false)
            it.start()
        }
        val client = OkHttpClient.Builder()
            .sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(5_000, TimeUnit.MILLISECONDS)
            .connectTimeout(5_000, TimeUnit.MILLISECONDS)
            .build()
        val database = Room.inMemoryDatabaseBuilder(context, CourseKeeperDatabase::class.java)
            .allowMainThreadQueries().build()
        val repository = CourseKeeperRepository(database)
        val realGateway = RepositoryTaskWriteGateway(repository)
        var writes = 0
        val counted = object : TaskWriteGateway {
            override suspend fun snapshot(): TaskWriteSnapshot = realGateway.snapshot()
            override suspend fun create(draft: TaskDraft, requestId: String): WriteReceipt =
                realGateway.create(draft, requestId).also { writes++ }
            override suspend fun update(id: String, expectedVersion: Long, changes: TaskDraft, requestId: String): WriteReceipt =
                realGateway.update(id, expectedVersion, changes, requestId).also { writes++ }
            override suspend fun setCompleted(id: String, completed: Boolean, expectedVersion: Long, requestId: String): WriteReceipt =
                realGateway.setCompleted(id, completed, expectedVersion, requestId).also { writes++ }
        }
        val gateway = wrapGateway?.invoke(counted) ?: counted
        val tools = TaskWriteTools(gateway)
        val gate = GatedTaskWriteConfirmationPort(tools)
        val vaultDirectory = File(context.cacheDir, "c-r08r12-${UUID.randomUUID()}").apply { mkdirs() }
        val store = AiCredentialStore(
            DeviceMemoryConfig(),
            CredentialVault(File(vaultDirectory, "credentials"), DeviceKeys()),
        )
        val baseUrl = "https://localhost:${server.port}/v1"
        val saved = store.saveConfig(AiConfigDraft(
            AiProtocol.OPENAI_COMPATIBLE_CHAT_COMPLETIONS, baseUrl, "mock-model", ApiKeySaveMode.SESSION_ONLY,
        )).getOrThrow()
        store.saveKey(SecretKeyInput("synthetic-r08r12-key"), ApiKeySaveMode.SESSION_ONLY, saved.revision).getOrThrow()
        val current = store.config.value
        if (verifyConsent) {
            val probes = com.coursekeeper.data.ai.RealAiProbePort(store, ModelAdapter(store.authProvider, client))
            val rejected = probes.testConnection(current.revision) as AiProbeResult.Failed
            assertEquals(AiProbeErrorCode.CONSENT_REQUIRED, rejected.code)
            assertEquals(0, server.requestCount)
        }
        store.recordConsent(current.normalizedEndpoint, current.revision).getOrThrow()
        store.recordProbeResult(AiProbeKind.CONNECTION, current.revision, true)
        store.recordProbeResult(AiProbeKind.TOOL_CALLING, current.revision, true)
        val adapter = ModelAdapter(store.authProvider, client)
        val runtime = AgentRuntime(
            client = AgentCompletion { request ->
                adapter.chatCompletion(
                    normalizedEndpoint = request.endpoint,
                    configRevision = request.configRevision,
                    model = request.model,
                    messages = request.messages,
                    tools = request.tools,
                    maxTokens = request.maxTokens,
                )
            },
            config = store.config,
            query = AgentQueryTools(SnapshotSource { repository.snapshot() }),
            writeTools = tools,
            gate = gate,
        )
        val controller = TaskWriteConfirmationController(gate)
        runtime.bindInvalidator(store)
        store.setEnabled(true).getOrThrow()
        val harness = Harness(
            server, database, repository, store, runtime, gate, controller,
            gatewayWrites = { writes },
            cleanup = { vaultDirectory.deleteRecursively() },
        )
        harnesses += harness
        return harness
    }

    private class Harness(
        val server: MockWebServer,
        private val database: CourseKeeperDatabase,
        val repository: CourseKeeperRepository,
        val store: AiCredentialStore,
        val runtime: AgentRuntime,
        val gate: GatedTaskWriteConfirmationPort,
        val controller: TaskWriteConfirmationController,
        val gatewayWrites: () -> Int,
        private val cleanup: () -> Unit,
    ) : AutoCloseable {
        override fun close() {
            runCatching { server.shutdown() }
            runCatching { database.close() }
            cleanup()
        }
    }

    private class DeviceMemoryConfig : AiConfigPersistence {
        var value = StoredAiConfig(AiConfigSnapshot())
        override suspend fun read(): StoredAiConfig = value
        override suspend fun write(value: StoredAiConfig) { this.value = value }
    }

    private class DeviceKeys : CredentialKeyProvider {
        private var key: SecretKey? = null
        override fun get(create: Boolean): SecretKey =
            key ?: if (create) KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { key = it }
            else error("no key")
        override fun clear() { key = null }
    }

    private fun messageResponse(content: String, usage: TokenUsage? = null): MockResponse {
        val message = JSONObject().put("role", "assistant").put("content", content)
        val root = JSONObject().put("choices", JSONArray().put(JSONObject().put("message", message)))
        if (usage != null) {
            root.put("usage", JSONObject()
                .put("prompt_tokens", usage.promptTokens ?: JSONObject.NULL)
                .put("completion_tokens", usage.completionTokens ?: JSONObject.NULL)
                .put("total_tokens", usage.totalTokens ?: JSONObject.NULL))
        }
        return jsonResponse(root)
    }

    private fun toolCallResponse(name: String, arguments: String, id: String = "call-1"): MockResponse {
        val call = JSONObject().put("id", id).put("type", "function")
            .put("function", JSONObject().put("name", name).put("arguments", arguments))
        val message = JSONObject().put("role", "assistant").put("content", JSONObject.NULL)
            .put("tool_calls", JSONArray().put(call))
        val root = JSONObject().put("choices", JSONArray().put(JSONObject().put("message", message)))
        return jsonResponse(root)
    }

    private fun errorResponse(status: Int, code: String?, message: String): MockResponse {
        val error = JSONObject().put("message", message)
        if (code != null) error.put("code", code)
        return MockResponse().setResponseCode(status)
            .setHeader("Content-Type", "application/json")
            .setBody(JSONObject().put("error", error).toString())
    }

    private fun jsonResponse(root: JSONObject): MockResponse = MockResponse().setResponseCode(200)
        .setHeader("Content-Type", "application/json")
        .setBody(root.toString())
}
