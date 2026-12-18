# D-确认弹窗展示补充 · 评估与建议（同名任务区分）

- **提供**：成员 D　|　**日期**：2026-12-18　|　**读者**：A（组长，决策 / 确认 UI）、C（调度/提示词，供知悉）
- **基线**：`main 897d23f`（2026-12-18）
- **依据**：R03 真机观察 §三-3（`docs/evidence/d-r03-2026-12-15/verification.md` 第 37 行，截图 `02-dup-confirm.png`）；B 阶段四验收报告「保留问题」（`docs/evidence/b-stage4-2026-12-18/verification.md` 第 25 行）
- **性质**：评估文档，**不实施**；是否做、做哪一层由 A 决定。本轮不改任何 Kotlin / 测试 / 他人文档

## 一、问题

R03-1b 真机实测：两条同名同版本任务 `r03report`（v1，截止分别为 `2026-12-16 12:00`、`2026-12-17 18:00`），
`complete_task` 确认弹窗只显示「标题 + 版本 v1 + 旧值/新值（待办→已完成）」——**写入本身正确**（DB 对账只有 12-16 那条 version 1→2），
但用户在确认弹窗里看不出写的是哪一条（截图 `02-dup-confirm.png`）。B 阶段四将该现象列为保留问题，
建议 A、D 评估在确认弹窗增加课程与截止时间。

## 二、现状（代码事实）

### 2.1 预览 DTO 与构造

| 结构 | 现有字段 | 位置 |
|---|---|---|
| `TaskWriteTarget` | `id`, `title`, `version`——**无课程、无截止、无类型** | `app/src/main/java/com/coursekeeper/agent/TaskWriteContract.kt:45` |
| `TaskWritePreview` | `tool`, `target`, `changes`, `risks`, `token`, `expiresAtMillis`, `binding`（含凭证，仅进程内流转） | `TaskWriteContract.kt:66-74` |
| `TaskWriteChange` | `field`, `before`, `after` | `TaskWriteContract.kt:42` |
| `TaskWriteModelView` | `tool`, `target`, `changes`, `risks` 四字段；`toModelView()` 只拷这四项，**不含 token/有效期/绑定** | `TaskWriteContract.kt:92-105` |
| `TaskWriteSnapshot` | `tasks: List<TaskRecord>`, `courses: List<CourseRecord>` | `TaskWriteContract.kt:114-117` |

三个预览函数如何构造 target 与 changes（`app/src/main/java/com/coursekeeper/agent/TaskWriteTools.kt`）：

| 工具 | target | changes 内容 | 位置 |
|---|---|---|---|
| `previewCreate` | `null` | 固定四项：title / type / dueAt / courseId，`before=null`，`after` 为代码算好的文本 | `TaskWriteTools.kt:45-65`（target 见 51 行，changes 55-60） |
| `previewUpdate` | `TaskWriteTarget(old.id, old.title, old.version)` | **仅列出有变化的字段**（title / type / dueAt / courseId） | `TaskWriteTools.kt:67-127`（target 120 行，changes 82-98） |
| `previewComplete` | `TaskWriteTarget(task.id, task.title, task.version)` | 只有 `status` 一项（`待办`↔`已完成`；`completed=false` 即恢复待办） | `TaskWriteTools.kt:130-158`（target 151 行，changes 155） |

现成的标签函数（同文件、私有，但可复用）：
- `dueLabel(dueAt)`（314 行）：非空输出 `LocalDateTime.toString().replace('T', ' ')`（如 `2026-12-16 12:00`，历史非零秒保留秒），空值输出常量 `截止待定`（362 行）；
- `courseLabel(courseId, courses)`（316-317 行）：按 id 查课程名；空值输出 `未关联`（363 行）；课程已删找不到时回退显示原 id。

两个关键事实：
1. `previewUpdate`（72 行）与 `previewComplete`（135 行）都**已经拿到完整 `snapshot`（含 `courses`）和旧 `TaskRecord`**，取课程名与截止文本**不需要任何额外 I/O**；
2. `previewCreate` 的 changes 已经把 title/type/dueAt/courseId 四项全部列出，课程与截止在新建弹窗里本来就展示。

