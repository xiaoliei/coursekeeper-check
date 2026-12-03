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
