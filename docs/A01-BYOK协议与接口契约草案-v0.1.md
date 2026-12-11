# A01 BYOK 协议、接口契约与实施冻结规范（v1.0 正式生效）

- **文档状态**：**v1.0 正式冻结生效（2026-12-11，A/B/C/D/E/F 六方 6/6 全票转正；为保持全仓既有引用路径不断链，文件名沿用原草案路径）**
- **起草人**：成员 A（刘毅）　|　**初稿日期**：2026-12-07　|　**转正日期**：2026-12-11
- **代码基线**：基础版最终锁包 `9fc8810`（CI release 包 `coursekeeper-0.2.0-9fc8810-release.apk`，SHA-256 `a408f3af…`）；A01/A02 六方合龙基线 `ca7e8f2` + 本轮 A 侧生产总装
- **上位依据**：
  - [课程任务管家项目任务计划书_BYOK版.docx](课程任务管家项目任务计划书_BYOK版.docx)（§八–§十一）
  - [课程任务管家六人分工计划_BYOK版.docx](课程任务管家六人分工计划_BYOK版.docx)（§七–§九）
  - [D-任务写工具说明.md](D-任务写工具说明.md)（A03 写入工具既定契约）
  - [课程停课覆盖层与同步课禁删方案-v1.0.md](课程停课覆盖层与同步课禁删方案-v1.0.md)（v1.1 排期衔接）

---

## 一、范围冻结与首期边界

1. **核心模式**：用户自带 API Key（BYOK）、Android 客户端直连用户配置的模型服务、首期仅保留**单套启用配置**、调用费用由用户向其模型服务商承担。
2. **实施顺序**：先只读查询（课程/任务），再受控写入（新建/修改/完成任务，全部须经本地代码校验与用户显式确认）。
3. **绝对底线（R01 / R07）**：未填写 Key、关闭 AI、密钥解密失败、配置失效、断网、超时、限流、额度不足或模型异常，**均不得阻断**四个基础页面、手动增删改查、统计看板、提醒通知与教务同步，且不得明显拖慢基础版冷启动与基础操作。
4. **首期明确不做（严控 4 周 / 每人 40h 范围）**：
   - 不建设团队模型网关、代付、充值或通用余额/精确人民币计价；
   - 不做多套配置切换、多协议并行（首期仅 1 种协议）、流式 SSE 复杂协议（先非流式 JSON，稳定优先）；
   - 不做 `delete_task` 批量删除工具、教务登录工具、同步控制工具；
   - 不做周计划生成、截图识别 DDL、课程停课覆盖层阶段 B（DB v5→v6 迁移留待 BYOK 验收后独立进入 v1.1）。

---

## 二、首期协议、URL 规则、实测模型清单与调用上限

### 2.1 首期兼容协议与地址规则（F 主责，A 联动校验）

| 项 | 冻结规范 |
|---|---|
| 协议类型 | 首期**仅实现 1 种**：`OPENAI_COMPATIBLE_CHAT_COMPLETIONS`（兼容 OpenAI Chat Completions Tool Calling JSON 协议）。UI 仅列出已实现的协议。 |
| 协议安全 | **仅允许 `https://`**；拒绝 `http://`（包括 `network_security_config.xml` 仅对教务放行的 `http://jw.stu.edu.cn`）、缺失主机名、含空白字符、query/fragment 或内嵌账号口令（`user:pass@host`）的 URL。 |
| Base URL 规范化与拼接 | 去除首尾空白与末尾多余 `/`，主机名转小写。请求端点拼接规则固定为：<br>1) 若路径已以 `/chat/completions` 结尾，保留原路径；<br>2) 否则直接拼接 `/chat/completions`（例如 `https://api.deepseek.com/v1` → `https://api.deepseek.com/v1/chat/completions`，`https://api.deepseek.com` → `https://api.deepseek.com/chat/completions`）。<br>UI 在授权确认与发起测试/对话前必须展示**目标域名（`targetHost`）与完整拼接端点（`normalizedEndpoint`）**。 |
| 跨域重定向阻断 | OkHttp 独立客户端关闭自动跨源跟随重定向（或自定义拦截器阻断携带 `Authorization` 头跳往不同 scheme/host/port），命中即返回 `REDIRECT_BLOCKED`，绝不转发 API Key。 |
| 独立网络隔离 | 模型请求使用独立 `OkHttpClient`，不共用教务 WebView CookieJar，失败绝不触发教务登录态退出。 |

### 2.2 请求、工具轮次与重试上限（冻结初值，A01 实测后定版）

| 参数 | 建议冻结初值 | 说明与落点 |
|---|---|---|
| 单次模型 HTTP 超时 | `30s`（connect `10s` / read `30s` / write `15s`） | F 在 `ModelAdapter` 强制执行 |
| 单用户问题最大模型请求数 | `5` 次（含工具回填后的再次请求与允许的重试） | C 在 `AgentRuntime` 计数，达上限即停止并告知原因 |
| 单用户问题最大工具调用轮次 | `4` 轮 | C 强制限制，防止工具死循环 |
| 单轮最大工具调用数 | `2` 个 | C 强制限制，超限拒绝执行并终止或提示拆分 |
| 单次模型输出上限 (`max_tokens`) | `2048` | F 写入请求体；**例外**：连接探测（`testConnection`）用 `64` 省费用，实测推理型模型 64 tokens 可能全为思考内容、`content` 为空，此时仅以 HTTP 200 + 合法 `choices/message` 结构判定连通 |
| 单会话上下文窗口上限 | 最近 `12` 条有效对话消息或约 `12,000` 字符（以先达为准） | C 截断/摘要旧轮次并在 UI 给出提示，绝不静默无限膨胀 |
| 自动重试策略 | 默认**不对可能已受理的付费请求自动重试**；仅对明确未到达或明确可重试故障（连接建立前失败 / `429` / `503` 且未返回内容）至多自动重试 **`1` 次**，且计入上述 `5` 次总请求预算 | C/F 共同执行；用户点击“停止”立即取消后续重试与调用。F 侧以 `CompletionResult.Failure.autoRetry` 表达该白名单：读超时、非 503 的 5xx、HTTP 200 但空 `choices` 一律**不**自动重试（`retryable` 仅供用户手动重试） |

