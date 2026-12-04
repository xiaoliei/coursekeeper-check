# 结项锁包与性能复测清单（F，2026-12-04）

- 触发条件：全组确认「不再有代码合入」并锁定最终提交号后执行；**代码一改，本清单从头再来**。
- 目的：让 [基础版性能基线报告](基础版性能基线报告.md) 里的门禁数字、APK 身份和性能数字，与最终交付的包**对得上号**。
- 现状提醒（2026-12-04）：报告采样基线是 `2b4da93`，之后已合入 17 个提交（截至 `12d4645`，其中 6 个 school/ 修复、11 个文档）、`school/` 模块净增约 700 行（含单测与测试资源净 +699；仅 `app/src/main` 净 +145）；报告的 489 项单测、35 项仪器测试、APK 哈希**都不再对应当前代码**。`12d4645`（最后一个代码提交）的临时快照见 §五，锁定后需按 §二 重跑并覆盖。

## 一、锁定前检查（5 分钟）

- [ ] `git status -sb` 干净，且 `main` 与 `origin/main` 无分叉；
- [ ] 群内确认 A/B/C/D/E 均无待合入分支（`git ls-remote --heads origin` 的 `feat/*`、`fix/*` 无新提交）；
- [ ] 记录锁定的提交号：`git rev-parse HEAD` → 填入 §五 表格；
- [ ] README 与《全组未完成清单》中「最终产物随结项锁定提交号」的占位改为该提交号。

## 二、重跑门禁（约 4 分钟 + 仪器测试约 3 分钟）

```bash
export JAVA_HOME="D:/Program Files/Android/Android Studio/jbr"

./gradlew :app:testDebugUnitTest --console=plain          # 记录 tests/failures/errors/skipped
./gradlew :app:assembleDebug --console=plain              # 记录产物大小与哈希
./gradlew :app:connectedDebugAndroidTest --console=plain  # 需 API 37 模拟器或真机在线
```

- [ ] 单测统计：从 `app/build/test-results/testDebugUnitTest/*.xml` 汇总（`tests/failures/errors/skipped`），不用控制台行数猜；
- [ ] 仪器测试统计：`app/build/outputs/androidTest-results/connected/` 或 Gradle 输出中的总项数；
- [ ] `ls -l app/build/outputs/apk/debug/app-debug.apk` + `sha256sum`；
- [ ] GitHub Actions：确认该提交号的 CI（单测 + assemble）为 `success`。

> debug 包**不可字节复现**：同一份代码多次构建大小/哈希都会变（报告 §五已记录三组）。包身份用 `versionName/versionCode` + 提交号，哈希只用于标识「归档的那一个文件」。

## 三、重采性能（约 15 分钟）

按报告 §七 执行；环境与参数必须固定：API 37 `Medium_Phone`、1080×2400、`-gpu host`、关三项动画、预授通知权限、首次启动点「先手动使用」、数据规模写明（任务条数/课程数）。

- [ ] 冷启动 10 次（丢弃前 2 次预热），记录 `TotalTime`/`WaitTime`/`LaunchState`；
- [ ] 看板首次进入 + 从首页切回各 10 次，`gfxinfo` reset → 点击 → 1.2 s 采集；
- [ ] 原始数据落盘到 `docs/evidence/f-perf-baseline-<锁定日期>/`（JSON 结构沿用 2026-12-03 那份）；
- [ ] 截图：看板一张，确认数字与手工推算一致。

## 四、回填报告

- [ ] 报告头：代码基线改为锁定提交号，采样日期改为锁定日期；
- [ ] §二 环境与包：产物大小/哈希、数据规模更新；
- [ ] §三 冷启动：真机 20 次样本**仍引用 A 的原始 JSON**，但在报告里注明「该样本采集于 11-30 构建，与最终包同版本号不同提交」；
- [ ] §四 看板：替换为最终包的中位/P95；
- [ ] §五 门禁：替换测试数、仪器测试数、APK 大小与哈希；
- [ ] §六 限制：若最终包与 A 样本不同提交，补一句「冷启动达标结论基于 11-30 构建；最终包未在真机复采」。

**真机冷启动复采（建议，需 A 执行）**：A 的 `cold-start-20runs.json` 只记了 `0.2.0`，没有提交号。请 A 在最终包上复跑 20 次，并把 `commit` 字段加进 JSON；若来不及，报告中必须写明样本与最终包的差异，不能默认二者等价。

## 五、锁定记录表（锁定后填写）

| 项 | 2026-12-04 临时快照（`12d4645`，最后一个代码提交） | 锁定时填写 |
| --- | --- | --- |
| 提交号 | `12d4645` | |
| `:app:testDebugUnitTest` | 507 / 0 / 0 / 0 | |
| `:app:connectedDebugAndroidTest` | 35 / 0（API 37 Medium_Phone） | |
| `assembleDebug` | 通过 | |
| APK 大小 / SHA-256 | 14,006,414 B / `624dac81…`（单次构建，不可复现） | |
| 冷启动（VM，10 次中位 / P95） | 未复采（沿用 12-03：3259 / 3684 ms，仅方向性） | |
| 看板首次 / 切回（中位 / P95） | 未复采（沿用 12-03：234.7/267.8、134.7/168.8 ms） | |
| 看板数字手工核对 | — | |

## 六、归档（锁定后一次性完成）

- [ ] APK 归档到结项产物目录，命名为 `coursekeeper-<versionName>-<commit短号>-debug.apk`；
- [ ] 源码快照：`git archive --format=zip -o coursekeeper-src-<commit短号>.zip <commit>`；
- [ ] 性能证据目录（JSON + 截图）随报告一起归档；
- [ ] 更新 `README.md`、`docs/2026-11-30-全组未完成清单-精简收尾版.md` 的最终提交号与产物信息；
- [ ] 在《真机测试总表》补一行「最终候选包冷启动/回归」记录（A/D 执行）。

> 本清单只负责 F 侧（门禁、性能、产物归档）。真机 7 场景闭环、操作说明回填由 A/D 按《全组未完成清单》§三执行。
