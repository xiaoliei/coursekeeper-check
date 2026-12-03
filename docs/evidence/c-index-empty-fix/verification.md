# 证据：空索引页修复与索引页覆盖边界（C，2026-12-03）

- 基线：main `b6b1f53`　|　环境：Windows + JDK 21 + Gradle `--offline`，本机无真机/模拟器/学校会话
- 结论来源：**JVM 单测**（可复跑）+ D 2026-11-29 真机记录（`docs/evidence/d-cbe01-backfill-verify/verification.md`）的静态核对
- 本目录不含真机截图：本轮没有设备，不用构造数据冒充真机结论

## 一、复跑命令与结果

```powershell
cd <repo>
.\gradlew.bat :app:testDebugUnitTest --offline --console=plain
.\gradlew.bat :app:assembleDebug --offline --console=plain
```

| 项 | 结果 |
| --- | --- |
| 全仓单测 | **452 项 / 0 失败 / 0 跳过**（54 个测试类） |
| 构建 | `:app:assembleDebug` 通过 |
| 本轮新增 | 11 例（索引解析 4、适配器编排 3、映射 4） |
| 本轮改动 | 5 个实现文件 + 3 个测试类 + 1 个 fixture 文件 |

改动文件：

```
app/src/main/java/com/coursekeeper/school/MyStuTaskParser.kt
app/src/main/java/com/coursekeeper/school/WebViewSchoolAdapter.kt
app/src/main/java/com/coursekeeper/school/SchoolCatalog.kt
app/src/main/java/com/coursekeeper/school/SchoolPageParser.kt
app/src/main/java/com/coursekeeper/data/sync/CourseLinker.kt
app/src/test/java/com/coursekeeper/school/MyStuTaskIndexParserTest.kt
app/src/test/java/com/coursekeeper/school/WebViewSchoolAdapterBackfillTest.kt
app/src/test/java/com/coursekeeper/data/sync/CourseLinkerTest.kt
app/src/test/resources/school/mystu-assign-index-empty.html   # 新增，取自 D 脱敏页的真实空页骨架
```

## 二、空索引页提前停止：修复前后对照

| 场景 | 修复前 | 修复后 | 用例 |
| --- | --- | --- | --- |
| 前两门课都是「该课程中没有作业」的 0 行页 | 第 2 门后 `break`，后面的课永不抓（D 真机：2 请求、0 导入） | 继续跑，第 3 门有作业的课被抓到并入库 | `emptyIndexPagesDoNotStopBackfill` |
| 页面结构认不出（`<html><body>页面结构变化</body></html>`） | 2 门后停 | 仍然 2 门后停（防白耗请求） | `unrecognizedIndexStructureStopsAfterTwoMissesInsteadOfWastingRequests` |
| 真实空页样例 | 0 条 + “结构可能不同”警告 | 0 条 + `structureRecognized=true` + 专门文案 | `realEmptyIndexPageIsRecognizedAsNormalZeroRows` |

真实空页 fixture 的关键骨架（与 D 的脱敏页一致）：

```html
<body id="page-mod-assign-index" class="... path-mod path-mod-assign ...">
  <div role="main"><h2>作业</h2><div class="notifyproblem">该课程中没有作业</div></div>
</body>
```

## 三、日期列 / 状态列

| 输入（构造） | 旧行为 | 现行为 | 用例 |
| --- | --- | --- | --- |
| 表头 `作业名/开放时间/到期日期/提交状态`，开放 11-01、到期 11-30 | 取首个日期 → 11-01 | 按表头取到期列 → 11-30 23:59 | `dueDateColumnWinsOverOtherDateColumns` |
| 无表头，行内 `开放时间 2026-11-01 00:00 截止时间 2026-11-30 23:59` | 11-01 | 11-30 23:59（“截止”标签优先） | `dueLabelWinsWhenHeaderIsMissing` |
| 到期列存在但为 `-`，另有开放时间列 | 取开放时间 | 留空，不借别的日期 | `emptyDueColumnDoesNotBorrowAnotherDate` |

**仍未校准**：没有“带作业行”的真实索引页样例，列语义按 Moodle 4.x 表格 + A 的构造样例实现。

## 四、老模块索引路径

| 场景 | 行为 | 用例 |
| --- | --- | --- |
| 新模块页 0 条（`structureRecognized`）+ 预算尚余 | 再抓 `mod/assignment/index.php?id=`，作业合并入库 | `legacyAssignmentIndexIsTriedOnlyWhenNewModulePageIsEmpty` |
| 新模块页已有作业 | 不抓老路径（不多花请求） | `legacyAssignmentIndexIsSkippedWhenNewModulePageAlreadyHasTasks` |
| 老路径 404 / 报错 | 跳过该课，不影响首页与其它课 | 由 `failingIndexRequestDegradesToHomepageResult` 覆盖同类降级 |

**未真机验证**：该校 Moodle 是否仍启用老 `assignment` 模块、`index.php` 是否还渲染表格；不可用时行为等价于“只补新模块”。

## 五、课程名映射收紧（A 的两个误绑构造）

| 输入 | 旧结果 | 现结果 | 用例 |
| --- | --- | --- | --- |
| `[2026秋] 软件工程 下`（本地有「软件工程」） | 错绑 `SE` | 未关联（“下”不当教师名剥） | `courseQualifierAndNonSemesterPrefixAreNotStripped` |
| `（双语）软件工程 张三`（本地有「软件工程」） | 错绑 `SE` | 未关联（“（双语）”不是学期标签） | 同上 |
| `[2026秋] 软件工程 杨晓毅/蔡浩`（D 已验收） | 命中 `SE` | **仍命中** `SE`（不回退） | `multiTeacherNamesAreStillStripped` |
| `[2026秋] 数据库 王老师`（E 的单测样例） | 命中 | **仍命中**（带“老师”后缀允许单字姓） | `TaskSubmissionSyncTest` 回归 |

## 六、后续真机结果（2026-12-03 当天，已补齐 1–3）

本文件是**离线单测轮**的证据；同日的真机复验另见 `docs/evidence/c-backfill-device-2026-12-03/`：

1. ✅ 一次同步发出 21 个索引页请求（旧实现 2 个即停），TASKS `inserted=7`；
2. ✅ 老模块路径逐页可抓：6 门「尚无作业」、4 门 Moodle 源码错误页、1 门按设计未试；
3. ✅ 真实带作业索引页已取得并校准（4 行、`00:00`、状态「没有作业」→ `NOT_SUBMITTED`）；
4. ❌ 弱网下 6 秒软预算的实际请求数与耗时仍未测（**不能写成硬上限**）。