### 2.3 首批验证服务与模型清单模板（A01 内由 F 实测回填）

> 首期**不承诺**任意 URL 或任意模型通用；只有经团队实测连接与工具调用双通过的组合才写入《用户配置指南》推荐示例。

| 服务商 / 兼容服务（示例） | Base URL 示例 | 候选 model 标识 | 连接测试 | 工具调用测试 | usage 返回 | 实测人 / 日期 |
|---|---|---|---|---|---|---|
| DeepSeek（官方 OpenAI 兼容） | `https://api.deepseek.com` | `deepseek-flash` | 通过（HTTP 200 / 1.4–1.6s） | 通过（`get_weather` 合法 `tool_calls`，参数 `{"city":"北京"}`） | 有（`prompt/completion/total`） | F / 2026-12-11 |
| DeepSeek（官方 OpenAI 兼容） | `https://api.deepseek.com` | `deepseek-v4-pro` | 通过（HTTP 200 / 1.7s） | 通过（`get_weather` 合法 `tool_calls`，参数 `{"city":"北京"}`） | 有（同上） | F / 2026-12-11 |
| 智谱 BigModel（OpenAI 兼容） | `https://open.bigmodel.cn/api/paas/v4` | `glm-5.3-flash` | 通过（HTTP 200 / 2.1s；`content` 为空，64 tokens 全为 reasoning） | 通过（`get_weather` 合法 `tool_calls`，参数 `{"city":"北京"}`） | 有（`prompt/completion/total`） | F / 2026-12-11 |

**2026-12-11 实测补充（F）**

- 端点：`https://api.deepseek.com`（规范化后拼接为 `/chat/completions`）；当前 DeepSeek 账户可用模型仅 `deepseek-flash` 与 `deepseek-v4-pro`（服务商 400 报文明确列举），`deepseek-chat` 在本账户不可用。
- 两家服务商均为推理型（原始响应含 `reasoning_content` / `completion_tokens_details.reasoning_tokens`）。**App 侧 `TokenUsage` 仅保留 `prompt/completion/total` 三个扁平字段**，reasoning/cached 明细不解析、不展示，仅在此记录服务商原始行为。
- **小 `max_tokens` 会被思考过程耗尽**：实测 `max_tokens=16` 时 `finish_reason=length` 且 `content` 为空；智谱在 64 tokens 下 `content` 亦为空。据此连接探测使用 `max_tokens=64`（§2.2 例外口径，见该表注释），工具探测维持 `2048`。
- **错误分项实测**（R09 依据）：错误 Key → `401 authentication_error`（DeepSeek）/ `401 令牌已过期或验证不正确`（智谱）；模型不存在 → **两家均返回 `400`（非 404）**，DeepSeek 为英文 `The supported API model names are …, but you passed …`、智谱为中文 `模型不存在，请检查模型代码。`（`code=1211`）；错误路径 → `404 not_found_error`。
- 据此修正 `ModelAdapter` 400 分流：优先按结构化 `error.code`（`model_not_found` / `1211`）判定，关键词中英双语兜底，且只匹配 `error.message/type/code` 而非整包报文（防止网关回显请求体导致误判）。

---

## 三、数据安全、密钥保护与工程红线

全组代码评审（含 A→B→C→D→E→F→A 交叉复核）将以下 **7 条红线** 视为 P0 阻断项：

1. **凭据绝不落明文**：API Key 不得写入 `SettingsStore`（`DataStore<Preferences>`）、Room 业务库、日志（`Log`/`println`）、异常堆栈、崩溃报告或导出文件。
2. **敏感草稿与确认凭证不进状态恢复及 `toString()`**：API Key 输入草稿与 `TaskWritePreview`（含裸 `token`）**禁止**放进 `rememberSaveable`、`SavedStateHandle` 或默认 `data class.toString()`；A 侧必须使用覆写脱敏 `toString()` 的受限封装（`SecretKeyInput` 与 `PendingConfirmationHandle`），严防任意日志/崩溃堆栈带出明文 Key 或 `token`。
3. **默认仅本次运行保存**：用户未主动勾选“加密保存在本机”前，API Key 仅存进程内存；勾选后由 E 使用 Android Keystore 保护密文并独立存放。解密或恢复失败时仅提示重填 Key，**绝不清空课程与任务数据**。
4. **改地址（含路径变更）必须断旧 Key 并重确认接收方**：只要规范化后的 `normalizedEndpoint` 发生变化（无论是 host 还是 path 变化，例如同一代理域名换了不同路径），必须立即清空旧 Key 绑定、清空 `consentedEndpoint`、递增 `configRevision`、使旧测试结果失效，并要求重新输入 Key 与重新确认接收方和数据/费用告知。
5. **凭据与教务严格隔离**：学校账号、密码、验证码、教务 Cookie 与 API Key 均**禁止**进入模型提示词或对话上下文；测试请求一律使用**虚构测试数据**（不读真实课表/任务）。
6. **模型绝不直接写库，也不得触碰 `confirm`**：模型只注册只读查询与 `preview*` 工具，收到的预览只能是 `TaskWritePreview.toModelView()`；`TaskWriteTools.confirm` **只允许由用户点击确认 UI 回调触发**。
7. **备份边界诚实落地**：当前 [AndroidManifest.xml](../app/src/main/AndroidManifest.xml) 仅设置了全局 `android:allowBackup="false"`，尚未配细粒度 `fullBackupContent` / `dataExtractionRules`。E 在 A02 落地加密凭据文件时须同步明确备份排除规则并在 R10 核验；同时 UI 需告知“清除本机密钥不等于撤销服务商密钥”。

