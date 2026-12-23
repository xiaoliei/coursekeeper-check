# F 复核记录：E 侧 R10 真机验收证据（2026-12-22）

- **复核人**：成员 F　|　**复核对象**：R10（凭据加密、清除、脱敏、备份排除、恢复失败、改地址清 Key、跨域重定向阻断）
- **被复核证据**：[e-r05-r06-r10-2026-12-22](../e-r05-r06-r10-2026-12-22/verification.md)（E，2026-12-22，Xiaomi `2410CRP4CC`，Android 15 / API 35，`main 98ead6c` + 真机仪器测试套件 `e8216d1`）
- **复核方式**：文档与证据文件逐项核对 + 代码事实交叉核对 + F 独立定向复跑（JVM），未重跑真机（与仓库既有复核口径一致，见 C 复核 R11、D 复核 R05）。

---

## 一、证据真实性与完整性核对

| 证据文件 | 存在性 | 内容核对 |
|---|---|---|
| [verification.md](../e-r05-r06-r10-2026-12-22/verification.md) | 存在 | §四 R10 表 8 行覆盖七要点全部场景，设备/构建/SHA-256/脱敏口径写明 |
| [vault-device-test.txt](../e-r05-r06-r10-2026-12-22/vault-device-test.txt) | 存在 | UTF-16LE 带 BOM，解码为 `AndroidCredentialVaultTest:.. Time: 0.25 OK (2 tests)`，与 §一 引文一致 |
| [r05-r06-r10-device-test.txt](../e-r05-r06-r10-2026-12-22/r05-r06-r10-device-test.txt) | 存在 | UTF-16LE 带 BOM，解码为 `R05R06R10DeviceTest:.......... Time: 1.314 OK (10 tests)`，与仓库 `@Test` 数量一致（R05 3 + R06 3 + R10 4） |
| [r10-logcat-leak-check.txt](../e-r05-r06-r10-2026-12-22/r10-logcat-leak-check.txt) | 存在 | `Searched synthetic key occurrences in logcat: 0`，与 §四 日志脱敏行一致 |
| [r06-after-db-dump.json](../e-r05-r06-r10-2026-12-22/r06-after-db-dump.json) | 存在 | `user_version=5`，合成数据（`R06-Course`、`R06-Task*`），无凭据字段（属 R06/C 复核范围，此处仅查脱敏） |
| `01/02-*.png` 两张截图 | 存在并逐张目检 | 与文字描述一致（顶栏无 AI 入口 → 有 AI 入口默认关闭），无敏感信息 |
| [a-r01-2026-12-14](../a-r01-2026-12-14/verification.md) | 存在 | A 于 vivo V2505A（Android 16 / API 36）代跑 `AndroidCredentialVaultTest` 2/2（0.142s），BLK-5 解除，与 E 证据互证 |

**脱敏核查**：全部证据文件检索仅含虚构 Key（`sk-r10-synthetic-device-test-9876`，测试源码常量）与 A 历史虚构 Key（`sk-r01-dummy-test-1234`）；无真实 API Key、无真实账号/密码/密码字段、无教务 Cookie。设备序列号已脱敏。**未发现脱敏问题。**

**基线一致性**：`git diff 98ead6c..HEAD`（HEAD=`1a81ec3`）在生产代码（`app/src/main`、构建脚本）上为零变动，仅新增 androidTest 测试文件——E 的真机证据与当前仓库代码一致，复核结论不受后续提交影响。

## 二、R10 七要点逐项核对

