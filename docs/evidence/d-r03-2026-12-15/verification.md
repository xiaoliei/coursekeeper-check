# D 侧 R03 真机联测记录（2026-12-15）

- **执行**：成员 D（配合 B 的 R03；B 主责、D 复核）　|　**复核**：待 B / A
- **代码基线**：`main 5e0aaf9`（含 B 阶段三 `1536a2a`、C 对话输出形态 `170a27a`、A R08 复核 `5e0aaf9`）
- **构建**：本机 `:app:assembleDebug`；APK SHA-256 `e624d33226011763dffab7065cbf06bda180917fb2d2c0ac81b46113bdf3a2c9`（本机 debug 签名，覆盖安装，保留 R04 数据）
- **设备**：荣耀 Magic5 Pro（PGT-AN10 / Android 16 / API 36）
- **模型**：`glm-5.0`（`https://ai.ctaigw.cn/v1/chat/completions`；连接测试与工具能力测试均通过；老师发放测试 Key，仅本次运行保存，不记录）
- **口径**：学校登录态已过期（「登录已过期 · 现有数据已保留」），本轮只用本地数据，未重新登录、未触发教务同步；测试任务均为本轮新建的 `r03*` MANUAL 任务（英文名），不涉及真实账号/密码/Key；截图均不含教师姓名、学号、Key。

## 一、数据基线

| 时点 | tasks | 待办 / 已完成 | write_requests |
|---|---|---|---|
| 装包后、开测前 | 21 | 13 / 8 | 1（R04 遗留） |
| 全部用例结束后 | 25 | 15 / 10 | 4（本轮新增 3 条 agent 写入） |

本轮新建：`r03report` ×2（截止 `2026-12-16 12:00`、`2026-12-17 18:00`）、`r03manual`（`2026-12-20 18:30`）、对话新建 `r03dialog`（`2026-12-20 18:30`）、`r03gone`（建后即删）。

## 二、逐项结果

| 编号 | 场景 | 实测结果 | 证据 |
|---|---|---|---|
| R03-1a | 重名澄清（两条同名不同截止） | 输入「把 r03report 标记完成」→ 进入 `CLARIFYING`，回答「共 2 条同标题任务，请补充课程名或截止日期后重试：」+ 编号列表 `1. r03report｜截止 2026-12-16 12:00｜未关联课程` / `2. …12-17 18:00…`；**不含 id/version**；无预览、0 写入（`write_requests` 1→1，两条仍 `version=1` 未完成） | `01-dup-clarify.png` |
| R03-1b | 补充日期后只改目标 | 发送「是 12 月 16 日那个」→ 仅出现确认预览（`r03report / 版本 v1 / 待办→已完成`）；确认前 DB 未变；确认后**仅 12-16 那条** `version 1→2`、`completedAt=2026-12-15T21:33:34.127549`、`manualDirty=1`；**12-17 那条仍 `version=1`、未完成、`manualDirty=0`**；`write_requests` +1（`recordId=0cbf3275…`，即 12-16 任务 id） | `02-dup-confirm.png`、`03-dup-result.png` |
| R03-2 | 对话新建 vs 手动新建 | 手动建 `r03manual`（12-20 18:30）；对话「帮我新建一个任务 r03dialog，截止 2026-12-20 18:30」→ 新建预览（标题/课程作业/截止/未关联）→ 确认后「任务已创建 v1」。DB 对比：`type=HOMEWORK`、`dueAt=2026-12-20T18:30`、`courseId=null`、`completedAt=null`、`version=1`、`manualDirty=0` **完全一致**；仅 `source` 按设计分别为 `AGENT` / `MANUAL`；`write_requests` +1 | `04-create-preview.png`、`05-create-result.png` |
| R03-3a | 对话修改 | 首次发送修改请求时模型编造歧义（见 §三-1，无写入）；纠正后模型重新查询 → 修改预览（标题 `r03manual`→`r03target`、截止 `2026-12-20 18:30`→`2026-12-21 09:15`，提示「截止时间变更后，提醒将按新时间重排」）→ 确认后 `version 1→2`、`manualDirty=1`、`write_requests` +1（`recordId=23d99b52…`） | `06-model-hallucination.png`、`07-update-preview.png`、`08-update-result.png` |
| R03-3b | 手动修改对照 | 任务页编辑 `r03dialog`，改为完全相同的目标值（`r03target` / `2026-12-21 09:15`）→ `version 1→2`、`manualDirty=1`、`write_requests` 不增加（仍 4）。两条最终 `title/dueAt/version/manualDirty` 完全一致，仅保留各自 `source` | DB 对账（§四） |
| R03-4 | 对话完成 vs 手动完成 | 对话完成 `r03report`（12-16）：`version 1→2`、`completedAt` 写入、`manualDirty=1`、`write_requests` +1。手动勾选完成 `r03target`（MANUAL 源）：`version 2→3`、`completedAt=2026-12-15T21:39:23.752780`、`manualDirty=1`、`write_requests` 不变。两者语义一致 | §四 |
| R03-5 | 删除后对话不误写 | 新建 `r03gone` → 任务菜单删除（DB 0 行，未产生 tombstone）；发送「把 r03gone 标记完成」→ 模型回复「没有找到名为 r03gone 的任务（待办和已完成中均无）…」，**无预览、0 写入**（tasks 25 不变、`write_requests` 4 不变） | `09-deleted-not-found.png` |
| R03-6 | 周次 / 课程确定性核对 | 学期 `startsOn=2026-09-07`、今日 12-15 → 第 15 教学周；对话回复「2026年12月15日（星期二），第15教学周」及 2 门课：`编译原理` 第3-5节 `东海岸-北塔-E教229-阶梯`、`操作系统原理` 第8-9节 `东海岸-北塔-E教202-阶梯`；与 DB `schedules(dayOfWeek=2, weeks 含第15周)` 逐条一致 | `11-plain-text-courses.png` |
| R03-7 | ① 提示词禁 Markdown 抽测（真实模型 3 条） | ①「你好，你能帮我做什么？」②「帮我看看今天有什么课程？」③「本周有哪些任务要截止？」三条回复均为纯文本编号/分段，**无 `**`、表格、`---`、代码块**；token 用量正常显示；③ 按本周（12/15–12/21）给出 4 条待办，顺序与完整时间（`r03report 12/17 18:00` → `r03target 12/21 09:15` → `提交-实验-03/04 12/21 23:59`）与查询一致 | `10-plain-text-greeting.png`、`11-plain-text-courses.png`、`12-plain-text-week-due.png` |

