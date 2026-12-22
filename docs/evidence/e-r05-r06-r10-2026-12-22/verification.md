# E 侧 R05 / R06 / R10 真机验收记录（2026-12-22）

- **执行**：成员 E　|　**复核**：R05 已由 **D** 复核通过（2026-12-22，见文末 §七）· R06 待 **C** 复核 · R10 待 **F** 复核
- **代码基线**：`main 98ead6c` + 本轮新增真机仪器测试套件 `app/src/androidTest/java/com/coursekeeper/data/R05R06R10DeviceTest.kt`
- **真机设备**：Xiaomi `2410CRP4CC`（序列号脱敏，Android 15 / API 35）
- **构建产物摘要（debug APK，本机验证）**：
  - 基础版 `9fc8810` `app-debug.apk` SHA-256：`6C96B1247B4FC7955D37B91B31CC7CA9CB023E9A6C5F84E63877059E76816E60`
  - 当前 BYOK 集成版 `app-debug.apk` SHA-256：`A3E015D5CAC0532073C33542B926C14AEDF2D6D32E55AB47D4C98BA6350257BB`
  - 当前 `app-debug-androidTest.apk` SHA-256：`665675C0B827527613BCD2713F8BB9B76CB278C7FBB9D90120BD2F33A7D98C80`
- **脱敏与口径说明**：
  - 全程未使用任何真实 API Key、真实学校账号/密码、验证码或教务 Cookie；所有数据均为合成测试数据（如 `R06-Course`、`R06-Task-*` 与虚构 Key `sk-r10-synthetic-device-test-9876`）。
  - 全部 2 张真机截图与数据库对账 JSON 均已逐项核查，无任何敏感信息；未实测范围在文末「证据边界」如实标注。

---

## 一、真机仪器测试执行结果（12/12 通过，0 失败 / 0 跳过）

```text
adb shell am instrument -w -e class com.coursekeeper.data.ai.AndroidCredentialVaultTest com.coursekeeper.test/androidx.test.runner.AndroidJUnitRunner
-> com.coursekeeper.data.ai.AndroidCredentialVaultTest:..  Time: 0.25   OK (2 tests)

adb shell am instrument -w -e class com.coursekeeper.data.R05R06R10DeviceTest com.coursekeeper.test/androidx.test.runner.AndroidJUnitRunner
-> com.coursekeeper.data.R05R06R10DeviceTest:..........    Time: 1.314  OK (10 tests)
```

原始输出见本目录 [vault-device-test.txt](vault-device-test.txt)、[r05-r06-r10-device-test.txt](r05-r06-r10-device-test.txt) 与 [r10-logcat-leak-check.txt](r10-logcat-leak-check.txt)。
同期全仓 JVM 单元测试回归：`testDebugUnitTest` **680 项（0 失败 / 0 错误 / 0 跳过）**，`testReleaseUnitTest` **680 项（0 失败 / 0 错误 / 0 跳过）**。
另可对照 A 于 2026-12-14 在 vivo V2505A（Android 16 / API 36）代跑通过的 `AndroidCredentialVaultTest`（2/2，[a-r01-2026-12-14](../a-r01-2026-12-14/verification.md)）。

---

## 二、R05 真机验收（手动 / 教务同步 / Agent 交错并发，D 已复核通过）

| 检查项 | 实测方式与结果 | 对应真机用例 |
|---|---|---|
| 同步更新使旧 Agent 预览失效 | 真机磁盘 Room + 真实 `SyncCoordinator` + 真实 `TaskWriteTools` + `GatedTaskWriteConfirmationPort`：同步导入任务（v1）→ Agent 生成修改预览（v1）→ 二次同步更新至 v2 → 经闸门确认返回 `Rejected(VERSION_CONFLICT)`，数据库保持学校最新内容不静默覆盖 | `R05R06R10DeviceTest#r05SchoolSyncAndManualEditsInvalidateStaleAgentPreviews` |
| 手动编辑使旧 Agent 预览失效 | 同上延续：按 v2 生成完成预览 → 手动 `updateTask` 改至 v3 → 闸门确认返回 `Rejected(VERSION_CONFLICT)`，保持用户最新标题且 `completedAt == null`、`version == 3` | 同上 |
| 手动与 Agent 同版本真并发 | 使用 `CompletableDeferred` 起跑线在 `Dispatchers.IO` 并发执行 `repository.updateTask(v1)` 与 `gate.confirm(handle)`：恰有 1 方成功、另 1 方报 `VERSION_CONFLICT`，`version == 2` 且标题与胜出方严格一致 | `R05R06R10DeviceTest#r05ConcurrentManualAndAgentWritesHaveExactlyOneWinner` |
| 同步拉取期间 Agent + 手动编辑保护 | 在同步拉取回调 `beforeTasks` 中依次完成 Agent 确认（v1→v2）与手动编辑（v2→v3、`manualDirty=true`）；迟到同步结果落库时返回 `IDLE` 且 `protectedCount == 1`，不覆盖用户最新数据；旧预览二次提交仍被拒 | `R05R06R10DeviceTest#r05AgentAndManualEditsDuringSchoolFetchAreProtectedFromStaleSync` |