---

## 四、六人最小接口契约（冻结草案）

> 设计原则：延续基础版 `HomeGateway` 的**“窄接口 + 独立实现”**风格。业务层与 UI 层只依赖窄接口，第 1 周用本地 Fake 并行推进，第 2–3 周无缝替换为真实实现。以下共享窄接口位于 `com.coursekeeper.ai`，任务写工具复用既有 `com.coursekeeper.agent`。

### 4.1 契约一：配置与凭据管理（A ↔ E，联合 F）

```kotlin
package com.coursekeeper.ai

enum class AiProtocol(val wireId: String, val label: String) {
    OPENAI_COMPATIBLE_CHAT_COMPLETIONS(
        wireId = "openai_chat_completions",
        label = "OpenAI 兼容（Chat Completions 工具调用）",
    ),
}

enum class ApiKeySaveMode(val label: String) {
    /** 默认：仅保存在当前进程内存，应用进程结束后清除。 */
    SESSION_ONLY("仅本次运行保存（默认）"),
    /** 经用户显式开启后，由 E 用 Android Keystore 加密保存于本机。 */
    ENCRYPTED_PERSISTENT("加密保存在本机"),
}

enum class CredentialStatus {
    MISSING,
    SESSION_ONLY,
    ENCRYPTED_SAVED,
    /** Keystore 密钥失效或密文损坏：仅提示重填，不影响基础业务数据。 */
    RECOVERY_FAILED,
}

/**
 * 脱敏后的配置快照：严禁包含 API Key 明文。
 * 任何影响目标端点、协议、模型或凭据的变更均必须递增 [revision]。
 */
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
    val maskedKeyHint: String? = null, // 如 "sk-••••1234"，可空
    /** 已确认数据与费用告知的完整规范化端点；host 或 path 任一变化均须置空并重确认。 */
    val consentedEndpoint: String? = null,
    val lastVerifiedConnectionRevision: Long? = null,
    val lastVerifiedToolsRevision: Long? = null,
    val recoveryErrorMessage: String? = null,
) {
    val hasUsableCredential: Boolean
        get() = credentialStatus == CredentialStatus.SESSION_ONLY ||
            credentialStatus == CredentialStatus.ENCRYPTED_SAVED

    val hasConsentedCurrentEndpoint: Boolean
        get() = normalizedEndpoint.isNotBlank() && consentedEndpoint == normalizedEndpoint

    val isConnectionVerifiedForCurrentRevision: Boolean
        get() = revision > 0L && lastVerifiedConnectionRevision == revision

    val isToolsVerifiedForCurrentRevision: Boolean
        get() = revision > 0L && lastVerifiedToolsRevision == revision

    val isCurrentRevisionVerifiedForAgent: Boolean
        get() = revision > 0L &&
            hasUsableCredential &&
            hasConsentedCurrentEndpoint &&
            isConnectionVerifiedForCurrentRevision &&
            isToolsVerifiedForCurrentRevision
}

/** 受限内存密钥入参：覆写 toString() 防止意外打入日志；消费方完成后必须调用 wipe()。 */
class SecretKeyInput(raw: String) {
    private val chars: CharArray = raw.trim().toCharArray()
    fun isBlank(): Boolean = chars.isEmpty()
    fun peekForAuth(): String = String(chars)
    fun wipe() { chars.fill('\u0000') }
    override fun toString(): String = "SecretKeyInput(***)"
}

data class AiConfigDraft(
    val protocol: AiProtocol,
    val baseUrl: String,
    val modelName: String,
    val saveMode: ApiKeySaveMode,
)

interface AiConfigPort {
    val config: kotlinx.coroutines.flow.StateFlow<AiConfigSnapshot>

    /**
     * 仅保存非敏感配置；绝不自动发起网络测试。
     * - 校验 HTTPS 与非空模型名；
     * - 若 normalizedEndpoint 变化（含 path 变化），实现侧必须原子清空旧 Key 绑定、清空 consentedEndpoint、
     *   递增 revision、关闭 AI 并使旧探测失效；
     * - 若仅变更 saveMode 且端点未变：
     *   1) SESSION_ONLY → ENCRYPTED_PERSISTENT：若内存已有可用 Key，则加密落盘（不递增 endpoint 变更，不要求重填）；
     *   2) ENCRYPTED_PERSISTENT → SESSION_ONLY：立即删除磁盘密文并保留当前进程内存副本，确保磁盘不残留密文。
     */
    suspend fun saveConfig(draft: AiConfigDraft): Result<AiConfigSnapshot>

    /** 记录用户已阅读并同意向 [normalizedEndpoint] 发送最小业务数据并自担费用；绑定 [expectedRevision] 防并发错绑。 */
    suspend fun recordConsent(normalizedEndpoint: String, expectedRevision: Long): Result<AiConfigSnapshot>

    /** 开关 AI：关闭始终允许（且立即联动取消在途请求与撤销预览）；开启仅当当前 revision 双测试均已通过时允许。 */
    suspend fun setEnabled(enabled: Boolean): Result<AiConfigSnapshot>
}

interface CredentialUiPort {
    /**
     * 替换/保存当前配置的 API Key（按 saveMode 走进程内存或 Keystore 加密），并递增 revision 使旧测试失效。
     * 无论成功失败，实现侧必须在 finally 中调用 key.wipe()；[expectedRevision] 不符时返回失败防止写错端点。
     */
    suspend fun saveKey(
        key: SecretKeyInput,
        saveMode: ApiKeySaveMode,
        expectedRevision: Long,
    ): Result<AiConfigSnapshot>

    /** 清除内存与本机加密 Key（不清除课程与任务数据），递增 revision 并自动关闭 AI。 */
    suspend fun clearKey(): Result<AiConfigSnapshot>
}
```

