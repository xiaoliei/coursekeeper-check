# B 阶段四验收报告

2026-12-18 · main f2d14c4 加本地改动 · Debug

2026-12-19 补充 · 课程管家 019a593 · R11 独立自测包 1.0

**R03 的任务一致性已由真机记录和本地回归验证。R11 在 vivo V2364A 真机上自测 6 项全部通过，C 已于 2026-12-21 复核通过（证据边界见复核记录）。** 12 月 18 日的本地及模拟器结果与 12 月 19 日的[真机记录](../b-r11-2026-12-19/verification.md)分开统计。

## 进度与分工

| 项目 | 结论 | 下一步 |
|---|---|---|
| R01 · A 主责，B 复核 | 已复核手动四页、清 Key 与重启留存。通知与同步沿用 A 引用的既有测试，未在本轮重做。 | E 在 R05、R06 复验同步与升级。 |
| R03 · B 主责，D 联测 | 任务对照通过。教学周、冲突、非零秒由本地测试补足。 | D 已复核历史秒值预览修复通过（2026-12-18）。A 确认混合证据口径。 |
| R07 · F 主责，B 复核 | [12 月 24 日复核](../b-r07-review-2026-12-24/verification.md)确认同机冷启动达标，保存有 3 次功能记录。 | 切周与保存缺基础版同口径对照，待 A 确认验收范围。 |
| R11 · B 主责，C 复核 | 独立自测包在 Android 16 真机上通过 6/6，已归档 [TXT](../b-r11-2026-12-19/R11-20261219-212338.txt)；C 已复核通过（2026-12-21），边界见[复核记录的文末结论](../b-r11-2026-12-19/verification.md)。 | 已更新收官矩阵；无需补跑。 |

## R03 · 手动与对话一致性

[12 月 15 日 D 的荣耀 Magic5 Pro 实测](../d-r03-2026-12-15/verification.md) 基于 5e0aaf9，至 f2d14c4 无 app/src 变化。B 抽查截图 01、02、03、07、08、09 及报告 §四的脱敏数据库记录，未直接读取原机数据库。

- 新建时两条任务均为 HOMEWORK，截止 12 月 20 日 18:30，版本 1。交叉修改后均为 r03target，截止 12 月 21 日 09:15，版本 2。手动与对话来源字段按设计保留。
- 同名任务澄清后只有 12 月 16 日那条变为已完成、版本 2，17 日那条仍为待办、版本 1。已删目标未写入。写入请求从 1 增至 4，与对话新建、修改、完成各一次相符。
- [同快照课程测试](xml/com.coursekeeper.agent.query.AgentQueryToolsTest.xml) 对比课表与工具的日期、周次排课 ID。第 10 周两课在第 2 节重合，代码得到 1 个冲突，第 11 周为 0。冲突由课表逻辑计算，查询工具不输出冲突字段。
- [Room 非零秒回归](xml/com.coursekeeper.agent.QueryWriteLinkTest.xml) 首轮复现历史 18:30:45 与预览目标 18:30 显示相同。修复 TaskWriteTools 的显示格式后，旧值保留秒，新值显示分钟，确认前原记录不变。查询协议仍截到分钟。D 原真机数据无非零秒，本修复不在原截图中。

**保留问题**　D 曾观察到模型未调用工具就编造同名候选，另有排序漂移和省略 23:59 的回复。重名确认弹窗仅凭标题与版本仍难区分。上述情况不能据数据库一致性推断为已解决，建议 C 核对模型输出，A、D 评估在确认弹窗增加课程与截止时间。

## R11 · 授权与数据范围

| 证据 | 观察 |
|---|---|
| [A 的授权弹窗](../a-r01-2026-12-14/05-ai-consent-dialog.png) 与 [设置测试](xml/com.coursekeeper.ai.AiSettingsViewModelTest.xml) | A 记录点击暂不同意后未发起探测。请求计数由自动化独立验证。 |
| [本地 HTTPS 实测](xml/com.coursekeeper.data.ai.ModelAdapterAndProbeTest.xml) | 使用生产调度、查询和 ModelAdapter，通过本机 TLS 服务接收 2 个探测及 3 个对话请求。前 3 个请求无虚构业务记录，第 4 个无任务数据。最终消息逐层核对课程、排课和任务字段集合。5 次请求均无 Cookie，正文无测试 Key、内部 ID 和原始提交 HTML 标记。 |
| [会话回归](xml/com.coursekeeper.ai.AgentRuntimeTest.xml) | 旧响应延迟至新配置已回答后释放，断言新会话无旧问题和旧回答，无待确认项，写入数为 0。 |
| [API 37 模拟器定向验证](xml/com.coursekeeper.ai.R08R12CoreDeviceTest.xml) | 未授权时连接探测被拒，服务收到 0 次请求。授权后使用虚构任务验证工具消息仅含 id、version、title、type、completed。延迟响应期间切换模型，旧会话失效，未写入。此用例在授权后预置双探测成功，实际双探测由 JVM TLS 用例和下述真机自测覆盖。 |
| [vivo V2364A 真机自测](../b-r11-2026-12-19/verification.md) | 授权前两类探测均被拦截，收到 0 次请求。授权后使用虚构数据，核对课程、排课和两种任务的字段白名单及敏感信息。切换配置后新请求无旧数据，迟到文本与工具调用均未触发预览或写入。 |

