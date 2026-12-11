package com.coursekeeper.data.ai

import com.coursekeeper.ai.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * F 的真实探测实现（A01 §4.2 契约二）：连接与工具能力两类测试均使用虚构提示词/虚构工具，
 * 绝不读取真实课表或任务。通过且 revision 未变时经 [AiCredentialStore.recordProbeResult]
 * 原子回写通过标记；迟到（revision 已变）一律返回 Cancelled 且不回写。
 *
 * 自动重试严格按 A01 §2.2 白名单执行（连接建立前失败 / 429 / 503 且未返回内容），
 * 同类探测单飞，避免重复点击发出并发付费请求。
 */
internal class RealAiProbePort(
    private val store: AiCredentialStore,
    private val adapter: ModelAdapter,
) : AiProbePort {
    private val connectionLock = Mutex()
    private val toolCallingLock = Mutex()

    override suspend fun testConnection(configRevision: Long): AiProbeResult =
        probe(AiProbeKind.CONNECTION, configRevision, connectionMessages, emptyList())

    override suspend fun testToolCalling(configRevision: Long): AiProbeResult =
        probe(AiProbeKind.TOOL_CALLING, configRevision, toolMessages, listOf(weatherTool))

    private suspend fun probe(
        kind: AiProbeKind,
        revision: Long,
        messages: List<ModelAdapter.Message>,
        tools: List<ModelAdapter.ToolDefinition>,
    ): AiProbeResult {
        val lock = if (kind == AiProbeKind.CONNECTION) connectionLock else toolCallingLock
        return lock.withLock { runProbe(kind, revision, messages, tools) }
    }

    private suspend fun runProbe(
        kind: AiProbeKind,
        revision: Long,
        messages: List<ModelAdapter.Message>,
        tools: List<ModelAdapter.ToolDefinition>,
    ): AiProbeResult {
        val config = store.awaitReady()
        if (config.revision != revision) return AiProbeResult.Cancelled(kind, revision)
        val code = when {
            config.normalizedEndpoint.isBlank() || config.modelName.isBlank() -> AiProbeErrorCode.INVALID_URL
            !config.hasUsableCredential -> AiProbeErrorCode.MISSING_KEY
            !config.hasConsentedCurrentEndpoint -> AiProbeErrorCode.CONSENT_REQUIRED
            else -> null
        }
        if (code != null) return AiProbeResult.Failed(kind, revision, code, preflightMessage(code), retryable = false)

        val startedAt = System.nanoTime()
        // 连接探测只需最小输出（省费用）；工具探测沿用 §2.2 冻结的 2048。
        // 实测推理型模型在过小 max_tokens 下 content 会被思考过程耗尽，故连接探测下限取 64。
        val maxTokens = if (kind == AiProbeKind.CONNECTION) 64 else 2048
        // 连接探测只验证“能连通、密钥有效、模型存在”，推理模型 content 为空也视为连通。
        val allowEmptyContent = kind == AiProbeKind.CONNECTION
        var attempt = adapter.chatCompletion(
            config.normalizedEndpoint, revision, config.modelName, messages, tools, maxTokens, allowEmptyContent,
        )
        if (attempt is ModelAdapter.CompletionResult.Failure && attempt.autoRetry && attempt.usage == null) {
            // A01 §2.2 白名单：连接建立前失败 / 429 / 503 且未返回内容，至多 1 次。
            attempt = adapter.chatCompletion(
                config.normalizedEndpoint, revision, config.modelName, messages, tools, maxTokens, allowEmptyContent,
            )
        }
        currentCoroutineContext().ensureActive() // 用户停止后以取消收场，不再产出迟到结果。
        val latencyMs = (System.nanoTime() - startedAt) / 1_000_000
        return when (val result = attempt) {
            is ModelAdapter.CompletionResult.Success -> when {
                kind == AiProbeKind.CONNECTION -> passed(kind, revision, latencyMs, result, "连接测试通过（${config.targetHost}）")
                result.completion.toolCalls.isEmpty() -> {
                    store.recordProbeResult(kind, revision, passed = false)
                    AiProbeResult.Failed(
                        kind, revision, AiProbeErrorCode.TOOL_CALL_UNSUPPORTED,
                        "模型未返回工具调用，不能启用 Agent；请更换支持工具调用的模型",
                        retryable = false, usage = result.completion.usage,
                    )
                }
                else -> passed(kind, revision, latencyMs, result, "工具能力测试通过（${config.targetHost}）")
            }
            is ModelAdapter.CompletionResult.Failure -> {
                // 配置在探测途中被替换时，适配器返回 STALE_CONFIG——这不是一次真实失败，按取消处理且不回写。
                if (result.code == AiProbeErrorCode.STALE_CONFIG) return AiProbeResult.Cancelled(kind, revision)
                store.recordProbeResult(kind, revision, passed = false)
                AiProbeResult.Failed(kind, revision, result.code, result.userMessage, result.retryable, result.usage)
            }
        }
    }

    private suspend fun passed(
        kind: AiProbeKind,
        revision: Long,
        latencyMs: Long,
        success: ModelAdapter.CompletionResult.Success,
        summary: String,
    ): AiProbeResult {
        val recorded = store.recordProbeResult(kind, revision, passed = true)
        if (!recorded) return AiProbeResult.Cancelled(kind, revision) // 回写时配置已变，不展示过时通过结果。
        return AiProbeResult.Passed(kind, revision, latencyMs, success.completion.usage, summary)
    }

    private fun preflightMessage(code: AiProbeErrorCode): String = when (code) {
        AiProbeErrorCode.INVALID_URL -> "请先保存有效的接口地址和模型名称"
        AiProbeErrorCode.MISSING_KEY -> "请先保存可用密钥"
        AiProbeErrorCode.CONSENT_REQUIRED -> "请先确认接收方与费用告知"
        else -> "配置未就绪，请检查后重试"
    }

    companion object {
        /** 连接探测：极简虚构提示词，最小化计费 token。 */
        private val connectionMessages = listOf(ModelAdapter.Message("user", "ping"))

        /** 工具探测：虚构天气工具与虚构提问，验证 tool_calls 合法性，不触碰真实数据。 */
        private val toolMessages = listOf(ModelAdapter.Message("user", "请调用 get_weather 工具查询城市：北京 的虚构天气。不要用文字回答。"))

        private val weatherTool = ModelAdapter.ToolDefinition(
            name = "get_weather",
            description = "探测用虚构工具：返回指定城市的天气（探测专用，不读取任何真实数据）。",
            parametersJson = """{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}""",
        )
    }
}