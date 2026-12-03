# D 真机复验（第五轮）：C 的 P3「草稿」作用域收紧（`60e769f`）

- 日期：2026-12-03　|　设备：荣耀 Magic5 Pro `PGT-AN10`（Android 16 / API 36）　|　被验版本：main `c452d94`（含 `60e769f`）的 debug 包
- 方法：`install -r` 保留 16 条数据 → 点「重新登录」（SSO 会话仍有效，**未输入密码**，自动跳回并开始同步）→ 首次同步 → 首页「刷新」二次同步 → `run-as` 拉库逐字段对比 + 截图 + 分析两次同步落盘的 21 个真实页面
- 前置：本地全量 **489 / 0 失败 / 0 跳过**、`assembleDebug` 通过
- 账号口径：全部为 D 本人账号；D 账号没有草稿状态的作业，**草稿路径本轮无法真机验证**

## 一、结论：现有数据零回归，但草稿作用域与本校主题不匹配

| 检查项 | 结果 |
|---|---|
| 首次同步（23:00） | `TASKS inserted=0, updated=0, protected=7, missingIdentity=0`，`status=IDLE` |
| 二次「刷新」（23:02） | 同上；两轮逐字段 0 变化 |
| 任务集 | 16 条 ID 集合不变；待办 9 / 已完成 7；4 条 `manualDirty` 原样 |
| 报告一 306298 | 保持 `SUBMITTED`、`completedAt=2026-12-03T21:18:58.671038`、v2、`manualDirty=0`；界面在「已完成」 |
| 其他关键行 | 307652 保持自动完成；309125 `NOT_SUBMITTED`；应用密码学 307183/307184 仍 `NOT_SUBMITTED` |
| 完整性 | `externalId` 无重复、`tombstones=0`、`missingIdentity=0` |
| 解析确实执行 | 23:00–23:01 与 23:02 各有 21 个 `view.php` 落盘页，说明详情抓取与解析都跑了 |

> 截图：`01-sync-running.png`（首次同步）、`02-completed-view.png`（已完成视图含报告一）。

**但是**：对 21 个真实页面（10 课程页 + 11 作业页）做结构检查，C 新加的 `submissionstatus` 选择器 **命中 0 次**；本校主题把提交状态渲染在**导航树**里。见 §二。

## 二、页面结构证据（D 账号真实页面）

| 结构 | 命中 |
|---|---|
| `#userfiles` 区块 | **11 / 11 个作业页**都有 |
| `class~=submissionstatus` | **0 / 21 个页面** |
| 「提交的作业」区块里的提交文件链接 | 7 个作业页有；4 个作业页写「没有提交任何文件」 |
| 「草稿」字样 | **0 / 21**（与第四轮一致） |

真实页面的状态文案位置（已脱敏，保留结构）：

```html
<li class="type_custom collapsed item_with_icon">
  <p class="tree_item leaf note early"><span tabindex="0">
    <img class="smallicon navicon" .../>已提交&nbsp;2026年11月19日&nbsp;星期四&nbsp;16:15
  </span></p>
</li>

<h3>提交的作业</h3>
<div id="userfiles" class="box generalbox boxaligncenter">
  <div id="userfiles" class="box generalbox boxaligncenter">
    <div class="box files">
      <div id="assignment_files_tree_…"><ul><li yuiConfig='…'>
        <div><img .../> <a href="…/pluginfile.php/…/mod_assignment/submission/…/xxx.docx">xxx.docx</a></div>
      </li></ul></div>
    </div>
  </div>
</div>
```

对 C 当前判定的影响：

| 判据 | 在真实页面上的表现 |
|---|---|
| `没有提交任何文件`（整页） | ✅ 不受影响：4 个未交作业页的 `#userfiles.nofiles` 内直接写这句 |
| 提交文件链接（整页） | ✅ 不受影响：7 个已交作业页有 `pluginfile.php/.../mod_assignment/submission/...` |
| `草稿`（仅 `#userfiles` / `submissionstatus`） | ⚠️ **本校主题的提交状态不在 `submissionstatus` 里**（0 命中），状态文案（如「已提交 日期」）在导航树 `p.tree_item leaf note`；若草稿页同样把「草稿」渲染在导航树，C 的新作用域会**漏掉草稿** |

## 三、风险与给 C 的处置（P2；有真实草稿样本后可能升 P1）

**风险方向**：

- 若草稿页的「草稿」在导航树、且 `#userfiles` 里有提交路径的文件链接 → 新判定会走「文件链接」分支判 `SUBMITTED`，把**未提交**作业自动标完成（false positive，违反 v1.1 的保守原则）；
- 若草稿页没有提交路径的文件链接 → 状态判 null，任务保持待办/逾期，行为与旧版 DRAFT 等价（只是 `schoolSubmission` 从 DRAFT 变 null，用户可见结果不变）。

D 账号没有草稿作业，**无法判断实际落在哪一支**，所以本轮不能给「草稿路径通过」的结论。

> **2026-12-04 更新（P1 已确认）**：D 用真实草稿页（`309125`，已上传作业但**未点「发送评分请求」**）复现——「草稿」只出现在 `<h3>提交草稿</h3>` 与导航树 `p.tree_item`，当前解析因文件链接命中 `mod_assignment/submission/` 判成 **`SUBMITTED`**（false positive）。证据、页面结构与修复建议见 `docs/evidence/d-draft-repro-2026-12-04/`；**修复前不要重新登录 App 触发同步**。

**选项（请 C 选一个并在回报中注明）**：

| 选项 | 做法 | 说明 |
|---|---|---|
| **1. 补上导航树状态节点（推荐）** | 把导航树里承载提交状态的节点（`li` 内含 `p.tree_item leaf note`，或该 `span` 的文本）纳入「草稿」的作用域；其余判定顺序与 `#userfiles` 范围不动 | 既保住 P3「不匹配正文帮助文案」的目标，又覆盖本校主题的真实状态位置 |
| **2. 用真实草稿页确认** | 用 C 自己账号找一个草稿作业，抓一份脱敏详情页做 fixture；若确认「草稿」就在 `#userfiles` / `submissionstatus` 内，则不改代码、补 fixture 即可 | 若 C 账号也没有草稿页，选 1 |
| 3. 回退整页匹配 | 不建议 | 会重新引入第四轮 P3 的漏判（帮助文案含「草稿」→ 已交作业判 DRAFT） |

> 建议 C 先做选项 2 的取样（有真实页面最好）；取不到就直接做选项 1。改动只在 `MyStuTaskParser` 的草稿作用域与对应测试，不要调整其他判据顺序。

## 四、边界

- 仅验证 D 本人账号；C 账号的页面结构/作业集合可能不同。
- 本轮未输入密码（SSO Cookie 仍在），未修改学校侧任何数据。
- 「草稿路径」没有真实样例，是本次唯一未覆盖项；页面结构证据与判定影响已列在 §二、§三。
