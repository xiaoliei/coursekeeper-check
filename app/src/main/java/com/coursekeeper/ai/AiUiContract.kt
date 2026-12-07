package com.coursekeeper.ai

import com.coursekeeper.agent.TaskWriteBinding
import com.coursekeeper.agent.TaskWriteModelView
import com.coursekeeper.agent.TaskWritePreview
import com.coursekeeper.agent.TaskWriteResult
import com.coursekeeper.agent.toModelView
import kotlinx.coroutines.flow.StateFlow
import java.net.URI
import java.util.Locale

enum class AiProtocol(val wireId: String, val label: String) {
    OPENAI_COMPATIBLE_CHAT_COMPLETIONS("openai_chat_completions", "OpenAI 兼容（Chat Completions 工具调用）"),
}

enum class ApiKeySaveMode(val label: String) {
    SESSION_ONLY("仅本次运行保存（默认）"),
    ENCRYPTED_PERSISTENT("加密保存在本机"),
}

enum class CredentialStatus { MISSING, SESSION_ONLY, ENCRYPTED_SAVED, RECOVERY_FAILED }

/** 只包含配置与脱敏的凭据状态，不承载 Key 明文。 */
data class AiConfigSnapshot(
    val revision: Long = 0L,
    val enabled: Boolean = false,
    val protocol: AiProtocol = AiProtocol.OPENAI_COMPATIBLE_CHAT_COMPLETIONS,
    val baseUrl: String = "",
    val normalizedEndpoint: String = "",
    val targetHost: String = "",
    val modelName: String = "",
    val saveMode: ApiKeySaveMode = ApiKeySaveMode.SESSION_ONLY,
    val credentialStatus: CredentialStatus = CredentialStatus.MISSING,
    val maskedKeyHint: String? = null,
    val consentedEndpoint: String? = null,
    val lastVerifiedConnectionRevision: Long? = null,
    val lastVerifiedToolsRevision: Long? = null,
    val recoveryErrorMessage: String? = null,
) {
    val hasUsableCredential: Boolean get() =
        credentialStatus == CredentialStatus.SESSION_ONLY || credentialStatus == CredentialStatus.ENCRYPTED_SAVED
    val hasConsentedCurrentEndpoint: Boolean get() =
        normalizedEndpoint.isNotBlank() && consentedEndpoint == normalizedEndpoint
    val isConnectionVerifiedForCurrentRevision: Boolean get() = revision > 0 && lastVerifiedConnectionRevision == revision
    val isToolsVerifiedForCurrentRevision: Boolean get() = revision > 0 && lastVerifiedToolsRevision == revision
    val isCurrentRevisionVerifiedForAgent: Boolean get() = revision > 0 && hasUsableCredential &&
        hasConsentedCurrentEndpoint && isConnectionVerifiedForCurrentRevision && isToolsVerifiedForCurrentRevision

    override fun toString(): String =
        "AiConfigSnapshot(revision=$revision, enabled=$enabled, credentialStatus=$credentialStatus, verified=$isCurrentRevisionVerifiedForAgent)"
}

/** 消费方在成功、失败及取消路径中均须 wipe；擦除后不可再次取出旧值。 */
class SecretKeyInput(raw: String) {
    private val chars = raw.trim().toCharArray()
    private var wiped = false
    @Synchronized fun isBlank(): Boolean = wiped || chars.isEmpty()
    @Synchronized fun peekForAuth(): String = if (wiped) "" else String(chars)
    @Synchronized fun wipe() { chars.fill('\u0000'); wiped = true }
    override fun toString(): String = "SecretKeyInput(***)"
}

data class AiConfigDraft(
    val protocol: AiProtocol,
    val baseUrl: String,
    val modelName: String,
    val saveMode: ApiKeySaveMode,
)

interface AiConfigPort {
    val config: StateFlow<AiConfigSnapshot>
    /** 端点变化时清 Key/授权；保存方式变化由凭据实现迁移，保存不触发网络。 */
    suspend fun saveConfig(draft: AiConfigDraft): Result<AiConfigSnapshot>
    suspend fun recordConsent(normalizedEndpoint: String, expectedRevision: Long): Result<AiConfigSnapshot>
    suspend fun setEnabled(enabled: Boolean): Result<AiConfigSnapshot>
}

