# D 复现：真实草稿页被当前解析判成 `SUBMITTED`（P1）

- 日期：2026-12-04　|　账号：D 本人　|　页面：`软件工程实验报告4及实验报告5`（`mod/assignment/view.php?id=309125`）
- 前提：C 的 `60e769f` 把「草稿」限制在 `#userfiles` / `submissionstatus` 内判定（D 第五轮复验曾提 P2：本校主题 `submissionstatus` 命中 0）
- 方法：用户在 MYSTU 给 309125 **上传正式作业草稿**（**未点「发送评分请求」**）→ App 在后台未成功同步 → 电脑浏览器保存该页 HTML → 脱敏后按当前解析逻辑逐条复算

## 一、结论：P2 升级为 P1（真实误判已复现）

**当前解析会把这个真实草稿页判成 `SUBMITTED`**。下一次成功同步会把 309125 自动标完成（v1.1），而它还没有发送评分请求。

## 二、App 侧状态：没有写库

| 检查项 | 结果 |
|---|---|
| 00:43 同步尝试 | COURSES / TASKS 均 `EXPIRED`（会话过期），未成功 |
| 最后一次成功同步 | 仍为 2026-12-03 23:02:28（第五轮验证） |
| 309125 | `schoolSubmission=NOT_SUBMITTED`、`completedAt=null`、`version=1`、`manualDirty=0` |
| 落盘详情页 | 12-04 无新页面（尝试在抓页前失败） |

> 结论：草稿上传后 App **没有**误标完成；但这只是因为会话过期。**修复前不要重新登录 App**，否则同步会把这个草稿判成已提交。

## 三、真实草稿页的结构（脱敏样例：`sample-draft-309125.html`）

「草稿」全页出现 **2 次**，都在当前作用域之外：

1. 提交区标题：`<h3>提交草稿</h3>`（紧挨 `#userfiles` 之前）；
2. 导航树：`<p class="tree_item branch"><span>提交草稿</span></p>`。

其它关键结构：

| 结构 | 结果 |
|---|---|
| `#userfiles` | 存在，纯文本只有 `draft-file.docx`，**不含「草稿」** |
| `class~=submissionstatus` | **0 命中** |
| 提交文件链接 | 2 处 `pluginfile.php/0/mod_assignment/submission/...`（草稿文件也在 submission 路径下） |
| 「没有提交任何文件」/「未提交」/「没有作业」 | 0 命中 |
| 「已提交」 | 0 命中 |

## 四、按当前解析逐条复算

判序：`没有提交任何文件/未提交/没有作业` → `草稿 in submissionAreaText` → `SUBMISSION_FILE` → `已提交` → null。

| 判据 | 本页结果 |
|---|---|
| NOT_SUBMITTED | 不命中 |
| DRAFT（仅 `#userfiles`/`submissionstatus`） | **不命中**（两处「草稿」都在作用域外） |
| SUBMITTED（文件链接） | **命中**（草稿文件链接在 `mod_assignment/submission/`） |
| 最终 | **`SUBMITTED`（误判）** |

## 五、影响

- 用户只要把作业保存为**草稿但未发送评分请求**，且草稿文件在提交区生成 `mod_assignment/submission/` 链接，同步就会把它当已提交并自动完成；
- 方向是 **false positive**（未交 → 标完成），违反 v1.1「只有 SUBMITTED 才自动完成」和「宁漏勿错」；
- D 账号的 309125 目前因会话过期未触发；任何重新登录/成功同步都会触发。

## 六、给 C 的修复建议（最小改动）

在现有判序不变的前提下，把「草稿」的识别范围补上**本校主题的真实位置**：

1. 页面标题：`<h3>` 含「草稿」（本页为「提交草稿」）；
2. 导航树状态节点：`p.tree_item` 文本含「草稿」（本页为「提交草稿」）；
3. 保留现有 `#userfiles` / `submissionstatus` 判定。

即：`DRAFT` 条件 = `submissionAreaText` 或 **`h3` 文本** 或 **`p.tree_item` 文本** 含「草稿」；**不要**回退到整页匹配（正文帮助文案「不能保存为草稿」会重新触发第四轮 P3 的漏判）。

**回归用真实样例**：`sample-draft-309125.html`

- 期望：`parseTaskDetail` 返回 `schoolSubmission="DRAFT"`、`dueAt=2026-12-10T15:45`；
- 现有 P3 构造用例（正文含「草稿」帮助文案 + 提交区有文件、`h3`/导航树无草稿）仍应返回 `SUBMITTED`；
- 现有「草稿在 `submissionstatus` 内」构造用例仍应返回 `DRAFT`。

## 七、修复后的真机验证方案

1. 单测 + 全量通过；
2. D 账号装包 → 重新登录触发同步（此时草稿仍在）；
3. 期望：309125 `schoolSubmission=DRAFT`、`completedAt=null`、`version` 不变、`manualDirty=0`；其余 15 条不变；
4. 之后用户点「发送评分请求」成为真提交，下一轮同步再自动完成（正确路径）。

## 八、边界

- 仅 D 本人账号；样例已脱敏（姓名→同学、用户 ID→0、`sesskey`→REDACTED、文件名→`draft-file.docx`），原始页面未入仓。
- 草稿是用户的正式作业；截止 2026-12-10 15:45 后学校会自动提交，这是学校行为，与本次复现无关。

## 九、2026-12-04 真机复验：修复未覆盖 feed 路径（P1 仍未闭环）

