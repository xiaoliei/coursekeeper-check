# C 侧 R08 / R12 真机验收记录（2026-12-15）

- **执行**：成员 C　|　**复核**：R08 A 已复核通过（2026-12-15）、R12 D 已复核通过（2026-12-15）
- **代码基线**：`main 1536a2a` + 本轮 C 侧改动（`AgentRuntime` 可重试标记修复、R08/R12 仪器测试、A 侧 UI 测试滚动定位修复）
- **设备**：REDMI K80（型号 24117RK2CC，Android 17 / API 37，逻辑分辨率 1080×2400）
- **构建**：debug APK 与 debug androidTest APK
- **口径**：没有真实 API Key、真实学校账号/密码或真实任务数据；模型请求全部发往测试进程内的 MockWebServer，仅使用合成 Key `synthetic-r08r12-key` 与内存 Room 数据库。未实测项不写“通过”。

## 一、测试环境说明（不涉及 App 代码）

1. Redmi K80 默认拦截 instrumentation 从后台启动测试宿主 Activity，logcat 为 `ActivityTaskManager: Abort background activity starts from 10422`。在 MIUI 权限页「应用管理 → 课程管家 → 其他权限 → 后台弹出界面 → 始终允许」后，Compose UI 用例可正常启动（与 A 在 vivo 上开启“后台弹出界面”一致）。
2. MIUI 省电会在 App 退到后台约 3 秒后冻结进程（`SmartPower ... freezeUid SUCCESS`），合并跑全量时可能让仪器测试挂起。将 `com.coursekeeper` 加入设备待机白名单并保持屏幕常亮后，全量一次跑通。
3. MockWebServer 使用 `okhttp-tls` 在测试进程内生成临时证书；私钥只在内存中，不落盘、不提交，也没有修改 `network_security_config`，生产与 debug 的信任配置保持原样。

## 二、执行结果

| 命令 | 结果 |
| --- | --- |
| `.\gradlew.bat :app:testDebugUnitTest --console=plain` | 675 项 / 0 失败 / 0 跳过（`out/count-tests.py` 统计） |
| `adb shell am instrument -w -e class com.coursekeeper.ai.R08R12CoreDeviceTest com.coursekeeper.test/androidx.test.runner.AndroidJUnitRunner` | `OK (9 tests)`，3.101s |
| `adb shell am instrument -w -e class com.coursekeeper.ai.R08R12UiDeviceTest com.coursekeeper.test/androidx.test.runner.AndroidJUnitRunner` | `OK (2 tests)`，80.697s |
| `adb shell am instrument -w com.coursekeeper.test/androidx.test.runner.AndroidJUnitRunner` | **`OK (59 tests)`**，227.001s（含原 48 项 + C 新增 11 项） |

原始输出见本目录 `device-all.txt`、`core-tests.txt`、`ui-tests.txt`。

## 三、R08 逐项结果

| 场景 | 实测结果 | 对应测试 |
| --- | --- | --- |
| 等待模型时关闭 AI | 通过生产 `AiCredentialStore.setEnabled(false)` 触发 `bindRuntimeInvalidator`，运行中的 `AgentRuntime.send` 被取消，状态不再是等待/工具处理，无待确认预览，内存任务表为空、写网关 0 次写入 | `R08R12CoreDeviceTest#r08ClosingAiWhileWaitingForModelCancelsRunWithZeroWrites` |
| 等待确认时关闭 AI | 模型已返回 `complete_task` 预览且内存库任务仍为 v1/未完成；关闭 AI 后控制器状态变为 `Aborted`，`gate.confirm(handle)` 返回 `AbortedBeforeCommit`，任务仍为 v1、未完成、0 写入 | `R08R12CoreDeviceTest#r08ClosingAiWhileWaitingForConfirmationAbortsWithZeroWrites` |
| 提交中关闭 AI | 用可控网关卡在已取得 `commitMutex` 的真实写入内；关闭 AI 的协程等待锁，提交完成后才生效。任务 `completedAt` 非空、version 1→2，确认控制器最终为 `Succeeded` 且只写 1 次 | `R08R12CoreDeviceTest#r08ClosingAiDuringCommitWaitsAndKeepsCommittedResult` |
| 已确认提交结果保留 | 同上：关闭 AI 不影响已越过闸门的提交，保留版本 2 与完成时间；`Succeeded` 回执不被 `onInvalidated` 清掉 | 同上 |
| 关闭 AI 后无迟到误写 | 取消后迟到的模型响应不产生预览/写入；`R08R12CoreDeviceTest` 三个关闭场景均校验任务表/写次数 | 上述三项 |