## 三、观察与问题（不改变"0 误写"结论）

1. **真实模型自编歧义（P3，模型层）**：发送「把 r03manual 的标题改成 r03target，截止时间改成 2026-12-21 09:15」后，模型未调用工具、直接回复「共 2 条同标题任务：1. r03manual｜暂无截止… / 2. r03manual｜截止 2026-12-19 18:00…」。DB 实际只有 1 条 `r03manual`，回复带 `token 用量`、无 CLARIFYING 提示 → 为模型生成的文字而非查询工具结果；未产生预览、0 写入（`06-model-hallucination.png`）。纠正「只有一条 r03manual…」后正常走查询→预览→确认。提示词中的确定性歧义处理拦住了实际写入，但真实模型仍可能编造候选。
2. **待办列表排序漂移（P2/P3，模型层展示）**：另一次「我有哪些待办任务？」回复中，模型把 `r03target（12/21 09:15）` 排在 `提交-实验-03/04（12/21 23:59）` 之后，并把后两者截止时间简写成 `12/21`（丢 `23:59`）；而 `query_tasks` 的确定性顺序是 `09:15` 在前。该截图含真实教师姓名，**未归档**；仅文字记录。对比同日「本周有哪些任务要截止？」输出顺序/时间则正确。建议 A/C 评估是否在提示词强调「按工具返回顺序与完整截止时间展示」。
3. **同名任务确认弹窗不可区分（P3，A 侧 UI 展示）**：`complete_task` 预览弹窗只显示「标题 + 版本 v1 + 旧值/新值」，两条同名 `r03report` 版本同为 1，弹窗无法从界面判断是哪一条（实际确认后写对了 12-16 那条，由 DB 对账证实）。建议预览补充截止时间/课程（`02-dup-confirm.png`）。
4. **历史非零秒任务**：本机现有任务 `dueAt` 全部为分钟精度（最长 16 字符）；任务编辑 UI 的 `DuePattern` 为严格 `uuuu-MM-dd HH:mm`，无法通过真机界面创建带秒任务，因此**本轮真机未能构造非零秒记录**。已知边界见 `docs/D-任务写工具说明.md` Q-5：带非零秒的既有 `dueAt` 按无秒 wire 回传会被判为「变更」，预览如实列出不会静默写错；是否需要补一条单测/构造数据请 B/A 定。
5. **并发改版（真机无操作窗口）**：确认预览为模态弹窗，弹窗期间无法进入任务编辑（同 R04-08 结论）。该场景由单测覆盖：`QueryWriteLinkTest.stale query version is rejected after an external edit`、`deletedBetweenQueryAndPreviewIsRejected`、`TaskWriteToolsTest.stale expected version is rejected…`、`confirm after the task was deleted returns NOT_FOUND`。
6. **附带确认**：上下文超过 12 条后出现「较早的对话已省略，仅把最近 12 条上下文发给模型」（A04 statusHint 生效）。

## 四、DB 对账（脱敏，`run-as` 同拉 db+wal+shm）

| 记录 | title | dueAt | version | manualDirty | source | completedAt |
|---|---|---|---|---|---|---|
| `0cbf3275…`（对话完成） | `r03report` | `2026-12-16T12:00` | 2 | 1 | MANUAL | `2026-12-15T21:33:34.127549` |
| `31b25a9d…`（对照未动） | `r03report` | `2026-12-17T18:00` | 1 | 0 | MANUAL | null |
| `b203746d…`（对话建、手动改） | `r03target` | `2026-12-21T09:15` | 2 | 1 | AGENT | null |
| `23d99b52…`（手动建、对话改、手动完成） | `r03target` | `2026-12-21T09:15` | 3 | 1 | MANUAL | `2026-12-15T21:39:23.752780` |

`write_requests` 共 4 条（初始 1 条 R04 遗留 + 本轮 3 条）：`26747d5f… → 0cbf3275… v2`（对话完成）、`60672e1f… → b203746d… v1`（对话新建）、`f20a8e56… → 23d99b52… v2`（对话修改）；手动编辑/手动完成不新增记录；`r03gone` 删除后 0 行、无新 tombstone。

## 五、未覆盖

- 教务同步相关（登录态过期，未重新登录）；冲突构造未做（本轮未造冲突课表）。
- 真实第三方服务商的 R02/R09 错误映射不在本轮（见 F 证据）。

## 六、撤回

- 删除本目录即可移除证据；真机数据卸载 App 即清空。