> **E 侧额外交付给 F 的内部读凭据窄口（不暴露给 A 或 C）**：
> `internal interface ModelAuthProvider { suspend fun resolveForEndpoint(normalizedEndpoint: String, expectedRevision: Long): ModelAuthToken? }`
> 确保 API Key 明文永不进入 A 的 `UiState` 与 C 的对话上下文。

---

### 4.2 契约二：连接与工具能力探测（A ↔ F）

```kotlin
package com.coursekeeper.ai

enum class AiProbeKind { CONNECTION, TOOL_CALLING }

enum class AiProbeErrorCode {
    INVALID_URL,
    MISSING_KEY,
    CONSENT_REQUIRED,
    AUTH_FAILED,
    MODEL_NOT_FOUND,
    UNSUPPORTED_PROTOCOL,
    TOOL_CALL_UNSUPPORTED,
    RATE_LIMITED,
    QUOTA_EXCEEDED,
    NETWORK_OR_TIMEOUT,
    REDIRECT_BLOCKED,
    RESPONSE_MALFORMED,
    STALE_CONFIG,
    UNKNOWN,
}

data class TokenUsage(
    val promptTokens: Int?,
    val completionTokens: Int?,
    val totalTokens: Int?,
) {
    val isAvailable: Boolean get() = promptTokens != null || completionTokens != null || totalTokens != null
}

sealed interface AiProbeResult {
    data class Passed(
        val kind: AiProbeKind,
        val configRevision: Long,
        val latencyMs: Long,
        val usage: TokenUsage? = null,
        val summary: String,
    ) : AiProbeResult

    data class Failed(
        val kind: AiProbeKind,
        val configRevision: Long,
        val code: AiProbeErrorCode,
        val userMessage: String,
        val retryable: Boolean,
        val usage: TokenUsage? = null,
    ) : AiProbeResult

    data class Cancelled(val kind: AiProbeKind, val configRevision: Long) : AiProbeResult
}

interface AiProbePort {
    /**
     * 使用极简虚构提示词验证端点、密钥与模型连通性（可能计费，须由用户主动点击触发）。
     * 通过且 [configRevision] 仍为当前版本时，由探测/配置协调层内部原子回写
     * `lastVerifiedConnectionRevision`，不暴露给 UI 手工伪造。
     */
    suspend fun testConnection(configRevision: Long): AiProbeResult

    /**
     * 使用虚构工具定义与虚构数据验证模型是否稳定返回合法 tool_calls（绝不读取真实课表/任务）。
     * 通过且 [configRevision] 仍为当前版本时，内部原子回写 `lastVerifiedToolsRevision`。
     */
    suspend fun testToolCalling(configRevision: Long): AiProbeResult
}
```

**明确边界**：
- 连接测试通过 **不等于** 工具能力通过；未通过 `TOOL_CALLING` 测试时，`setEnabled(true)` 必须拒绝。
- 若探测返回时的 `configRevision` 与当前 `AiConfigSnapshot.revision` 不一致，探测层不得回写通过标记，A 侧也不展示过时通过结果。

---

### 4.3 契约三：对话会话与调度（A ↔ C）

