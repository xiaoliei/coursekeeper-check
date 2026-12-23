# 结项锁包与性能复测清单（F，2026-12-04）

- 触发条件：全组确认「不再有代码合入」并锁定最终提交号后执行；**代码一改，本清单从头再来**。
- 目的：让 [基础版性能基线报告](基础版性能基线报告.md) 里的门禁数字、APK 身份和性能数字，与最终交付的包**对得上号**。
- 现状提醒（2026-12-04）：报告采样基线是 `2b4da93`，之后已合入 17 个提交（截至 `12d4645`，其中 6 个 school/ 修复、11 个文档）、`school/` 模块净增约 700 行（含单测与测试资源净 +699；仅 `app/src/main` 净 +145）；报告的 489 项单测、35 项仪器测试、APK 哈希**都不再对应当前代码**。`12d4645`（最后一个代码提交）的临时快照见 §五，锁定后需按 §二 重跑并覆盖。

## 一、锁定前检查（5 分钟）

- [x] `git status -sb` 干净，且 `main` 与 `origin/main` 无分叉；
- [x] 群内确认 A/B/C/D/E 均无待合入分支（`git ls-remote --heads origin` 的 `feat/*`、`fix/*` 无新提交）；（2026-12-06：A 群内确认无待合入；远端 `feat/school-adapter`（领先 9 个提交）、`fix/school-adapter-review`（领先 4 个）为 11-14～11-17 的历史分支，提交已以 `85d635b`/`8c6658b`/`2994731`/`2bcf37b` 落在 main，`git cherry` 确认后者的 4 个补丁 main 均有等价提交；其余分支领先 0）
- [x] 记录锁定的提交号：`git rev-parse HEAD` → 填入 §五 表格；（第一轮 `7353a75`；**2026-12-06 晚重锁为 `9fc8810`**：其后合入 E `165aa77`、C `650a2fc` 两处 P2 修复与 release 构建配置，按「代码一改从头再来」重跑；**2026-12-22 再次重锁为 `1a81ec3`**：其后合入 A/B 的 BYOK/Agent 系列，按「代码一改从头再来」重跑，CI run 51092979506 `success`）
- [x] README 与《全组未完成清单》中「最终产物随结项锁定提交号」的占位改为该提交号。

## 二、重跑门禁（约 4 分钟 + 仪器测试约 3 分钟）

```bash
export JAVA_HOME="D:/Program Files/Android/Android Studio/jbr"

./gradlew :app:testDebugUnitTest --rerun --console=plain    # 记录 tests/failures/errors/skipped
./gradlew :app:testReleaseUnitTest --rerun --console=plain  # 同上
./gradlew :app:assembleDebug --console=plain                # 记录产物大小与哈希
./gradlew :app:assembleRelease --console=plain              # 需本机配置 release 密钥库，见 §六
./gradlew :app:connectedDebugAndroidTest --console=plain    # 需 API 37 模拟器或真机在线
```

- [x] 单测统计：从 `app/build/test-results/testDebugUnitTest/*.xml` 汇总（`tests/failures/errors/skipped`），不用控制台行数猜；
- [x] 仪器测试统计：`app/build/outputs/androidTest-results/connected/` 或 Gradle 输出中的总项数；
- [x] `ls -l app/build/outputs/apk/release/app-release.apk` + `sha256sum`；
- [x] GitHub Actions：确认该提交号的 CI（单测 + assembleDebug + assembleRelease + 签名校验）为 `success`。

> debug 包**不可字节复现**：同一份代码多次构建大小/哈希都会变（报告 §五已记录三组）。包身份用 `versionName/versionCode` + 提交号，哈希只用于标识「归档的那一个文件」。

## 三、重采性能（约 15 分钟）

按报告 §七 执行；环境与参数必须固定：API 37 `Medium_Phone`、1080×2400、`-gpu host`、关三项动画、预授通知权限、首次启动点「先手动使用」、数据规模写明（任务条数/课程数）。

- [x] 冷启动 10 次（丢弃前 2 次预热），记录 `TotalTime`/`WaitTime`/`LaunchState`；
- [x] 看板首次进入 + 从首页切回各 10 次，`gfxinfo` reset → 点击 → 1.2 s 采集；
- [x] 原始数据落盘到 `docs/evidence/f-<轮次>-<锁定日期>/`（JSON 结构沿用 2026-12-03 那份）；
- [x] 截图：看板一张，确认数字与手工推算一致。

## 四、回填报告

- [x] 报告头：代码基线改为锁定提交号，采样日期改为锁定日期；
- [x] §二 环境与包：产物大小/哈希、数据规模更新；
- [x] §三 冷启动：真机 20 次样本**仍引用 A 的原始 JSON**，但在报告里注明「该样本采集于 11-30 构建，与最终包同版本号不同提交」；
- [x] §四 看板：替换为最终包的中位/P95；
- [x] §五 门禁：替换测试数、仪器测试数、APK 大小与哈希；
- [x] §六 限制：若最终包与 A 样本不同提交，补一句「冷启动达标结论基于 11-30 构建；最终包未在真机复采」。