说明：确认弹窗是模态的，无法在弹窗显示时用真机点击顶部“关闭 AI”触发关闭；因此「等待确认/提交中」两场景通过生产 `AiCredentialStore` 绑定与真实 `GatedTaskWriteConfirmationPort`、真实 `TaskWriteTools`、真实 Room 写入在设备上验证，真机 UI 点击路径见 D 的 `docs/evidence/d-r04-2026-12-11/verification.md`（R04-09）。

## 四、R12 逐项结果

| 场景 | 实测结果 | 对应测试 |
| --- | --- | --- |
| 收费提示 | 配置页同意弹窗显示「费用由你选择的服务商计收；测试和重试也可能计费。」以及目标域名/完整端点；点「暂不同意」后连接/工具探测次数均为 0 | `R08R12UiDeviceTest#r12ConsentDialogDisclosesCostBeforeAnyProbe`；另可对照 A 的真机截图 `docs/evidence/a-r01-2026-12-14/05-ai-consent-dialog.png` |
| `usage` 与缺失标注 | 收到 `usage` 时消息保留 `TokenUsage(11,7,18)`，对话页显示「token 用量：输入 11 · 输出 7 · 合计 18」；无 `usage` 时 `usageMissingHint=true`，显示「服务商未返回 token 用量」 | `R08R12CoreDeviceTest#r12UsageIsKeptAndMissingUsageIsMarked` + `R08R12UiDeviceTest#r12ChatDisplaysUsageAndMissingUsageMark` |
| 超时 | 设备内 Mock 不响应，400ms 读超时后该轮 `FAILED`，消息「连接模型服务超时，请检查网络后重试」，`errorCode=NETWORK_OR_TIMEOUT`，`canRetry=true`，仅 1 次请求、0 写入 | `R08R12CoreDeviceTest#r12TimeoutFailsTheTurnWithoutWriting` |
| 额度不足 | 402 + `insufficient_quota` → `QUOTA_EXCEEDED`，消息「服务账户额度不足，请前往服务商处理」，不自动重试、不提供手动重试，1 次请求 | `R08R12CoreDeviceTest#r12QuotaExceededFailsTheTurnAndDoesNotRetry` |
| 限流 | 连续 429（非额度不足）→ 自动重试 1 次后失败，`RATE_LIMITED`，消息「请求被限流，请稍后重试」，共 2 次请求 | `R08R12CoreDeviceTest#r12RateLimitAutoRetriesOnceThenStops` |
| 5 次模型请求上限 | 首次 429 自动重试 1 次 + 4 轮工具调用，共 5 次请求后停止，消息含「模型调用上限（5 次）」 | `R08R12CoreDeviceTest#r12ModelRequestBudgetStopsAtFive` |
| 4 轮工具调用上限 | 模型每轮都返回工具调用，第 5 轮前停止，消息含「工具调用轮次超过上限（4 轮）」，共 5 次请求 | `R08R12CoreDeviceTest#r12ToolRoundBudgetStopsAtFour` |

## 五、本轮发现并修复的问题

1. **`AgentMessage.canRetry` 误标所有带错误码的失败**：`AgentRuntime.finishFailure` 原来写 `canRetry = code != null`，使额度不足、鉴权失败、地址/协议错误也显示“重试”按钮；A01 §2.2 规定 `retryable` 才表示“用户手动重试有意义”。已改为使用 `ModelAdapter.CompletionResult.Failure.retryable`，并补 JVM 用例 `onlyRetryableModelFailuresOfferRetry`；设备用例覆盖超时可重试、额度不足不可重试。
2. **A 侧既有 `AiScreensUiTest.scrollTo` 在 Redmi 键盘聚焦时命中两个滚动节点**：输入框也会暴露 `ScrollBy`，导致 `consentGatesProbes...` 失败。已将该 helper 限定为带 `VerticalScrollAxisRange` 的纵向滚动容器（与 C 的 `R08R12UiDeviceTest.scrollTo` 同口径），全量 59 项因而通过。