---

## 三、R06 真机验收（基础版 `9fc8810` 覆盖升级无损、关闭 AI 可用、备份恢复，待 C 复核）

### 3.1 基础版 `9fc8810` → BYOK 集成版（`98ead6c`）真机无卸载覆盖安装实操

1. **安装旧版并构造数据**：在真机全新安装基础版 `9fc8810` debug 包（`firstInstallTime=2026-12-22 22:07:29`，`lastUpdateTime=2026-12-22 22:07:29`），跳过学校登录进入手动模式，设置学期（`2026-09-01` / 20 周），新建手工课 `R06-Course`（周一 1–2 节，1–16 周），新建任务 `R06-Task－Done`（勾选完成）与 `R06－Task－Todo`（保持待办），升级前截图见 [01-before-upgrade-9fc8810.png](01-before-upgrade-9fc8810.png)（顶栏仅「导入」「学校」，无 AI 入口；任务清单显示「待办 1 项 · 已完成 1 项」）。
2. **不卸载覆盖安装**：使用 `adb install -r` 直接覆盖安装当前 BYOK 集成版（`98ead6c`），系统包元数据确认 `firstInstallTime` 保持 `2026-12-22 22:07:29` 不变、`lastUpdateTime` 更新为 `2026-12-22 22:17:50`。
3. **升级后核验与 SQLite 全表对账**：
   - 启动升级后应用，**0 条 FATAL / 崩溃**（`logcat -b crash -d` 为空），首页出现「AI」入口（默认关闭）并准确展示「第 17 教学周」「今日已完成 1」，见 [02-after-upgrade-byok.png](02-after-upgrade-byok.png)。
   - 执行 `run-as com.coursekeeper ls -la no_backup/byok` 返回 `No such file or directory`，证实升级启动后默认关闭 AI、不初始化 BYOK 存储目录。
   - 拉取升级后真实设备 SQLite（`coursekeeper.db` + `-wal` + `-shm`）全表核查（完整脱敏快照见 [r06-after-db-dump.json](r06-after-db-dump.json)）：
     - `PRAGMA user_version = 5`；
     - `semesters`：1 条（`semester-default`，`2026-09-01`，20 周，v1）；
     - `courses`：1 条（`R06-Course`，`MANUAL`，v1）及对应 `schedules` 1 条（`weeks=65535`，`weeksText=1-16`）；
     - `tasks`：2 条（`R06-Task－Done` 保留 `completedAt=2026-12-22T22:12:01.107216`、v4、`manualDirty=1`；`R06－Task－Todo` 保持待办、`completedAt=null`、v1），无任何丢失或字段损坏。

### 3.2 真机迁移链与一致业务备份恢复测试

| 检查项 | 实测结果 | 对应真机用例 |
|---|---|---|
| v1 有数据库 → v5 连续迁移 + AI 关闭可用 | 真机原生 SQLite 按 `1.json` 建 v1 表并写入学期、同步课、单周排课、关联已删课程且 `manualDirty=1` 的已完成任务 → `CourseKeeperDatabase.open` 升级至 v5，ID/版本/周次位图（`1,3,5,7,9,11,13,15`）/完成时间/已删课程关联全部无损；AI 未初始化下手动建任务与 `requestId` 幂等重放均正常 | `R05R06R10DeviceTest#r06V1BaselineWithRecordsMigratesLosslesslyAndWorksWithAiDisabled` |
| v1 空库 → v5 升级 | 空库升级后表仍为空、不凭空造数据，AI 关闭下新建与读取正常 | `R05R06R10DeviceTest#r06EmptyV1BaselineMigratesCleanlyWithoutInventingRecords` |
| 一致业务库备份恢复（排除 BYOK 凭据） | 同设备存在加密 BYOK 凭据（`noBackupFilesDir`）时，关闭业务库并复制 SQLite 主文件到恢复库；验证课程/排课/任务/来源字段/`school_course_cache`/墓碑（再同步已删任务不复活）/`requestId` 重放全部与原库一致，且业务库字节流不含测试 API Key | `R05R06R10DeviceTest#r06ConsistentBusinessBackupRestoreExcludesByokAndPreservesData` |

