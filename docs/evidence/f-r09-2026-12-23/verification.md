# R09 真机验收记录（分项反馈与双测启用门禁）

- **执行**：成员 F　|　**日期**：2026-12-23
- **对应项**：R09 —「错地址（含 http://）/ 错 Key / 错模型 / 不支持工具分项反馈，连接与工具测试分离，未双通过不可启用」（主责 F，复核 A）
- **代码基线**：`main 1a81ec3`（debug 构建，含 [f-r02](../f-r02-2026-12-23/verification.md) §三 所述仅-debug 测试装置改动）
- **设备**：Android 模拟器 API 36（`google_apis` x86_64，`CK_Root` AVD）
- **结论**：**通过**。五类错误分项反馈彼此区分；连接测试与工具能力测试**独立触发、独立判定**；**仅当两者均通过时 AI 总开关才可启用**（实测 `enabled` 属性为 `false`/`true` 严格对应）。

---

## 一、测试装置

同 [R02 记录](../f-r02-2026-12-23/verification.md) §一：本地 TLS mock + `adb reverse` + hosts 映射 + 用户 CA。mock 额外支持 **model 维度的分项行为**：
- `model=unknown-model-x` → HTTP 404 `model_not_found`（模拟错模型）
- `model=no-tool-support` → 即使请求带 `tools` 也只返回 content、不含 `tool_calls`（模拟不支持工具）
- 其余按 key 行为（正常/401/429/…），见 [mock_llm_tls.py](mock_llm_tls.py)

---

## 二、分项反馈用例

| 用例 | 注入条件 | 应用提示（实测原文） | 判定 |
|---|---|---|---|
| R09a 错地址 http | Base URL = `http://api.deepseek.com` | **模型接口仅允许 HTTPS**（输入即拦截，未发网络请求） | ✅ |
| R09b 非法地址 | Base URL = `https://` | **请输入有效的 HTTPS 接口地址** | ✅ |
| R09c 错 Key | Key `sk-wrong-key-000` → 401 | **密钥鉴权失败，请检查或替换 API Key**（连接、工具两处一致） | ✅ |
| R09d 错模型 | model `unknown-model-x` → 404 | **接口地址或模型不存在，请核对 Base URL 与模型名称** | ✅ |
| R09e 不支持工具 | model `no-tool-support`（请求含 tools 但返回无 tool_calls） | 连接测试**已通过 · 24 ms**；工具能力测试**模型未返回工具调用，不能启用 Agent；请更换支持工具调用的模型** | ✅ |
| R09f 正常对照 | model `deepseek-flash` + `sk-ok` | 连接**已通过 · 28 ms**；工具**已通过 · 10 ms** | ✅ |

**结论**：错地址、错 Key、错模型、不支持工具给出**四类不同的分项文案**，用户可据此定位问题。

---

## 三、连接/工具分离与启用门禁（关键）

在每种状态下读取 AI 总开关（Compose Switch）的 `enabled` 属性：

| 场景 | 连接测试 | 工具能力测试 | 开关 enabled | 开关 checked | 判定 |
|---|---|---|---|---|---|
| 工具不支持（`no-tool-support`） | ✅ 通过 24 ms | ❌ 未返回工具调用 | **false** | false | ✅ 不可启用 |
| 双测通过（`deepseek-flash`） | ✅ 通过 23 ms | ✅ 通过 16 ms | **true** | false | ✅ 可启用 |
| 鉴权失败（错 Key） | ❌ 鉴权失败 | ❌ 鉴权失败 | **false** | false | ✅ 不可启用 |

**核心结论**：AI 开关的可用性严格等价于「连接 + 工具双通过」。**仅连接通过（工具未通过）时开关仍为 `false`，无法启用 Agent**，符合 A01 §4.2 双测红线与 README 的「未双通过不可启用」。

---

## 四、证据文件

- `results-feedback.json`：6 个分项用例结果（含各用例 URL 校验、连接、工具、开关状态）
- `results-gate.json`：3 个门禁用例（工具失败/双通过/错 Key）的开关 `enabled/checked` 实测值
- `mock-server.log`：mock 服务端请求轨迹（含 404 model_not_found、无 tool_calls 响应）
- `mock_llm_tls.py`：mock 服务脚本（含 model 维度分支，可复现）
- 截图：`r09a-http-url-rejected.png` … `r09f-both-pass.png`

---

## 五、限制与待办

- API 36 模拟器执行；R09 要求的「分项反馈 + 双测门禁」为纯逻辑/UI 行为，模拟器与真机应一致，**建议 A 复核时在真机抽查双测门禁一项**。
- 未覆盖非 OpenAI-compatible 协议（首期不支持，见《已验证协议与兼容模型列表》§一）。
- 错地址判定以应用内 `normalizeAiBaseUrl`（HTTPS-only、无 query/fragment/userInfo）为准；`http://` 在输入层即被拒绝，符合红线。