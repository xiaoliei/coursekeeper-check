# 课程管家 · B 成员工作交接

更新于 2026-12-24。仓库 [coursekeeper-check](https://github.com/xiaoliei/coursekeeper-check)，分支 `main`。阶段四本地回归基线为 `f2d14c4` 加当时的本地改动，R11 真机自测使用 `019a593` 的共享代码。用 `git log -1 --oneline -- docs/B-工作交接.md` 查询交接版本。

## 当前状态

**R11 真机自测 6/6 通过，B 已归档原始报告，C 已于 2026-12-21 复核通过（证据边界见[复核记录](evidence/b-r11-2026-12-19/verification.md)文末）。** R03 已通过。B 已复核 R07 原始数据，冷启动达标。切周和任务保存的量化范围待 A 确认。

| 项目 | 已完成 | 下一步 |
|---|---|---|
| BLK-6、R01 | 仅手工课可删除。A 的真机套件含 5 项删除保护测试，B 已核对手动四页和清 Key 后的数据留存。 | 通知与同步的复测范围见 [A 的记录](evidence/a-r01-2026-12-14/verification.md)。 |
| R03 | D 真机任务对照通过。B 补测日期、周次、冲突及历史秒值，修复确认预览看不出秒数变化的问题。 | D 已复核 `18:30:45 → 18:30` 的预览通过（2026-12-18），A 确认验收范围。 |
| R11 | 本地 TLS、模拟器验证通过。vivo V2364A（Android 16）[真机自测](evidence/b-r11-2026-12-19/verification.md)通过 6/6，耗时 3.807 秒；C 已复核通过（2026-12-21）并更新矩阵。 | 无需补跑；若后续需要原工程真机 XML，可按需增强。 |
| R07 | [B 复核](evidence/b-r07-review-2026-12-24/verification.md)确认冷启动达标，3 次保存与删除后计数复原。已修复采集脚本。 | A 确认是否接受缩减范围。若需严格量化，由 F 补采基础版和集成版切周、保存数据，B 复核。 |

## R11 复核记录

1. 核对[真机记录](evidence/b-r11-2026-12-19/verification.md)和[手机导出的 TXT](evidence/b-r11-2026-12-19/R11-20261219-212338.txt)。本次独立自测包使用本机 HTTPS 模拟服务和虚构数据，APK 摘要与交付包一致。
2. 对照[阶段四报告](evidence/b-stage4-2026-12-18/verification.md)中的本地和模拟器证据。真机 TXT 与原工程仪器测试 XML 分开归档。
3. **C 已于 2026-12-21 复核通过**并更新[收官矩阵](2026-12-11-BYOK收官待完成清单.md)。若后续仍需原工程真机 XML，B 按下方流程补跑（增强证据，不阻塞本次结论）。

### 原工程仪器测试补跑流程（按需）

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

## 交付与回归

- 2026-12-24 在 `8ed56e1` 复跑，Debug 和 Release 各 680 项单测、API 37 模拟器 70 项、采集脚本 6 项全部通过。见[联调记录](evidence/b-r07-review-2026-12-24/verification.md)。

- [阶段二](evidence/b-stage2-2026-12-14/verification.md) · [阶段三](evidence/b-stage3-2026-12-14/verification.md) · [阶段四与测试证据](evidence/b-stage4-2026-12-18/verification.md) · [D 的 R03 对账](evidence/d-r03-2026-12-15/verification.md)
- [B-A02](B-A02-只读查询契约-v0.1.md) 与 [A01 §4.4](A01-BYOK协议与接口契约草案-v0.1.md) 沿用原文件名。B 的 `agent/query/` 读取仓储快照，C 的 `ai/AgentRuntime.kt` 负责澄清，D 的 `agent/TaskWriteTools.kt` 负责预览及确认。只读接口保留分钟精度，写入使用查询所得 ID 和版本。
- 2026-12-18 本地 Debug 和 Release 各 680 项 JVM 测试全部通过，均无跳过。API 37 模拟器 60 项通过。两个变体构建和 lintVitalRelease 均成功。全量回归命令如下。两种构建变体共享测试，不将其相加计算独立用例。阶段四报告的 245 项 JVM 测试是全量 Debug 的子集。模拟器与物理机记录分开。

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:testReleaseUnitTest :app:assembleRelease
.\gradlew.bat :app:connectedDebugAndroidTest
```

**已知限制**　模型可能自行编造候选、改变排序或省略截止时间。同名同版本任务的确认弹窗仍需 A、D 评估补充课程与截止时间。停课覆盖层及群消息解析留到后续版本。本次不含正式发布签名和团队终签。
