# D-任务写工具说明（A03 接入文档）

- **提供**：成员 D　|　**日期**：2026-12-08（基线 `9cfe4e9`，已含 A01 W1）　|　**读者**：A（配置页/确认 UI）、C（AgentRuntime 调度层）
- **范围**：`agent/` 写工具（A03：`3661d81` 切片 + `7d2d359` 接线前置）+ `ai/` 确认闸门与应用级单例接线（A01 W1，main `9cfe4e9`）。
- **口径声明**：参数名/类型/required/nullable/错误码映射的**单一事实源是 `TaskWriteWire`**（纯 Kotlin 常量，有防漂移测试）。本文是它的成文解读；若将来文档与代码不一致，以 `TaskWriteWire` 为准并回来改本文。
- **本文不是设计文档**：不解释为什么这么设计（见 `跨对话交接/2026-11-25-A03写入工具/进度.md` 与质检记录），只讲"接入者怎么用、哪些事不能做"。

---

## 一、总览：三个写工具

| wire 名 | 用途 | 关键前提 | 是否需用户确认 |
|---|---|---|---|
| `create_task` | 新建任务（落库 `source=AGENT`） | 无 | 是 |
| `update_task` | 修改任务（**全量替换**） | `id` + `expectedVersion` 须来自只读查询 | 是 |
| `complete_task` | 标记完成 / 恢复待办 | 同上 | 是 |

三个工具的注册规格都在 `TaskWriteWire.TOOLS`（`spec(tool)` 按枚举取）；`requiresConfirmation` 恒为 `true`（`TaskWriteWire.kt:18,45-49`）。

**调用前提（Q-6 跨成员约定）**：`update_task` / `complete_task` 的 `id` 与 `expectedVersion` 必须来自**只读查询工具返回的任务对象**（`TaskItem`，带 `id`+`version`）。B 已于 `02ebfa5` 交付 `query_courses` / `query_tasks`（契约见 `docs/B-A02-只读查询契约-v0.1.md` §七「给 D」）；`dueAt` 为分钟口径（`yyyy-MM-ddTHH:mm`），写侧补 `:00`。查询→预览→确认链路已由 `QueryWriteLinkTest` 集成覆盖（同一份 Room 数据同时喂查询与写工具）。

## 二、create_task

**用途**：模型代用户新建一条任务。落库来源为 `RecordSource.AGENT`，与手工入口（`MANUAL`）区分；同步合并不触碰 AGENT 任务（质检已核实 `SyncMerge` 只认 SYNC 记录）。

参数（`TaskWriteWire.kt:54-62`）：

| 参数 | 类型 | required | nullable | 含义 |
|---|---|---|---|---|
| `title` | string | ✅ | 否 | 任务名称，去首尾空白后 1~60 字 |
| `type` | string | ✅ | 否 | 任务类型，允许值 = `TaskType.entries`：`HOMEWORK` / `LAB_REPORT` / `CLUB` / `WORK` / `OTHER` |
| `dueAt` | string | 否 | 是 | 截止时间，`yyyy-MM-ddTHH:mm`；**缺省表示暂无截止** |
| `courseId` | string | 否 | 是 | 关联课程 id；**缺省表示不关联** |

注意：create 的 `dueAt`/`courseId` 是 `required=false`——**省略与传 null 同义**（都是"没有"），没有"清空已有值"的问题。

**提醒行为**：截止时间只挂两档提醒槽位（截止−24h / −1h，纯函数 `reminderSlots`）。截止落在窗口外的具体后果由预览的 risks 明示（见 §六 风险文案），调度层无需自己计算。

**成功回执**：`WriteReceipt(id, version, changed)`，新任务 `version=1`、`changed=true`。

## 三、update_task

**用途**：修改任务字段。**全量替换语义——draft 四字段是任务的完整新状态，不是补丁**（patch 语义留 A04 再议）。

参数（`TaskWriteWire.kt:69-80`）：

