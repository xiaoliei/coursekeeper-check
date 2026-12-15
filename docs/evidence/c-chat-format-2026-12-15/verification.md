# C 侧：对话输出形态 ①+②（2026-12-15）

- **依据**：D《[AI 对话输出形态优化 · 评估与建议](../../D-AI对话输出形态优化-评估与建议.md)》；用户决策：本轮做 ①+②，③ 真选择卡放 v1.1，④ 兜底清洗先不做。
- **代码基线**：`main f4d235a`（含 B `1536a2a` 的查询歧义直接置位与可读候选字段）
- **范围**：仅调整系统提示词与重名任务候选的展示格式；不改确认闸门、状态机、写入逻辑和候选数量口径。

## 一、改动

1. **① 提示词禁 Markdown**（`AgentRuntime.systemPrompt()`）
   - 规则 7：回复必须是纯文本，不使用 Markdown、表格、分隔线、标题、代码块或加粗等格式符号。
   - 规则 8：能直接生成写入预览时调用写工具，不用文字复述预览或让用户回复确认。
   - 规则 9：需要澄清时用「1. 标题｜截止｜课程」编号列表列出可读候选，不展示任务 id/version，不替用户选择。
2. **② 重名候选改为编号可读列表**（`AgentQueryTools` 的 `DUPLICATE_TITLE` message；`AgentRuntime.clarify()` 原样展示）
   - 原格式：`共 2 条同标题任务，报告（未关联课程，2026-12-16T12:00）、报告（...）。请补充...`
   - 新格式：

     ```text
     共 2 条同标题任务，请补充课程名或截止日期后重试：
     1. 报告｜截止 2026-12-16 12:00｜未关联课程
     2. 报告｜截止 2026-12-17 18:00｜未关联课程
     ```

   - 仍最多展示 10 条、本地保留全部候选 id；不展示 id/version；不自动选择、不生成预览、0 写入。

## 二、验证

| 命令 / 用例 | 结果 |
| --- | --- |
| `.\gradlew.bat :app:testDebugUnitTest --console=plain` | **676 项 / 0 失败 / 0 跳过** |
| `AgentRuntimeTest.systemPromptRequiresPlainTextAndReadableCandidates` | 通过：锁定纯文本、禁 Markdown/表格、优先预览、编号候选提示 |
| `ClarificationRoomTest.duplicateThenDateThenConfirmChangesOnlyChosenTask` | 通过：重名澄清显示编号列表（标题/截止/课程），不包含内部任务 id；补充日期前每一轮均 `CLARIFYING`、无预览、0 写入 |

## 三、未覆盖与说明

- ① 是提示词软约束，模型是否 100% 遵守仍需真实模型真机抽测；本轮无真实 API Key，不做真实模型抽测。
- ② 只改善文字可读性，不改变“无选择卡”的现状；真选择卡（③）延后 v1.1。
- ④ 兜底清洗未实施；待 ① 上线后真机抽测仍偶发 Markdown 再评估。
- `AgentQueryTools` 的 message 格式改动属 B 侧文件的展示层小改动（未改 `QueryAmbiguity` 字段与候选数量口径），B 可在复核 R03/R11 时一并确认。