**真机冷启动复采（建议，需 A 执行）**：A 的 `cold-start-20runs.json` 只记了 `0.2.0`，没有提交号。请 A 在最终包上复跑 20 次，并把 `commit` 字段加进 JSON；若来不及，报告中必须写明样本与最终包的差异，不能默认二者等价。

## 五、锁定记录表（锁定后填写）

| 项 | 2026-12-04 临时快照（`12d4645`） | 第一轮（2026-12-06，`7353a75`，debug） | 上一轮（2026-12-06 晚，`9fc8810`，release） | **当前（2026-12-22，`1a81ec3`，release）** |
| --- | --- | --- | --- | --- |
| 提交号 | `12d4645` | `7353a750c57857269145667aa338b7eade26de0`（最后一个代码提交 `31860d2`，其后仅文档） | `9fc8810be16277a272cb1236e7364e986b17a2c2`（锁定提交本身即最后一个代码提交） | **`1a81ec3408ba3a21c2fa8629f4af9c4d00f799a2`**（最后一个代码提交 `7316203`，锁定提交自身为文档提交） |
| `:app:testDebugUnitTest` | 507 / 0 / 0 / 0 | 519 / 0 / 0 / 0（58 个套件） | 527 / 0 / 0 / 0（59 个套件） | **680 / 0 / 0 / 0**（77 个套件，本地 `--rerun` XML 汇总；同提交 CI run 51092979506 通过。较上轮 +153：BYOK/Agent 系列 `app/src/test` 净增约 3748 行） |
| `:app:testReleaseUnitTest` | — | — | 527 / 0 / 0 / 0（59 个套件，`--rerun`） | **680 / 0 / 0 / 0**（77 个套件，本地 `--rerun`） |
| `:app:connectedDebugAndroidTest` | 35 / 0（API 37 Medium_Phone） | 35 / 0 / 0 / 0（本地构建） | 35 / 0 / 0 / 0（API 37 Medium_Phone；跑在本地 debug 构建上，未在 CI 包上执行） | **70 / 0 / 0 / 0**（API 36 / Android 16，`CK_Root` AVD，本地 debug 构建；2026-12-23 补跑，证据 [evidence/f-relock-1a81ec3-2026-12-23/instrumented-tests.xml](evidence/f-relock-1a81ec3-2026-12-23/instrumented-tests.xml)） |
| 构建 | 通过 | `assembleDebug` 通过；CI run 47600188525 `success` | `assembleDebug` + `assembleRelease` 通过；CI run 47646623121 `success`，含 release 签名校验 | `assembleDebug` + `assembleRelease` 通过；CI run 51092979506 `success`（testDebugUnitTest + testReleaseUnitTest + assembleDebug + assembleRelease + release 签名校验），另本地双 variant 单测门禁通过 |
| APK 大小 / SHA-256 | 14,006,414 B / `624dac81…` | 13,711,109 B / `a1d97335…`（CI debug 包） | 9,218,282 B / `a408f3affb2ce12205dbaf06148741af7c8d94be743321c38aa5a248f766e651`（CI release 包，证书 `c4511df7…`；本地构建 `bb0daa2f…`，不对外） | **9,702,571 B / `8811183092c384a6de3922201b67451623f66b1a7b8279a6c914c05f432efd5f`**（CI release 包 `coursekeeper-0.2.0-1a81ec3-release.apk`，证书 `c4511df7…` 与 §六 一致） |
| 冷启动（VM，10 次中位 / P95） | 未复采 | 2939 / 3150 ms | 771 / 858.5 ms（同场 debug 对照 2955 / 3027.4 ms） | **模拟器两态对比见 R07 报告，真机复采待办**；**真机补测（Xiaomi API34，同机对比 9fc8810）冷启动中位 232.0/232.5 ms vs 基线 233.0 ms（AI 关 -0.4%、AI 空闲 -0.2%）、切周逐帧 3.6/3.9 ms 一致，见 [evidence/f-r07-device-2026-12-23](evidence/f-r07-device-2026-12-23/verification.md)** |
| 看板首次 / 切回（中位 / P95） | 未复采 | 164.5/195.1、118.7/142.8 ms | 63.7/124.3、52.7/77.0 ms（同场 debug 对照 148.9/159.0、111.4/116.2 ms） | **模拟器两态对比见 R07 报告，真机复采待办** |
| 看板数字手工核对 | — | 通过 | 通过（本周 1/4、4 类各 1、截止 5/0/1、压力 50·适中、提醒 3 条，逐项一致） | — |

证据：当前轮 [evidence/f-final-relock-2026-12-06/verification.md](evidence/f-final-relock-2026-12-06/verification.md)；第一轮 [evidence/f-perf-baseline-2026-12-06/verification.md](evidence/f-perf-baseline-2026-12-06/verification.md)。2026-12-22 重锁轮的性能证据目录为 `evidence/f-r07-*`（待 R07 报告任务落盘）。真机冷启动未在任何最终包上复采，报告已注明样本与最终包的差异。