---

## 四、R10 真机验收（凭据加密、清除、脱敏、备份排除、恢复失败、改地址与跨域阻断，待 F 复核）

| 检查项 | 实测结果 | 对应证据 / 真机用例 |
|---|---|---|
| 掩码与输入擦除 | 保存虚构 Key `sk-r10-synthetic-device-test-9876` 后，`SecretKeyInput` 立即擦除为空，`maskedKeyHint` 脱敏且不含完整 Key，`toString()` 无明文 | `R05R06R10DeviceTest#r10MaskingRealKeystorePersistenceRestartAndClearKeyPreserveBusinessData` |
| 默认仅本次运行 & 真实 Keystore 加密持久化 | `SESSION_ONLY` 不落盘密文；切换 `ENCRYPTED_PERSISTENT` 后经真实 Android Keystore AES-GCM 随机 IV 加密存储，磁盘 `config.preferences_pb` 与密文文件 0 明文；关闭重开 Store 自动解密恢复并签发一次性 `ModelAuthToken`（用后擦除） | 同上 + `AndroidCredentialVaultTest`（2/2 OK） |
| 清除本机密钥不删业务数据 | `clearKey()` 后 AI 关闭、状态回 `MISSING`、密文与 Keystore 条目清除，Room 业务课程与任务零变化 | 同上 |
| 日志脱敏核查 | 跑完全部 12 项真机测试后扫描完整 `logcat`，检索测试 Key `sk-r10-synthetic-device-test-9876` 出现 **0 次** | [r10-logcat-leak-check.txt](r10-logcat-leak-check.txt) |
| 备份排除核查 | 校验运行中应用 `ApplicationInfo.flags` 满足 `FLAG_ALLOW_BACKUP == 0`（`android:allowBackup="false"`），凭据目录严格位于系统自动排除的 `noBackupFilesDir` | `R05R06R10DeviceTest#r10BackupExclusionManifestAndCrossOriginRedirectBlocked` |
| 密文损坏 / 密钥丢失恢复失败 | 篡改磁盘密文后重新打开，进入 `RECOVERY_FAILED`、AI 关闭、错误提示不含路径与密钥、业务课程与任务无损；重填新 Key 后可恢复正常加密保存 | `R05R06R10DeviceTest#r10CorruptedCiphertextTriggersRecoveryFailedWithoutTouchingBusinessData` + `AndroidCredentialVaultTest#missingKeystoreEntryFailsRecoveryAndNewKeyCanBeSaved` |
| 改地址（含路径）清旧 Key & 拒非 HTTPS | `http://jw.stu.edu.cn` 被拒且保留原有效配置；同域改路径（`/v1` → `/v2`）立即清空旧 Key、清 `consentedEndpoint`、删磁盘密文、作废已签发 `ModelAuthToken` 并拒绝旧版本 `saveKey` | `R05R06R10DeviceTest#r10EndpointPathChangeClearsKeyConsentAndBlocksOldLease` |
| 跨域重定向阻断 | 设备内启动两台本地 HTTPS `MockWebServer`（内存临时 TLS 证书），源站返回 `302` 指向另一端口目标站；真实 `ModelAdapter` 返回 `Failure(REDIRECT_BLOCKED, retryable=false)`，源站收到 1 次请求、目标站收到 **0 次请求**（不转发 `Authorization`） | `R05R06R10DeviceTest#r10BackupExclusionManifestAndCrossOriginRedirectBlocked` |

---

## 五、证据边界与未覆盖项说明

1. R06 覆盖安装实操使用同本机 debug 签名的 `9fc8810` 与当前 `98ead6c` debug APK（便于 `run-as` 拉取 SQLite 进行逐表对账）；正式签名 release 包的覆盖升级需同签名证书，将随 F 最终锁包口径归档。
2. R05 的教务同步交错与 R10 的 302 跨域跳转在真机上采用可控 `SchoolAdapter` 与设备内本地 HTTPS `MockWebServer` 构造确定性竞态与跳转响应，调用的 Room、Repository、`SyncCoordinator`、`TaskWriteTools`、`GatedTaskWriteConfirmationPort`、`AiCredentialStore`、Android Keystore 与 `ModelAdapter` 均为生产实现；真实第三方服务商连通与错误映射沿用 F 的 [f-model-probe-2026-12-11](../f-model-probe-2026-12-11/verification.md)。
3. 实际 UI 点击层面的掩码展示、非 HTTPS 红字、拒绝授权与清 Key 交互截图可同时对照 A 在 vivo 真机的 [a-r01-2026-12-14](../a-r01-2026-12-14/verification.md)。

