# A 侧复核与终审记录：R09 复核、R07 验收范围签收与锁包一致性核对（2026-12-26）

- **复核 / 终审人**：成员 A（刘毅，学号 2024611096）
- **日期**：2026-12-26
- **代码基线**：`main d4f9ad8`（锁定发布提交 `1a81ec3`，最后代码提交 `7316203`；核查 `git diff --stat 1a81ec3..HEAD -- app/` 输出为空，自 `1a81ec3` 锁包以来 `app/` 生产代码、单测、仪器测试与构建脚本零变动）
- **复核对象**：
  - **R09**（主责 F / 复核 A）：[f-r09-2026-12-23/verification.md](../f-r09-2026-12-23/verification.md)
  - **R07**（主责 F / 复核 B / 范围签收 A）：[R07-同机release性能对比报告.md](../../R07-同机release性能对比报告.md)、[b-r07-review-2026-12-24/verification.md](../b-r07-review-2026-12-24/verification.md)

---

## 一、R09 复核记录（分项反馈与双测启用门禁）

### 1.1 证据与代码逐项核对

逐一核对了 `docs/evidence/f-r09-2026-12-23/` 下全部原始材料（`verification.md`、`results-feedback.json`、`results-gate.json`、`mock-server.log` 与 6 张截图 `r09a`–`r09f`），并与生产代码 `AiUiContract.kt`、`AiSettingsScreen.kt`、`AiSettingsViewModel.kt`、`ModelAdapter.kt` 交叉核对：

| 核对项 | 原始材料核查结果 | 代码与互证核对 | 判定 |
|---|---|---|---|
| **R09a 错地址（`http://api.deepseek.com`）** | `results-feedback.json` 捕获内联红字 `模型接口仅允许 HTTPS`；`r09a-http-url-rejected.png` 显示两项探测均返回 `请先保存配置修改`；`mock-server.log` 在 `17:27:11–17:30:58` 间 0 次业务请求 | `normalizeAiBaseUrl` 在输入/保存层拦截非 HTTPS；A 侧 vivo 真机截图 [03-ai-https-reject.png](../a-r01-2026-12-14/03-ai-https-reject.png) 直接拍摄到 `http://jw.stu.edu.cn` 实时红字 `模型接口仅允许 HTTPS` | 通过 |
| **R09b 非法 HTTPS 地址（`https://`）** | `results-feedback.json` 捕获内联红字 `请输入有效的 HTTPS 接口地址`；`r09b-invalid-url-rejected.png` 显示 `请先保存配置修改`；mock 0 请求 | 与 `normalizeAiBaseUrl` 空主机名拦截口径一致 | 通过 |
| **R09c 错 Key（401）** | `r09c-wrong-key.png` 显示掩码 `••••-000` 及连接/工具两区均提示 `密钥鉴权失败，请检查或替换 API Key`；与 `results-feedback.json` 及 `mock-server.log`（`17:30:58`、`17:31:08` 均返回 `401`）一致 | 与 `ModelAdapter` 401 → `AUTH_FAILED` 映射及 F 真实服务商 401 实测（`f-model-probe-2026-12-11`）一致 | 通过 |
| **R09d 错模型（404）** | `r09d-wrong-model.png` 连接/工具两区均显示 `接口地址或模型不存在，请核对 Base URL 与模型名称`；与 `results-feedback.json` 及 `mock-server.log`（`17:32:13`、`17:32:27` 均返回 `404 model_not_found`）一致 | 与 `ModelAdapter` 404 → `MODEL_NOT_FOUND` 映射一致；真实服务商 400 型 `model_not_found`（DeepSeek / 智谱 `1211`）另由 `f-model-probe-2026-12-11` 与 JVM 单测覆盖 | 通过 |
| **R09e 不支持工具** | `r09e-tools-not-supported.png` 显示连接测试 `已通过 · 24 ms`（`token 用量：输入 12 · 输出 8 · 合计 20`），工具能力测试红字 `模型未返回工具调用，不能启用 Agent；请更换支持工具调用的模型`；与 `mock-server.log`（`17:33:32` ping 成功、`17:33:46` `200 content only`）一致 | 证实连接与工具能力测试完全独立触发、独立判定，连接通过不等于工具可用 | 通过 |
| **R09f 双通过对照** | `r09f-both-pass.png` 显示连接 `已通过 · 28 ms`、工具 `已通过 · 10 ms`；与 `mock-server.log`（`17:34:50`、`17:35:04`）一致 | 正常配置下两项测试均通过并展示耗时与用量 | 通过 |
| **双测启用门禁（3 态）** | `results-gate.json` 与 `mock-server.log`（`17:37:19–17:40:08`）记录：`gate-tools-fail`（仅连接过、工具失败）开关 `enabled=false`、`checked=false`；`gate-wrong-key` 开关 `enabled=false`；`gate-both-pass` 开关 `enabled=true` 且提示切换为 `当前配置的连接与工具能力均已验证。` | 对照生产 `AiSettingsScreen.kt:62-63`（Switch `enabled` 绑定 `isCurrentRevisionVerifiedForAgent`）与 `AiSettingsViewModel.kt:136`（`setEnabled(true)` 服务端/状态层兜底拒开）；同时由 A 侧 vivo V2505A 真机仪器测试 `AiScreensUiTest#consentGatesProbesAndBothResultsAreRequiredToEnableAi`（4/4 OK，见 [a-r01-2026-12-14](../a-r01-2026-12-14/verification.md)）在物理真机独立验证仅连接通过时开关不可点、双通过后可开启 | 通过 |

