# C 侧：索引页课程名回退（最终候选包 P2，2026-12-06）

- 触发：D 在华为最终候选包回归中发现，同步后 4 条高级算法任务（`304207/304208/304224/304225`）的任务卡从「高级算法原理实践」变成「未关联课程」；数据未丢，只是显示回退失效。
- 关联记录：`docs/evidence/d-final-regression-2026-12-06/verification.md` §三/§四；E 的合并层修复 `165aa77`。

## 一、根因确认（C 侧）

1. `WebViewSchoolAdapter.backfillTaskIndex` 构造 `namesByCourse` 时只取**首页 feed 任务**的 `sourceCourseId → sourceCourseName`；高级算法是 MYSTU 独有课，不在教务课表/首页 feed 里，所以补抓该课索引页时 `courseName = null`。
2. `MyStuTaskParser.parseTaskIndex` 旧实现把 `sourceCourseName = courseName` 原样上交，且 `fieldsComplete` 默认 `true`；新导入/重复导入的行因此 `sourceCourseName = null`。
3. `SyncMerge` 主路径随后用 `item.sourceCourseName` 覆盖旧值；旧的 4 条任务来源名被清空，任务卡回退到「未关联课程」。

## 二、C 侧修复

`parseTaskIndex` 增加**索引页面包屑回退**：

- 真实页 `<title>` 只有「作业」，但 breadcrumb 里有 `course/view.php?id=` 链接，其 `title`/锚文本就是课程全名（如 `[2026秋] 高级算法原理实践 廖海泳/陈银冬`）；
- 调用方传入非空 `courseName` 时仍优先；传入空串/空白时走回退；
- 面包屑没有 `course/view.php` 链接时保持 `null`，不拿「作业」当课程名、不猜。

真实脱敏样例：`docs/evidence/d-backfill-reverify-2026-12-03/sample-index-with-rows-高级算法.html`；已复制为测试 fixture `app/src/test/resources/school/mystu-assign-index-advanced.html`（`sesskey` 为 `REDACTED`）。

## 三、与 E 的配合

- E 的 `165aa77` 已让主路径：`sourceCourseName = item.sourceCourseName ?: old.sourceCourseName`（`sourceCourseId` 同理），缺失不表示清空。
- C 的回退让补抓行**本身带名字**，E 的修复让缺失时保留旧值；两者合起来：
  - 已存在的 4 条任务：下一次同步补抓高级算法索引页 → 新值非空 → 名字补回；
  - 以后新导入的 MYSTU 独有课任务：首次入库就带名字，不再依赖旧值。
- 不需要手工改库；仍遵守 `manualDirty` / `completedAt != null` 整条保护。

## 四、测试

新增 4 例（`MyStuTaskIndexParserTest`）：

| 用例 | 断言 |
| --- | --- |
| `realAdvancedIndexSuppliesCourseNameWhenCallerHasNone` | 真实高级算法索引页 4 行，全部 `sourceCourseName="[2026秋] 高级算法原理实践 廖海泳/陈银冬"` |
| `explicitCourseNameStillWinsOverIndexBreadcrumb` | 调用方给名字时不被面包屑覆盖 |
| `blankCallerNameFallsBackToIndexBreadcrumb` | 空串按“没给”处理，仍回退 |
| `indexWithoutCourseBreadcrumbLeavesSourceNameNull` | 无课程面包屑 → `null`，不猜 |

全仓 JVM **527 项 / 0 失败 / 0 跳过**；`:app:assembleDebug` 通过。E 侧 `TaskProvenanceSyncTest` 4 例（缺失来源保留、业务字段更新、新任务隔离、名称补回）同批通过。

## 五、未做 / 后续

- 本轮设备未连接，未在华为/荣耀真机复跑这 4 条卡片；需 D 或 F 用包含本修复的新包在下一轮同步确认「高级算法原理实践」恢复。C 的账号虽有同名任务，但当前无设备在线。
- 本次改了 `app/src/main`（`MyStuTaskParser`）与测试资源，属于锁包后代码改动；若按“修 + 重锁”结论执行，F 需按结项清单重新锁包/重跑门禁与产物哈希。
- 面包屑结构变化（主题改版）时回退失效 → `sourceCourseName=null`，任务卡仍会显示「未关联课程」，但不影响数据；届时再按真实页校准。