```kotlin
package com.coursekeeper.ai

import com.coursekeeper.agent.TaskWriteBinding
import com.coursekeeper.agent.TaskWriteModelView
import com.coursekeeper.agent.TaskWritePreview

enum class AgentRunPhase {
    IDLE,
    WAITING_MODEL,
    RUNNING_TOOLS,
    CLARIFYING,
    AWAITING_CONFIRMATION,
    COMMITTING,
    FAILED,
    CANCELLED,
}

enum class AgentMessageRole { USER, ASSISTANT, SYSTEM_NOTICE }

data class AgentToolTrace(
    val toolName: String,
    val statusLabel: String, // 例如 "已查询本周课程（3 条）" / "已生成写入预览"
)

data class AgentMessage(
    val id: String,
    val role: AgentMessageRole,
    val content: String,
    val toolTraces: List<AgentToolTrace> = emptyList(),
    val usage: TokenUsage? = null,
    val usageMissingHint: Boolean = false, // true 时 UI 显式标注“服务商未返回 token 用量”
    val errorCode: AiProbeErrorCode? = null,
    val canRetry: Boolean = false,
)

/**
 * 在途写入预览的脱敏句柄（非 data class，自定义 toString() 绝不暴露裸 token）。
 * 仅供本地确认 UI 与 [TaskWriteConfirmationPort] 使用，严禁序列化、落盘或传给模型。
 */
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
        sessionId == other.sessionId &&
        configRevision == other.configRevision &&
        binding == other.binding &&
        expiresAtMillis == other.expiresAtMillis

    override fun hashCode(): Int =
        (((sessionId.hashCode() * 31 + configRevision.hashCode()) * 31 + binding.hashCode()) * 31 + expiresAtMillis.hashCode())

    override fun toString(): String =
        "PendingConfirmationHandle(tool=${modelView.tool}, targetId=${modelView.target?.id}, changes=${modelView.changes.size}, sessionId=$sessionId, configRevision=$configRevision, token=***)"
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
    /** 当前挂起等待用户点击确认的脱敏预览句柄（仅内存持有，toString() 脱敏）。 */
    val pendingConfirmation: PendingConfirmationHandle? = null,
)

interface AgentSessionPort {
    val state: kotlinx.coroutines.flow.StateFlow<AgentSessionState>
    suspend fun send(prompt: String)
    suspend fun cancelCurrentRun()
    suspend fun startNewSession(reason: String? = null)

    /** 由用户点击确认/取消后，将本地确认结果回告对话流展示（绝不传裸 token 给模型）。 */
    suspend fun reportConfirmationOutcome(
        binding: TaskWriteBinding,
        outcomeSummary: String,
        committed: Boolean,
    )

    /** 配置变更或关闭 AI 时调用：立即取消在途请求、切换新会话、清空挂起预览句柄。 */
    suspend fun onConfigOrEnabledChanged(configRevision: Long, enabled: Boolean)
}
```

---

### 4.4 契约四：只读查询工具（B ↔ C，联合 D）

> 弥补 `docs/D-任务写工具说明.md` §一中指出的 Q-6 前置缺口：B 必须在 A02 交付只读查询工具，为 `update_task` / `complete_task` 提供真实的 `id` 与 `version`。

| 工具 wire 名 | 核心参数（均由代码校验） | 返回最小字段集（**严禁直接复用 `HomeContract.TaskUi` 展示文本**） |
|---|---|---|
| `query_courses` | `date`（可选 `yyyy-MM-dd`）、`week`（可选正整数）、`keyword`（可选课程名片段） | 顶层：`semesterConfigured`、`semesterStartDate`、`currentWeek`；`courses[]` 保留两层结构：`{ courseId, title, teacher, schedules: [{ scheduleId, dayOfWeek, startPeriod, endPeriod, location, weeksMask, weeksText }] }`。不含同步原始 HTML、教务内部标识或无关备注。 |
| `query_tasks` | `status`（`PENDING`/`COMPLETED`/`ALL`）、`type`（可选 `TaskType`）、`dueFrom` / `dueTo`（可选 `yyyy-MM-dd`）、`courseKeyword` / `keyword`（可选） | `tasks[]`: `{ id, version, title, type, dueAt, courseId, courseName, completed }`。其中 `id` 与 `version` 直接取自 Room `TaskRecord`；`dueAt` 统一输出与 `TaskWriteWire` 同口径的 `yyyy-MM-ddTHH:mm` 或 `null`（若库内历史记录带非零秒，按 `D-任务写工具说明.md` §九 #5 约定在 A04 统一截断秒或在预览中如实列出，避免静默精度漂移）。 |

**B 与 C 的澄清约定（R04 / R11）**：
- 日期表达存在歧义（如未设学期却问“下周三的课”）或任务关键词命中多条同名任务时，工具返回结构化 `ambiguity` 与候选列表，C 进入 `CLARIFYING` 向用户澄清，**不得自行猜测并直接发起写入预览**。
- 工具查询结果发送给模型前，只序列化上述最小字段白名单（R11 虚构数据与真实最小字段对照）。

---

### 4.5 契约五：任务写入确认与 R08 提交闸门（A ↔ D，联合 C/E）

1. **既定事实**：仓库内 `app/src/main/java/com/coursekeeper/agent/` 已有 D 完成的 4 个文件（`TaskWriteContract.kt`、`TaskWriteTools.kt`、`TaskWriteWire.kt`、`RepositoryTaskWriteGateway.kt`）与 32 项单测，**全组直接复用，不另造一套写工具**。
2. **单例归属（解决 `D-任务写工具说明.md` 红线③）**：真实 `TaskWriteTools` 必须作为应用级惰性单例存在（由 `AiRuntimeContainer` / `CourseKeeperData` 惰性创建，不随页面旋转重建）。
3. **A 侧确认窄口**：