## 六、未覆盖与责任边界

- 本轮 R08/R12 的模型服务是设备内 Mock HTTPS，但走的是真实 `ModelAdapter`、真实 `AgentRuntime`、真实 `AiCredentialStore` 绑定、真实 `GatedTaskWriteConfirmationPort`、真实 Room 写入和真实 Compose UI；对真实第三方模型服务的连通、错误映射与协议实测见 `docs/evidence/f-model-probe-2026-12-11/verification.md`（F）。
- **R02 / R06 / R11 的复核**由 C 负责，但主责成员（F / E / B）的 A05 真机证据尚未提交，本轮未勾选，待证据到位后再复核。
- R08 复核人 A 与 R12 复核人 D 均已于 2026-12-15 复核通过。

## 七、D 复核记录（2026-12-15）

- **复核人**：成员 D
- **复核方式**：对照本文档、`core-tests.txt` / `ui-tests.txt` / `device-all.txt` 原始输出，以及 `R08R12CoreDeviceTest`、`R08R12UiDeviceTest` 源码逐项核对。
- **结论**：**通过，无 P0/P1**。R12 七项（收费提示、`usage` 与缺失标注、超时、额度不足、限流、5 次请求上限、4 轮工具调用上限）均有测试断言支撑；原始输出 9 + 2 项 OK，全量 59 项 OK（11 个测试类计数合计 59，与自述一致）。
- **非阻塞备注**：
  1. 任务计划书 R12 原句的「基础功能正常」未在 A01 §6.1 的 R12 口径单列，按 R02（F 主责，待真机）的「仅影响对话，基础页可交互」验收，不在 R12 重复补证。
  2. 超时/额度不足/限流/上限的证据为设备内 Mock HTTPS（走真实 `ModelAdapter`/`AgentRuntime`/Room/Compose）；真实服务商连通与错误映射以 `docs/evidence/f-model-probe-2026-12-11/verification.md` 为准。
  3. `docs/C-A02-调度与解码规范-v0.1.md` §一/§九原写「`CLARIFYING` 未使用」，已在本提交同步更正为 B `1536a2a` 后的现状。

## 八、A 复核记录与口径确认（2026-12-15）

- **复核人**：成员 A（刘毅）
- **R08 复核方式**：对照本文档、`R08R12CoreDeviceTest.kt`、`R08R12UiDeviceTest.kt` 源码及 `core-tests.txt`（9/9 OK）、`ui-tests.txt`（2/2 OK）、`device-all.txt`（59/59 OK）逐项核对。
- **R08 结论**：**通过，无 P0/P1**。等待模型时关闭 AI 取消请求且 0 写入、等待确认时关闭 AI 置 `Aborted` 且 `gate.confirm` 返回 `AbortedBeforeCommit`（0 写入）、提交中持 `commitMutex` 等待落库完成后再关闭并保留 version 2 结果三项，均已通过生产 `AiCredentialStore`、`bindRuntimeInvalidator`、`GatedTaskWriteConfirmationPort`、真实 `TaskWriteTools` 与 Room 实测闭环，配合 D 的 R04-09 真实 UI 点击记录覆盖完整。
- **R12 D 复核备注确认**：
  1. 同意「基础功能正常」按 A01 §6.1 归入 **R02（F 主责）** 收口，R12 无需重复补证；
  2. 接受 R12 超时/额度不足/限流/上限采用设备内 Mock HTTPS（走真实 `ModelAdapter`/`AgentRuntime`/Room/Compose）的证据边界，与 F `docs/evidence/f-model-probe-2026-12-11/verification.md` 真实服务商实测互补闭环；
  3. `docs/C-A02-调度与解码规范-v0.1.md` `CLARIFYING` 同步更正知悉。
