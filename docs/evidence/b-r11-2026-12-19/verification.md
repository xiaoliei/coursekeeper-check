# B · R11 真机自测记录

**2026-12-19，vivo V2364A 真机自测通过 6/6，失败 0 项，未执行 0 项。** B 已归档[手机导出的原始 TXT](R11-20261219-212338.txt)；C 已复核通过（2026-12-21，边界见文末）。

## 运行信息

| 项目 | 记录 |
|---|---|
| 设备与系统 | vivo V2364A，Android 16，API 36 |
| 开始时间与耗时 | 2026-12-19 21:23:38 +08:00，3.807 秒 |
| 自测应用 | `com.coursekeeper.r11check` 1.0 |
| 课程管家共享代码 | [019a593](https://github.com/xiaoliei/coursekeeper-check/commit/019a593715eda393ef11ba8e0dc016436e65ad41) |
| 自测 APK SHA-256 | `784d91d4caf12674529c853f1579672519a6e4e67e0d2efe98cfe54db264c88b` |
| 原始 TXT SHA-256 | `b27d90c7449169d1a1eb201c6e83e3d3e3d5b3d7fdd904788da53f53e04a5ecf` |

已核对手机报告中的 APK 摘要与交付的自测包一致。TXT 摘要按导出原始字节计算，编码为带 BOM 的 UTF-8，换行符为 LF。

## 六项实测结果

| 检查 | 设备记录 | 耗时 |
|---|---|---:|
| 未授权请求拦截 | 连接、工具探测均被拒绝，本机服务收到 0 次请求 | 86 ms |
| 虚构数据探测 | 两次 HTTPS 探测只用 `ping` 和虚构天气工具 | 32 ms |
| 查询字段白名单 | 课程 4 个字段、排课 7 个字段。无截止时间且无关联课程的任务为 5 个字段，包含截止时间和课程信息的任务为 8 个字段 | 87 ms |
| 敏感信息检查 | 前 5 次请求均无 Cookie，正文未含测试密钥或教务标记 | 0 ms |
| 切换模型配置 | 旧会话和验证状态已清除，新请求未携带旧数据 | 1816 ms |
| 迟到响应与写入 | 迟到文本和工具调用均被隔离，预览 0 次、写入 0 次 | 1784 ms |

## 复核范围

本轮由独立自测应用调用课程管家共享代码，在手机上使用本机 HTTPS 模拟服务及内存 Room 虚构数据。未访问外部模型，未读取其他应用的数据。授权前的请求计数只覆盖这两类探测，敏感信息结论限于受测请求。

本次真机证据为 TXT。此前的 [JVM 与 API 37 模拟器 XML](../b-stage4-2026-12-18/verification.md) 单独保留。本次未在物理机上执行原工程的 `connectedDebugAndroidTest`，也没有该命令生成的真机 XML。

请 C 对照 [A01 的 R11 条目](../../A01-BYOK协议与接口契约草案-v0.1.md) 复核六项结果及证据范围，确认后更新[收官矩阵](../../2026-12-11-BYOK收官待完成清单.md)。如需原工程仪器测试，按[阶段四报告](../b-stage4-2026-12-18/verification.md)中的定向命令补跑并另行归档。

## C 复核结论（2026-12-21）

**复核通过：采信 B 归档的真机独立自测 6/6 结果，并对照同提交的仓库内 JVM / API 37 模拟器同口径用例，R11 可按现有 A05 口径收口；证据边界见下。**

- **原始报告可核对**：仓库内原始 TXT 的 Git blob 为 1292 字节、UTF-8 BOM + LF，SHA-256 为 `b27d90c7449169d1a1eb201c6e83e3d3e3d5b3d7fdd904788da53f53e04a5ecf`，与本文运行信息一致。工作区因 `core.autocrlf=true` 为 CRLF（1317 字节），不是报告原件；以 Git blob 字节为准。APK 未入库，APK 的 SHA-256 只能采信 B 的记录，C 未重算。
- **A01 R11 四项对照**：拒绝授权 0 请求 → `consentRequiredBeforeAnyNetworkTraffic`、`r11ConsentPayloadAndConfigIsolation`（未授权连接探测被拒、服务端 0 请求）与真机 TXT「未授权请求拦截」；测试仅虚构数据 → `probeSendsExpectedMaxTokensAndFictionalToolsOnly`、`r11InspectActualTlsToolRequests` 与 TXT「虚构数据探测」；最小字段 / 无教务凭据 → 生产 `AgentQueryTools` 白名单、`realQueriesExposeOnlyWhitelistedToolFields`、`r11InspectActualTlsToolRequests`、`r11ConsentPayloadAndConfigIsolation` 与 TXT「查询字段白名单」「敏感信息检查」；换配置隔离 → `r11LateResponseCannotCrossConfigurationBoundary`、`stalePreviewIsAbortedAfterConfigChange`、`configChangeWhileProbeInFlightCancelsAndNeverWrites`、`r11ConsentPayloadAndConfigIsolation` 与 TXT「切换模型配置」「迟到响应与写入」。
- **仓库内独立复核**：同提交 `019a593` 的[阶段四报告](../b-stage4-2026-12-18/verification.md)及归档 XML 中，`ModelAdapterAndProbeTest` 34/34、`AgentRuntimeTest` 22/22、`R08R12CoreDeviceTest` 10/10 均 0 失败 / 0 跳过；其中 JVM TLS 用例检查了本机 TLS 服务实际截获的 5 个请求（2 次探测 + 3 次对话），设备用例在 API 37 模拟器上复核未授权零请求与配置切换隔离。C 于 2026-12-21 在 `b058ef6` 运行全仓 JVM 单测，**680 项 / 0 失败 / 0 跳过**。
- **证据边界**：`com.coursekeeper.r11check` 的源码与 APK 未提交仓库，C 没有独立重跑该真机自测包；本结论建立在 B 的原始 TXT、可核对的提交 / 代码与同口径仓库内自动化测试之上。结论不覆盖真实服务商流量、自由文本脱敏或其他未受测入口；与 B 本文「复核范围」一致。若后续需要更严格的原工程真机 XML，可按 B 交接的定向命令补跑，作为增强证据，不影响本次复核结论。