interface CredentialUiPort {
    /** expectedRevision 不符时拒绝；无论结果如何均须在 finally 中擦除 key。 */
    suspend fun saveKey(key: SecretKeyInput, saveMode: ApiKeySaveMode, expectedRevision: Long): Result<AiConfigSnapshot>
    suspend fun clearKey(): Result<AiConfigSnapshot>
}

enum class AiProbeKind { CONNECTION, TOOL_CALLING }
enum class AiProbeErrorCode {
    INVALID_URL, MISSING_KEY, CONSENT_REQUIRED, AUTH_FAILED, MODEL_NOT_FOUND, UNSUPPORTED_PROTOCOL,
    TOOL_CALL_UNSUPPORTED, RATE_LIMITED, QUOTA_EXCEEDED, NETWORK_OR_TIMEOUT, REDIRECT_BLOCKED,
    RESPONSE_MALFORMED, STALE_CONFIG, UNKNOWN,
}

data class TokenUsage(val promptTokens: Int?, val completionTokens: Int?, val totalTokens: Int?) {
    val isAvailable: Boolean get() = promptTokens != null || completionTokens != null || totalTokens != null
}

sealed interface AiProbeResult {
    data class Passed(
        val kind: AiProbeKind,
        val configRevision: Long,
        val latencyMs: Long,
        val usage: TokenUsage? = null,
        val summary: String,
    ) : AiProbeResult {
        override fun toString(): String = "Passed(kind=$kind, configRevision=$configRevision)"
    }
    data class Failed(
        val kind: AiProbeKind,
        val configRevision: Long,
        val code: AiProbeErrorCode,
        val userMessage: String,
        val retryable: Boolean,
        val usage: TokenUsage? = null,
    ) : AiProbeResult {
        override fun toString(): String = "Failed(kind=$kind, configRevision=$configRevision, code=$code)"
    }
    data class Cancelled(val kind: AiProbeKind, val configRevision: Long) : AiProbeResult
}

interface AiProbePort {
    /** 使用虚构数据；通过标记由探测/配置层按 revision 原子回写，UI 不能自行标记。 */
    suspend fun testConnection(configRevision: Long): AiProbeResult
    suspend fun testToolCalling(configRevision: Long): AiProbeResult
}

enum class AgentRunPhase { IDLE, WAITING_MODEL, RUNNING_TOOLS, CLARIFYING, AWAITING_CONFIRMATION, COMMITTING, FAILED, CANCELLED }
enum class AgentMessageRole { USER, ASSISTANT, SYSTEM_NOTICE }
data class AgentToolTrace(val toolName: String, val statusLabel: String) {
    override fun toString(): String = "AgentToolTrace(toolName=$toolName)"
}
data class AgentMessage(
    val id: String,
    val role: AgentMessageRole,
    val content: String,
    val toolTraces: List<AgentToolTrace> = emptyList(),
    val usage: TokenUsage? = null,
    val usageMissingHint: Boolean = false,
    val errorCode: AiProbeErrorCode? = null,
    val canRetry: Boolean = false,
) {
    override fun toString(): String = "AgentMessage(id=$id, role=$role, errorCode=$errorCode, content=***)"
}

/** 仅内存流转；模型只接收 modelView，完整预览仅供确认适配器使用。 */
class PendingConfirmationHandle(
    private val preview: TaskWritePreview,
    val sessionId: String,
    val configRevision: Long,
) {
    val modelView: TaskWriteModelView = preview.toModelView()
    val expiresAtMillis: Long = preview.expiresAtMillis
    val binding: TaskWriteBinding = preview.binding
    internal fun rawPreviewForConfirm(): TaskWritePreview = preview

    override fun equals(other: Any?): Boolean = other is PendingConfirmationHandle &&
        sessionId == other.sessionId && configRevision == other.configRevision &&
        binding == other.binding && expiresAtMillis == other.expiresAtMillis
    override fun hashCode(): Int =
        (((sessionId.hashCode() * 31 + configRevision.hashCode()) * 31 + binding.hashCode()) * 31 + expiresAtMillis.hashCode())
    override fun toString(): String =
        "PendingConfirmationHandle(tool=${modelView.tool}, changes=${modelView.changes.size}, sessionId=$sessionId, configRevision=$configRevision, token=***)"
}