```kotlin
package com.coursekeeper.ai

import com.coursekeeper.agent.TaskWriteResult

/** R08 提交闸门结果：明确区分“已提交保留”“业务/凭证拒绝”“提交前拦截未写入”。 */
sealed interface TaskConfirmOutcome {
    data class Committed(val result: TaskWriteResult.Success) : TaskConfirmOutcome
    data class Rejected(val result: TaskWriteResult.Failure) : TaskConfirmOutcome
    /** 提交进入写库前已被关闭 AI、切会话或改配置拦截，保证 0 写入。 */
    data class AbortedBeforeCommit(val reason: String) : TaskConfirmOutcome
}

interface TaskWriteConfirmationPort {
    suspend fun confirm(handle: PendingConfirmationHandle): TaskConfirmOutcome
    suspend fun revoke(handle: PendingConfirmationHandle): Boolean
    /** 停用 AI / 切会话 / 改配置时调用：与 confirm 共用同一提交闸门互斥锁，并立即作废全部在途预览。 */
    suspend fun invalidateAll(newEnabled: Boolean, newSessionId: String, newConfigRevision: Long)
}
```

4. **R08 竞态闭环的线性化分界点（请 C/D/E 重点核对）**：
   - `TaskWriteTools.consume` 目前在锁内取出 `token`、在锁外执行 `gateway` 写入；`revokeAll()` 仅清空内存 `pending` map。
   - 在 `TaskWriteConfirmationPort` 外层建立串行 `commitMutex` 闸门，将 **获取 `commitMutex`** 定义为 R08 的精确线性化分界点：
     - **分界点前关闭 AI / 切会话 / 改配置**：`invalidateAll(...)` 先拿到 `commitMutex` → 更新 `(enabled, activeSessionId, activeConfigRevision)` 并调用 `TaskWriteTools.revokeAll()`；随后到达的 `confirm(handle)` 拿锁后发现闸门状态不匹配，直接返回 `AbortedBeforeCommit("AI 已关闭或会话已切换，操作已取消，未写入数据")`，**保证 0 写入**。
     - **分界点后已进入确认提交**：`confirm(handle)` 先拿到 `commitMutex` 且闸门检查通过 → 在 `withContext(NonCancellable)` 中执行 `TaskWriteTools.confirm(token, binding)` 完成单次原子写入并返回 `Committed`（按计划书 §十 R08“已确认且已提交的结果准确保留”）；并发到达的 `invalidateAll(...)` 等待该笔已确认提交落完后立即生效，彻底阻断任何后续预览与写入。
     - **等待模型或等待确认期间关闭 AI**：由 C 取消在途协程 + 调用 `invalidateAll(...)` 清空 `pending`，任何迟到预览均因 `sessionId/configRevision` 失配被直接丢弃并 `revoke`。
5. **两处小口径对齐（登记给 D/E 在 A03/A04 收口）**：
   - `TaskWriteTools.kt:206` 使用 `"agent-write:" + token` 作为 Repository 去重表的 `requestId`：文档中“凭证不落盘”精准口径为“待确认凭证仅存内存、不落盘；已确认提交后的幂等请求编号会记入本地写去重表，仅用于防重复提交，不可用于再次确认”。
   - `TaskWriteContract.kt:38` 注释中 `before == null` 仅在 `create_task` 出现（`update_task` 从无值改为有值时为“截止待定/未关联”文本），后续 A04 同步修注释即可。

---

## 五、A 侧界面入口、交互与惰性加载规范

1. **零侵入入口与真·惰性加载（R01 / R07）**：
   - 保持 `AppShell` 底部四页导航（首页 / 课表 / 任务 / 数据）与「＋ 手动添加任务」按钮**完全不变**。
   - 在 `AppShell` 顶栏右侧新增轻量「AI」入口（支持快捷打开配置/对话或一键关闭 AI），AI 状态完全独立于 `HomeUiState.loading / readError / onboarding`。
   - **真·惰性初始化**：`MainActivity` 与 `HomeDataOwner` 在首屏启动期**不构造** `AiSettingsViewModel`、`AgentChatViewModel`、`OkHttpClient`、`Keystore` 实例或 `TaskWriteTools`；仅在用户主动点开 AI 页面时由 `AiFeatureHost` 按需创建。
2. **BYOK 配置页（`AiSettingsScreen`）必含项**：
   - AI 总开关（未通过当前版本双测试时禁用开启并给出原因）；
   - 协议类型（只读展示首期唯一已实现协议）、Base URL、model 名称、掩码 API Key 输入（明暗切换、严禁进 `rememberSaveable`）；
   - 保存方式单选：**默认“仅本次运行保存”**，可选“加密保存在本机”；提供“替换密钥”与“清除密钥”按钮（明示清除本机密钥不撤销服务商密钥，解密失败时给出重填引导）；
   - **数据接收方与费用告知弹窗**：展示目标域名 `targetHost`、完整拼接端点 `normalizedEndpoint`、仅发送当前问题所需的最小课程/任务字段（不含教务凭据与完整数据库）、服务商留存规则及测试/重试均可能计费说明，用户主动同意后才允许点测试；
   - **两类独立测试按钮与反馈区**：“测试连接”与“测试工具能力”分开展示状态（未测 / 测试中 / 已通过 + 耗时与 `usage` / 失败原因 + 可重试提示 / 配置已变更需重测）；**点“保存配置”绝不自动发网络请求**。
3. **AI 独立对话页（`AgentChatScreen`）必含项**：
   - 独立全屏路由，系统返回与左上角返回均回到原 Tab；顶栏含“新会话”“配置”“关闭 AI”；
   - 支持发送、运行中“停止”、澄清态提示、工具执行状态条、每条回复的 `usage` 展示（服务商未返回时显式标注“服务商未返回用量”）、失败原因与不阻断基础功能的说明。