### 2.2 弹窗当前渲染哪些字段

`app/src/main/java/com/coursekeeper/ui/ai/TaskWriteConfirmationDialog.kt`：
- 数据来源只有 `handle.modelView`（51 行）；`PendingConfirmationHandle` 只把 `modelView` 暴露给 UI（`app/src/main/java/com/coursekeeper/ai/AiUiContract.kt:143-160`，148 行），原始 `TaskWritePreview` 仅 internal `rawPreviewForConfirm()`（151 行）；
- 标题按 `tool` 映射（35-43 行）：确认新建任务 / 确认修改任务 / 确认任务状态变更；
- 目标块（52-55 行）：`preview.target?.let { Text(target.title); Text("版本 v${target.version}") }`——**只有标题与版本**；
- 变更块（59-74 行）：按 field 名映射「任务标题 / 任务类型 / 截止时间 / 关联课程 / 任务状态」，原值 `before ?: "未设置"`（69 行），`after == null` 显示「将清空」（70-71 行）；
- 风险块（75-81 行）；弹窗为模态（`DialogProperties`，45-46 行；R03 §三-5 / R04-08 已记无并发操作窗口）。

### 2.3 三种操作受影响程度

| 操作 | 弹窗现在能看到 | 同名同版本能否区分 | 结论 |
|---|---|---|---|
| `create_task` | 无目标块；四项变更全部列出（任务标题/类型/截止时间/关联课程） | 不涉及分辨已有任务 | **已完整，无需改**（截图 `04-create-preview.png`） |
| `update_task` | 标题 + 版本 + **仅变化字段** | 变化字段含截止或课程时可看到对应项；但若区分点在**未变化字段**（如只改标题/类型，或同标题同版本同截止、仅课程不同的两条只改了截止），弹窗仍不含课程/截止上下文，无法区分 | 受影响（子集场景） |
| `complete_task`（含恢复待办） | 标题 + 版本 + 任务状态 | **无法区分**（R03-1b 实测，截图 `02-dup-confirm.png`） | 最明显 |

### 2.4 相邻边界（改动不涉及）

- `TaskWriteWire` 只有三个工具的**参数/错误码**规格，没有预览 DTO 的 wire 结构（`app/src/main/java/com/coursekeeper/agent/TaskWriteWire.kt:15-105`）——补展示字段不触 wire；
- 模型当前拿到的任务数据来自 `query_tasks` 结果 JSON：`id/version/title/type/dueAt/courseId/courseName/completed`（`app/src/main/java/com/coursekeeper/ai/AgentRuntime.kt:581-595`，`tasksJson`）；确认后只回传 `binding + outcomeSummary + committed`（`reportConfirmationOutcome`，`AgentRuntime.kt:123-138`），**没有任何路径把预览对象/`modelView` 发给模型**；`modelView` 现仅被 UI 与 `TaskWriteConfirmationController.previewSummary`（`app/src/main/java/com/coursekeeper/ai/TaskWriteConfirmationController.kt:122-126`）读取；
- `TaskWriteModelView` 字段集有防漂移测试：`TaskWriteToolsTest.kt:350` `model view strips token expiry and binding`（断言顶层字段恰为 `changes/risks/target/tool`）；
- 弹窗只有一个仪器化 Compose 测试：`app/src/androidTest/java/com/coursekeeper/ai/AiScreensUiTest.kt:111` `updatePreviewHighlightsClearedDueDateAndDisablesSubmittingActions`（无 JVM 单测直接渲染弹窗）；
- `AgentChatViewModel` 只持有 `sessionPort` 与 `confirmationController`（`app/src/main/java/com/coursekeeper/ai/AgentChatViewModel.kt:16-19`），**没有 Repository/快照访问**。

## 三、方案分层

