package com.coursekeeper.data.ai

import com.coursekeeper.ai.AiProbeErrorCode
import com.coursekeeper.ai.TokenUsage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * F 的模型网络层（A01 §二/§4.2）：唯一负责与 OPENAI_COMPATIBLE_CHAT_COMPLETIONS 端点
 * 的 HTTP/JSON 交互。独立 OkHttpClient（无 CookieJar、不跟随重定向），凭据只经
 * [ModelAuthProvider] 窄口按次解析，明文 Key 不进入本类任何字段。
 * 探测（[RealAiProbePort]）与后续 C 的 AgentRuntime 共用本适配器。
 *
 * 线程约定：响应读取与 JSON 解析在 [ioDispatcher] 执行，调用方可在 Main 上直接调用。
 */
internal class ModelAdapter(
    private val authProvider: ModelAuthProvider,
    client: OkHttpClient? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /**
     * 会话消息。[toolCalls] 非空表示这是模型的工具调用回合（需要原样回填给下一次请求），
     * [toolCallId] 非空表示这是工具执行结果（role=tool）。两字段默认空，探测与普通对话不受影响。
     */
    data class Message(
        val role: String,
        val content: String,
        val toolCalls: List<ToolCallRequest> = emptyList(),
        val toolCallId: String? = null,
    )

    /** tools 字段定义；[parametersJson] 必须是合法 JSON Schema 对象文本。 */
    data class ToolDefinition(val name: String, val description: String, val parametersJson: String)

    data class ToolCallRequest(val id: String, val name: String, val argumentsJson: String)

    data class Completion(val content: String?, val toolCalls: List<ToolCallRequest>, val usage: TokenUsage?)

    sealed interface CompletionResult {
        data class Success(val completion: Completion) : CompletionResult

        /**
         * [retryable] 仅表达“用户手动重试可能有意义”；[autoRetry] 严格按 A01 §2.2 白名单
         * （连接建立前失败 / 429 / 503 且未返回内容），只有它为真才允许自动重发，
         * 避免对可能已受理计费的请求重复扣费。
         */
        data class Failure(
            val code: AiProbeErrorCode,
            val userMessage: String,
            val retryable: Boolean,
            val autoRetry: Boolean = false,
            val usage: TokenUsage? = null,
        ) : CompletionResult
    }

    init {
        // 注入客户端只允许作为传输层替身（TLS 桩/测试）；带 Authenticator（默认 Authenticator.NONE
        // 除外）或拦截器的客户端可能在 401 后自动重发（含 Authorization 头），与“不自动重试付费请求”冲突。
        require(client == null || (client.authenticator === okhttp3.Authenticator.NONE &&
            client.interceptors.isEmpty() && client.networkInterceptors.isEmpty())) {
            "ModelAdapter client must not carry authenticators or interceptors"
        }
    }

    // 安全硬化不依赖调用方传入的客户端：无论是否注入 client，都强制关闭重定向跟随与 Cookie，
    // 防止密钥经重定向外跳或共享教务登录态；超时采用传入值并受 callTimeout 总闸约束。
    private val client = (client ?: OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()).newBuilder()
        .cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false)
        .followSslRedirects(false)
        // §2.2 单项超时之和可叠加，callTimeout 作为单次请求总闸。
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    /**
     * 非流式 Chat Completions 调用；取消即断开底层连接并向上传播 [CancellationException]。
     * [allowEmptyContent] 供连接探测使用：推理型模型在小 max_tokens 下可能只产出思考内容、
     * `content` 为空但连通性正常，此时不应误判为响应畸形。
     */
    suspend fun chatCompletion(
        normalizedEndpoint: String,
        configRevision: Long,
        model: String,
        messages: List<Message>,
        tools: List<ToolDefinition> = emptyList(),
        maxTokens: Int = 2048,
        allowEmptyContent: Boolean = false,
    ): CompletionResult {
        // 请求体是纯字符串构造，必须在签发凭据之前完成：非法工具 Schema 等异常不应留下未擦除的 token。
        val body = try {
            buildRequestBody(model, messages, tools, maxTokens)
        } catch (_: JSONException) {
            return CompletionResult.Failure(
                AiProbeErrorCode.UNSUPPORTED_PROTOCOL, "工具定义格式无效，请检查本地工具声明", retryable = false,
            )
        }
        val token = authProvider.resolveForEndpoint(normalizedEndpoint, configRevision)
            ?: return CompletionResult.Failure(
                AiProbeErrorCode.STALE_CONFIG, "配置已变更或密钥不可用，请重新保存并测试", retryable = false,
            )
        val request = try {
            // useForAuthorization 内部用完即擦除；finally 保证异常路径也不留明文副本。
            token.useForAuthorization { header ->
                Request.Builder()
                    .url(normalizedEndpoint)
                    .header("Authorization", header)
                    .header("Content-Type", "application/json")
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .build()
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            // 含已经被清除的 token（IllegalStateException）与 OkHttp 拒收的 URL（IllegalArgumentException）。
            return CompletionResult.Failure(
                AiProbeErrorCode.INVALID_URL, "接口地址无效或密钥已被清除，请检查后重新测试", retryable = false,
            )
        } finally {
            token.close()
        }
        val response = try {
            client.newCall(request).await()
        } catch (c: CancellationException) {
            throw c
        } catch (_: SocketTimeoutException) {
            // 请求可能已送达并被计费：不自动重试，仅提示用户手动重试。
            return CompletionResult.Failure(
                AiProbeErrorCode.NETWORK_OR_TIMEOUT, "连接模型服务超时，请检查网络后重试", retryable = true,
            )
        } catch (e: IOException) {
            // 仅明确连接建立前失败（DNS/握手前拒绝）才允许自动重试。
            val neverReached = e is ConnectException || e is UnknownHostException
            return CompletionResult.Failure(
                AiProbeErrorCode.NETWORK_OR_TIMEOUT, "无法连接模型服务，请检查网络或接口地址",
                retryable = true, autoRetry = neverReached,
            )
        }
        return withContext(ioDispatcher) {
            response.use { resp ->
                val rawBody = readBoundedBody(resp)
                if (rawBody == null) return@use CompletionResult.Failure(
                    AiProbeErrorCode.RESPONSE_MALFORMED, "服务端响应过大，已停止解析", retryable = false,
                )
                val usage = parseUsage(rawBody)
                // 额度不足可能被服务商包在 429/5xx 里（如 500 + insufficient_quota），需先于点级分流识别。
                val quotaInBody = isQuotaError(rawBody)
                when (resp.code) {
                    in 300..399 -> CompletionResult.Failure(
                        AiProbeErrorCode.REDIRECT_BLOCKED,
                        "模型服务返回重定向，已阻断以保护密钥；请确认接口地址为最终地址",
                        retryable = false,
                    )
                    401, 403 -> CompletionResult.Failure(
                        AiProbeErrorCode.AUTH_FAILED, "密钥鉴权失败，请检查或替换 API Key", retryable = false, usage = usage,
                    )
                    429 -> if (quotaInBody) CompletionResult.Failure(
                        AiProbeErrorCode.QUOTA_EXCEEDED, "服务账户额度不足，请前往服务商处理", retryable = false, usage = usage,
                    ) else CompletionResult.Failure(
                        AiProbeErrorCode.RATE_LIMITED, "请求被限流，请稍后重试",
                        retryable = true, autoRetry = true, usage = usage,
                    )
                    404 -> CompletionResult.Failure(
                        AiProbeErrorCode.MODEL_NOT_FOUND, "接口地址或模型不存在，请核对 Base URL 与模型名称",
                        retryable = false, usage = usage,
                    )
                    402 -> CompletionResult.Failure(
                        AiProbeErrorCode.QUOTA_EXCEEDED, "服务账户额度不足，请前往服务商处理", retryable = false, usage = usage,
                    )
                    400 -> errorBodyMapping(rawBody, usage)
                    503 -> if (quotaInBody) CompletionResult.Failure(
                        AiProbeErrorCode.QUOTA_EXCEEDED, "服务账户额度不足，请前往服务商处理", retryable = false, usage = usage,
                    ) else CompletionResult.Failure(
                        AiProbeErrorCode.NETWORK_OR_TIMEOUT, "模型服务暂时不可用，请稍后重试",
                        retryable = true, autoRetry = true, usage = usage,
                    )
                    in 500..599 -> if (quotaInBody) CompletionResult.Failure(
                        AiProbeErrorCode.QUOTA_EXCEEDED, "服务账户额度不足，请前往服务商处理", retryable = false, usage = usage,
                    ) else CompletionResult.Failure(
                        AiProbeErrorCode.NETWORK_OR_TIMEOUT, "模型服务暂时不可用，请稍后重试", retryable = true, usage = usage,
                    )
                    else -> if (resp.isSuccessful) {
                        parseCompletion(rawBody, usage, allowEmptyContent)
                    } else {
                        CompletionResult.Failure(
                            AiProbeErrorCode.UNKNOWN, "模型服务返回异常状态（HTTP ${resp.code}）", retryable = false, usage = usage,
                        )
                    }
                }
            }
        }
    }

    /**
     * 非 2xx 错误体分流。只对结构化字段（`error.message` / `error.code` / `error.type`）做匹配，
     * 不对整包 rawBody 做子串判断——多数网关会把请求体回显进错误报文，整包子串会误判。
     * 优先用 `error.code`（如智谱 `1211`）判定，关键词仅作兜底。
     */
    private fun errorBodyMapping(rawBody: String, usage: TokenUsage?): CompletionResult.Failure {
        val error = errorObject(rawBody)
        val message = (error?.optAsString("message") ?: "").lowercase(Locale.ROOT)
        val type = (error?.optAsString("type") ?: "").lowercase(Locale.ROOT)
        val code = (error?.optAsString("code") ?: "").lowercase(Locale.ROOT)
        val text = "$message $type"

        val quota = isQuotaError(rawBody)
        if (quota) return CompletionResult.Failure(
            AiProbeErrorCode.QUOTA_EXCEEDED, "服务账户额度不足，请前往服务商处理", retryable = false, usage = usage,
        )

        // 模型不存在：优先结构化 code，其次收窄的关键词（DeepSeek 英文列举 / 智谱中文）。
        val modelInvalid = code == "model_not_found" || code == "1211" ||
            text.contains("model names are") || text.contains("model not exist") ||
            text.contains("model does not exist") || text.contains("invalid model") ||
            text.contains("unsupported model") || text.contains("no such model") ||
            text.contains("模型不存在") || text.contains("不支持的模型") ||
            Regex("""but you passed [^.]*model""").containsMatchIn(text)
        if (modelInvalid) return CompletionResult.Failure(
            AiProbeErrorCode.MODEL_NOT_FOUND, "模型名称不存在，请核对服务商支持的模型标识", retryable = false, usage = usage,
        )

        val toolUnsupported = text.contains("tool") || text.contains("function") || text.contains("工具调用") ||
            (error?.optAsString("param").orEmpty().lowercase(Locale.ROOT).contains("tool"))
        if (toolUnsupported && (text.contains("not supported") || text.contains("unsupported") ||
                text.contains("not support") || text.contains("不支持"))) {
            return CompletionResult.Failure(
                AiProbeErrorCode.TOOL_CALL_UNSUPPORTED, "模型或服务不支持工具调用，不能启用 Agent", retryable = false, usage = usage,
            )
        }
        return CompletionResult.Failure(
            AiProbeErrorCode.UNSUPPORTED_PROTOCOL, "请求被拒绝，请核对接口地址与协议是否为 OpenAI 兼容 Chat Completions",
            retryable = false, usage = usage,
        )
    }

    /**
     * 额度不足判定：只认结构化 [`error.code`] 与明确的额度措辞，避免把 “insufficient capacity”
     * 这类可重试报文误判为额度不足。
     */
    private fun isQuotaError(rawBody: String): Boolean {
        val error = errorObject(rawBody) ?: return false
        val code = error.optAsString("code").lowercase(Locale.ROOT)
        if (code == "insufficient_quota" || code == "quota_exceeded" || code == "quota") return true
        val text = (error.optAsString("message") + " " + error.optAsString("type")).lowercase(Locale.ROOT)
        return text.contains("insufficient_quota") || text.contains("insufficient quota") ||
            text.contains("quota exceeded") || text.contains("exceeded your current quota") ||
            text.contains("额度不足")
    }

    /** 兼容 `error` 为对象或被包成数组两种形态；解析失败返回 null。 */
    private fun errorObject(rawBody: String): JSONObject? = try {
        val root = JSONObject(rawBody)
        when (val error = root.opt("error")) {
            is JSONObject -> error
            is JSONArray -> error.optJSONObject(0)
            else -> null
        }
    } catch (_: JSONException) { null }

    private fun parseCompletion(rawBody: String, usage: TokenUsage?, allowEmptyContent: Boolean): CompletionResult {
        val root = try { JSONObject(rawBody) } catch (_: JSONException) {
            return CompletionResult.Failure(AiProbeErrorCode.RESPONSE_MALFORMED, "模型返回格式异常，请重试或更换模型", retryable = false, usage = usage)
        }
        val choices = root.optJSONArray("choices") ?: return CompletionResult.Failure(
            AiProbeErrorCode.RESPONSE_MALFORMED, "模型返回缺少 choices 字段", retryable = false, usage = usage,
        )
        if (choices.length() == 0) return CompletionResult.Failure(
            // 响应已到达且可能已计费：仅允许用户手动重试。
            AiProbeErrorCode.RESPONSE_MALFORMED, "模型返回空 choices", retryable = true, usage = usage,
        )
        val message = choices.optJSONObject(0)?.optJSONObject("message") ?: return CompletionResult.Failure(
            AiProbeErrorCode.RESPONSE_MALFORMED, "模型返回缺少 message 字段", retryable = false, usage = usage,
        )
        val content = if (message.isNull("content")) null else message.optAsString("content")
        val toolCalls = mutableListOf<ToolCallRequest>()
        val calls = message.optJSONArray("tool_calls")
        if (calls != null) {
            for (i in 0 until calls.length()) {
                val call = calls.optJSONObject(i) ?: return CompletionResult.Failure(
                    AiProbeErrorCode.RESPONSE_MALFORMED, "模型返回 tool_calls 项格式异常", retryable = false, usage = usage,
                )
                val function = call.optJSONObject("function") ?: return CompletionResult.Failure(
                    AiProbeErrorCode.RESPONSE_MALFORMED, "模型返回 tool_calls 缺少 function", retryable = false, usage = usage,
                )
                val name = function.optAsString("name")
                val arguments = function.optAsString("arguments").ifBlank { "{}" }
                // 参数必须是合法 JSON（对象或数组），否则视为模型输出不稳定。
                val valid = try { JSONObject(arguments); true } catch (_: JSONException) {
                    try { JSONArray(arguments); true } catch (_: JSONException) { false }
                }
                if (!valid || name.isBlank()) return CompletionResult.Failure(
                    AiProbeErrorCode.RESPONSE_MALFORMED, "模型返回的工具调用参数不是合法 JSON", retryable = false, usage = usage,
                )
                toolCalls.add(ToolCallRequest(call.optAsString("id"), name, arguments))
            }
        }
        if (content.isNullOrBlank() && toolCalls.isEmpty() && !allowEmptyContent) return CompletionResult.Failure(
            AiProbeErrorCode.RESPONSE_MALFORMED, "模型未返回内容或工具调用", retryable = true, usage = usage,
        )
        return CompletionResult.Success(Completion(content, toolCalls, usage))
    }

    private fun parseUsage(rawBody: String): TokenUsage? = try {
        val usage = JSONObject(rawBody).optJSONObject("usage") ?: return null
        val prompt = usage.optIntOrNull("prompt_tokens")
        val completion = usage.optIntOrNull("completion_tokens")
        val total = usage.optIntOrNull("total_tokens")
        TokenUsage(prompt, completion, total).takeIf { it.isAvailable }
    } catch (_: JSONException) { null }

    /**
     * 有上限地读取响应体：用户可配置任意 Base URL，不能让超大响应拖垮内存。
     * 返回 null 表示超过 [MAX_RESPONSE_BYTES]。
     */
    private fun readBoundedBody(resp: Response): String? {
        val body = resp.body ?: return ""
        if (body.contentLength() > MAX_RESPONSE_BYTES) return null
        // Response.peekBody 会在上限内缓冲，不消费原 body；之后由外层 use 关闭。
        val peeked = resp.peekBody(MAX_RESPONSE_BYTES + 1)
        if (peeked.contentLength() > MAX_RESPONSE_BYTES) return null
        return peeked.string()
    }

    private fun buildRequestBody(
        model: String,
        messages: List<Message>,
        tools: List<ToolDefinition>,
        maxTokens: Int,
    ): String {
        val root = JSONObject()
            .put("model", model)
            .put("messages", JSONArray().apply {
                messages.forEach { message ->
                    val encoded = JSONObject().put("role", message.role)
                    if (message.toolCalls.isNotEmpty()) {
                        // 工具调用回合：content 允许为空，但 tool_calls 必须原样回填，否则下一轮 400。
                        encoded.put("content", if (message.content.isBlank()) JSONObject.NULL else message.content)
                        encoded.put("tool_calls", JSONArray().apply {
                            message.toolCalls.forEach { call ->
                                put(JSONObject()
                                    .put("id", call.id)
                                    .put("type", "function")
                                    .put("function", JSONObject()
                                        .put("name", call.name)
                                        .put("arguments", call.argumentsJson)))
                            }
                        })
                    } else {
                        encoded.put("content", message.content)
                        message.toolCallId?.let { encoded.put("tool_call_id", it) }
                    }
                    put(encoded)
                }
            })
            .put("max_tokens", maxTokens)
            .put("stream", false)
        if (tools.isNotEmpty()) {
            root.put("tool_choice", "auto")
            root.put("tools", JSONArray().apply {
                tools.forEach {
                    put(JSONObject()
                        .put("type", "function")
                        .put("function", JSONObject()
                            .put("name", it.name)
                            .put("description", it.description)
                            .put("parameters", JSONObject(it.parametersJson))))
                }
            })
        }
        return root.toString()
    }

    companion object {
        /** 2 MiB 足以容纳任意合理的错误报文与响应，超出即拒收。 */
        private const val MAX_RESPONSE_BYTES = 2L * 1024 * 1024
    }
}

private fun JSONObject.optAsString(key: String): String =
    if (isNull(key)) "" else optString(key, "")

private fun JSONObject.optIntOrNull(key: String): Int? =
    if (isNull(key) || !has(key)) null else optInt(key)

/**
 * 挂起执行 HTTP 调用；协程取消时立即 cancel 底层 Call，不留在途连接。
 * 取消后到达的 [Response] 由 `onCancellation` 回收，避免连接泄漏。
 */
private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) {
            // 取消后到达的响应直接回收，避免连接泄漏；resume 到已取消续体是 no-op。
            if (continuation.isActive) continuation.resume(response) else response.close()
        }
        override fun onFailure(call: Call, e: IOException) {
            // 取消触发的 onFailure 在已取消续体上会被忽略，不会掩盖 CancellationException。
            continuation.resumeWithException(e)
        }
    })
    continuation.invokeOnCancellation { cancel() }
}