data class AgentSessionState(
    val sessionId: String,
    val configRevision: Long,
    val enabled: Boolean,
    val activeRunId: String? = null,
    val phase: AgentRunPhase = AgentRunPhase.IDLE,
    val messages: List<AgentMessage> = emptyList(),
    val statusHint: String? = null,
    val lastError: String? = null,
    val modelRequestCountInRun: Int = 0,
    val toolRoundCountInRun: Int = 0,
    val pendingConfirmation: PendingConfirmationHandle? = null,
) {
    override fun toString(): String =
        "AgentSessionState(sessionId=$sessionId, configRevision=$configRevision, enabled=$enabled, phase=$phase, messages=${messages.size}, pending=${pendingConfirmation != null})"
}

interface AgentSessionPort {
    val state: StateFlow<AgentSessionState>
    suspend fun send(prompt: String)
    suspend fun cancelCurrentRun()
    suspend fun startNewSession(reason: String? = null)
    suspend fun reportConfirmationOutcome(binding: TaskWriteBinding, outcomeSummary: String, committed: Boolean)
    suspend fun onConfigOrEnabledChanged(configRevision: Long, enabled: Boolean)
}

sealed interface TaskConfirmOutcome {
    data class Committed(val result: TaskWriteResult.Success) : TaskConfirmOutcome
    data class Rejected(val result: TaskWriteResult.Failure) : TaskConfirmOutcome {
        override fun toString(): String = "Rejected(error=${result.failure.error})"
    }
    data class AbortedBeforeCommit(val reason: String) : TaskConfirmOutcome {
        override fun toString(): String = "AbortedBeforeCommit"
    }
}

interface TaskWriteConfirmationPort {
    suspend fun confirm(handle: PendingConfirmationHandle): TaskConfirmOutcome
    suspend fun revoke(handle: PendingConfirmationHandle): Boolean
    suspend fun invalidateAll(newEnabled: Boolean, newSessionId: String, newConfigRevision: Long)
}

data class AiEndpointNormalization(val baseUrl: String, val normalizedEndpoint: String, val targetHost: String)

/** 不访问网络。只接受无鉴权信息、无 query/fragment 的 HTTPS 地址。 */
fun normalizeAiBaseUrl(raw: String): Result<AiEndpointNormalization> {
    fun invalid(message: String) = Result.failure<AiEndpointNormalization>(IllegalArgumentException(message))
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return invalid("接口地址不能为空或包含空白字符")
    val uri = try { URI(trimmed) } catch (_: Exception) { return invalid("请输入有效的 HTTPS 接口地址") }
    if (!uri.scheme.equals("https", ignoreCase = true)) return invalid("模型接口仅允许 HTTPS")
    val host = uri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
        ?: return invalid("接口地址缺少有效主机名")
    if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) {
        return invalid("接口地址不能包含账号口令、查询参数或片段")
    }
    if (uri.port != -1 && uri.port !in 1..65535 || uri.rawAuthority?.endsWith(":") == true) return invalid("接口端口无效")
    val port = if (uri.port == -1 || uri.port == 443) "" else ":${uri.port}"
    val base = "https://$host$port" + uri.rawPath.orEmpty().trimEnd('/')
    val endpoint = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
    return Result.success(AiEndpointNormalization(base, endpoint, host))
}

/** 短 Key 全遮罩，避免尾号本身就是完整 Key。 */
fun maskApiKey(raw: String): String = raw.trim().let { if (it.length <= 8) "••••" else "••••${it.takeLast(4)}" }
