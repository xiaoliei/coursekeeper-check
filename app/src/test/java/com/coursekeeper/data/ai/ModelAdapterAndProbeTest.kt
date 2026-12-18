package com.coursekeeper.data.ai

import com.coursekeeper.ai.*
import com.coursekeeper.data.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.net.ssl.SSLContext

/**
 * F 网络层与探测实现的单测（A01 §二/§4.2）：本地 TLS MockWebServer，不发外网流量。
 * 注意 `server.requestCount` 在连接建立时即递增，早于响应读取；用它断言“未发起调用”，
 * 不表达“网络栈零字节”。真正的流量隔离依据见 evidence 文档。
 */
class ModelAdapterAndProbeTest {
    private val directory by lazy { File(System.getProperty("java.io.tmpdir"), "byok-probe-${System.nanoTime()}").apply { mkdirs() } }
    private val server = MockWebServer()
    private val serverStarted = AtomicInteger(0)
    private val certificate by lazy { HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build() }

    /** normalizeAiBaseUrl 仅允许 https，本地测试必须起 TLS 端点并让客户端信任 127.0.0.1 证书。 */
    private fun startServer() {
        if (serverStarted.getAndIncrement() == 0) {
            val certificates = HandshakeCertificates.Builder().heldCertificate(certificate).build()
            server.useHttps(certificates.sslSocketFactory(), false)
            server.start()
        }
    }