| # | 要点 | 结论 | E 证据 | 代码位置核对 |
|---|---|---|---|---|
| 1 | 掩码与输入擦除 | **pass** | `r10Masking…ClearKeyPreserveBusinessData`：`maskedKeyHint` 不含完整 Key、`toString()` 无明文、`SecretKeyInput` 用后 `isBlank()` | `AiUiContract.kt:226` `maskApiKey` 仅保留末 4 位（`••••` + last 4）；`AiCredentialStore.kt` 仅存 `maskedKeyHint`，`secret` 为 char[] 且 `fill('\u0000')` 擦除 |
| 2 | Keystore 加密 | **pass** | 真机 `AndroidCredentialVaultTest` 2/2（0.25s）；切 `ENCRYPTED_PERSISTENT` 后磁盘文件 0 明文、重启自动解密恢复、随机 IV（两份密文不同） | `CredentialVault.kt`：AndroidKeyStore AES-256 密钥（`setRandomizedEncryptionRequired(true)`）、AES/GCM/NoPadding、随机 12 字节 IV、AAD 绑定 `id+endpoint`（换端点解密必失败）、`AtomicFile` 原子写、明文字节 `finally` 擦除 |
| 3 | 清除本机密钥不删业务数据 | **pass** | 同用例第 4 步：`clearKey()` 后 AI 关闭、`MISSING`、密文目录清空，`repo.snapshot()` 前后相等 | `AiCredentialStore.commit`：写空 → `persistence.write` → `vault.retain(id=null)` 删密文 → `vault.clearEncryptionKey()` 删 Keystore 条目（`AndroidCredentialKeyProvider.clear()` → `deleteEntry`）；全程不触碰 Room |
| 4 | 日志与备份排除 | **pass（口径见备注 2、3）** | [r10-logcat-leak-check.txt](../e-r05-r06-r10-2026-12-22/r10-logcat-leak-check.txt)：测试 Key 检索 0 命中；用例断言 `FLAG_ALLOW_BACKUP == 0` 且凭据目录位于 `noBackupFilesDir` | `AndroidManifest.xml:9` `android:allowBackup="false"`；`AiCredentialStore.create` 根目录 `context.noBackupFilesDir/byok`；F 另核对 `data/ai/` 与 `ai/` 包源码，无任何 `Log.` / `println` / `printStackTrace` 语句 |
| 5 | 密文损坏 / 密钥丢失恢复失败 | **pass** | `r10CorruptedCiphertext…`（篡改末字节 → `RECOVERY_FAILED`、提示不含路径与 Key、业务无损、可重填恢复）+ `AndroidCredentialVaultTest#missingKeystoreEntryFailsRecoveryAndNewKeyCanBeSaved`（Keystore 条目丢失分支） | `AiCredentialStore.initialize`：`catch` 后 `discardMemory()` + `recoveryState()`（固定脱敏文案）+ `runCatching { retain(null); clearEncryptionKey() }`，不透传底层异常 |
| 6 | 改地址（含路径）清旧 Key、拒非 HTTPS | **pass** | `r10EndpointPathChange…`：`http://jw.stu.edu.cn` 被拒且原配置保留；`/v1`→`/v2` 后 revision+1、`MISSING`、`consentedEndpoint=null`、旧令牌 `isClosed()`、旧 revision `saveKey` 被拒且输入仍被擦除 | `AiUiContract.kt:212` 仅允许 HTTPS（"模型接口仅允许 HTTPS"）；`saveConfig` 中 `moved → consentedEndpoint=null、recreate=true`；`commit` 末尾 `vault.retain(id)` 删旧密文、`invalidateTokens()` 作废已签发令牌；`ModelAuthProvider` 校验 `normalizedEndpoint` 与 `revision` 拒发旧租约 |
| 7 | 跨域重定向阻断 | **pass** | `r10BackupExclusionManifestAndCrossOriginRedirectBlocked`：设备内双 HTTPS MockWebServer，源站 302 → `Failure(REDIRECT_BLOCKED, retryable=false)`，源站 1 次、目标站 **0 次**请求 | `ModelAdapter.kt`：客户端强制 `followRedirects(false)` + `followSslRedirects(false)` + `CookieJar.NO_COOKIES`（且 init 拒绝带 Authenticator/拦截器的注入客户端）；`300..399 → REDIRECT_BLOCKED` 不跟随、不重发，Authorization 无从转发 |

## 三、F 独立定向复跑（2026-12-22，`main 1a81ec3`，JVM）

- `:app:testDebugUnitTest --tests AiCredentialStoreTest --tests ModelAdapterAndProbeTest`：**15/15 + 34/34，0 失败 / 0 错误 / 0 跳过**（XML 归档于 `app/build/test-results/`），覆盖内存/加密模式、密文绑定、清除与恢复失败、配置版本失效、重定向阻断与错误分流等同主题生产逻辑。
- 真机层未重跑：采信 E 原始 TXT + A 2026-12-14 vivo 真机代跑 Keystore 2/2 + 上述 JVM 独立复跑三角互证。

## 四、非阻塞备注（不影响结论）

1. **真机 TXT 为类级汇总**（10 点 + `OK (10 tests)`，不列逐用例名）：与 D 复核 R05 时同一口径；仓库 `@Test` 数量核对一致（R10 共 4 个），且 R10 各场景另有 JVM 同主题用例独立佐证，采信成立，无需补证。
2. **备份排除实现口径**：仓库不存在 `dataExtractionRules.xml` / `backup_rules.xml`（验收要点的举例措辞），实际采用 `android:allowBackup="false"` 整体关闭 + 凭据目录置于系统始终排除的 `noBackupFilesDir`。实现与 E 证据、[E-BYOK 说明](../../E-BYOK凭据与接入说明.md)「应用继续使用 allowBackup=false」一致，且排除强度不低于规则文件方式，接受。
3. **日志核查证据形态**：`r10-logcat-leak-check.txt` 为一行检索结论（0 命中），非完整 logcat 归档；鉴于 AI 相关源码（`data/ai/`、`ai/`）经 F 核对无任何日志输出语句，该结论与代码事实自洽，采信。
4. R10 的 302 跨域跳转使用设备内本地 HTTPS `MockWebServer`（内存 TLS 证书）构造确定性响应，`ModelAdapter` 为生产实现；真实服务商流量边界沿用 F 的 [f-model-probe-2026-12-11](../f-model-probe-2026-12-11/verification.md)，与 E §五-2 证据边界一致。

## 五、F 复核结论

**通过（无保留）。** E 的 R10 真机证据文件真实齐全、七要点全部覆盖且与代码实现逐项吻合、无脱敏问题、设备与构建写明、基线与当前代码一致；F 独立 JVM 定向复跑 49/49 通过。R10 可按 A05 口径收口，建议同步更新[收官清单](../../2026-12-11-BYOK收官待完成清单.md) §2.2 矩阵与 [E-BYOK 说明](../../E-BYOK凭据与接入说明.md)中的复核标记（本次已同步回填）。