4. **写入确认预览弹窗（`TaskWriteConfirmationDialog`）必含项**：
   - 严格承接 D 的 `PendingConfirmationHandle` / `TaskWriteModelView`：操作类型（新建/修改/完成或恢复）、目标任务标题 + `version`、逐行 `before → after` 变更表；
   - **`after == null` 必须醒目高亮显示「将清空」标签**；
   - 原样完整展示 `risks`（清空提醒、槽位提示、解除关联、内容一致仍升版本、同状态 `changed=false` 无变化等）；
   - 确认时回传完整 `binding`；提交中禁用确认按钮防双击；取消触发 `revoke`；区分展示 `task_not_found` / `version_conflict` / `token_expired` / `token_invalid` / `invalid_field` 五类中文指引，且区分“内容已修改”与“无实质变更（`changed=false`）”。

---

## 六、R01–R12 验收矩阵与 R07 同口径性能基线

### 6.1 R01–R12 责任与复核表（与六人分工计划对齐）

| 用例 | 主责 | 复核 | 核心通过门槛 |
|---|---|---|---|
| R01 | A | B | 未填 Key 或关闭 AI 时四页、维护、统计、通知、教务同步全可用，关闭不删业务数据 |
| R02 | F | C | 断网、超时、限流、无效凭据、额度不足、格式错只影响对话，基础页可交互 |
| R03 | B | D | 手动与对话同输入结果一致，日期/周次/冲突仍由确定性业务代码计算 |
| R04 | D | A | 模糊日期/同名先澄清，取消/非法不落库，重复请求幂等不重复写任务或提醒 |
| R05 | E | D | 手动、教务同步与 Agent 交错并发，版本冲突拒写并提示重读，不静默覆盖 |
| R06 | E | C | 基础版正常/空库/边界样例升级至集成版数据无损，关闭 AI 可用，备份可恢复 |
| R07 | F | B | 同设备、同数据、同 release 构建对比 AI 关闭/空闲/请求中三态，劣化 ≤10% 且达绝对目标 |
| R08 | C | A | 等待模型/等待确认/提交前关闭 AI 均无延迟误写，已提交结果保留 |
| R09 | F | A | 错误地址/Key/模型/不支持工具分项反馈，连接与工具测试独立，未通过不可启用 |
| R10 | E | F | 掩码、加密、清除、日志脱敏、备份排除、恢复失败处理、改地址不带旧 Key、跨域阻断 |
| R11 | B | C | 拒绝授权 0 请求；测试仅虚构数据；最小字段无教务凭据；换配置隔离旧会话与迟到响应 |
| R12 | C | D | 测试收费提示、`usage` 与缺失标注、超时/额度不足/限流与轮次上限到达即停 |

### 6.2 R07 性能基线冻结口径（同步 `9fc8810` 实测）

- **已留存基础版真机 release 冷启动权威基线**：
  - 设备：vivo V2505A（Android 16 / API 36）；包体：CI release `coursekeeper-0.2.0-9fc8810-release.apk`（SHA-256 `a408f3af…`，不可调试）；
  - 数据量：1 学期（`2026-09-07` / 20 周）/ 10 课 / 13 排课 / 19 任务；
  - 20 次有缓存全 `COLD` 实测（丢弃 2 次预热）：**最小 `97 ms` / 中位 `105.5 ms` / P90 `110 ms` / P95 `112 ms` / 最大 `117 ms`**（原始 JSON：[docs/evidence/a-release-9fc8810-2026-12-07/cold-start-release-20runs.json](evidence/a-release-9fc8810-2026-12-07/cold-start-release-20runs.json)）。
- **R07 新增对照门槛（A01 与 F 锁定）**：
  - 在相同真机、相同数据集、相同 release 签名构建下，分别采集基础版与 BYOK 集成版（**AI 关闭 / AI 空闲 / AI 请求中**三态）的冷启动（20 次）、任务保存（20 次）、课表切周（20 次）中位数与 P95；
  - 门槛：相对基础版劣化 **≤10%**，且冷启动中位/P95 仍满足绝对目标 **≤300 ms**，无新增整页阻塞或数据库写锁卡顿。

---

## 七、4 周协同排期、6 人 40h 复估与待拍板事项

### 7.1 四周里程碑

| 周次 | 目标 | 六方核心产出 |
|---|---|---|
| 第 1 周（A01） | 契约冻结 & 假数据打通 | **A**：A01 契约冻结 + 本地配置/对话/确认 UI 与 Fake 单测打通；**B**：冻结只读查询 DTO 与时间/歧义规则；**C**：冻结调度状态机与解码红线；**D**：确认既有写工具单例与 R08 闸门对接；**E**：冻结 Keystore/备份排除方案；**F**：冻结协议/URL/错误码并补齐实测模型列表与构建依赖（OkHttp/JSON）。 |
| 第 2 周（A02） | 真实配置验证 & 只读查询 | **E** 交付 Keystore 凭据与配置存储；**F** 交付 `ModelAdapter` + 连接/工具两类测试；**B** 交付只读查询工具；**C** 交付只读调度链路；**A** 将配置页与对话页从 Fake 切到 E/F/C 真实实现。 |
| 第 3 周（A03–A04） | 确认写入 & 密钥/切换/取消收口 | **D/C/A/E** 贯通 `preview → 确认弹窗 → R08 提交闸门 → confirm`；补齐密钥清除、改地址重绑、AI 总开关中途关闭与迟到响应隔离。 |
| 第 4 周（A05） | R01–R12 全项回归 & 交付 | 全员按 §6.1 执行 R01–R12 验收并留存脱敏证据；A 汇总《BYOK 用户配置指南》，F 汇总《实测兼容列表》与 R07 报告，E 汇总《密钥清除与恢复说明》。 |