    private fun trustingClient(timeouts: Boolean = false): OkHttpClient {
        // 客户端信任服务端自签证书（okhttp-tls 官方本地 TLS 模式）。
        val certificates = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val trustManager = certificates.trustManager
        val sslContext = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), null) }
        return OkHttpClient.Builder().apply {
            sslSocketFactory(sslContext.socketFactory, trustManager)
            if (timeouts) { connectTimeout(200, TimeUnit.MILLISECONDS); readTimeout(200, TimeUnit.MILLISECONDS) }
        }.build()
    }

    @After fun clean() { server.close(); directory.deleteRecursively() }

    // ---- 测试桩 ----

    private class MemoryConfig : AiConfigPersistence {
        var value = StoredAiConfig(AiConfigSnapshot())
        override suspend fun read() = value
        override suspend fun write(value: StoredAiConfig) { this.value = value }
    }
    private class FixedKeys : CredentialKeyProvider {
        private var key: SecretKey? = null
        override fun get(create: Boolean): SecretKey =
            key ?: if (create) KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { key = it }
            else error("Synthetic lost key")
        override fun clear() { key = null }
    }

    private fun store() = AiCredentialStore(MemoryConfig(), CredentialVault(File(directory, "credentials-${System.nanoTime()}"), FixedKeys()))

    private fun baseUrl() = "https://127.0.0.1:${server.port}/v1"

    private suspend fun prepare(s: AiCredentialStore): AiConfigSnapshot {
        val configured = s.saveConfig(AiConfigDraft(
            AiProtocol.OPENAI_COMPATIBLE_CHAT_COMPLETIONS, baseUrl(), "test-model", ApiKeySaveMode.SESSION_ONLY,
        )).getOrThrow()
        s.saveKey(SecretKeyInput(TEST_KEY), ApiKeySaveMode.SESSION_ONLY, configured.revision).getOrThrow()
        val latest = s.config.value
        return s.recordConsent(latest.normalizedEndpoint, latest.revision).getOrThrow()
    }

    private fun adapter(store: AiCredentialStore, timeouts: Boolean = false) =
        ModelAdapter(store.authProvider, trustingClient(timeouts))

    private fun chatBody(content: String? = "pong", toolName: String? = null, usage: Boolean = true): String {
        val message = buildString {
            append("{")
            if (content != null) append("\"content\":\"$content\"")
            if (toolName != null) {
                if (content != null) append(",")
                append("\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"$toolName\",")
                append("\"arguments\":\"{\\\"city\\\":\\\"北京\\\"}\"}}]")
            }
            append("}")
        }
        return "{\"choices\":[{\"message\":$message}]${if (usage) ",\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":2,\"total_tokens\":7}" else ""}}"
    }

    private fun ok(body: String) = MockResponse().setResponseCode(200).setBody(body)
    private fun status(code: Int, body: String = "{}") = MockResponse().setResponseCode(code).setBody(body)
    private fun takeBody() = (server.takeRequest(5, TimeUnit.SECONDS) ?: error("no request arrived")).body.readUtf8()

    @Test fun r11InspectActualTlsToolRequests() = runTest {
        startServer()
        val credentials = store()
        val consent = prepare(credentials)
        val network = adapter(credentials)
        val probes = RealAiProbePort(credentials, network)
        server.enqueue(ok(chatBody()))
        server.enqueue(ok(chatBody(null, "get_weather")))
        assertTrue(probes.testConnection(consent.revision) is AiProbeResult.Passed)
        assertTrue(probes.testToolCalling(consent.revision) is AiProbeResult.Passed)
        val day = java.time.LocalDate.of(2026, 9, 7)
        val snapshot = DataSnapshot(
            semesters = listOf(SemesterRecord("term", "学期", day, 16)),
            courses = listOf(CourseRecord("c", "虚构课", "term", "示例教师", externalId = "private-school-id")),
            schedules = listOf(ScheduleRecord("s", "c", 1, 1, 2, 7L, location = "示例教室")),
            tasks = listOf(TaskRecord("t", "虚构作业", TaskType.HOMEWORK, day.atTime(10, 30), courseId = "c",
                schoolSubmission = "<html>private-account</html>", sourceCourseId = "private-school-id")),
        )
        val gateway = AgentRuntimeTest.FakeGateway()
        val writes = com.coursekeeper.agent.TaskWriteTools(gateway)
        val runtime = AgentRuntime(
            client = AgentCompletion { r -> network.chatCompletion(r.endpoint, r.configRevision, r.model,
                r.messages, r.tools, maxTokens = r.maxTokens) },
            config = credentials.config, query = com.coursekeeper.agent.query.AgentQueryTools({ snapshot }, { day }),
            writeTools = writes, gate = GatedTaskWriteConfirmationPort(writes),
        )
        runtime.bindInvalidator(credentials)
        credentials.setEnabled(true).getOrThrow()
        for (tool in listOf("query_courses", "query_tasks")) {
            val response = org.json.JSONObject(chatBody(null, tool))
            val call = response.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
                .getJSONArray("tool_calls").getJSONObject(0)
            call.put("id", tool)
            call.getJSONObject("function").put("arguments", "{}")
            server.enqueue(ok(response.toString()))
        }
        server.enqueue(ok(chatBody()))
        runtime.send("查询课程和任务")
        assertEquals(5, server.requestCount)
        val bodies = List(5) {
            val request = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            assertNull(request.getHeader("Cookie"))
            val body = request.body.readUtf8()
            for (blocked in listOf(TEST_KEY, "private-school-id", "private-account", "<html>", "schoolSubmission", "externalId"))
                assertFalse(body.contains(blocked))
            body
        }
        assertTrue(bodies.take(3).none { "虚构课" in it || "虚构作业" in it })
        assertFalse("虚构作业" in bodies[3])
        val messages = org.json.JSONObject(bodies.last()).getJSONArray("messages")
        val payloads = (0 until messages.length()).map { messages.getJSONObject(it) }
            .filter { it.getString("role") == "tool" }.map { org.json.JSONObject(it.getString("content")) }
        assertEquals(2, payloads.size)
        fun org.json.JSONObject.fields(vararg expected: String) =
            assertEquals(expected.toSet(), keys().asSequence().toSet())
        payloads.first().fields("semesterConfigured", "semesterStartDate", "currentWeek", "courses")
        val course = payloads.first().getJSONArray("courses").getJSONObject(0)
        course.fields("courseId", "title", "teacher", "schedules")
        course.getJSONArray("schedules").getJSONObject(0).fields("scheduleId", "dayOfWeek", "startPeriod", "endPeriod", "weeksMask", "weeksText", "location")
        payloads.last().fields("tasks")
        payloads.last().getJSONArray("tasks").getJSONObject(0).fields("id", "version", "title", "type", "dueAt", "courseId", "courseName", "completed")
        assertEquals(0, gateway.writes)
    }

    // ---- ModelAdapter ----

    @Test fun successParsesContentAndUsageAndSendsBearerToken() = runTest {
        startServer()
        val s0 = store()
        val s = prepare(s0)
        server.enqueue(ok(chatBody()))
        val result = adapter(s0).chatCompletion(s.normalizedEndpoint, s.revision, "test-model",
            listOf(ModelAdapter.Message("user", "ping")))
        val success = result as ModelAdapter.CompletionResult.Success
        assertEquals("pong", success.completion.content)
        assertTrue(success.completion.toolCalls.isEmpty())
        assertEquals(7, success.completion.usage?.totalTokens)
        val request = server.takeRequest(5, TimeUnit.SECONDS) ?: error("no request arrived")
        assertEquals("POST", request.method)
        assertEquals("/v1/chat/completions", request.path)
        assertEquals("Bearer $TEST_KEY", request.getHeader("Authorization"))
        val sent = request.body.readUtf8()
        assertTrue(sent.contains("\"max_tokens\":2048"))
        assertTrue(sent.contains("\"stream\":false"))
        assertFalse(sent.contains("tools"))
    }

    @Test fun requestIncludesToolsAndToolChoiceWhenProvided() = runTest {
        startServer()
        val s0 = store()
        val s = prepare(s0)
        server.enqueue(ok(chatBody(content = null, toolName = "get_weather")))
        val result = adapter(s0).chatCompletion(s.normalizedEndpoint, s.revision, "test-model",
            listOf(ModelAdapter.Message("user", "ping")),
            listOf(ModelAdapter.ToolDefinition("get_weather", "probe", """{"type":"object","properties":{"city":{"type":"string"}}}""")))
        val success = result as ModelAdapter.CompletionResult.Success
        assertEquals("get_weather", success.completion.toolCalls.single().name)
        val sent = takeBody()
        assertTrue(sent.contains("\"tool_choice\":\"auto\""))
        assertTrue(sent.contains("\"get_weather\""))
        assertTrue(sent.contains("\"type\":\"object\""))
        assertEquals(1, server.requestCount)
    }

    @Test fun redirectOnSameHostIsBlockedAndNeverFollowed() = runTest {
        startServer()
        val s0 = store()
        val s = prepare(s0)
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://127.0.0.1:${server.port}/v2/chat/completions"))
        server.enqueue(ok(chatBody()))
        val result = adapter(s0).chatCompletion(s.normalizedEndpoint, s.revision, "test-model", listOf(ModelAdapter.Message("user", "ping")))
        assertEquals(AiProbeErrorCode.REDIRECT_BLOCKED, (result as ModelAdapter.CompletionResult.Failure).code)
        assertFalse(result.retryable)
        assertEquals(1, server.requestCount) // 绝不跟随重定向二次请求，密钥不外跳。
    }

    /** 跨 host/scheme 重定向同样必须阻断，且目标 host 一次请求都收不到。 */
    @Test fun crossHostRedirectIsBlockedAndTargetNeverContacted() = runTest {
        startServer()
        val s0 = store()
        val s = prepare(s0)
        val other = MockWebServer().apply { start() }
        try {
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/v1/chat/completions").toString()))
            server.enqueue(ok(chatBody()))
            val result = adapter(s0).chatCompletion(s.normalizedEndpoint, s.revision, "test-model", listOf(ModelAdapter.Message("user", "ping")))
            assertEquals(AiProbeErrorCode.REDIRECT_BLOCKED, (result as ModelAdapter.CompletionResult.Failure).code)
            assertEquals(0, other.requestCount)
            assertEquals(1, server.requestCount)
        } finally { other.close() }
    }

    /** URI 可解析但 OkHttp 拒收的地址（IPv6 zone-id）必须映射为 INVALID_URL，不能逃逸成崩溃。 */
    @Test fun endpointRejectedByOkHttpMapsToInvalidUrl() = runTest {
        startServer()
        val s = store()
        // normalizeAiBaseUrl 允许带 zone-id 的 IPv6（URI 层合法），但 OkHttp HttpUrl 拒收；
        // 需完整保存配置使 token 可签发，才能走到 Request.Builder.url() 的拒绝路径。
        val bad = "https://[::1%25eth0]/v1"
        val configured = s.saveConfig(AiConfigDraft(
            AiProtocol.OPENAI_COMPATIBLE_CHAT_COMPLETIONS, bad, "test-model", ApiKeySaveMode.SESSION_ONLY,
        )).getOrThrow()
        s.saveKey(SecretKeyInput(TEST_KEY), ApiKeySaveMode.SESSION_ONLY, configured.revision).getOrThrow()
        val consented = s.recordConsent(s.config.value.normalizedEndpoint, s.config.value.revision).getOrThrow()
        val result = adapter(s).chatCompletion(
            consented.normalizedEndpoint, consented.revision, "test-model", listOf(ModelAdapter.Message("user", "ping")),
        )
        assertEquals(AiProbeErrorCode.INVALID_URL, (result as ModelAdapter.CompletionResult.Failure).code)
        assertEquals(0, server.requestCount)
    }

    @Test fun httpStatusMapsToContractErrorCodes() = runTest {
        startServer()
        val cases = listOf(
            Triple(401, AiProbeErrorCode.AUTH_FAILED, false),
            Triple(403, AiProbeErrorCode.AUTH_FAILED, false),
            Triple(404, AiProbeErrorCode.MODEL_NOT_FOUND, false),
            Triple(402, AiProbeErrorCode.QUOTA_EXCEEDED, false),
            Triple(429, AiProbeErrorCode.RATE_LIMITED, true),
            Triple(400, AiProbeErrorCode.UNSUPPORTED_PROTOCOL, false),
            Triple(503, AiProbeErrorCode.NETWORK_OR_TIMEOUT, true),
            Triple(500, AiProbeErrorCode.NETWORK_OR_TIMEOUT, true),
            Triple(418, AiProbeErrorCode.UNKNOWN, false),
        )
        for ((code, expected, retryable) in cases) {
            val s0 = store()
            val s = prepare(s0)
            server.enqueue(status(code, "{\"error\":{\"message\":\"boom\"}}"))
            val result = adapter(s0).chatCompletion(s.normalizedEndpoint, s.revision, "test-model", listOf(ModelAdapter.Message("user", "ping")))
            val failure = result as ModelAdapter.CompletionResult.Failure
            assertEquals("HTTP $code", expected, failure.code)
            assertEquals("HTTP $code retryable", retryable, failure.retryable)
            takeBody()
        }
    }

    /** 只有 §2.2 白名单内的失败允许自动重试：429/503 是，500 与 200 空 choices 不是。 */
    @Test fun autoRetryWhitelistMatchesA01Section22() = runTest {
        startServer()
        for ((code, autoRetry) in listOf(429 to true, 503 to true, 500 to false, 502 to false)) {
            val s0 = store()
            val s = prepare(s0)
            server.enqueue(status(code))
            val failure = adapter(s0).chatCompletion(s.normalizedEndpoint, s.revision, "test-model", listOf(ModelAdapter.Message("user", "ping")))
                as ModelAdapter.CompletionResult.Failure
            assertEquals("HTTP $code autoRetry", autoRetry, failure.autoRetry)
            takeBody()
        }
        val s0 = store()
        val s = prepare(s0)
        server.enqueue(ok("{\"choices\":[]}"))
        val empty = adapter(s0).chatCompletion(s.normalizedEndpoint, s.revision, "test-model", listOf(ModelAdapter.Message("user", "ping")))
            as ModelAdapter.CompletionResult.Failure
        assertFalse("200 + 空 choices 已计费，不得自动重试", empty.autoRetry)
        assertTrue(empty.retryable) // 仍允许用户手动重试
        takeBody()
    }

    @Test fun quotaErrorBodyMapsToQuotaExceeded() = runTest {
        startServer()
        val s0 = store()
        val s = prepare(s0)
        server.enqueue(status(500, "{\"error\":{\"message\":\"insufficient quota for this account\"}}"))
        val result = adapter(s0).chatCompletion(s.normalizedEndpoint, s.revision, "test-model", listOf(ModelAdapter.Message("user", "ping")))
        assertEquals(AiProbeErrorCode.QUOTA_EXCEEDED, (result as ModelAdapter.CompletionResult.Failure).code)
    }

    @Test fun toolUnsupported400BodyMapsToToolCallUnsupported() = runTest {
        startServer()
        val s0 = store()
        val s = prepare(s0)
        server.enqueue(status(400, "{\"error\":{\"message\":\"tools not supported by this model\"}}"))
        val result = adapter(s0).chatCompletion(s.normalizedEndpoint, s.revision, "test-model", listOf(ModelAdapter.Message("user", "ping")))
        assertEquals(AiProbeErrorCode.TOOL_CALL_UNSUPPORTED, (result as ModelAdapter.CompletionResult.Failure).code)
    }

    /** DeepSeek 实测：模型不存在返回 400 而非 404，须分项为 MODEL_NOT_FOUND（R09）。 */
    @Test fun modelNotExist400BodyMapsToModelNotFound() = runTest {
        startServer()
        val s0 = store()
        val s = prepare(s0)
        val deepSeekBody = """{"error":{"message":"The supported API model names are deepseek-flash, deepseek-v4-pro, """ +
            """but you passed deepseek-nonexistent-model. (request_id: 51d46bdc-e5f6-457f-b697-867e8dfa3600)",""" +
            """"type":"invalid_request_error","param":null,"code":"invalid_request_error"}}"""
        server.enqueue(status(400, deepSeekBody))
        val result = adapter(s0).chatCompletion(s.normalizedEndpoint, s.revision, "missing-model", listOf(ModelAdapter.Message("user", "ping")))
        assertEquals(AiProbeErrorCode.MODEL_NOT_FOUND, (result as ModelAdapter.CompletionResult.Failure).code)
        assertFalse(result.userMessage.contains("deepseek-nonexistent-model")) // 不回显用户输入/服务商原文
    }

    /** 智谱（BigModel）实测：400 报文为中文“模型不存在”，同样须分项为 MODEL_NOT_FOUND。 */
    @Test fun bigModelChineseModelNotExist400MapsToModelNotFound() = runTest {
        startServer()
        val s0 = store()
        val s = prepare(s0)
        server.enqueue(status(400, "{\"error\":{\"code\":\"1211\",\"message\":\"模型不存在，请检查模型代码。\"}}"))
        val result = adapter(s0).chatCompletion(s.normalizedEndpoint, s.revision, "glm-nonexistent-model", listOf(ModelAdapter.Message("user", "ping")))
        assertEquals(AiProbeErrorCode.MODEL_NOT_FOUND, (result as ModelAdapter.CompletionResult.Failure).code)
    }

    /**
     * 400 误判回归：普通参数错误报文里出现 “model” 与 “passed” 不得判成 MODEL_NOT_FOUND；
     * 网关回显请求体（含我们发的 `"model":"..."`）时同样不得误判。
     */
    @Test fun parameterErrorMentioningModelAndPassedIsNotModelNotFound() = runTest {
        startServer()
        val s0 = store()
        val s = prepare(s0)
        val bodies = listOf(
            """{"error":{"message":"Invalid schema for function 'weather_model': parameter 'city' was not passed"}}""",
            """{"error":{"message":"invalid value","request_body":"{\"model\":\"test-model\",\"passed\":true}"}}""",
            """{"error":{"message":"请检查模型名称与调用参数"}}""",
        )
        for (body in bodies) {
            server.enqueue(status(400, body))
            val result = adapter(s0).chatCompletion(s.normalizedEndpoint, s.revision, "test-model", listOf(ModelAdapter.Message("user", "ping")))
            val failure = result as ModelAdapter.CompletionResult.Failure
            assertNotEquals("body=$body", AiProbeErrorCode.MODEL_NOT_FOUND, failure.code)
            takeBody()
        }
    }

    /** error 字段为数组形态时也要能解析出模型错误码。 */
    @Test fun errorArrayShapeIsParsed() = runTest {
        startServer()
        val s0 = store()
        val s = prepare(s0)
        server.enqueue(status(400, "{\"error\":[{\"message\":\"模型不存在，请检查模型代码。\"}]}"))
        val result = adapter(s0).chatCompletion(s.normalizedEndpoint, s.revision, "test-model", listOf(ModelAdapter.Message("user", "ping")))
        assertEquals(AiProbeErrorCode.MODEL_NOT_FOUND, (result as ModelAdapter.CompletionResult.Failure).code)
    }

    @Test fun malformedBodiesMapToResponseMalformed() = runTest {
        startServer()
        val s0 = store()
        val s = prepare(s0)
        for (body in listOf("not-json", "{\"choices\":[]}", "{\"choices\":[{\"message\":{\"content\":\"\"}}]}",
                "{\"choices\":[{\"message\":{\"tool_calls\":[{\"function\":{\"name\":\"t\",\"arguments\":\"not-json\"}}]}}]}")) {
            server.enqueue(ok(body))
            val result = adapter(s0).chatCompletion(s.normalizedEndpoint, s.revision, "test-model", listOf(ModelAdapter.Message("user", "ping")))
            assertEquals("body=$body", AiProbeErrorCode.RESPONSE_MALFORMED, (result as ModelAdapter.CompletionResult.Failure).code)
            takeBody()
        }
    }

    @Test fun staleRevisionNeverSendsNetworkRequest() = runTest {
        startServer()
        val s0 = store()
        val s = prepare(s0)
        val result = adapter(s0).chatCompletion(s.normalizedEndpoint, s.revision + 1, "test-model", listOf(ModelAdapter.Message("user", "ping")))
        assertEquals(AiProbeErrorCode.STALE_CONFIG, (result as ModelAdapter.CompletionResult.Failure).code)
        assertEquals(0, server.requestCount)
    }

    @Test fun timeoutMapsToRetryableButNotAutoRetry() = runTest {
        startServer()
        val s0 = store()
        val s = prepare(s0)
        // NO_RESPONSE：连接建立后永不响应，触发客户端读超时（bodyDelay 在 h2 下不可靠）。
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val result = adapter(s0, timeouts = true).chatCompletion(s.normalizedEndpoint, s.revision, "test-model", listOf(ModelAdapter.Message("user", "ping")))
        val failure = result as ModelAdapter.CompletionResult.Failure
        assertEquals(AiProbeErrorCode.NETWORK_OR_TIMEOUT, failure.code)
        assertTrue(failure.retryable)
        assertFalse("超时后请求可能已受理计费，不得自动重试", failure.autoRetry)
    }

    /** 协程取消必须以 CancellationException 传播，不能被吞成一次普通失败（影响 R08）。 */
    @Test fun cancellationPropagatesAndProducesNoResult() = runTest {
        startServer()
        val s0 = store()
        val s = prepare(s0)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val adapter = adapter(s0)
        val outcome = AtomicReference<Any?>(null)
        val job = launch(Dispatchers.IO) {
            try {
                outcome.set(adapter.chatCompletion(s.normalizedEndpoint, s.revision, "test-model", listOf(ModelAdapter.Message("user", "ping"))))
            } catch (c: CancellationException) {
                throw c
            }
        }
        // 等请求真正发出（requestCount 在连接建立时递增），再取消，确保取消发生在途。
        val deadline = System.currentTimeMillis() + 5_000
        while (server.requestCount == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(1, server.requestCount)
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertNull("取消后不得产出任何 CompletionResult", outcome.get())
    }

    /** 非法工具 Schema 必须在签发凭据之前失败：token 不得被签发，且不发请求。 */
    @Test fun invalidToolSchemaFailsBeforeCredentialIssued() = runTest {
        startServer()
        val s0 = store()
        val s = prepare(s0)
        val result = adapter(s0).chatCompletion(s.normalizedEndpoint, s.revision, "test-model",
            listOf(ModelAdapter.Message("user", "ping")),
            listOf(ModelAdapter.ToolDefinition("bad", "d", "{invalid")))
        assertEquals(AiProbeErrorCode.UNSUPPORTED_PROTOCOL, (result as ModelAdapter.CompletionResult.Failure).code)
        assertEquals(0, server.requestCount)
        // token 已被正常关闭：再次解析仍可签发新 token（未被悬空占用）。
        assertNotNull(s0.authProvider.resolveForEndpoint(s.normalizedEndpoint, s.revision))
    }

    /** 注入带 Cookie/重定向的客户端也必须被硬化：不跟随、不带 Cookie。 */
    @Test fun injectedClientIsHardenedAgainstCookiesAndRedirects() = runTest {
        startServer()
        val s0 = store()
        val s = prepare(s0)
        val hostile = trustingClient().newBuilder().followRedirects(true).cookieJar(object : okhttp3.CookieJar {
            override fun saveFromResponse(url: okhttp3.HttpUrl, cookies: List<okhttp3.Cookie>) {}
            override fun loadForRequest(url: okhttp3.HttpUrl) = listOf(
                okhttp3.Cookie.Builder().domain("127.0.0.1").path("/").name("session").value("leak").build(),
            )
        }).build()
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://127.0.0.1:${server.port}/v2"))
        server.enqueue(ok(chatBody()))
        val result = ModelAdapter(s0.authProvider, hostile).chatCompletion(
            s.normalizedEndpoint, s.revision, "test-model", listOf(ModelAdapter.Message("user", "ping")),
        )
        assertEquals(AiProbeErrorCode.REDIRECT_BLOCKED, (result as ModelAdapter.CompletionResult.Failure).code)
        val request = server.takeRequest(5, TimeUnit.SECONDS) ?: error("no request")
        assertNull("模型请求不得携带任何 Cookie", request.getHeader("Cookie"))
        assertEquals(1, server.requestCount)
    }

    /** 超大响应体不得拖垮内存，映射为明确的格式错误。 */
    @Test fun oversizedResponseIsRejected() = runTest {
        startServer()
        val s0 = store()
        val s = prepare(s0)
        val huge = "x".repeat(2 * 1024 * 1024 + 10)
        server.enqueue(ok("{\"choices\":[{\"message\":{\"content\":\"$huge\"}}]}"))
        val result = adapter(s0).chatCompletion(s.normalizedEndpoint, s.revision, "test-model", listOf(ModelAdapter.Message("user", "ping")))
        assertEquals(AiProbeErrorCode.RESPONSE_MALFORMED, (result as ModelAdapter.CompletionResult.Failure).code)
    }

    // ---- RealAiProbePort ----

    @Test fun connectionProbeMissingKeyFailsWithoutTrafficThenPassesAndWritesVerification() = runTest {
        startServer()
        val s = store()
        val port = RealAiProbePort(s, adapter(s))
        // 完全空配置：无地址优先判 INVALID_URL（连端点都没有时无密钥也无意义）。
        assertEquals(AiProbeErrorCode.INVALID_URL, (port.testConnection(s.config.value.revision) as AiProbeResult.Failed).code)
        assertEquals(0, server.requestCount)
        // 保存地址与模型但未保存密钥：MISSING_KEY，且仍零请求。
        val configured = s.saveConfig(AiConfigDraft(
            AiProtocol.OPENAI_COMPATIBLE_CHAT_COMPLETIONS, baseUrl(), "test-model", ApiKeySaveMode.SESSION_ONLY,
        )).getOrThrow()
        assertEquals(AiProbeErrorCode.MISSING_KEY, (port.testConnection(configured.revision) as AiProbeResult.Failed).code)
        assertEquals(0, server.requestCount)
        val prepared = prepare(s)
        server.enqueue(ok(chatBody()))
        val passed = port.testConnection(prepared.revision) as AiProbeResult.Passed
        assertEquals(prepared.revision, passed.configRevision)
        assertEquals(5, passed.usage?.promptTokens)
        assertEquals(prepared.revision, s.config.value.lastVerifiedConnectionRevision)
        assertNull(s.config.value.lastVerifiedToolsRevision)
        // 401 → 失败并清除通过标记。
        server.enqueue(status(401))
        val failed = port.testConnection(prepared.revision) as AiProbeResult.Failed
        assertEquals(AiProbeErrorCode.AUTH_FAILED, failed.code)
        assertNull(s.config.value.lastVerifiedConnectionRevision)
    }

    /** 连接探测实际发出 max_tokens=64 且不含 tools；工具探测发出 2048 且含虚构工具。 */
    @Test fun probeSendsExpectedMaxTokensAndFictionalToolsOnly() = runTest {
        startServer()
        val s = store()
        val prepared = prepare(s)
        val port = RealAiProbePort(s, adapter(s))
        server.enqueue(ok(chatBody()))
        port.testConnection(prepared.revision)
        val connectionBody = takeBody()
        assertTrue(connectionBody.contains("\"max_tokens\":64"))
        assertTrue(connectionBody.contains("\"stream\":false"))
        assertFalse(connectionBody.contains("\"tools\""))

        server.enqueue(ok(chatBody(content = null, toolName = "get_weather")))
        port.testToolCalling(prepared.revision)
        val toolBody = takeBody()
        assertTrue(toolBody.contains("\"max_tokens\":2048"))
        assertTrue(toolBody.contains("\"tool_choice\":\"auto\""))
        assertTrue(toolBody.contains("\"name\":\"get_weather\""))
        assertTrue(toolBody.contains("\"required\":[\"city\"]"))
        // R11 红线 5：探测请求只含虚构数据，不含任何课程/任务字段。
        assertFalse(toolBody.contains("课程") || toolBody.contains("任务") || toolBody.contains("课表"))
    }

    @Test fun toolProbeRequiresRealToolCallsAndWritesToolsVerification() = runTest {
        startServer()
        val s = store()
        val prepared = prepare(s)
        val port = RealAiProbePort(s, adapter(s))
        // 返回纯文本 → 未返回工具调用，不回写 tools 标记（也不动 connection 标记）。
        server.enqueue(ok(chatBody(content = "北京今天晴")))
        val unsupported = port.testToolCalling(prepared.revision) as AiProbeResult.Failed
        assertEquals(AiProbeErrorCode.TOOL_CALL_UNSUPPORTED, unsupported.code)
        assertNull(s.config.value.lastVerifiedToolsRevision)
        assertNull(s.config.value.lastVerifiedConnectionRevision)
        // 返回合法 tool_calls → 通过并只回写 tools 标记。
        server.enqueue(ok(chatBody(content = null, toolName = "get_weather")))
        val passed = port.testToolCalling(prepared.revision) as AiProbeResult.Passed
        assertEquals(prepared.revision, s.config.value.lastVerifiedToolsRevision)
        assertNull(s.config.value.lastVerifiedConnectionRevision)
        assertTrue(passed.summary.contains(s.config.value.targetHost))
    }

    /** 工具探测遇到 content 为空且无 tool_calls：口径是“响应畸形”，不得误写通过或误判不支持。 */
    @Test fun toolProbeWithEmptyContentIsMalformedNotUnsupported() = runTest {
        startServer()
        val s = store()
        val prepared = prepare(s)
        val port = RealAiProbePort(s, adapter(s))
        server.enqueue(ok(chatBody(content = "")))
        val failed = port.testToolCalling(prepared.revision) as AiProbeResult.Failed
        assertEquals(AiProbeErrorCode.RESPONSE_MALFORMED, failed.code)
        assertNull(s.config.value.lastVerifiedToolsRevision)
    }

    @Test fun retryableFailureWithoutUsageRetriesExactlyOnce() = runTest {
        startServer()
        val s = store()
        val prepared = prepare(s)
        val port = RealAiProbePort(s, adapter(s))
        server.enqueue(status(429))
        server.enqueue(ok(chatBody()))
        val passed = port.testConnection(prepared.revision) as AiProbeResult.Passed
        assertEquals(prepared.revision, passed.configRevision)
        assertEquals(2, server.requestCount)
    }

    /** §2.2 “至多 1 次”：连续两次 429 后仍失败，且总共只发 2 次请求。 */
    @Test fun probeRetryIsCappedAtOneAttempt() = runTest {
        startServer()
        val s = store()
        val prepared = prepare(s)
        val port = RealAiProbePort(s, adapter(s))
        server.enqueue(status(429))
        server.enqueue(status(429))
        val failed = port.testConnection(prepared.revision) as AiProbeResult.Failed
        assertEquals(AiProbeErrorCode.RATE_LIMITED, failed.code)
        assertEquals(2, server.requestCount)
        assertNull(s.config.value.lastVerifiedConnectionRevision)
    }

    @Test fun retryableFailureWithUsageDoesNotRetryPaidRequest() = runTest {
        startServer()
        val s = store()
        val prepared = prepare(s)
        val port = RealAiProbePort(s, adapter(s))
        server.enqueue(status(429, "{\"choices\":[],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":2,\"total_tokens\":7}}"))
        val failed = port.testConnection(prepared.revision) as AiProbeResult.Failed
        assertEquals(AiProbeErrorCode.RATE_LIMITED, failed.code)
        assertEquals(1, server.requestCount)
    }

    /** 500 不在 §2.2 白名单：只发一次，交给用户手动重试。 */
    @Test fun serverErrorIsNotAutoRetried() = runTest {
        startServer()
        val s = store()
        val prepared = prepare(s)
        val port = RealAiProbePort(s, adapter(s))
        server.enqueue(status(500, "{\"error\":{\"message\":\"internal error\"}}"))
        val failed = port.testConnection(prepared.revision) as AiProbeResult.Failed
        assertEquals(AiProbeErrorCode.NETWORK_OR_TIMEOUT, failed.code)
        assertEquals(1, server.requestCount)
    }

    @Test fun staleRevisionReturnsCancelledAndNeverWrites() = runTest {
        startServer()
        val s = store()
        val prepared = prepare(s)
        val port = RealAiProbePort(s, adapter(s))
        val cancelled = port.testConnection(prepared.revision + 5)
        assertTrue(cancelled is AiProbeResult.Cancelled)
        assertEquals(0, server.requestCount)
        assertNull(s.config.value.lastVerifiedConnectionRevision)
    }

    /**
     * 探测在途时配置被替换：结果按取消处理，两个标记都不回写。
     *
     * 注意：等待必须在真实时间上进行。`runTest` 的虚拟时间会在调度器空闲时瞬间快进，
     * 直接 `withTimeout { outcome.await() }` 会在网络线程返回前就判超时（CI 偶发红）。
     */
    @Test fun configChangeWhileProbeInFlightCancelsAndNeverWrites() = runTest {
        startServer()
        val s = store()
        val prepared = prepare(s)
        val port = RealAiProbePort(s, adapter(s))
        val gate = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                gate.await(10, TimeUnit.SECONDS)
                return MockResponse().setResponseCode(200).setBody(chatBody())
            }
        }
        val outcome = CompletableDeferred<AiProbeResult>()
        val job = launch(Dispatchers.IO) { outcome.complete(port.testConnection(prepared.revision)) }
        val deadline = System.currentTimeMillis() + 5_000
        while (server.requestCount == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(1, server.requestCount)
        s.saveConfig(AiConfigDraft(
            AiProtocol.OPENAI_COMPATIBLE_CHAT_COMPLETIONS, baseUrl().replace("/v1", "/v2"), "test-model", ApiKeySaveMode.SESSION_ONLY,
        )).getOrThrow()
        gate.countDown()
        // 切到真实调度器再等：虚拟时间不作用于网络/IO 回调。
        val result = withContext(Dispatchers.Default.limitedParallelism(1)) {
            withTimeout(10_000) { outcome.await() }
        }
        assertTrue("配置已变更时应按取消处理，实际=$result", result is AiProbeResult.Cancelled)
        assertNull(s.config.value.lastVerifiedConnectionRevision)
        assertNull(s.config.value.lastVerifiedToolsRevision)
        job.join()
    }

    @Test fun consentRequiredBeforeAnyNetworkTraffic() = runTest {
        startServer()
        val s = store()
        s.saveConfig(AiConfigDraft(
            AiProtocol.OPENAI_COMPATIBLE_CHAT_COMPLETIONS, baseUrl(), "test-model", ApiKeySaveMode.SESSION_ONLY,
        )).getOrThrow()
        s.saveKey(SecretKeyInput(TEST_KEY), ApiKeySaveMode.SESSION_ONLY, s.config.value.revision).getOrThrow()
        val port = RealAiProbePort(s, adapter(s))
        val failed = port.testConnection(s.config.value.revision) as AiProbeResult.Failed
        assertEquals(AiProbeErrorCode.CONSENT_REQUIRED, failed.code)
        assertEquals(0, server.requestCount)
    }

    /** 实测风险：推理型模型在连接探测的小 max_tokens 下可能只有思考内容、content 为空，但连通性正常。 */
    @Test fun connectionProbeTreatsEmptyContentAsReachable() = runTest {
        startServer()
        val s = store()
        val prepared = prepare(s)
        val port = RealAiProbePort(s, adapter(s))
        server.enqueue(ok("{\"choices\":[{\"message\":{\"content\":\"\",\"finish_reason\":\"length\"}}]," +
            "\"usage\":{\"prompt_tokens\":31,\"completion_tokens\":16,\"total_tokens\":47}}"))
        val passed = port.testConnection(prepared.revision) as AiProbeResult.Passed
        assertEquals(prepared.revision, s.config.value.lastVerifiedConnectionRevision)
        assertEquals(31, passed.usage?.promptTokens)
    }

    /** 红线 #1/#2 回归：任何失败结果都不得带出密钥样字符串或服务商原文。 */
    @Test fun failureResultsNeverLeakSecretOrProviderText() = runTest {
        startServer()
        val s0 = store()
        val s = prepare(s0)
        val bodies = listOf(
            401 to "{\"error\":{\"message\":\"Incorrect API key provided: $TEST_KEY\"}}",
            400 to "{\"error\":{\"message\":\"bad request with $TEST_KEY inside\"}}",
            429 to "{\"error\":{\"message\":\"rate limited $TEST_KEY\"}}",
        )
        for ((code, body) in bodies) {
            server.enqueue(status(code, body))
            val result = adapter(s0).chatCompletion(s.normalizedEndpoint, s.revision, "test-model", listOf(ModelAdapter.Message("user", "ping")))
            val failure = result as ModelAdapter.CompletionResult.Failure
            assertFalse("HTTP $code userMessage", failure.userMessage.contains(TEST_KEY))
            assertFalse("HTTP $code toString", failure.toString().contains(TEST_KEY))
            takeBody()
        }
    }

    private companion object { const val TEST_KEY = "{{SECRET_probe88a1}}" }
}