- 分支 `fix/draft-scope-navtree`（最终 `616adf9`，494/0/0）装包（01:34）→ 用户重新登录 → 01:35:37 同步成功（TASKS `IDLE`、`inserted=0`、`updated=1`、`protected=7`）。
- **结果：309125 被标完成**：`schoolSubmission=SUBMITTED`、`completedAt=2026-12-04T01:35:37.210052`、`version=2`、`manualDirty=0`；完成/待办 7/9 → 8/8；其余 15 条不变、tombstones=0。
- **根因不是详情解析器**：本次同步落盘中，309125 的详情页**没有被抓取**——软件工程只抓了 306298 / 307468 / 307652 / 308661 四条（每课预算 4），309125 是第 5 条。首页 feed（`我的主页`）对它的原文是：
  ```html
  <div class="assignment overview">
    <div class="name">作业 (2.2): <a href=".../mod/assignment/view.php?id=309125">软件工程实验报告4及实验报告5</a></div>
    <div class="info">截止时间: 2026年12月10日 星期四 15:45</div>
    <div class="details">已提交, 没有评分</div>
  </div>
  ```
  `submissionOf` 把「已提交」映射为 `SUBMITTED`，v1.1 直接自动完成——详情页的「提交草稿」没有被使用。
- **结论**：`616adf9` 的详情解析器修复正确但**不足以**关闭本 P1；真正的触发路径是 **feed 的「已提交」状态 + 未做详情核验**。该分支不能按「修复 P1」推送。
- **下一步修复方向**（需 C 的 adapter/解析 + D 的 v1.1 口径）：
  1. feed 中状态为 `SUBMITTED` 的任务，自动完成前先抓详情页核验；详情为 `DRAFT` 时降级为 `DRAFT`、不完成；
  2. 或 v1.1 改为「只有详情页确认的 `SUBMITTED` 才自动完成」，feed 状态只作发现/展示；
  3. 预算与已保护任务过滤一并设计（只对未完成且 feed 报 `SUBMITTED` 的任务发请求）。
- **数据处置**：309125 当前被误标完成。用户可在任务页「已完成 → 309125 → ⋯ → 恢复待办」手动撤销（会置 `manualDirty=1`，之后不再自动完成，需手动勾）；或保留完成态等 12-10 自动提交。**不要直接改库回退**（违反硬约束）。
- **实际处置（2026-12-04 01:4x，用户选择恢复待办）**：App 内「已完成 → 309125 → ⋯ → 恢复待办」成功：`completedAt=null`、`manualDirty=1`、`version=3`；完成/待办回到 **7/9**；`schoolSubmission` 仍为 `SUBMITTED`（历史值，`manualDirty=1` 后同步整条跳过，不再改它）。截图 `09-restored.png`。

## 十、2026-12-04 华为 API 29 + 本人账号端到端复验（通过）

- 设备：华为 TEL-AN00a（Android 10 / API 29）；App 最终分支 `fix/feed-draft-verify`（`0c2d9ae`，502/0/0）覆盖安装；旧库 4 条 11-11 手动测试任务保留。
- 账号：D 本人；**同学的账号未接入 App**（用户确认同学尚未登录过）。
- 操作：在 309125 重新上传 1KB dummy txt 做草稿，**未点「发送评分请求」**；华为登录本人账号 → 同步。
- 结果：TASKS `IDLE`、`inserted=12`、`updated=0`、`protectedCount=0`；`309125 schoolSubmission=DRAFT`、`completedAt=null`、`manualDirty=0`、`version=1`；待办 5 / 已完成 11（含旧库 4 条手动任务）；无重复、tombstones=0。
- 详情页实抓：`sync-debug/view.php-114821-696.html`，id=309125，`<h3>提交草稿</h3>` + `#userfiles`，全页无「已提交」——feed 的「已提交, 没有评分」被正确降级。
- 结论：**P1 的 feed 路径闭环**；草稿保持待办、不自动完成。截图 `10-huawei-pending.png`。
- 边界/收尾：D 本人账号；MYSTU 不能把草稿文件删空，用户已用**正式作业**替换 dummy（仍为草稿、「发送评分请求」未点），只改变文件名、不改变「提交草稿」状态，不影响 DRAFT 结论；荣耀主账号的 309125 仍是 `manualDirty=1`，未参与本次验证。

## 十一、feed 核验已知限制（2026-12-04 质检记档）

1. feed 核验对已完成/`manualDirty` 任务仍发请求；`SUBMITTED` 超过 8 条或慢网时尾部任务可能一直 `UNKNOWN`（无轮转/无本地保护过滤）；方向是漏自动完成，不会误完成。
2. 6s 仅核验段「请求间检查」；整个 tasks 模块在慢网下仍可能超过 30s（与既有快照/补抓软预算同源，重试会放大）。
3. 核验只覆盖 **feed**；索引页 `SUBMITTED` 未核验（本账号索引页无草稿样本；后续可把索引 href 纳入 `detailUrls` 并在合并后核验）。
4. 详情解析器对非精确草稿标签变体（如「保存草稿」「提交草稿（未发送）」+ submission 文件链接）仍可能判 `SUBMITTED`；需更多真实样例。
5. 存量 fixture/证据的 `sesskey` 已在当前文件清理；历史 git blob 无法在不重写历史下去除（泄露值 `4KGazp6PR4` / `0npmp8rs02`，会话级、大概率已过期）。
6. 309125 荣耀主账号仍 `manualDirty=1`；历史被误标完成的任务不会自动回退，需用户手动或一次性数据修复。
