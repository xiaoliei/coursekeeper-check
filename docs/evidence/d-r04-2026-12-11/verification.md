# R04 误操作与重复提交 · 真机验收记录（2026-12-12）

- **执行**：成员 D（主项目对话）　|　**复核**：A
- **基线**：`main 2eb3067` 的 debug 包（`assembleDebug` 构建，2026-12-12 01:07 安装）
- **设备**：荣耀 Magic5 Pro（PGT-AN10，Android 16 / API 36）
- **模型**：`glm-5.0`（OpenAI 兼容端点，连接/工具双测试已通过）
- **口径**：未实测项不写“通过”；本记录只写实测结果与证据位置

## 一、测试数据

| 数据 | 来源 | 用途 |
|---|---|---|
| 逾期作业若干（小组作业，组长已提交） | 学校同步 | R04-01/03/09 的写操作素材 |
| `testdup` ×2（同名、截止待定） | 手动新建 | R04-02 重名澄清 |
| `testremind`（截止 2026-12-12 23:59） | 手动新建 | R04-09/10（有提醒槽位） |

## 二、逐条结果

| 编号 | 实测结果 | 证据 |
|---|---|---|
| R04-01 模糊日期 | **通过**：输入「下周三前交实验报告」→ AI 列出实验相关任务并追问具体任务/日期，未弹确认卡、未写库 | `r04_01.png` |
| R04-02 重名澄清 | **通过**：输入「把 testdup 标记完成」→ AI 明确「有 2 条同标题」，要求指定 1/2，未自动选、未写库 | `r04_02.png` |
| R04-03 取消确认 | **通过**：确认卡（testdup，待办→已完成）点「取消」→ 弹窗「本次确认未写入任务」，任务数不变（待办 14/已完成 7） | `r04_02b.png`、`r04_03_cancel.png` |
| R04-04a/b/c 参数非法 | **未执行（单测覆盖）**：`blank title is rejected at preview`、`too long title is rejected at preview`、`unknown course is rejected at preview`；真机无自然入口（模型不会传非法参数） | — |
| R04-04d 非法类型 | **未执行（单测覆盖）**：`wire parameters match TaskDraft and preview signatures`（解码层红线） | — |
| R04-05 同 requestId 重放 | **未执行（单测覆盖）**：`requestReceiptsReplayCreateUpdateAndDeleteWithoutAnotherWrite`、`repeating the same confirmation never writes twice`；UI 确认成功后卡片关闭，无重复提交入口 | — |
| R04-06 同 token 重复确认 | **未执行（单测覆盖）**：`token is single use`、`repeating the same confirmation never writes twice` | — |
| R04-07 绑定不符 | **未执行（单测覆盖）**：`same token cannot be used against another task`、`same token cannot be used with a different change fingerprint` | — |
| R04-08 版本冲突 | **未执行（单测覆盖）**：`stale expected version is rejected already at preview`、`stale expected version is rejected without overwriting`、`external update causes version conflict without overwriting`、`concurrentWritersOnlyOneCanUseTheSameVersion`；预览弹窗为 modal，真机无「预览后、确认前改同一任务」的操作窗口 | — |
| R04-09 ② 切会话 | **通过**：确认卡在屏时点「新会话」→ 弹「本次确认未写入任务」+「已取消本次写入确认」，任务不变 | `r04_09_new_session.png` |
| R04-09 ①a 快捷关闭 AI | **通过**：关闭 AI 后顶部变为「AI」（无“·开”），对话页显示「AI 已关闭」，0 写入；「关闭瞬间作废在途预览」由 `R08 disable before acquiring gate aborts with zero writes` 覆盖（弹窗为 modal，真机无法在预览时点关闭） | `r04_09a_closed.png` |
| R04-09 ①b 退出应用 | **通过**：确认卡在屏时杀进程重开 → 无预览残留、任务不变；Key 为「仅本次运行保存」，重开后 AI 关闭（符合设计）。`close()` 的 `Rejected(TOKEN_MISMATCH)` 由单测 `close revokes pending preview tokens without resetting the gate` 覆盖 | `r04_09b_preview2.png`、`after_restart_chat.png` |
| R04-09 ③ 提交中关闭 | **未执行**：提交窗口过短，真机无法精确插入操作；由 `R08 disable during commit waits and preserves completed write` 覆盖 | — |
| R04-10 提醒不重复 | **通过**：对 testremind 正常确认写入 → 任务 `version 1→2`、`completedAt` 写入、`write_requests` 仅 1 条（`agent-write:<token>`）、提醒登记表 `registered_task_ids` 移除该任务（完成撤排）；任务页待办 13/已完成 8（只 +1） | `r04_10_preview.png`、`r04_10_confirm.png` + 下方 DB 对账 |

## 三、DB 对账（debug `run-as`，db+wal+shm 三件同拉）

写入前：
- `testremind`：`version=1, completedAt=null, dueAt=2026-12-12T23:59`
- `write_requests`：0 条
- `reminder_scheduler.xml` 的 `registered_task_ids`：含 testremind id

写入后：
- `testremind`：`version=2, completedAt=2026-12-12T01:56:18.93`（只 +1，无重复写）
- `write_requests`：**1 条**（requestId=`agent-write:<token>`，recordId=testremind，version=2，changed=1）
- `registered_task_ids`：已移除 testremind id（完成撤排）

## 四、观察与已知限制（不判失败）

1. **P3 展示**：重名歧义候选只显示两个 UUID，两条测试数据完全相同时用户无法区分（真实场景通常有截止/课程差异）；不影响「不自动选、0 写入」的判定。
2. **观察**：R04-01 澄清中模型自行把「下周三」写成 2026-12-16（相对日期理解）；最终写入仍经代码预览与用户确认，未发现越权写库。
3. **观察**：连续发送相同请求时，AI 先询问「需要重新生成预览吗」，未直接重复生成——符合重复请求不重复写入口径。
4. 本次测试使用老师发放的小组开发 Key，学期结束由老师关闭；报告与截图不含 Key/账号/密码。