| 方案 | 做法 | 覆盖 | 代价 | 评价 |
|---|---|---|---|---|
| **① 只改 complete/restore 弹窗** | 只给「任务状态变更」弹窗展示目标任务的课程+截止 | 只覆盖 R03 实测的 complete（含恢复待办） | 与 ② 的 D 侧改法相同（数据必须经 DTO 传过去）；若单独加「仅 complete 有」的字段反而多一条不对称分支 | **被 ② 包含**：D 侧改法相同，update 的缺口不补 |
| **② `TaskWriteTarget` 增加展示字段（推荐）** | D 在 `previewUpdate`/`previewComplete` 填充课程与截止文本；A 在弹窗目标块显示；create 不动 | complete/restore **与** update 全部可区分；create 已完整 | D 约 20–30 分钟 + A 约 15–30 分钟（含测试）；合计约 0.2–0.3 人日 | **推荐**：统一、零额外 I/O、不触绑定/校验 |
| **③ UI 层自行从快照/Repository 取** | A 给 ViewModel/弹窗注入仓储或查询函数，按 `target.id` 读任务/课程 | 同样能补展示 | A 侧 2–3 小时（协程加载、loading 态、课程映射、测试桩）+ 与 D/E 协调 | **不推荐**：多一条数据路径，可能与预览快照不一致；重复实现 `courseLabel` 逻辑 |

### 方案 ② 的细节与 `toModelView` 红线

**DTO 改法**（D 侧）：
- `TaskWriteTarget` 增加 `courseLabel: String`、`dueLabel: String`（如 `data class TaskWriteTarget(id, title, version, courseLabel, dueLabel)`）；全仓只有 D 内两处构造（`TaskWriteTools.kt:120`、`151`），可不设默认值让编译器兜底（若 A 侧测试有直接构造再加默认值即可）；
- `previewUpdate`：用 `courseLabel(old.courseId, snapshot.courses)`、`dueLabel(old.dueAt)`——展示的是**预览时的旧记录**（改动前的任务身份），与 changes 里的原值同源；
- `previewComplete`：用 `courseLabel(task.courseId, snapshot.courses)`、`dueLabel(task.dueAt)`；
- `previewCreate`：`target` 保持 `null`（新建弹窗四项变更已完整）；
- 标签复用现有私有函数，口径与 update 的变更行完全一致（`未关联` / `截止待定` / `yyyy-MM-dd HH:mm`，历史非零秒保留秒）。

**A 侧展示**（`TaskWriteConfirmationDialog.kt:52-55`）：
在 `target.title` 与 `版本 v…` 之后加一行次要文本，例如 `课程：编译原理 · 截止：2026-12-16 12:00`（无课程/无截止直接显示 `未关联`/`截止待定`）。
`create` 无 target 块不受影响；update 弹窗会同时出现「目标上下文（旧值）」与「变更原值」的少量重复，属可接受冗余（上下文行用于区分任务，变更行用于看差异）。

**`toModelView` 暴露与红线**：
- 新字段挂在 `TaskWriteTarget` 上，`toModelView()` 原样拷贝 `target`，因此 **`TaskWriteModelView.target` 会带上课程/截止文本**；
- 评估为**可接受**：二者是任务自身的非敏感展示文本，模型在 `query_tasks` 结果里本来就拿得到同样信息（`courseName`、`dueAt`，`AgentRuntime.kt:581-595`），且不含 token / `expiresAtMillis` / `binding` 任何凭证字段；
- 红线不变：`TaskWriteModelView` 顶层仍只能是 `tool/target/changes/risks` 四字段（`TaskWriteToolsTest.kt:350` 保持通过）；凭证字段与展示字段无关；`PendingConfirmationHandle.toString` 保持脱敏（`AiUiContract.kt:158-159`）；`TaskWritePreview` 的 `toString` 带 token 是既有已知面，弹窗继续只读 `modelView`；
- 若 A 坚持模型视图保持最小，可改把两字段只放 `TaskWritePreview` 并经新字段进 `TaskWriteModelView`——这会改动模型视图字段集与其防漂移测试，换不到额外安全收益（数据模型已可见），**不推荐**。