| 参数 | 类型 | required | nullable | 含义 |
|---|---|---|---|---|
| `id` | string | ✅ | 否 | 目标任务 id（须来自只读查询） |
| `expectedVersion` | integer | ✅ | 否 | 调用方手里的任务版本；不符即拒（VERSION_CONFLICT） |
| `title` | string | ✅ | 否 | 新标题（全量替换） |
| `type` | string | ✅ | 否 | 新类型（全量替换），允许值同 create |
| `dueAt` | string | ✅ | **是** | 新截止时间；**null = 清空截止（提醒将取消）** |
| `courseId` | string | ✅ | **是** | 新关联课程 id；**null = 解除课程关联** |

**这是本文最重要的一个表**：update 的 draft 字段 `required=true` 且 `dueAt`/`courseId` `nullable=true`。两个维度独立——"必传"防漏传，"可 null"表达显式清空。模型**漏传**与**传 null** 在数据层都会得到同样的结果（该字段被清空），所以解码层必须先按 §七 红线④拦住"缺参"，剩下的 null 才是用户真实意图。

**成功回执**：`WriteReceipt`，`version = 旧版本+1`，`changed=true`；若新内容与当前完全一致，预览会提示"确认仍会生成新版本（version+1）"。

**课程关联口径**（与 Repository 一致）：沿用已删除课程的旧关联允许保留；把任务改到一个**不存在的新课程**会被拒（INVALID_FIELD）。

## 四、complete_task

**用途**：`completed=true` 标记完成，`completed=false` 恢复待办。`completedAt` 由 Repository 按其时钟写入/清空（v1.1 口径，见 `docs/任务字段与通知规则-v1.0.md` ——标题为 v1.1），**工具与调度层都不自行拼时间**。

参数（`TaskWriteWire.kt:82-88`）：

| 参数 | 类型 | required | nullable | 含义 |
|---|---|---|---|---|
| `id` | string | ✅ | 否 | 目标任务 id（须来自只读查询） |
| `completed` | boolean | ✅ | 否 | true 标记完成；false 恢复待办 |
| `expectedVersion` | integer | ✅ | 否 | 调用方手里的任务版本；不符即拒 |

**幂等场景**：对已完成任务再发 `completed=true`（或对待办任务发 false）不是错误——`changed=false` 的回执，版本不变；预览的 risks 会先说明"确认不会产生变更"（原文：`任务已是完成状态，确认不会产生变更` / `任务已是待办状态，确认不会产生变更`，`TaskWriteTools.kt:145-146`）。

## 五、成功回执与错误码

**回执** `WriteReceipt`（`data/RepositoryContract.kt:28`）：

| 字段 | 含义 |
|---|---|
| `id` | 任务 id（create 时即新任务 id） |
| `version` | 写入后的最新版本 |
| `changed` | 本次是否真的变更（false = no-op 完成/恢复） |
| `replayed` | true = 该 `requestId` 之前已生效过，返回的是**当时的原回执**，未二次写入 |

**错误码**（`TaskWriteError` → wire 稳定字符串，映射在 `TaskWriteWire.wireError`，`TaskWriteWire.kt:98-104`）：

| wire 码 | 触发场景 | 阶段 |
|---|---|---|
| `task_not_found` | update/complete 的任务不存在；确认前任务被删 | 预览或确认 |
| `version_conflict` | 调用方 `expectedVersion` 已过期（预览当场拒，不签发 token）；或确认时任务已被他人改过（不覆盖） | 预览或确认 |
| `token_expired` | 确认凭证超过 5 分钟 | 确认 |
| `token_invalid` | 凭证无效/已使用/与操作不匹配（换任务、改指纹）/被 revoke | 确认 |
| `invalid_field` | 空标题、超 60 字、新课程不存在（预览即拒，不签发 token）；及 Repository 层同类校验 | 预览或确认 |

错误详情在 `TaskWriteFailure.detail`（中文，可直接展示）。所有错误都**不会产生半写**：拒绝发生在写库之前，或由 Repository 版本校验兜底。

## 六、确认流：preview → token → confirm

模型**永远不直接写库**。每个写操作分两步：

```
previewCreate/previewUpdate/previewComplete（模型可调用）
        │  返回 TaskWritePreviewResult：
        │  ├─ Rejected(failure)  —— 预览阶段就拦下（缺参校验/版本过期/任务不存在），无 token
        │  └─ Ready(preview)     —— 含 token；给模型只能传 preview.toModelView()
        ▼
confirm(token, binding?)（仅确认 UI 点击回调调用）
        │  校验：token 存在 → 未过期 → 绑定匹配 → 原子取出（并发/重复只有一个成功）
        │  执行：requestId = "agent-write:" + token → Repository 写库
        ▼
TaskWriteResult：Success(WriteReceipt) | Failure(TaskWriteFailure)
```