### 7.2 工时复估与停课方案衔接（请六方在下方勾选反馈）

- **默认工时基线**：每人 `40h`（4 周 × 10h/周，全组 `240h`），D 因 A03 写工具主体已前置交付，可适当分担联调与 R04/R12 回归复核，按“超过均值 10% 动态平衡”口径在 W1 末复核。
- **衔接确认项**：[课程停课覆盖层与同步课禁删方案-v1.0.md](课程停课覆盖层与同步课禁删方案-v1.0.md) 的**阶段 A（0.2 人天止血：UI 隐藏 SYNC 课删除 + 仓储拒删 SYNC 课，零 DB 迁移）**是否安排在 W1 顺手合入（由 B/E 确认余力），阶段 B（DB v5→v6 迁移与停课 UI）维持在 BYOK 验收后进入 v1.1。

### 7.3 六方确认勾选栏（A01 转正前填写）

| 成员 | 负责契约 | 同意转正 | 修订意见 / 工时复估备注 |
|---|---|---|---|
| A（刘毅） | §四 4.1–4.5 UI 窄口、§五、§七 | [x] 已起草并转正 | 2026-12-11：六方 6/6 勾齐正式转正 v1.0；已完成 `MainActivity` 真实惰性生产总装（`AiFeatureRuntime.fromData` 接 E/F/B/C/D 真实端口）、设置页恢复态/已验证态与 `statusHint` 细节补齐，以及五方集成单测与 Compose UI / R01 回归测试。 |
| B | §四 4.4 只读查询工具、R03/R11 | [x] 同意转正 | 2026-12-09：同意 §4.4；DTO/时间/歧义规则冻结稿见 [B-A02 只读查询契约](B-A02-只读查询契约-v0.1.md)，待 C/D 对齐工具注册与候选上限后实施 |
| C | §四 4.3 调度与隔离、§四 4.5 闸门、R08/R12 | [x] 同意转正 | 2026-12-11：同意 §4.3/§4.5。首版只读 `AgentRuntime`（协程调度、5 次请求/4 轮/单轮 2 调用上限、缺参 ≠ null 解码）与 `AiRuntimeAssembly` 已交付；E 的 `bindRuntimeInvalidator`、D 的 `fromPorts` 共享闸门均已绑通（含重启后闸门重新播种）。规范见 [C-A02 调度与解码规范](C-A02-调度与解码规范-v0.1.md)；全仓 658/0。**待 A 切真实端口后在真机复验 R08/R12**，`CLARIFYING` 与上下文截断提示留 A04 |
| D | §四 4.5 写工具与确认闸门、R04 | [x] 同意转正 | 见下方「D 复核备注」 |
| E | §四 4.1 凭据加密与备份边界、R05/R06/R10 | [x] 同意本人契约转正 | 2026-12-08：配置/凭据实现及应用级写工具已交付；同意 W1 先做阶段 A 的 E 数据层禁删，阶段 B 留在 BYOK 后。接入口、备份排除及设备验证边界见 [E 交接](E-BYOK凭据与接入说明.md)；其余成员按各自确认栏收口。 |
| F | §二 协议与实测模型表、§四 4.2 探测、R02/R07/R09 | [x] 同意转正 | 2026-12-11：同意 §二与 §4.2。DeepSeek（`deepseek-flash` / `deepseek-v4-pro`）与智谱（`glm-5.3-flash`）连接+工具双测通过，实测表见 §2.3，证据见 [f-model-probe-2026-12-11](evidence/f-model-probe-2026-12-11/verification.md)；`ModelAdapter`（含 URL/超时/重定向阻断/错误分项/自动重试白名单）与 `AiProbePort` 真实实现及 33 项单测已交付，已过实现与测试双审查并修复全部 P1。**R07 三态性能对照、R02 与 R09 人工验收**待 A 将真实端口切进 `MainActivity`、集成版可运行后补证据。 |

**D 复核备注（2026-12-07）**

1. **真实 `TaskWriteTools` 单例**：需由 `CourseKeeperData` / `HomeDataOwner` 注入应用级单例；当前 `MainActivity.kt:77` 仍走 `DemoAiBundle`，`DemoAiBundle.kt:19` 自建 `TaskWriteTools`，单例尚未接。W1 确认方案，W2/W3 落地。
2. **闸门初始状态**：`GatedTaskWriteConfirmationPort` 的 `enabled/sessionId/configRevision` 要按当前配置/会话初始化，否则应用重启后已启用 AI 的首次确认会被 `AbortedBeforeCommit`。
3. **`AiFeatureHost.close()`**：当前只清 Key 草稿/ViewModel/scope，建议补 `invalidateAll/revokeAll`，保证关闭 AI 时 0 写入。
4. **两条文档收口**：`TaskWriteTools.kt:206` 的 `agent-write:<token>` requestId 口径接受；`TaskWriteContract.kt:38` 的 `before == null` 注释在 A04 修正。
5. **R04 / 停课阶段 A**：R04 复核无异议；停课阶段 A（E+B）不涉及 D，阶段 B 的 D 验收 4h 按 A 的 v1.0 排在 BYOK 后。
