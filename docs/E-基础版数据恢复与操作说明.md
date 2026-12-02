# E：基础版数据恢复与操作说明

日期：2026-12-02。核对主线 `878f070`，Room v5。对应基础版收尾清单中 E 的恢复样例与操作说明。

## 使用者怎么保留数据

升级安装包时使用同包名、同签名的覆盖安装，保留应用数据；不要先卸载或清除存储。应用首次打开时自动升级数据库。D 已有覆盖安装到 v5、保留任务及手动状态的真机记录，见下方证据。

断网、学校登录过期或一个同步模块失败时，可继续查看和编辑本地任务；恢复网络/重新登录后再刷新。失败不应清空原数据；任务已删除后，其删除记录会阻止同步重新创建它。

应用目前没有用户可点击的数据库导出/导入入口，且 `allowBackup=false`。重新登录学校不能恢复全部本地数据：手动任务、手动修改和删除记录不能靠学校重新拉取还原。下面的恢复方法供开发验收使用。

## 可复跑的恢复样例

样例在 `app/src/test/java/com/coursekeeper/data/StorageRecoveryTest.kt`，使用临时测试库和虚构数据，不接触手机真实数据。

`persistedWritesReceiptsAndTombstonesSurviveReopenAndBusinessBackupRestore` 完整执行：

1. 创建课程与排课，导入待办及学校已提交任务，同时保存有作业和无作业课程编号。
2. 删除同步待办，留下删除记录；创建一条手动任务并标完成，保存创建请求回执。
3. 读取一致业务快照和课程缓存，关闭数据库后复制数据库文件到另一个测试库名。
4. 从复制文件重新打开数据库，逐项比较课程、排课、任务、完成时间、来源字段、版本、关联和同步状态；另外检查不在 DataSnapshot 中的课程缓存。
5. 重放相同创建请求，返回原任务 ID 与原回执，不重复创建；再次同步后已删任务不复活，手动完成和学校自动完成记录保持原值。
6. 关闭并清理两个测试库。

旧版本样例使用仓库中的 Room schema 建旧库，再由正式 `CourseKeeperDatabase.open` 完成升级：

| 样例 | 验证内容 |
| --- | --- |
| StorageRecoveryTest | v1 空库/有数据库到当前版本，保留已删除课程关联和完成状态 |
| MigrationV3Test | v2 周次/单双周转位图，保留 ID、回执、墓碑；非法旧周次迁移失败后原库不变 |
| MigrationV4Test | v3 原有各表字段保留；新增学校来源列为空，后续可写入 |
| SchoolCourseCacheTest | v4→v5、缓存关闭重开、按学校读取、异常批次回滚 |

在 JDK 21、项目 SDK 已配置的工程目录执行（中文路径构建失败时使用源码的英文路径副本）：

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests 'com.coursekeeper.data.StorageRecoveryTest' --tests 'com.coursekeeper.data.MigrationV3Test' --tests 'com.coursekeeper.data.MigrationV4Test' --tests 'com.coursekeeper.data.SchoolCourseCacheTest'
```

预期退出码为 0。报告位于 `app/build/reports/tests/testDebugUnitTest/index.html`，原始结果位于 `app/build/test-results/testDebugUnitTest/`。最终交付前按 README 跑全量单测，再构建应用包。

## 开发恢复边界

此样例是业务数据库恢复，不是整机备份。正式开发恢复流程必须先停止所有数据库使用者并关闭连接，或取得一致 SQLite 快照；不能在应用仍写库时只复制 `coursekeeper.db`，否则 WAL 中的已提交数据可能丢失。

恢复先在独立测试库或测试安装中打开副本，核对 Room 版本、任务与课程数量、稳定 ID、版本、完成/手动标记、关联、墓碑、回执、缓存和同步时间。当前版本只支持已登记的向上迁移，不用旧 APK 打开新 schema。校验失败时保留原件，排查来源版本和错误；不要用清库或破坏性 fallback 代替恢复。

设置存放于 DataStore，学校 Cookie 由 C 管理，提醒登记存放于 SharedPreferences，这些不在上述数据库副本中。恢复业务数据后要重新核对学校登录、引导设置及通知权限，并通过 D 的完整任务快照对账重建未来提醒；已经过去的提醒不补发。数据库副本也不包含未来 BYOK 密钥，凭据恢复属于后期 E 工作。

## 已有设备证据

- [D：学校已提交自动完成](evidence/d-cd01-verify/verification.md)：覆盖迁移、自动完成、手动恢复及随后同步不覆盖。
- [D：双模块作业复验](evidence/d-multimodule-verify/verification.md)：覆盖安装保留旧数据，库版本为 5，新作业入库且受保护任务不变。
- [D：自动关联与补抓复验](evidence/d-cbe01-backfill-verify/verification.md)：关联/自动完成同次更新，手动状态保留，同时明确补抓覆盖仍有限制。
- [A：11-30 异常验收](evidence/a-home-integration/2026-11-30-anomaly.md)：真实部分成功、弱网恢复与同步中退出，记录范围内原有受保护数据保留。

这些记录证明对应版本的设备行为；本轮复用证据，不声明已在当前候选包重做真机恢复。

## 本轮复跑结果

2026-12-02 在主线 `878f070` 加本轮恢复断言的源码上执行全量测试，441 项通过，失败/错误/跳过均为 0；`:app:assembleDebug` 与 `:app:assembleDebugAndroidTest` 成功。逐套件结果见 [验证摘要](evidence/e-closeout-2026-12-02/unit-summary.json)。本轮无新增真机测试。
