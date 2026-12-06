# 结项锁包与性能复测清单（F，2026-12-04）

- 触发条件：全组确认「不再有代码合入」并锁定最终提交号后执行；**代码一改，本清单从头再来**。
- 目的：让 [基础版性能基线报告](基础版性能基线报告.md) 里的门禁数字、APK 身份和性能数字，与最终交付的包**对得上号**。
- 现状提醒（2026-12-04）：报告采样基线是 `2b4da93`，之后已合入 17 个提交（截至 `12d4645`，其中 6 个 school/ 修复、11 个文档）、`school/` 模块净增约 700 行（含单测与测试资源净 +699；仅 `app/src/main` 净 +145）；报告的 489 项单测、35 项仪器测试、APK 哈希**都不再对应当前代码**。`12d4645`（最后一个代码提交）的临时快照见 §五，锁定后需按 §二 重跑并覆盖。

## 一、锁定前检查（5 分钟）

- [x] `git status -sb` 干净，且 `main` 与 `origin/main` 无分叉；
- [x] 群内确认 A/B/C/D/E 均无待合入分支（`git ls-remote --heads origin` 的 `feat/*`、`fix/*` 无新提交）；（2026-12-06：A 群内确认无待合入；远端 `feat/school-adapter`（领先 9 个提交）、`fix/school-adapter-review`（领先 4 个）为 11-14～11-17 的历史分支，提交已以 `85d635b`/`8c6658b`/`2994731`/`2bcf37b` 落在 main，`git cherry` 确认后者的 4 个补丁 main 均有等价提交；其余分支领先 0）
- [x] 记录锁定的提交号：`git rev-parse HEAD` → 填入 §五 表格；（`7353a75`）
- [x] README 与《全组未完成清单》中「最终产物随结项锁定提交号」的占位改为该提交号。

## 二、重跑门禁（约 4 分钟 + 仪器测试约 3 分钟）

```bash
export JAVA_HOME="D:/Program Files/Android/Android Studio/jbr"

./gradlew :app:testDebugUnitTest --console=plain          # 记录 tests/failures/errors/skipped
./gradlew :app:assembleDebug --console=plain              # 记录产物大小与哈希
./gradlew :app:connectedDebugAndroidTest --console=plain  # 需 API 37 模拟器或真机在线
```

- [x] 单测统计：从 `app/build/test-results/testDebugUnitTest/*.xml` 汇总（`tests/failures/errors/skipped`），不用控制台行数猜；
- [x] 仪器测试统计：`app/build/outputs/androidTest-results/connected/` 或 Gradle 输出中的总项数；
- [x] `ls -l app/build/outputs/apk/debug/app-debug.apk` + `sha256sum`；
- [x] GitHub Actions：确认该提交号的 CI（单测 + assemble）为 `success`。

> debug 包**不可字节复现**：同一份代码多次构建大小/哈希都会变（报告 §五已记录三组）。包身份用 `versionName/versionCode` + 提交号，哈希只用于标识「归档的那一个文件」。

## 三、重采性能（约 15 分钟）

按报告 §七 执行；环境与参数必须固定：API 37 `Medium_Phone`、1080×2400、`-gpu host`、关三项动画、预授通知权限、首次启动点「先手动使用」、数据规模写明（任务条数/课程数）。

- [x] 冷启动 10 次（丢弃前 2 次预热），记录 `TotalTime`/`WaitTime`/`LaunchState`；
- [x] 看板首次进入 + 从首页切回各 10 次，`gfxinfo` reset → 点击 → 1.2 s 采集；
- [x] 原始数据落盘到 `docs/evidence/f-perf-baseline-<锁定日期>/`（JSON 结构沿用 2026-12-03 那份）；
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

| 项 | 2026-12-04 临时快照（`12d4645`，最后一个代码提交） | 锁定时填写（2026-12-06，`7353a75`） |
| --- | --- | --- |
| 提交号 | `12d4645` | `7353a75`（`7353a750c57857269145667aa338b7eade26de0d`；最后一个代码提交 `31860d2`，其后仅文档） |
| `:app:testDebugUnitTest` | 507 / 0 / 0 / 0 | **519 / 0 / 0 / 0**（58 个套件，`--rerun` 强制重跑，XML 汇总） |
| `:app:connectedDebugAndroidTest` | 35 / 0（API 37 Medium_Phone） | **35 / 0 / 0 / 0**（API 37 Medium_Phone；**跑在本地构建上，未在 CI 包上执行**） |
| `assembleDebug` | 通过 | 通过；CI run 47600188525 `success`。**对外包 = 该次 CI 的 artifact** |
| APK 大小 / SHA-256 | 14,006,414 B / `624dac81…`（单次构建，不可复现） | **13,711,109 B / `a1d97335077ee9ab92be2c25e731639282985f5ca74db1f40e9c3766aff44fc4`**（CI 构建；本地构建为 14,006,142 B / `f628a0d6…`，不对外） |
| 冷启动（VM，10 次中位 / P95） | 未复采（沿用 12-03：3259 / 3684 ms，仅方向性） | **2939 / 3150 ms**（CI 包，仅方向性；本地构建两轮为 3670 / 4064、3220 / 3310，波动约 13%） |
| 看板首次 / 切回（中位 / P95） | 未复采（沿用 12-03：234.7/267.8、134.7/168.8 ms） | **164.5/195.1、118.7/142.8 ms**（CI 包；本地构建 200.6/249.1、153.4/169.6；帧指标改用 `FrameCompleted − Vsync`，见复测记录） |
| 看板数字手工核对 | — | 通过（本周 1/4、4 类各 1、截止 5/0/1、压力 50·适中、提醒 3 条，逐项一致） |