### 方案 ③ 为什么不推荐（具体事实）

- `AgentChatViewModel`（16-19 行）无仓储依赖，弹窗只接 `TaskWriteConfirmationUiState`；要在 UI 层取课程名，需要新增注入、挂起查询与加载态，并把 `courseId → 课程名` 的映射在 A 侧重写一遍；
- 预览与展示可能出现时间差：任务/课程在弹窗期间被改（虽模态无操作窗口，但同步/其他入口仍可能改库），UI 从库现取的数据与 D 预览时的快照可能不一致，展示与 token 绑定内容脱节；
- 若 UI 直接读 `handle.rawPreviewForConfirm()`（internal）会绕过 `modelView` 裁剪边界，**不应采纳**。

## 四、建议（供 A 决策）

1. **推荐做方案 ②**，范围保持最小：只加「课程名 + 截止时间」两项展示文本；任务类型不必须（create 已展示，update 改类型时也会出现在 changes 里）；
2. **推荐 update 与 complete/restore 都显示**：两份数据 D 侧本来就有且零额外 I/O；只显示 complete 对用户心智反而突兀（同为写任务，为何修改弹窗没有上下文）。若 A 想更保守，可 D 侧两处都填、A 侧先只渲染 `COMPLETE`，后续放开无 D 改动；
3. **create 弹窗不改**（四项变更已完整）；不改 `TaskWriteWire`、不改写入与版本校验、不改凭证绑定/指纹；
4. 模型层观察 ①（自编候选）②（排序漂移/省略时间）**不在本方案**，按 B 阶段四建议交 C 核对模型输出；
5. 若不做：不影响功能与 R04 结论（写入与 0 误写已通过），仅同名任务在最终确认时缺少「最后一眼」可核对信息，R03 该观察继续保留。

## 五、改动点与成本

| 侧 / 文件 | 改什么 | 测试 | 实现+自验 | 人审查/验证 | 折人日 |
|---|---|---|---|---|---|
| **D** `agent/TaskWriteContract.kt` | `TaskWriteTarget` 加 `courseLabel`、`dueLabel`（KDoc 注明展示用、不进绑定/指纹） | — | — | — | — |
| **D** `agent/TaskWriteTools.kt` | `previewUpdate`（120 行）、`previewComplete`（151 行）填两字段；`previewCreate` 不动 | — | — | — | — |
| **D** `TaskWriteToolsTest.kt` | 新增断言：complete/restore 与 update 的 target 标签（含 `null → 未关联 / 截止待定`）；沿用 `model view strips token expiry and binding`；target 文本不含 token | 上列 + 现有全量 | 20–30 分钟 | 10–15 分钟 | **约 0.1–0.15 人日** |
| **A** `ui/ai/TaskWriteConfirmationDialog.kt` | 52-55 行 target 块下加一行课程/截止次要文本；其他分支不动 | `AiScreensUiTest.kt`（androidTest，需模拟器/真机）补同名任务弹窗可区分断言、确认/取消仍可用、不含 token | 15–30 分钟 | 10–15 分钟 | **约 0.15 人日** |
| **D** `docs/D-任务写工具说明.md` | 实施轮同步字段说明与事实来源表（D 自己的文档） | — | 10 分钟 | 含在复核内 | — |

合计：**约 0.2–0.3 人日（半天内）**。按工单口径，实现由 agent 分钟级完成，**瓶颈是人审查/验证 10–15 分钟**（D 单测 + A 仪器测试各一次）。

## 六、最小验收（若 A 决定实施）

1. **D 单测**（JVM，既有基线只增不减、0 失败）：
   - `previewComplete` / 恢复待办：target 带课程名与 `yyyy-MM-dd HH:mm` 截止；无课程 → `未关联`，无截止 → `截止待定`；
   - `previewUpdate`：target 展示旧记录的课程/截止（非模型传入的 draft 值）；
   - `model view strips token expiry and binding` 仍通过；`toModelView()` 后 target 文本仍不含 token；