## 六、release 包（2026-12-06 起对外交付以 release 包为准）

- **口径**：对外交付 = CI 产出的 release 包；debug 包只用于日常联调。§五第一轮那一列和《基础版性能基线报告》的早期版本把 CI debug 包称为「对外包」，是 `7353a75` 那一轮的口径，已按本节回填。
- **产出**：CI 在 main 的每次 push 上额外产出 `app-release` artifact，先跑 `:app:testReleaseUnitTest` 再 `:app:assembleRelease`；固定密钥库签名、不可调试、未开混淆与资源压缩。artifact 名称不带提交号且有保留期，锁定后须及时下载归档。
- **签名校验**：CI 用 `apksigner verify --print-certs` 校验，并自动比对证书指纹；不是正式证书则该次 CI 失败。证书 SHA-256 `c4511df7ba0a9a1315209b3aa6537bf5b704b31d2afb7f2c69f74b3d2bd2f218`（`CN=CourseKeeper`，RSA 2048，PKCS12，有效期至 2056-11-28）。
- **密钥库**：不入库。本机备份在 F 的仓库外目录 `D:\Code\coursekeeper-release-key\`（密钥库 + 同目录的凭据文件），另存一份到离线介质；丢失后无法再覆盖升级已分发的 release 包，GitHub Secrets 中的副本无法导出。

| 用途 | 配置方式 |
| --- | --- |
| CI | 仓库 Secrets：`COURSEKEEPER_KEYSTORE_BASE64`（`base64 -w0` 单行编码的密钥库）、`COURSEKEEPER_KEYSTORE_PASSWORD`、`COURSEKEEPER_KEY_ALIAS`、`COURSEKEEPER_KEY_PASSWORD`；经环境变量 `COURSEKEEPER_KEYSTORE_PATH` 等传入构建 |
| 本机 | `local.properties`（已被 `.gitignore` 忽略）写 `keystore.filePath`、`keystore.password`、`keystore.keyAlias`、`keystore.keyPassword`；路径写正斜杠，口令只用 ASCII；PKCS12 的密钥口令必须等于库口令 |

- **未配置或配错**：四项都没配时产出 `app-release-unsigned.apk`（不签名，装不上，只用于本机验证）；只配了一部分则配置阶段直接报错并列出缺哪几项。PR 与 fork 不构建 release。
- **换包须知**：release 与任何 debug 包签名不同，已装 debug 包的设备必须卸载重装（会丢本地数据）；「覆盖安装保留数据」只在 release 覆盖 release 时成立。各成员回归时统一下载 CI 的 release 包，不要往测试机装本机构建的包。
- **灌数据方法**：release 包不能 `run-as`。模拟器上取数时，用正式密钥库在本机临时签一个可调试的 debug 包装入测试库，再覆盖安装 CI release 包（签名相同，数据保留）；临时包只在本机使用，用完即删，做法见 [重锁记录 §二](evidence/f-final-relock-2026-12-06/verification.md)。
- **尚未覆盖**：仪器测试只在本地 debug 构建上跑过；release 包未在真机上运行；未开混淆与资源压缩。

## 七、归档（锁定后一次性完成）

- [x] APK 归档到结项产物目录，命名为 `coursekeeper-<versionName>-<commit短号>-release.apk`；（`archive/coursekeeper-final/coursekeeper-0.2.0-9fc8810-release.apk`；**2026-12-22 重锁新增 `coursekeeper-0.2.0-1a81ec3-release.apk`**：9,702,571 B，SHA-256 `88111830…`，CI run 51092979506 `app-release` artifact 原文件，证书指纹与 §六 一致；debug 包不归档）
- [x] 源码快照：`git archive --format=zip -o coursekeeper-src-<commit短号>.zip <commit>`；（`archive/coursekeeper-final/coursekeeper-src-9fc8810.zip`；**2026-12-22 重锁新增 `coursekeeper-src-1a81ec3.zip`**：`git archive 1a81ec3`）
- [x] 性能证据目录（JSON + 截图）随报告一起归档；（`evidence/f-final-relock-2026-12-06/`，采样脚本沿用 `evidence/f-perf-baseline-2026-12-06/perf.py`；**2026-12-22 重锁轮证据见 `docs/evidence/f-r07-*`，待 R07 报告任务落盘**）
- [x] 更新 `README.md`、`docs/2026-11-30-全组未完成清单-精简收尾版.md` 的最终提交号与产物信息；
- [ ] 在《真机测试总表》补一行「最终候选包冷启动/回归」记录（A/D 执行）。

> 本清单只负责 F 侧（门禁、性能、产物归档）。真机 7 场景闭环、操作说明回填由 A/D 按《全组未完成清单》§三执行。
