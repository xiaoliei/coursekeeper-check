# 课程管家 · B 成员工作交接

更新于 2026-12-18。仓库 [coursekeeper-check](https://github.com/xiaoliei/coursekeeper-check)，分支 `main`。本轮基线 `f2d14c4`，阶段四改动随本文件同批提交。用 `git log -1 --oneline -- docs/B-工作交接.md` 查询交接版本。

## 当前状态

**阶段四本地验证通过，阶段五已归档阶段报告与测试证据。R11 物理机复跑、队友复核及最终签收仍待完成。**

| 项目 | 已完成 | 下一步 |
|---|---|---|
| BLK-6、R01 | 仅手工课可删除。A 的真机套件含 5 项删除保护测试，B 已核对手动四页和清 Key 后的数据留存。 | 通知与同步的复测范围见 [A 的记录](evidence/a-r01-2026-12-14/verification.md)。 |
| R03 | D 真机任务对照通过。B 补测日期、周次、冲突及历史秒值，修复确认预览看不出秒数变化的问题。 | D 已复核 `18:30:45 → 18:30` 的预览通过（2026-12-18），A 确认验收范围。 |
| R11 | 未授权零请求、虚构探测、请求字段、配置隔离与迟到响应通过本地 TLS 和模拟器验证。 | B 用专用物理机复跑，C 复核脱敏证据后更新矩阵。 |
| R07 | B 为复核人。 | F 提供同机同 release 包的三态数据后，B 核对冷启动、保存、切周各 20 次及 105.5 ms 基线。 |

## 下一次先做 R11

1. 在仓库根目录运行 `git status -sb` 和 `git pull --ff-only`，保留本地改动。记录 `git rev-parse HEAD`。环境为 Windows、JDK 21、Android SDK 37，使用仓库 Gradle Wrapper。
2. 连接已授权 USB 调试的专用测试机，确认仅选择目标物理设备。以下命令会安装调试包和测试包，使用本地 HTTPS、虚构数据和临时 Room 库，无需真实 Key。
3. 在 PowerShell 中执行以下命令。将序列号替换为设备列表中的实际值。

```powershell
adb devices -l
$env:ANDROID_SERIAL = '测试机序列号'
.\gradlew.bat :app:connectedDebugAndroidTest '-Pandroid.testInstrumentationRunnerArguments.class=com.coursekeeper.ai.R08R12CoreDeviceTest#r11ConsentPayloadAndConfigIsolation'
Get-FileHash app/build/outputs/apk/debug/app-debug.apk -Algorithm SHA256
```

4. 检查 `app/build/outputs/androidTest-results/connected/debug/` 下的 XML，确认目标用例实际运行且无失败、错误和跳过。将设备型号、Android 版本、提交号、包摘要和脱敏 XML 归档至 `docs/evidence/b-r11-日期/`，勿上传原始请求头、序列号、密钥或个人信息。
5. 请 C 复核后更新[收官矩阵](2026-12-11-BYOK收官待完成清单.md)。如有问题，保留未通过标记并记录复现步骤。A 负责项目最终签收。

## 交付与回归

- [阶段二](evidence/b-stage2-2026-12-14/verification.md) · [阶段三](evidence/b-stage3-2026-12-14/verification.md) · [阶段四与测试证据](evidence/b-stage4-2026-12-18/verification.md) · [D 的 R03 对账](evidence/d-r03-2026-12-15/verification.md)
- [B-A02](B-A02-只读查询契约-v0.1.md) 与 [A01 §4.4](A01-BYOK协议与接口契约草案-v0.1.md) 沿用原文件名。B 的 `agent/query/` 读取仓储快照，C 的 `ai/AgentRuntime.kt` 负责澄清，D 的 `agent/TaskWriteTools.kt` 负责预览及确认。只读接口保留分钟精度，写入使用查询所得 ID 和版本。
- 2026-12-18 本地 Debug 和 Release 各 680 项 JVM 测试全部通过，均无跳过。API 37 模拟器 60 项通过。两个变体构建和 lintVitalRelease 均成功。全量回归命令如下。两种构建变体共享测试，不将其相加计算独立用例。阶段四报告的 245 项 JVM 测试是全量 Debug 的子集。模拟器与物理机记录分开。

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:testReleaseUnitTest :app:assembleRelease
.\gradlew.bat :app:connectedDebugAndroidTest
```

**已知限制**　模型可能自行编造候选、改变排序或省略截止时间。同名同版本任务的确认弹窗仍需 A、D 评估补充课程与截止时间。停课覆盖层及群消息解析留到后续版本。本次不含正式发布签名和团队终签。