范围仅覆盖构造的请求与受测入口。未抓取第三方服务商流量，未验证任意自由文本自动脱敏。请勿归档原始请求头、真实凭据、学校个人信息或完整数据库。

## R01 与 BLK-6 复核

[A 的 vivo 真机报告](../a-r01-2026-12-14/verification.md) 记录 48 项仪器测试通过，包含 5 项 CourseDeletionUiTest。抽查 05、07、08、10、11、12 截图，重启前后主页一致。SQLite 对账为 1 学期、1 课程、1 排课、2 任务，已完成版本 2、待办版本 1。清 Key 没有删除业务记录。截图 11 顶部含系统通知，外发前建议裁去。

## 12 月 18 日 · 本地和模拟器回归

本地 **245 项 JVM + 60 项 API 37 模拟器测试全部通过**，共 305 项，0 失败、0 跳过。JVM 限定下列四个包，模拟器跑全部仪器用例，定向预跑未重复计数。[脱敏 XML](xml/) 已移除环境属性、机器名与日志。

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest --tests 'com.coursekeeper.course.*' --tests 'com.coursekeeper.agent.*' --tests 'com.coursekeeper.ai.*' --tests 'com.coursekeeper.data.ai.*' --console=plain
.\gradlew.bat :app:connectedDebugAndroidTest --offline
```

调试包 `app/build/outputs/apk/debug/app-debug.apk`，SHA-256 为 `569CE0EDECE98B4B4DE1E6062678B3726A1E5EF2C3FE6CECFD6A66605007D689`。

## 12 月 19 日 · R11 真机自测

vivo V2364A（Android 16 / API 36）于 21:23:38（UTC+8）运行 `com.coursekeeper.r11check` 1.0，耗时 3.807 秒。通过 6 项，失败 0 项，未执行 0 项。[手机原始 TXT](../b-r11-2026-12-19/R11-20261219-212338.txt) 内的 APK 摘要与交付的独立自测包一致，详见[真机记录](../b-r11-2026-12-19/verification.md)。

独立自测包使用 `019a593` 的共享代码、本机 HTTPS 模拟服务和内存 Room 虚构数据。此次未连接第三方模型，也未在真机执行原工程仪器测试。上面的 Debug 包摘要及模拟器 XML 仅对应 12 月 18 日的回归。

### 如需补充原工程真机仪器测试

在专用测试机启用 USB 调试并授权，用 `adb devices` 确认序列号。下列命令在仓库根目录执行，使用临时 Room 库、测试密钥和本机 HTTPS 服务。Gradle 会安装测试包，请使用无个人业务数据的测试设备。

```powershell
$env:ANDROID_SERIAL = '替换为测试机序列号'
.\gradlew.bat :app:connectedDebugAndroidTest '-Pandroid.testInstrumentationRunnerArguments.class=com.coursekeeper.ai.R08R12CoreDeviceTest#r11ConsentPayloadAndConfigIsolation'
```

补跑时核对 XML 中目标用例实际执行且无失败、错误或跳过，记录设备、系统、提交号与 APK 摘要，脱敏后单独归档，交 C 复核。

## D 复核记录（2026-12-18）

- **复核人**：成员 D
- **范围**：`TaskWriteTools.dueLabel()` 历史截止秒值预览修复（`7316203`）及 `QueryWriteLinkTest.r03HistorySecondsAreVisibleBeforeMinuteReplacement`。
- **核对**：`dueLabel` 改用 `LocalDateTime.toString().replace('T', ' ')`，零秒常规记录仍输出 `yyyy-MM-dd HH:mm`，非零秒记录保留秒；查询 wire 仍按契约截到分钟；`DUE_FORMAT` 删除后全仓无其他引用。
- **本地复跑**（2026-12-18，独立于 CI）：`QueryWriteLinkTest` 6/0（新用例实际执行，验证 `2026-12-20 18:30:45 → 2026-12-20 18:30`、确认前原记录不变）、`TaskWriteToolsTest` 32/0、`AgentQueryToolsTest` 18/0、`AgentRuntimeTest` 22/0；CI `3a12852` 绿。
- **结论**：历史秒值预览修复**复核通过，无 P0/P1**。限制同 B 报告：D 原真机数据无非零秒任务，本修复为单测 + 代码复核验证，无对应真机截图。
- **保留**：模型自编候选、排序漂移与省略截止时间、同名确认弹窗不可区分三条观察仍未解决，按本报告建议交 C 核对模型输出、A/D 评估确认弹窗展示。
