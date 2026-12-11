# F 模型端点实测证据（2026-12-11）

- **实测人**：F
- **用途**：A01 §2.3 实测模型表回填依据；R09 错误分项反馈依据
- **凭据**：经环境变量注入，未落盘、未写入本文件或日志；本文所有报文均已脱敏
- **端点**：DeepSeek `https://api.deepseek.com`；智谱 `https://open.bigmodel.cn/api/paas/v4`（均经 `normalizeAiBaseUrl` 规范化并拼接 `/chat/completions`）
- **口径**：以下 `max_tokens` 为当时请求值；App 侧 `TokenUsage` 只保留 `prompt/completion/total` 三个扁平字段，不解析也不展示 reasoning/cached 明细

## 一、连接与工具调用双测

| model | 连接测试 | 工具调用测试 | usage |
|---|---|---|---|
| `deepseek-flash` | HTTP 200，1.39–1.64 s（`max_tokens=64`），`content="pong 🏓…"` | HTTP 200，1.10 s（`max_tokens=2048`），1 个 `tool_calls`：`get_weather({"city":"北京"})` | 有：连接 `prompt_tokens=31`、工具 `prompt_tokens=323`，各含 `completion/total` |
| `deepseek-v4-pro` | HTTP 200，1.72 s（`max_tokens=64`），`content="pong"` | HTTP 200，2.29 s（`max_tokens=2048`），1 个 `tool_calls`：`get_weather({"city":"北京"})` | 有：连接 `prompt_tokens=84`、工具 `prompt_tokens=386` |
| 智谱 `glm-5.3-flash` | HTTP 200，2.12 s（`max_tokens=64`），`content` 为空（`completion_tokens=64` 全为 reasoning） | HTTP 200，2.71 s（`max_tokens=2048`），1 个 `tool_calls`：`get_weather({"city":"北京"})` | 有：连接 `prompt_tokens=13`、工具 `prompt_tokens=188` |

探测提示词与工具均为虚构数据（`ping` 与虚构 `get_weather`），未读取任何真实课表/任务。

## 二、错误分项实测（R09）

| 场景 | 实际响应 | `ModelAdapter` 映射为 |
|---|---|---|
| 错误 API Key（DeepSeek） | `401 authentication_error`，报文 `Authentication Fails, Your api key: ****robe is invalid` | `AUTH_FAILED` |
| 模型不存在（DeepSeek） | **`400`**（非 404），报文 `The supported API model names are deepseek-flash, deepseek-v4-pro, but you passed …` | `MODEL_NOT_FOUND` |
| 错误路径（`/chat/completions/v1`） | `404 not_found_error`，报文 `Not Found` | `MODEL_NOT_FOUND`（地址或模型不存在） |
| 错误 API Key（智谱） | `401`，报文 `令牌已过期或验证不正确` | `AUTH_FAILED` |
| 模型不存在（智谱） | **`400`**，报文 `{"code":"1211","message":"模型不存在，请检查模型代码。"}`（**中文**） | `MODEL_NOT_FOUND` |

## 三、实测发现与代码修正

1. **模型名错误用 400 而非 404**：原实现把 400 默认判 `UNSUPPORTED_PROTOCOL`，违反 R09“模型错误分项”。修正为优先按结构化 `error.code`（`model_not_found` / `1211`）判定，关键词中英双语兜底，且只匹配 `error.message/type/code`、不匹配整包报文（防止网关回显请求体误判）；单测 `modelNotExist400BodyMapsToModelNotFound`、`bigModelChineseModelNotExist400MapsToModelNotFound`、`parameterErrorMentioningModelAndPassedIsNotModelNotFound`。
2. **推理型模型小 `max_tokens` 会耗尽思考过程**：`max_tokens=16` 时 `finish_reason=length`、`content` 为空；智谱在 64 tokens 下 `content` 亦为空。据此连接探测取 `max_tokens=64` 并启用 `allowEmptyContent`（HTTP 200 且 `choices/message` 结构合法即视为连通），工具探测维持 `2048` 且要求合法 `tool_calls`；单测 `connectionProbeTreatsEmptyContentAsReachable`、`toolProbeWithEmptyContentIsMalformedNotUnsupported`。
3. **自动重试白名单**：仅连接建立前失败 / `429` / `503`（且未返回内容）自动重试 1 次；读超时、其他 5xx、HTTP 200 空 `choices` 一律不自动重试。单测 `autoRetryWhitelistMatchesA01Section22`、`probeRetryIsCappedAtOneAttempt`、`serverErrorIsNotAutoRetried`、`retryableFailureWithUsageDoesNotRetryPaidRequest`。
4. 当前 DeepSeek 账户可用模型仅 `deepseek-flash`、`deepseek-v4-pro`（服务商报文列举），`deepseek-chat` 在本账户下不可用；智谱 `glm-5.3-flash` 在本账户可用。

## 四、本轮审查修复记录（2026-12-11，代码审查后）

- **取消传播**：`CancellationException` 不再被 `IllegalStateException` 分支吞并，向上传播（单测 `cancellationPropagatesAndProducesNoResult`）。
- **凭据擦除**：请求体构造前置到凭据签发之前，非法工具 Schema 不发请求也不签发 token；`token.close()` 置于 `finally`。
- **主线程 I/O**：响应读取与 JSON 解析移至可注入的 `ioDispatcher`（默认 `Dispatchers.IO`）。
- **URL 拒绝**：OkHttp 拒收的地址（如带 zone-id 的 IPv6）映射为 `INVALID_URL` 而非逃逸异常（单测 `endpointRejectedByOkHttpMapsToInvalidUrl`）。
- **客户端硬化**：注入客户端若带 `Authenticator`（非 `NONE`）或拦截器直接拒绝；Cookie/重定向在 `newBuilder()` 后强制关闭（单测 `injectedClientIsHardenedAgainstCookiesAndRedirects`）。
- **响应体上限**：超过 2 MiB 的响应体拒收为 `RESPONSE_MALFORMED`（单测 `oversizedResponseIsRejected`）。
- **单飞**：同类探测以 `Mutex` 串行，避免重复点击发出并发付费请求。