# E-1 复验记录（F，2026-12-05）

- 日期：2026-12-05 15:26–15:28　|　复核人：F　|　代码基线：`main 6ae95d5`（含 E `33a21fd` 修复、`c969fb3` 观察项处置）
- 方式：预置步骤的**方式二**（Robolectric 定向单测）。方式一（真机，需学校账号）**本轮未执行**，原因：F 手上无学校账号；不外推为真机通过。
- 命令：

```bash
export JAVA_HOME="D:/Program Files/Android/Android Studio/jbr"
./gradlew :app:testDebugUnitTest --tests "com.coursekeeper.data.SyncCoordinatorTest" --console=plain
```

## 一、结果

| 轮次 | 代码状态 | 结果 |
| --- | --- | --- |
| 1 | `6ae95d5` 原样 | BUILD SUCCESSFUL，27 / 0 / 0 / 0 |
| 2（反向验证） | 临时去掉 `SyncMerge.kt:137` 的 `retainedCourse = old?.courseId`，其余不变 | BUILD FAILED，27 项中 **2 项失败**：`resyncAfterDeletingImportedCourseUpdatesAndInsertsTasksWhileRetainingAssociation`、`deletedNameLinkedCourseDoesNotBlockSchoolCompletion` |
| 3 | 还原为 `6ae95d5`（`git status` 干净） | BUILD SUCCESSFUL，27 / 0 / 0 / 0 |

第 2 轮说明回归用例对这一行修复敏感，不是「同步失败时断言恰好也成立」的假阳性。第 2 轮的失败 XML **未留档**（被第 3 轮覆盖），旁证是 E 的 [修复验证记录](../e-sync-fixes-2026-12-05/verification.json) 中 `beforeFix.E-1` 记录了相同的两个用例名与 `expected:<IDLE> but was:<ERROR>`。第 3 轮的 XML 见同目录 `TEST-com.coursekeeper.data.SyncCoordinatorTest.xml`（仅 `hostname` 属性值改为 `localhost`，其余未改）。

## 二、对照预置判定标准

预置要求用例断言 `status == IDLE`、`updated == 1`、`inserted == 1`，只看「关联保留」不算。

| 判定项 | 用例内断言 | 结论 |
| --- | --- | --- |
| 删课后改标题 + 新增作业，`status == IDLE`、`errorCode == null` | `resyncAfterDeletingImportedCourse…` | 满足 |
| `updated == 1`、`inserted == 1` | 同上 | 满足 |
| 原任务 `courseId` 仍指向已删课程 | 同上 `assertEquals(course.id, updated.courseId)` | 满足 |
| 再次同步幂等（0 / 0，任务记录不变） | 同上 | 满足 |
| 按课程名关联的课程被删后，学校 `SUBMITTED` 仍能自动完成 | `deletedNameLinkedCourseDoesNotBlockSchoolCompletion` | 满足 |
| 补全分支（`fieldsComplete=false`）未被加上课程存在性校验 | `partialFieldsAfterCourseDeletionKeepAssociationAndCompleteTask` | 满足 |
| O-1：失败/中断/过期时计数清零，`lastSuccessAt` 保留 | `failedFetchClears…`、`invalidBatchClears…`、`expiredSessionClears…`、`cancelledFetchClears…` | 满足 |
| O-6：非 `DataException` 的合并异常记录类型与位置，不含任务内容 | `unexpectedMergeFailureLogsLocationWithoutPrivateDataAndRollsBack` | 满足 |

## 三、结论

- **E-1 在方式二下闭环。**
- O-1 在**库内记录层面**由 4 个清零用例覆盖；预置步骤第 6 项写的「同步详情里不再显示旧值」属于界面观察，本轮**未观察**（当前 `app/src/main` 中除 `data/` 外没有代码读取 `inserted/updated/protectedCount`）。
- **未覆盖**：真机/模拟器上的删课 → 同步回执（方式一），本期不补测；F 回填《基础版性能基线报告》时在 §限制注明「E-1 仅单测闭环」。
- 本轮未改应用代码与测试代码；第 2 轮的临时改动已在同一命令内 `git checkout` 还原。