证据：[evidence/f-perf-baseline-2026-12-06/verification.md](evidence/f-perf-baseline-2026-12-06/verification.md)。真机冷启动未在最终包复采（A 未安排），报告已注明样本与最终包的差异。

## 六、release 包（2026-12-06 起对外交付以 release 包为准）

- **口径**：对外交付 = CI 产出的 release 包；debug 包只用于日常联调。§五与《基础版性能基线报告》中把 CI debug 包称为「对外包」的表述是 `7353a75` 那一轮的口径，重新锁包后以本节为准并同步回填。
- **产出**：CI 在 main 的每次 push 上额外产出 `app-release` artifact，先跑 `:app:testReleaseUnitTest` 再 `:app:assembleRelease`；固定密钥库签名、不可调试、未开混淆与资源压缩。artifact 名称不带提交号且有保留期，锁定后须及时下载归档。
- **签名校验**：CI 用 `apksigner verify --print-certs` 校验，并自动比对证书指纹；不是正式证书则该次 CI 失败。证书 SHA-256 `c4511df7ba0a9a1315209b3aa6537bf5b704b31d2afb7f2c69f74b3d2bd2f218`（`CN=CourseKeeper`，RSA 2048，PKCS12，有效期至 2056-11-28）。
- **密钥库**：不入库。本机备份在 F 的仓库外目录 `D:\Code\coursekeeper-release-key\`（密钥库 + 同目录的凭据文件），另存一份到离线介质；丢失后无法再覆盖升级已分发的 release 包，GitHub Secrets 中的副本无法导出。

| 用途 | 配置方式 |
| --- | --- |
| CI | 仓库 Secrets：`COURSEKEEPER_KEYSTORE_BASE64`（`base64 -w0` 单行编码的密钥库）、`COURSEKEEPER_KEYSTORE_PASSWORD`、`COURSEKEEPER_KEY_ALIAS`、`COURSEKEEPER_KEY_PASSWORD`；经环境变量 `COURSEKEEPER_KEYSTORE_PATH` 等传入构建 |
| 本机 | `local.properties`（已被 `.gitignore` 忽略）写 `keystore.filePath`、`keystore.password`、`keystore.keyAlias`、`keystore.keyPassword`；路径写正斜杠，口令只用 ASCII；PKCS12 的密钥口令必须等于库口令 |

- **未配置或配错**：四项都没配时产出 `app-release-unsigned.apk`（不签名，装不上，只用于本机验证）；只配了一部分则配置阶段直接报错并列出缺哪几项。PR 与 fork 不构建 release。
- **换包须知**：release 与任何 debug 包签名不同，已装 debug 包的设备必须卸载重装（会丢本地数据）；「覆盖安装保留数据」只在 release 覆盖 release 时成立。各成员回归时统一下载 CI 的 release 包，不要往测试机装本机构建的包。
- **尚未覆盖**：仪器测试与 §三 的性能数字目前都来自 debug 包。重新锁包时性能须在 release 包上复采，报告须写明采样所用包类型。

## 七、归档（锁定后一次性完成）

- [x] APK 归档到结项产物目录，命名为 `coursekeeper-<versionName>-<commit短号>-debug.apk`；（`archive/coursekeeper-final/coursekeeper-0.2.0-7353a75-debug.apk`，即 CI artifact 原文件，与 §五 哈希一致）
- [ ] release APK 归档为 `coursekeeper-<versionName>-<commit短号>-release.apk`，并在 §五 记录大小、SHA-256 与证书指纹；
- [x] 源码快照：`git archive --format=zip -o coursekeeper-src-<commit短号>.zip <commit>`；（`archive/coursekeeper-final/coursekeeper-src-7353a75.zip`）
- [x] 性能证据目录（JSON + 截图）随报告一起归档；（`evidence/f-perf-baseline-2026-12-06/`，含采样脚本）
- [x] 更新 `README.md`、`docs/2026-11-30-全组未完成清单-精简收尾版.md` 的最终提交号与产物信息；
- [ ] 在《真机测试总表》补一行「最终候选包冷启动/回归」记录（A/D 执行）。

> 本清单只负责 F 侧（门禁、性能、产物归档）。真机 7 场景闭环、操作说明回填由 A/D 按《全组未完成清单》§三执行。