### 1.2 复核结论与已披露边界

- **R09 复核结论**：**通过，无 P0/P1**。五类错误分项文案彼此区分、连接与工具测试独立、未双通过不可启用 AI 总开关均已闭环。
- **非阻塞边界说明**：
  1. F 本轮 R09 在 **API 36 模拟器 + 本地 TLS Mock** 上执行（临时 debug-only `network_security_config` 已还原，已验证 `git diff 1a81ec3..HEAD -- app/` 为空）；物理真机侧的双测开关门禁与非 HTTPS 拦截由 A 侧 vivo V2505A 真机记录（`a-r01-2026-12-14` 的 `AiScreensUiTest` 4/4 与 `03-ai-https-reject.png`）互补闭环，真实服务商错误响应由 F 的 `f-model-probe-2026-12-11` 互补闭环。
  2. `r09a-http-url-rejected.png` 与 `r09b-invalid-url-rejected.png` 截屏位置滚在配置页下半区（展示「请先保存配置修改」与 0 网络请求），输入框下方的红字校验文案记录在 `results-feedback.json`，并由 A 侧 `03-ai-https-reject.png` 补充物理真机直拍，不影响通过结论。
  3. 脱敏核查：全部 JSON、日志与 6 张截图仅使用虚构 Key（`sk-ok`、`sk-wrong-key-000`）与本地 mock 域名映射，无真实凭据或个人信息泄露。

---

## 二、R07 验收范围终审拍板（A 签收）

对照 F 的 [R07-同机release性能对比报告.md](../../R07-同机release性能对比报告.md)、真机原始数据目录 [f-r07-device-2026-12-23](../f-r07-device-2026-12-23/verification.md) 与 B 的 [b-r07-review-2026-12-24/verification.md](../b-r07-review-2026-12-24/verification.md)：

1. **已达标的核心量化指标**：
   - **真机同机同正式签名 release 包冷启动（Xiaomi 23113RKC6C / Android 14，n=20，非预热 COLD）**：
     - `9fc8810` 基础版基线：中位 `233.0 ms` / P95 `248.1 ms`
     - `1a81ec3` BYOK AI 关闭：中位 `232.0 ms`（**-0.4%**）/ P95 `243.1 ms`（**-2.0%**）
     - `1a81ec3` BYOK AI 空闲：中位 `232.5 ms`（**-0.2%**）/ P95 `244.5 ms`（**-1.5%**）
     - 满足 A01 §6.2 **相对劣化 ≤10%** 且 **绝对中位/P95 ≤300 ms** 门槛；模拟器两态对照方向一致（AI 空闲 vs 关闭中位 `+0.4%`）。
   - **任务保存功能核验**：3 次新建、保存与删除后数据计数完整复原，无崩溃、无数据库写锁卡顿。
   - **全仓回归与脚本修正**：`1a81ec3` 双变体单测 **680/680**、仪器测试 **70/70**、CI run `51092979506`（含 release 签名指纹校验）全绿；B 已修复测量脚本列号解析与防误采校验（离线回归 6/6）。
2. **A 终审拍板结论（接受缩减范围签收）**：
   - **同意按当前已实测范围签收 R07 通过**，不要求在个人日常手机上强行批量造数或为补采重开锁包。
   - **明确登记为本轮已知限制（转入 v1.1 专用测试机性能专项）**：
     - 课表切周的 `9fc8810` 同口径对照与「AI 请求中」同步时间窗逐帧复采（旧脚本固定列号与长会话漂移原因留待后续用 B 已修正的 `week.py` 复采）；
     - 任务保存 20 次端到端定量耗时采样（本轮按 3 次轻量功能核验口径结项）。

---

## 三、关联事项与锁包终核

1. **锁包代码零漂移核对**：`git diff --stat 1a81ec3..HEAD -- app/` 为空，说明 F 锁定的最终 BYOK CI release 包 `coursekeeper-0.2.0-1a81ec3-release.apk`（`9,702,571 B`，SHA-256 `8811183092c384a6de3922201b67451623f66b1a7b8279a6c914c05f432efd5f`，CI run `51092979506`，证书指纹 `c4511df7…`）与当前主线 `app/` 代码完全一致。
2. **D 确认弹窗补充评估处理**：[D-确认弹窗展示-评估与建议.md](../../D-确认弹窗展示-评估与建议.md)（方案 ②：在 `TaskWriteTarget` 与确认弹窗目标块补显示课程名与截止时间以区分同名同版本任务）不涉及 0 误写红线，因 `1a81ec3` 已锁包，本轮不改代码，统一登记入《BYOK 收官待完成清单》§四 v1.1 优先改进项。