**凭证（token）属性**：

| 属性 | 值 | 出处 |
|---|---|---|
| 有效期 | 5 分钟（过期即 `token_expired`，凭证同时作废） | `TaskWriteTools.kt:351` |
| 使用次数 | 一次——原子取出后同 token 再来一律 `token_invalid` | `TaskWriteToolsTest`：`token is single use` |
| 绑定 | 工具 + 任务 id + `expectedVersion` + 变更指纹（SHA-256）——拿 A 任务的凭证写 B、或换了拟变更内容，都是 `token_invalid` | `TaskWriteContract.kt:52-57` |
| 存储 | 只在内存，≤64 条，超限淘汰最旧；不落盘不入库 | `TaskWriteTools.kt:352` |
| 可撤销 | `revoke(token)` / `revokeAll()`，见 §八 | `TaskWriteTools.kt:219-228` |

**绑定不符不消耗凭证**：回传了错误的 `binding` 得到 `token_invalid` 后，凭证仍在——用正确绑定重试同一 token 仍能完成（测试 `same token cannot be used against another task`）。UI 据此可以放心做"绑定校验失败 → 提示 → 重试"。

**幂等兜底**：`requestId = "agent-write:" + token` 进入 Repository 的写请求去重表。即使凭证层出意外（如进程重启后同 token 重复提交），同 requestId 的重放返回原回执（`replayed=true`）而非二次写入；同 requestId 配不同指纹则直接 `REQUEST_ID_REUSED`→`token_invalid`（`CourseKeeperRepository.kt:175-178`）。

**风险文案（previewUpdate 原文，`TaskWriteTools.kt:100-115`）**——调度层不要自己编提示，直接透传 `risks`：

| 场景 | 文案 |
|---|---|
| 清空截止（旧有 → null） | 将清空截止时间：该任务不再产生到点提醒，已登记的提醒将取消 |
| 新增截止（null → 有） | 将新增截止时间（+ 槽位提示） |
| 改期 | 截止时间变更后，提醒将按新时间重排（+ 槽位提示） |
| 槽位提示三档 | 截止时间已过，不会产生到点提醒 ／ 截止不足 1 小时：两个提醒槽位均已过去，不会到点提醒 ／ 截止不足 24 小时：只有 1 小时槽位会提醒（`TaskWriteTools.kt:285-291`） |
| 解除课程关联 | 将解除课程关联（任务本身保留） |
| 新关联 / 换关联 | 将关联课程「X」／ 课程关联将更换为「X」 |
| 内容一致 | 内容与当前一致；确认仍会生成新版本（version+1） |

**`after=null` 语义**：`TaskWriteChange` 中 `after==null` 表示**该字段将被清空**（只出现在 update 真实清空时；`before==null` 只出现在 create）。A 的确认框应把 `after=null` 的行醒目显示——这是比风险文案更机械的信号。

## 七、接线红线（违反第①②条按 P0 处理）

1. **模型工具只注册 `preview*`；`confirm` 不得注册为模型工具**。confirm 接收裸 token——模型一旦能调它，就能自己确认自己的预览，"用户确认"形同虚设。给模型的预览数据只能是 `preview.toModelView()` 的结果（`TaskWriteModelView`，仅 tool/target/changes/risks 四字段，无 token/有效期/绑定，`TaskWriteContract.kt:91-104`）。
2. **不得把 `TaskWritePreview`（更别提 `TaskWritePreviewResult.Ready`）原样序列化、写日志或透传给模型**——data class 的 `toString()` 会带出 token。包内当前无任何 Log/println/@Serializable（质检核实）；泄漏点只会出现在接线层。
3. **`TaskWriteTools` 必须应用级单例——已由 E 的 `CourseKeeperData.taskWriteTools`（`by lazy`）持有**（A01 W1 落地）。接线直接传该属性；**禁止在 Composable / runtime factory 里另建** `TaskWriteTools`。凭证只存实例内存：旋转重建/每页新建实例 → 屏上凭证全失效，confirm 恒 `token_invalid`。
4. **解码层必须强制 `required=true` 的"缺参 ≠ null"**：缺参报参数错误，不得静默映射为 null——否则等于替用户清空字段。即便解码层失守，仍有 `after=null` + 风险文案 + 确认框三道兜底，不会**静默**落库，但红线本身不能省。
5. **`expectedVersion` 的来源**：只接 B 的只读查询返回的 `id`+`version`（见 §一前提，Q-6）。调度层不得自行记忆/猜测版本。

