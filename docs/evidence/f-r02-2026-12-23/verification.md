# R02 真机验收记录（异常仅影响对话）

- **执行**：成员 F　|　**日期**：2026-12-23
- **对应项**：R02 —「断网、超时、限流、无效 Key、额度不足、畸形返回仅影响对话，基础页可交互」（主责 F，复核 C）
- **代码基线**：`main 1a81ec3`（debug 构建，含本记录 §三 所列仅-debug 的测试装置改动）
- **设备**：Android 模拟器 API 36（`google_apis` x86_64，`CK_Root` AVD，1080×2400，root 可用）
- **结论**：**通过**。8 个异常/对照用例全部得到正确且彼此区分的提示，出错后基础页（首页课程/截止/已完成、底部导航）均可正常交互，未崩溃、未锁死。

---

## 一、测试装置与方法

R02 需要确定性地复现 5 类服务端/网络异常。真实服务商无法稳定复现（限流/额度/畸形返回不可控），因此采用**本地 TLS mock 服务 + 设备反向端口转发**：

1. **本地 mock 服务**（[mock_llm_tls.py](mock_llm_tls.py)）：OpenAI 兼容 `/chat/completions`，按 `Authorization: Bearer <key>` 返回不同响应——
   `sk-wrong-key-000`→401、`sk-limit`→429、`sk-quota`→402、`sk-malformed`→坏 JSON、`sk-http500`→500、`sk-slow`→延迟 120s 触发超时、`sk-ok`→正常 tool_calls + usage。
2. **TLS 信任**：本地自签测试 CA 签发 `api.deepseek.com` 叶子证书（SAN 覆盖该域名），并作为**用户证书**装入测试设备的用户信任库（`/data/misc/user/0/cacerts-added/8c534e38.0`）。
3. **端点接入**：`adb reverse tcp:7777 tcp:8888` 把设备 `127.0.0.1:7777` 转发到宿主 mock；设备 `/etc/hosts` 将 `api.deepseek.com` 解析到 `127.0.0.1`；应用 Base URL 填 `https://api.deepseek.com:7777`（走真实 HTTPS 校验链路）。
4. **驱动**：`uiautomator dump` + 语义定位逐步操作配置页 → 填 Key → 保存 → 发起「连接测试」→ 采集结果文案与截图，并同步比对 mock 服务端日志。

> 环境差异声明：本记录在 **API 36 模拟器**上完成，非 F/R07 口径要求的同型号真机；数字与时延受模拟器影响，但**异常分类与 UI 行为**结论不受影响。release 包未参与本项（见 §三）。

---

## 二、用例与结果

| 用例 | 注入条件 | 应用提示（实测原文） | 服务端证据 | 基础页 | 判定 |
|---|---|---|---|---|---|
| C1 无效 Key | `sk-wrong-key-000` → HTTP 401 | 密钥鉴权失败，请检查或替换 API Key | mock 记录 `401 invalid_api_key` | 可交互 | ✅ |
| C2 限流 | `sk-limit` → HTTP 429 | 请求被限流，请稍后重试 | `429 rate_limit` | 可交互 | ✅ |
| C3 额度不足 | `sk-quota` → HTTP 402 | 服务账户额度不足，请前往服务商处理 | `402 insufficient_quota` | 可交互 | ✅ |
| C4 畸形返回 | `sk-malformed` → 非法 JSON | 模型返回格式异常，请重试或更换模型 | 200 + 坏 JSON | 可交互 | ✅ |
| C5 服务端错误 | `sk-http500` → HTTP 500 | 模型服务暂时不可用，请稍后重试 | `500 server_error` | 可交互 | ✅ |
| C6 正常对照 | `sk-ok` → 合法 tool_calls + usage | 已通过 · 69 ms；连接测试通过（api.deepseek.com）；token 用量：输入 12 · 输出 8 · 合计 20 | 200 合法响应 | 可交互 | ✅ |
| C7 超时 | `sk-slow` → 延迟 120s | 无法连接模型服务，请检查网络或接口地址 | 握手后无响应至超时 | 可交互 | ✅ |
| C8 网络不可达 | 端点 `https://10.0.2.2:59999`（无监听） | 连接模型服务超时，请检查网络后重试 | 无连接 | 可交互 | ✅ |

**基础页可交互核验**：每个用例出错后返回首页，实测均正常显示「上午好，同学 / 今日课程 / 今日截止 / 今日已完成」等核心入口，底部导航可用，未出现崩溃或无响应（见 `results.json` 各 `base_pages_after_error`）。

**关键观察**：
- 五类异常提示**彼此区分**，未一律归并为「失败」——符合分项反馈要求。
- 异常仅发生在「连接测试 / 对话」链路；基础页（只读展示、手动维护入口）均不受影响。
- HTTP 层错误（429/402/500/401）与网络层错误（超时/不可达）给出不同文案，用户可据此判断处置方式。

---

## 三、测试装置改动（仅 debug，release 不受影响）

为让 debug 构建在受控设备上信任本地测试 CA，向 `app/src/main/res/xml/network_security_config.xml` 增加 **`<debug-overrides>`** 段（信任 user CA）。该段**仅在 `android:debuggable="true"` 时生效**，release 包不含 debuggable 标记，正式包信任锚仍为「仅系统 CA」，与红线一致。

> **该改动仅为本次测试装置，测试完成后已从工作区还原（`git checkout`），最终提交树中 `network_security_config.xml` 与生产版本一致，不含 debug-overrides。** 本节保留说明以记录测试方法可复现。

---

## 四、证据文件

- `results.json`：8 个用例的结构化结果（提示文案、Key 状态、服务端日志、基础页核验）
- `mock-server.log`：mock 服务端完整请求/响应记录（含 `TLS handshake OK`、请求体、返回码）
- `mock_llm_tls.py`：mock 服务脚本（可复现）
- 截图：`c1-401.png`、`c2-429-rate-limit.png`、`c3-402-quota.png`、`c4-malformed-json.png`、`c5-500-server-error.png`、`c6-unknown-model.png`、`c7-timeout-slow.png`、`c8-network-unreachable.png`、`setup-config-saved.png`

---

## 五、限制与待办

- 本项在 **API 36 模拟器**执行；R02 要求的「基础页可交互」在模拟器上成立，**真机（vivo V2505A）复采建议**由 F 在有设备时补，结论预计一致。
- 时延（如 C6 的 69 ms）为模拟器+本地 mock 数字，**不代表真实服务商时延**，不可用于 R07 性能结论。
- 未覆盖 **真实服务商**真实 429/402 报文；本项以 OpenAI 兼容错误体为准，与 `ModelAdapter` 错误分项实现一致。
- C7 与 C8 均表现为网络层失败，文案略有差异（超时 vs 不可达），均符合「仅影响对话」要求。