---

## 六、证据文件清单

- `vault-device-test.txt`：真机 `AndroidCredentialVaultTest` 原始输出（2/2 OK）
- `r05-r06-r10-device-test.txt`：真机 `R05R06R10DeviceTest` 原始输出（10/10 OK）
- `r10-logcat-leak-check.txt`：真机 `logcat` 检索测试 Key 0 命中结果
- `01-before-upgrade-9fc8810.png`：基础版 `9fc8810` 升级前任务页真机截图
- `02-after-upgrade-byok.png`：覆盖升级至 BYOK 集成版（`98ead6c`）后首页真机截图（默认关闭 AI）
- `r06-after-db-dump.json`：覆盖升级后拉取的脱敏 SQLite 全表核对快照（`user_version = 5`）

## 七、D 复核记录（2026-12-22）

- **复核人**：成员 D
- **范围**：R05（手动 / 教务同步 / Agent 交错并发，版本冲突拒写不静默覆盖）—— `R05R06R10DeviceTest.kt` 3 个 R05 用例、`verification.md` §二/§五及原始 TXT。R06（C 复核）、R10（F 复核）不在本次范围。
- **核对**：
  - 用例覆盖矩阵 R05 四场景：`r05SchoolSyncAndManualEditsInvalidateStaleAgentPreviews`（同步/手动改版分别使旧修改预览、旧完成预览 `Rejected(VERSION_CONFLICT)`，DB 保持最新值、version 递增、`completedAt` 不被旧预览改动）、`r05ConcurrentManualAndAgentWritesHaveExactlyOneWinner`（同版本真并发恰一方成功，失败方 `VERSION_CONFLICT`）、`r05AgentAndManualEditsDuringSchoolFetchAreProtectedFromStaleSync`（同步拉取期间 Agent+手动修改，迟到同步 `IDLE` + `protectedCount == 1`，不静默覆盖、旧预览重放被拒）。
  - 生产代码链路：`GatedTaskWriteConfirmationPort.confirm`（闸门）→ `TaskWriteTools.confirm`（凭证原子取出）→ `RepositoryTaskWriteGateway` → `CourseKeeperRepository.taskAtVersion` 在 `database.withTransaction` 内校验版本（`CourseKeeperRepository.kt:121-125`）→ `TaskWriteTools.kt:332` 映射 `VERSION_CONFLICT`；`SyncCoordinator.synchronize` 在网络请求前读 baseline（`SyncCoordinator.kt:73`），`mergeTasks` 对 `manualDirty`/`completedAt` 保护并 `protectedCount++`，版本不符抛 `VERSION_CONFLICT` 整模块回滚。测试使用的均为生产实现（真磁盘 Room、`SyncCoordinator`、`TaskWriteTools`、`GatedTaskWriteConfirmationPort`），非 mock。
  - 证据：原始 TXT 解码（UTF-16LE + BOM）为 `R05R06R10DeviceTest:.......... Time: 1.314 OK (10 tests)`、`AndroidCredentialVaultTest:.. Time: 0.25 OK (2 tests)`；测试类 `@Test` 共 10 个（R05 3 + R06 3 + R10 4），数量一致；§二 R05 表 4 行与 3 个用例映射一致。
  - 本地独立复跑（2026-12-22，`main 03af88c`）：`:app:compileDebugAndroidTestKotlin` BUILD SUCCESSFUL（CI 不编译 androidTest，本地补验新测试文件可编译）；`:app:testDebugUnitTest` **680 / 0 失败 / 0 跳过**（含 `AgentSyncIsolationTest` 3/3、`SyncCoordinatorTest` 27/27、`TaskWriteToolsTest` 32/32、`TaskWriteConfirmationControllerTest` 5/5、`TaskWriteConfirmationRoomTest` 4/4）。
- **结论**：**R05 复核通过，无 P0/P1/P2。**
- **非阻塞备注**：
  1. 真机 TXT 为类级汇总（10 个点 + `OK (10 tests)`），不列逐用例名；与仓库 10 个 `@Test` 数量一致，R05 3 场景另有 JVM `AgentSyncIsolationTest` 同名独立复跑 3/3，采信成立，无需补证。
  2. R05 的教务同步交错用可控 `ControlledAdapter` 构造确定性并发（Room/Repository/SyncCoordinator/TaskWriteTools/闸门为生产实现），真实教务网络链路由既有同步测试覆盖；与本文 §五-2 证据边界一致，接受。
  3. R06 覆盖升级用 debug 签名包（非最终 release 锁包）、R10 跨域用设备内 Mock HTTPS —— 属 R06（C）/R10（F）复核范围，不阻塞 R05。