## 八、凭证生命周期与 R08 闸门

| 事件 | 行为 |
|---|---|
| 关闭 AI / 切换会话（R08/R11） | 经 `TaskWriteConfirmationPort.invalidateAll(当前三要素)`：更新闸门三要素并 `tools.revokeAll()`，作废全部在途预览 |
| 撤销单张预览 | `revoke(token): Boolean`——true=撤到；false=已使用/已过期/不存在（三种情况后续 confirm 都是 `token_invalid`，调用方无需区分） |
| 进程死亡 | 等价 `revokeAll()`：凭证不落盘，重启后 confirm 一律 `token_invalid`，模型需重新预览（无数据风险，只是交互重来） |
| 预览后任务被外部改动/删除 | 无需撤销：confirm 时由版本校验（`version_conflict`）/存在性检查（`task_not_found`）兜底，已测 |

`revoke`/`revokeAll` 与预览/确认共用同一把锁，无"先检查后行动"窗口（质检核实）。

### R08 闸门（A01 W1 落地的确认入口）

`TaskWriteConfirmationPort`（`ai/AiUiContract.kt`）三个方法：

- `confirm(handle)`：handle 的 `sessionId`/`configRevision` 与闸门当前三要素不一致、或闸门关闭 → `AbortedBeforeCommit`（不写库）；
- `revoke(handle)`：撤单张在途预览；
- `invalidateAll(newEnabled, newSessionId, newConfigRevision)`：更新三要素并 `tools.revokeAll()`。

`GatedTaskWriteConfirmationPort`（`ai/GatedTaskWriteConfirmationPort.kt`）实现要点：

- `commitMutex` 线性化"确认 vs 关闭/切会话"——先取锁且校验通过的确认允许完成，后到的 `invalidateAll` 等这笔提交结束；
- 三要素校验通过后的写库包在 `NonCancellable` 里，宿主取消不会留下半写；
- 只把 `TaskWriteResult` 映射成 UI 结果，不透传存储异常。

`AiWriteGateSeed(enabled, sessionId, configRevision)`（`ai/AiWriteGateSeed.kt`）是闸门初始状态：

- `enabled` 的**存储**归 E 的 `AiConfigPort`，A 的配置页负责启用开关与连接/工具能力验证；
- `sessionId` 由 C 的 session 每次新会话/取消时变化，并调用 `invalidateAll`；
- `configRevision` 与 `AiConfigSnapshot.revision` 同源。

**真实接线（需要运行期作废，如 C 的 session）**：

```kotlin
val gate = CourseKeeperData.taskWriteTools.gated(seed)   // seed = AiWriteGateSeed(...)
// session 持有 gate；切会话/取消时调 gate.invalidateAll(enabled, newSessionId, revision)
val runtime = AiFeatureRuntime.fromPorts(
    configPort = ..., credentialPort = ..., probePort = ...,
    sessionPort = session,
    confirmationPort = gate,        // 同一实例：session 与 runtime 共享
)
```

`AiFeatureRuntime.fromWriteTools(tools, ...)` 是便捷入口（内部自建闸门，外部拿不到实例），**仅限"无运行期作废需求"的接线**。

`AiFeatureHost.close()`：用**当前 session 三要素**调 `invalidateAll`——只吊销在途凭证、**不重置闸门三要素**（否则共享 gate 会被宿主关闭永久关死）；清理异常不崩应用（凭证 5 分钟自然过期），已提交回执不受影响。

## 九、已知限制与边界

