# E：BYOK 凭据与接入说明

2026-12-08，基于 `main 579ebed`。依据六人分工计划、[A01 契约 §4.1](A01-BYOK协议与接口契约草案-v0.1.md)和[同步课禁删方案](课程停课覆盖层与同步课禁删方案-v1.0.md)。本轮交付 E 的真实数据接口；应用当前仍使用 A 的演示组合，真实模型请求与会话由 A/C/F 接入。

## 本轮交付

- `deleteCourse` 仅允许删除 `MANUAL` 课程，其他来源返回 `COURSE_DELETE_FORBIDDEN`，不写墓碑、不消耗失败请求编号。手工删除仍保留任务及原课程关联；历史课程墓碑和学校撤课清理保持原规则。B 可据此隐藏同步课删除按钮。
- `AiCredentialStore` 实现 `AiConfigPort` / `CredentialUiPort`：配置、授权、两类测试状态与密钥操作串行提交，失败信息不携带原异常、路径或密钥。
- `CourseKeeperData.aiCredentials` 与 `taskWriteTools` 均为惰性应用级单例；首屏创建基础数据层时不初始化 Keystore 或 AI 写工具。真实写工具复用原 Repository 的版本校验、事务和请求去重。
- Room 仍为 v5，本轮没有数据库升级。完整停课覆盖层及 v5→v6 迁移依照排期留在 BYOK 验收后的 v1.1。

## A / C / F / D 如何接入

```kotlin
val data = CourseKeeperData.get(applicationContext)
val credentials = data.aiCredentials // 在 AI 功能内首次访问
val initial = credentials.awaitReady()
val configPort: AiConfigPort = credentials
val credentialPort: CredentialUiPort = credentials
val writeTools = data.taskWriteTools // D 的真实应用级单例
```

| 使用方 | 接口与要求 |
|---|---|
| A | 将 `configPort`、`credentialPort` 注入现有配置 ViewModel；仅展示脱敏快照。保存不发网络请求；失败时读取最新快照。 |
| F | 内部 `credentials.authProvider.resolveForEndpoint(endpoint, revision)` 仅在地址、版本、用户授权和密钥均有效时返回一次性 `ModelAuthToken`；`useForAuthorization` 仅供构造鉴权头，用后擦除，也可主动 `close()`。不将明文带给 A/C 或日志。 |
| F | 实际连接/工具测试完成后调用内部 `recordProbeResult(kind, revision, passed)`；返回 `false` 表示不能采用该结果。过期版本不得回写成功；模型配置或密钥变化后须重测。 |
| C | 先调用内部 `bindRuntimeInvalidator { next -> ... }`，完成取消在途请求、切会话与确认闸门的作废操作。回调在新配置发布前执行，直接使用 `next`，不能重入本存储，也不能读取旧快照来否决此次变更。绑定时会先传入恢复后的状态；未绑定时拒绝开启 AI。 |
| C / D | 用 `data.taskWriteTools` 构造真实确认闸门，并正确初始化会话、版本及启用状态。该单例不向模型暴露 `confirm`。配置切换和关闭 AI 的闸门操作与确认提交继续遵守 A01 的互斥顺序。 |

F 的鉴权接口也用于尚未开启 AI 时的主动连接测试，因此读取密钥不以 AI 开关作为授权替代。已经构造出的请求须由 C/F 取消；跨域跳转和请求发送前检查仍归 F。E 不实现 HTTP 客户端或模型调度。

## 密钥保存、清除与恢复

1. 默认 `SESSION_ONLY`：Key 仅存内存；进程重启后需重填，已通过的测试与启用状态随之失效。
2. 用户选择 `ENCRYPTED_PERSISTENT` 后，以 Android Keystore 的 AES 密钥执行 AES-GCM 加密，随机 IV；密文同时绑定完整规范化端点和文件编号。配置位于 `noBackupFilesDir/byok/config.preferences_pb`，密文独立位于 `noBackupFilesDir/byok/credentials/`，业务 Room 库和普通设置不保存 Key。
3. 同一端点切换保存方式：内存→加密会保存现有 Key；加密→内存会立即删除磁盘密文并保留当前进程副本。更换地址（含路径）会清掉旧 Key、用户授权和测试结果，关闭 AI；仅改模型会保留 Key，但仍需重新测试。
4. `clearKey()` 清除内存、密文和对应 Keystore 加密条目，递增配置版本并关闭 AI；保留模型地址、课程、任务。清除本机 Key 不等于撤销服务商 Key，服务商撤销仍需到其管理页操作。
5. 密文损坏或 Keystore 条目丢失时，显示 `RECOVERY_FAILED` 并要求重填 Key；保留可读取的普通配置，课程任务不变。AI 配置文件损坏时仅重建该配置并清理无引用的密文，可重新填写。写入失败时禁止继续使用内存凭据，返回脱敏错误；可重试保存或清除。
6. 持久化顺序为“新密文 → DataStore 原子切换文件编号 → 清理旧密文”；初始化清理未被配置引用的孤儿文件。用户关闭 AI 或改配置时，已发出的、尚未消费的鉴权副本失效。

应用继续使用 `allowBackup=false`；凭据与配置另外放在系统始终排除自动备份的 `noBackupFilesDir`。业务库备份恢复样例只复制一致的 SQLite 库，不包含这个目录。依据：[Android Keystore](https://developer.android.com/privacy-and-security/keystore)、[Android 自动备份排除目录](https://developer.android.com/identity/data/autobackup#Files)。

## 验证与当前边界

- debug/release 各 579 项 JVM 测试通过，失败/错误/跳过均为 0；debug、未签名 release 与设备测试 APK 构建成功。本轮新增 20 项 JVM 测试，构建副本 182 个源码、schema 和构建文件与工作区一致。
- `CourseDeletionPolicyTest`：同步课拒删且无副作用；手工课删除与重复请求仍正确。旧误删后的同步及旧库迁移回归继续保留。
- `AiCredentialStoreTest`：内存/加密模式、真实 Preferences 重开、密文绑定、清除与恢复、配置版本、测试结果失效、写失败、取消及请求构造不阻塞清除；使用虚构 Key 和 JVM AES 密钥提供器。
- `AgentSyncIsolationTest`：学校更新、手动修改和真实 Agent 写工具交错执行；过期预览拒写、迟到同步不覆盖、并发写入只有一个成功。
- R06 复用本轮全量执行的迁移和 `StorageRecoveryTest`，另验证清除/解密失败不改业务快照。结果与源码核对见 [本轮验证记录](evidence/e-byok-2026-12-08/verification.json)。
- 新增 `AndroidCredentialVaultTest` 两项真实 Android Keystore 测试，使用独立测试别名与目录；本轮无连接设备，仅完成编译，尚未执行。R10 的设备验证与接入真实模型后的 R05/R06/R10 联调仍需完成，不能把本轮本地测试当成 Agent 全套验收。

连接测试设备后的定向命令：

```powershell
.\gradlew.bat :app:connectedDebugAndroidTest '-Pandroid.testInstrumentationRunnerArguments.class=com.coursekeeper.data.ai.AndroidCredentialVaultTest'
```