2. **弹窗可区分**：同名同版本两条任务（如 R03 的 `r03report` 12-16 / 12-17），分别触发 complete 预览，
   弹窗显示不同的截止（与课程，若有），用户不看 DB 即可判断目标；update 预览同样显示目标上下文；create 弹窗保持原四项变更展示；
3. **R03 / R04 回归**（不改变写入语义）：
   - R03-1a/1b：重名澄清 → 补充日期 → 预览（现在能看到该条的截止）→ 确认只改目标、另一条不动；
   - R04-03 取消确认 → 0 写入、凭证失效不回退；R04-08 版本冲突仍 `Rejected(VERSION_CONFLICT)`；R04-09 关闭/切会话仍 `Aborted`/`Rejected(TOKEN_MISMATCH)`；R04-05/06/07 幂等与绑定不变；R04-10 提醒登记不变；
   - 真机（如安排）：完成同名两条中的一条，弹窗可区分；取消不改 DB；确认后仅目标 version+1（复刻 R03-1b 对账）；
4. **红线核对**：`TaskWriteModelView` 顶层仍四字段；`toModelView` 不带 token/`expiresAtMillis`/`binding`；`TaskWriteWire`、`confirm` 校验、`binding`/指纹、Repository 均无 diff。

## 七、风险与边界

| 风险/边界 | 说明与对策 |
|---|---|
| token / binding 外泄 | 新字段只是 `TaskRecord`/`CourseRecord` 派生的纯文本；不把 `TaskWritePreview` 的凭证字段带进任何展示结构；弹窗继续只读 `modelView`，`PendingConfirmationHandle.toString` 保持脱敏；D 侧补「target 文本不含 token」断言 |
| `toModelView` 裁剪红线 | 字段挂在 `TaskWriteTarget` 上会自动进入 `modelView.target`；判定非敏感（`query_tasks` 已向模型提供 `courseName`/`dueAt`）；顶层字段集防漂移测试保持通过（`TaskWriteToolsTest.kt:350`）；若 A 要求更严，可改放 `TaskWritePreview` 专用字段，代价是多改一处测试 |
| 不改写入与版本校验 | 不改进 `TaskWriteBinding` / 指纹（`TaskWriteTools.kt:293-308`）/ `confirm`（166-214）/ `execute`（204-214）/ Repository；target 新字段不参与指纹与绑定 |
| 完全相同的两条仍不可区分 | 若 title、version、course、due 全部相同，UI 上本就无从区分；不建议展示内部 UUID（`id`）给用户，属数据本身相同而非展示缺陷 |
| 课程已删的旧关联 | `courseLabel` 找不到课程时回退显示原 id（317 行），与现有 update 变更行行为一致；如需可另改为「未知课程」，不在本轮最小改法内 |
| 展示与确认时点差异 | 头部显示的是预览时快照；若确认前外部改版，confirm 仍按版本冲突拒绝（R04-08），且弹窗模态无并发操作窗口（R03 §三-5） |
| 长文本布局 | 弹窗内容区可滚动（`TaskWriteConfirmationDialog.kt:49` `verticalScroll`）；课程名过长由 A 在展示层决定换行/截断，无数据风险 |
| 单测只增不减 | D 新增断言不改旧用例语义；A 的 Compose 测试位于 `androidTest`，需模拟器/真机执行，不混入 JVM 单测数 |

## 八、结论

- **建议采纳方案 ②**：`TaskWriteTarget` 加 `courseLabel` / `dueLabel`，D 在 `previewUpdate` 与 `previewComplete` 用现成 `courseLabel` / `dueLabel` 填充（零额外 I/O），A 在确认弹窗目标块下显示一行；**update 与 complete/restore 同时受益，create 不动**；
- 方案 ① 是 ② 的子集（D 侧成本相同），方案 ③ 多一条数据路径且与快照可能不一致，不推荐；
- 成本约 **0.2–0.3 人日（半天内）**，瓶颈是人审查/验证 10–15 分钟；不改变任何写入、版本校验、凭证绑定与提醒语义。