| # | 限制 | 说明 |
|---|---|---|
| 1 | update 是全量替换，不是 patch | patch 语义明确留 A04 再议；本轮红线④就是它的代价 |
| 2 | 凭证有效期按系统时区墙钟计时 | issue/consume 都用设备当前时区换算 epoch；预览后设备改时区会平移过期点（最多数小时），后果限于"提前/推迟过期" |
| 3 | 凭证 ≤64 条，超限淘汰最旧 | 淘汰是静默的——被淘汰的屏上预览 confirm 时得 `token_invalid`；正常交互（一次预览一次确认）远达不到 |
| 4 | title 上限 60 字存在双出处 | 工具侧用 `TaskWriteWire.TITLE_MAX_LENGTH`，Repository 与学校解析器仍各自硬编码 60；若漂移，预览放行、确认被 `invalid_field` 拒（不会错落库，质检 R-2） |
| 5 | `dueAt` wire 格式无秒位 | 带非零秒的既有 dueAt 按 wire 格式回传会被判为"变更"——预览会如实列出该项，不会静默写错；A04 解析层应截断秒（质检 R-3） |
| 6 | `Ready.toString()` 会展开 token | 无机械防护（质检 R-4）；红线②是唯一防线，接线层做日志时自查 |
| 7 | delete 工具不做 | 墓碑语义另议，勿在 A03 范围内自造 |
| 8 | 并发压测未做 | 凭证层 synchronized + 原子取出，质检核过锁面（5 个访问点同锁、无跨挂起点持锁）；但多线程压测未跑 |
| 9 | `before==null` 只在 create 出现 | update 从无值到有值产出占位文本（"截止待定"/"未关联"），不是 null（质检 R-1；`TaskWriteChange` KDoc 已同步） |

## 十、读者自测（读完后应能不看源码回答）

1. **update_task 漏传 dueAt 会发生什么？**——正确接线下根本到不了工具：解码层对 `required=true` 的缺参报错（缺参≠null）。若解码层失守，dueAt 被按 null 处理 = 清空截止，任务不再产生到点提醒、已登记提醒取消；预览 risks 会写明"将清空截止时间…"，changes 里该项 `after=null`，确认框须醒目提示。
2. **token 过期后 confirm 返回什么？**——`Failure(token_expired)`，detail 为"确认凭证已过期（5 分钟），请重新预览"；该凭证同时作废，仓库不会有任何写入。用户重新触发预览即可。
3. **为什么 confirm 不能注册为模型工具？**——confirm 接收裸 token 且唯一作用就是落库。注册给模型 = 模型可以自行确认它自己发起的预览，绕过用户确认（模型视图已剔除 token，正常流模型手里根本没有 token；把 confirm 开给模型等于亲手递上绕过通道）。红线①按 P0 处理。

## 十一、事实来源表

| 事实 | 出处 |
|---|---|
| 工具 wire 名与枚举 | `agent/TaskWriteWire.kt:92-95`（`TOOLS`/`spec`）；`TaskWriteContract.kt:18-22`（`TaskWriteTool`） |
| create 参数（required/nullable） | `TaskWriteWire.kt:54-62`；测试 `wire parameters match TaskDraft and preview signatures` |
| update 参数（required=true + nullable 独立维度） | `TaskWriteWire.kt:69-80`；同上测试 |
| complete 参数 | `TaskWriteWire.kt:82-88`；同上测试 |
| `TaskType` 允许值 | `data/model/Records.kt:14`；`TaskWriteWire.kt:27`（取自枚举）；测试 `wire error codes and task type values are enum backed` |
| `REQUIRES_CONFIRMATION=true` | `TaskWriteWire.kt:18` |
| dueAt 格式 | `TaskWriteWire.kt:21` |
| 错误码→wire 映射 | `TaskWriteWire.kt:98-104`；测试 `wire error codes ...`（全枚举互异） |
| TTL 5 分钟 | `TaskWriteTools.kt:351`（`5L*60*1000`）；测试 `token expires after five minutes` |
| ≤64 条/内存/淘汰 | `TaskWriteTools.kt:352`；测试 `revokeAll invalidates every pending confirmation`（作废后新预览照常） |
| requestId=`agent-write:`+token、重放返回原回执 | `TaskWriteTools.kt:353,206`；`data/CourseKeeperRepository.kt:175-181`；测试 `repeating the same confirmation never writes twice` |
| 绑定四元组、不符不消耗凭证 | `TaskWriteContract` 的 `TaskWriteBinding`；测试 `same token cannot be used against another task` / `... different change fingerprint` |
| 模型视图四字段、toModelView | `TaskWriteContract` 的 `TaskWriteModelView` / `TaskWritePreview.toModelView()`；测试 `model view strips token expiry and binding` |
| confirm 仅确认 UI 调用（红线） | `TaskWriteContract` 的 `TaskWriteModelView` KDoc「接线红线」与 `TaskWriteTools` 类 KDoc；质检 Q-1（`2026-11-25-A03写入工具/进度.md` §七之二） |
| 应用级单例（已由 E 持有） | `data/CourseKeeperData.kt:20`：`val taskWriteTools: TaskWriteTools by lazy { TaskWriteTools(RepositoryTaskWriteGateway(repository)) }`；`TaskWriteTools` 类 KDoc 的单实例要求不变；测试 `AiWriteToolsSingletonTest`（进程单例 + 凭证跨重建） |
| 缺参≠null（解码层红线） | `TaskWriteWire.kt:12` 与对象 KDoc；`2026-11-25-A03接线前置/进度.md` §九"给 C 的集成红线" |
| 全量替换语义+风险文案原文 | `TaskWriteTools.kt:100-115`；测试 `clearing the due date ...` / `detaching the course ...` |
| 槽位提示三档 | `TaskWriteTools.kt:285-291`（调 `reminder/ReminderContract.kt:14` `reminderSlots`） |
| `after=null`/`before=null` 语义 | `TaskWriteContract` 的 `TaskWriteChange` KDoc；测试 `clearing/detaching ... emits a null after`；R-1 见 `2026-11-25-A03接线前置/进度.md` §九 |
| revoke/revokeAll 语义与触发 | `TaskWriteTools.kt:219-228`；测试 `revoke ...` / `revokeAll ...`；R08/R11 |
| R08 闸门契约 | `ai/AiUiContract.kt` 的 `TaskWriteConfirmationPort`（`confirm/revoke/invalidateAll`）与 `TaskConfirmOutcome` |
| 闸门实现（线性化 / NonCancellable） | `ai/GatedTaskWriteConfirmationPort.kt`：`commitMutex` 线性化、三要素校验、写库包 `NonCancellable` |
| 闸门播种与共享构造 | `ai/AiWriteGateSeed.kt`：`AiWriteGateSeed` / `AiWriteGateSeedProvider` / `ClosedAiWriteGateSeed` / `TaskWriteTools.gated(seed)` |
| runtime 装配与 close 语义 | `ai/AiFeatureHost.kt`：`AiFeatureRuntime.fromPorts`（public 共享 gate）、`fromWriteTools`（便捷入口）、`AiFeatureHost.close()`（按当前三要素 invalidate、不重置闸门、异常不崩）；测试 `AiFeatureHostTest`（close 不重置共享闸门、重建后仍可确认） |
| source=AGENT、SyncMerge 不碰 | `agent/RepositoryTaskWriteGateway.kt:24`；`data/model/Records.kt:13`；测试 `agent created tasks are stored with source AGENT`；SyncMerge 核实见 `2026-11-25-A03接线前置/进度.md` §九之二 |
| completedAt 走 Repository 时钟（v1.1） | `data/CourseKeeperRepository.kt:56`（setTaskCompleted）；`docs/任务字段与通知规则-v1.0.md`（标题 v1.1）；测试 `complete writes clock instant and restore clears it` |
| 32 项测试=行为规格 | `app/src/test/java/com/coursekeeper/agent/TaskWriteToolsTest.kt`（`@Test` 计 32，`git log -1 7d2d359` 为来源提交） |
| 双出处 60 字 / 无秒位 / Ready.toString | 质检 R-2/R-3/R-4：`2026-11-25-A03接线前置/进度.md` §九之二 |

> 维护约定：`agent/` 写工具与 `ai/` 闸门行为变化时，先改 `TaskWriteWire`/实现与测试，再回本文更新对应行；本文事实以 `9cfe4e9`（A01 W1 合入后）为基准；易漂移处优先按符号名引用。
