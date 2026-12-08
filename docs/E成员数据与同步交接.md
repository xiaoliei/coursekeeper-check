# E 成员：本地数据与同步交接

更新日期为 2026-12-08。代码基线为 `main 579ebed`。本轮依据六人分工、A01 BYOK 契约及同步课禁删定稿方案，交付 E 的配置/凭据存储、数据层禁删保护、应用级写工具和回归测试。旧修复记录按原版本保留。

## 2026-12-08：BYOK 与同步课禁删

- 学校同步课程禁止通过 `deleteCourse` 删除，返回 `COURSE_DELETE_FORBIDDEN`；手工课程正常删除，历史课程墓碑继续有效。课程页错误映射已兼容，隐藏按钮仍由 B 接入。
- `CourseKeeperData.aiCredentials` 提供真实配置与密钥接口，支持默认仅本次运行保存、Keystore 加密、清除、解密失败恢复和地址/版本绑定；`taskWriteTools` 提供真实应用级单例，两者均惰性初始化。
- E 同意 A01 的本人契约与阶段 A 先做数据层禁删的安排。完整停课表及 v5→v6 迁移仍按计划放在 BYOK 验收后。
- 代码分段提交为 `0f8d5fd`、`65cf004`、`b020eb0`。debug/release 各 **579 项单测通过**；应用与设备测试 APK 构建成功，本地 release 为未签名验证包。新增 20 项 JVM 回归和 2 项尚未执行的 Keystore 设备用例；182 个源码、schema 与构建文件已和构建副本核对一致。
- 接入方法、密钥清除恢复说明、测试范围及待设备验证项见 [E BYOK 交接](E-BYOK凭据与接入说明.md)。

## 开发范围

E 提供 Room 实体、DAO、Repository、DataStore 设置、数据库迁移、SyncCoordinator、本人测试及接口说明。B 继续负责 CourseService、周次和冲突校验；C 负责官方登录、会话及学校解析；D 负责 TaskService、业务校验、任务页面及提醒；A 负责 HomeGateway 接入与状态展示；F 负责统计及交叉验收。

当前 A 首页、B 课程服务、D 任务页与通知、F 看板共用 E 的 Room 快照。C 的汕头大学适配器已接入课表和作业同步。

基础版已验收，本轮进入 A01/A02 的 E 侧交付；Keystore/配置接口已实现，真实模型链路由 A/C/F 接入，R10 设备与联调验收单独记录。A00 所需版本、requestId 和事务能力继续复用。

## 统一入口

```kotlin
val data = CourseKeeperData.get(applicationContext)
val repository = data.repository
val settings = data.settings
// B/D 业务服务在校验后调用 repository；页面经业务服务消费数据。
repository.snapshots.collect { snapshot -> /* 更新共享业务状态 */ }

// C 持有应用级 SchoolAdapter 单例；同一实例交给全应用共用的协调器。
val sync = data.syncCoordinator(schoolAdapter)
sync.state.collect { summary -> /* A 显示非阻断状态 */ }
sync.onForeground()              // 缓存展示后调用；延迟 400 ms 检测会话
sync.synchronize(force = true)    // A 的下拉刷新回调
```

`CourseKeeperData.get` 提供统一的数据入口。页面先读 SQLite，再由 A/C 调用协调器。网络请求在数据库事务外执行。调用方提供协程作用域并处理取消。两次刷新重叠时，应用级协调器返回 `InProgress`。

## 表结构与存储约定

| 表 | 内容与约束 |
|---|---|
| semesters / periods | 学期和节次配置；起始日可空，E 不猜日期；节次随学期级版本一起提交 |
| courses / schedules | 课程与排课分开；排课存 weeks 位图、规范 weeksText、可空条目 teacher；删课级联删排课，课程版本覆盖整个排课集合 |
| tasks | UUID 主键；五类枚举、可空 dueAt/completedAt、courseId、source、externalId、version、manualDirty；v4 新增可空 schoolSubmission、sourceCourseId、sourceCourseName |
| school_course_cache | v5 新增；学校 ID + 作业系统来源课程 ID 联合主键，保存成功同步发现过的课程编号 |
| sync_records | 课表、作业各一条；学校、状态、尝试/成功时间、错误码和合并计数 |
| tombstones | `(module, source, externalId)`；物理删除同步任务后阻止重建；课程同样保护 |
| write_requests | requestId 唯一；操作参数摘要与已提交回执，随业务写入一起提交 |
| data_revision | 统一变更通知；每次提交后发出完整、一致的 DataSnapshot |

课程/任务各自有 `(source, externalId)` 唯一索引。手动任务 externalId 为空，允许多条同标题任务。任务不对课程建级联外键：删除课程时保留任务及原 courseId；B/D 根据找不到课程显示“课程已删除”。

v3 的 `ScheduleDraft` / `ScheduleRecord` 使用 `weeks: Long`、`weeksText: String`、`teacher: String?`。第 n 周使用 bit(n-1)，支持 1—64 周；第 64 周是 Long 的符号位，负数不能直接视为非法。`ScheduleWeeks.format()` 输出规范文本，例如 7424 对应 `9,11-13`。条目 teacher 为空时由 B 的读侧使用课程默认教师。

新写入要求周次非空、文本与位图一致，已关联学期时不得超出其 weekCount；学期 weekCount 可为 1—64，不新增未经确认的默认值。B/C 负责输入文本解析和字段级容错，E 只接收已结构化数据并作持久化边界校验。保留旧区间参数的转换构造器供现有调用兼容；旧字段及单双周枚举不再存入排课表。

```kotlin
val weeks = (1L shl 8) or (1L shl 10) or (1L shl 11) or (1L shl 12)
val entry = ScheduleDraft(dayOfWeek = 2, startPeriod = 1, endPeriod = 2,
    weeks = weeks, teacher = "条目教师") // weeksText 默认由位图生成：9,11-13
```

任务的日期按 D v1.0 保存本地 `LocalDateTime`，完成使用设备本地时钟；同步尝试和成功时间使用 `Instant`。任务状态、逾期、今日/本周、压力和统计均由 B/D/F 的业务代码计算，数据库不保存派生状态。

DataStore 只保存选中学校、引导完成标记；`completeOnboarding()` 可用于跳过登录后记住选择。学期/节次需事务和版本管理，存 Room。学校密码、Cookie、验证码和 API Key 均不进入这些表或设置。

## Repository 读写接口

读接口：`snapshot()`、`snapshots`、`getTask(id)`、`getCourse(id)`。Snapshot 包含学期、节次、课程、排课、任务及同步记录。任务按 dueAt 升序、空值最前返回；D 在统一业务查询中执行类型/课程/状态/日期筛选。相同数据不会重复发出业务快照。

| 操作 | 参数与返回 |
|---|---|
| createTask | TaskDraft、source（MANUAL/AGENT，默认 MANUAL）、可选 requestId |
| updateTask | id、expectedVersion、完整 TaskDraft、可选 requestId；可显式清空截止/课程 |
| setTaskCompleted | id、completed、expectedVersion、可选 requestId |
| deleteTask | id、expectedVersion、可选 requestId |
| createCourse / updateCourse / deleteCourse | CourseDraft（含完整排课集合）；更新/删除必带 expectedVersion；可选 requestId；deleteCourse 仅允许 MANUAL，其他来源返回 COURSE_DELETE_FORBIDDEN |
| saveSemester | SemesterRecord、完整节次集合、expectedVersion（新建为 null） |

操作返回 `WriteReceipt(id, version, changed, replayed)`。新增版本 1，成功编辑/状态变化递增；完成切换到同一状态返回 `changed=false`，保持版本与完成时间。删除回执版本为旧版本 +1。新建关联需课程存在；已有课程删除后的原关联允许保留。

版本由 Repository 作为业务持久化边界统一递增，调用方不得自行增加或直接调用 DAO。事务内检查当前版本，旧版本返回 `VERSION_CONFLICT`，禁止静默覆盖。B/D 服务提交用户实际看见的 expectedVersion，不能为了避开冲突而先读最新版本代替它。同步使用网络请求前的基线版本，不能在网络返回后临时取最新版本覆盖。

相同 requestId 和相同参数返回原回执、不再次写入；同 ID 换参数返回 `REQUEST_ID_REUSED`。校验失败不会占用 requestId。回执持久化，可在进程重启后重放，重放不会复活已删除任务。D 的提醒应只由 `changed && !replayed` 的提交结果或记录版本变化驱动；重放不得再创建提醒。

任务基本校验与错误码遵守 D v1.0：`TASK_NOT_FOUND`、`EMPTY_TITLE`、`TITLE_TOO_LONG`、`VERSION_CONFLICT`、`COURSE_NOT_FOUND`，通过 `DataException.code` 和人话 `message` 返回。数据格式/非法来源使用 `INVALID_RECORD`；请求 ID 误用为 `REQUEST_ID_REUSED`。提醒创建/取消及权限申请仍归 D；E 不申请通知权限。

## C 的同步输入与合并规则

`SchoolAdapter` 提供 `schoolId`、`checkSession()`、`fetchCourses()`、`fetchTasks()`。会话返回 VALID/EXPIRED/OFFLINE。模块返回 `ModuleResult.Success(records, completeSnapshot, sourceCourseIds)` 或 `Failure(reason, retryable)`。`completeSnapshot` 默认 `false`，用于明确授权课表镜像清理。同步记录的异常信息使用枚举错误码。

`ImportedCourse(externalId, CourseDraft)` 要求稳定外部 ID。`ImportedTask(externalId?, TaskDraft, courseExternalId?, sourceCourseId?, sourceCourseName?, schoolSubmission?, fieldsComplete=true)` 由 C 填已验证的作业稳定 ID；课程关联使用外部课程 ID，由 E 解析到本地 ID，未知关联可空。不接受 C 猜测的本地 UUID。

C 的首校适配器取 MYSTU 作业链接 `view.php?id=` 的编号作为 externalId。缺少稳定 ID 的任务暂缓入库并计入 `missingIdentity`。MYSTU 与教务使用不同的课程编号，来源数字 ID 不直接当作教务编号。`CourseLinker` 先使用显式教务编号，否则尝试按来源课程名规范化后唯一匹配；名称无匹配或有歧义时，新任务未关联，旧任务保留原关联。`sourceCourseId` / `sourceCourseName` 同时落库。C 已在 12 月 3 日修复“软件工程 下”和“（双语）软件工程”的裁剪误绑构造，现有映射回归纳入本轮测试。截止时间待定的任务可正常保存。

来源课程编号和名称的 `null` 表示本次来源未提供，不要求清空。已有任务分别保留自身旧值，非空新值正常更新，完整输入和补全输入都遵守此规则。新任务缺失的来源信息仍为空；完整输入的截止时间、提交状态继续按原规则更新。

`schoolSubmission` 原样保存 C 返回的 `SUBMITTED / NOT_SUBMITTED / DRAFT / REOPENED / UNKNOWN` 或空值。只有严格等于 `SUBMITTED` 时，才给未手动修改、未完成的同步任务填入本次同步时刻的 `completedAt`，不置位 `manualDirty`。完成时间使用 Repository 的本地时区，与手动完成一致。新记录初始版本为 1；已有记录的学校字段变化与自动完成同次合并只递增一次版本。

C 新增的 `fieldsComplete=false` 用于课程页发现及详情补全。已有未保护任务保留原标题、类型与已有关联，只补来源提供的非空截止、提交状态、来源课程信息；缺少关联时才尝试补关联，不用页面缺失字段清空旧值。显式 `SUBMITTED` 仍按同一规则自动完成。新任务仍走正常字段校验和插入。完整字段分支与补全分支均允许保留已删除课程的旧关联。

合并规则：

1. 每个模块独立事务；课程先提交，任务再解析关联。一模块失败不回滚另一模块成功结果。
2. 同来源同稳定 ID 更新已有记录；相同内容不改版本、不重建排课；完全相同的重复行折叠，同 ID 不同内容拒绝整个模块并回滚。v3 差异比对和条目 ID 覆盖 weeks、weeksText、teacher 以及原有星期/节次/地点；仅周次或教师不同的条目不会撞 ID。
3. manualDirty 或 completedAt 非空的任务整条受到保护，包括学校来源字段；手动编辑/完成/撤销后置位任务级 manualDirty，不做字段级追踪。来源字段表示最后接受的快照，不是学校实时状态。学校改为 `REOPENED` 不回退已完成任务；用户恢复待办后不再自动完成。手动修改过的课程也保护。
4. 用户删除同步任务的同一事务写墓碑；同步课程禁止新增用户删除，历史课程墓碑仍保留。后续拉取命中墓碑跳过，不复活；任务保留历史删课前的 courseId，同步更新时按“沿用原关联”校验，不要求该课程仍存在。新任务不会继承别人的失效关联。
5. 课表清理只接受非空、已明确标为完整、且属于同一 `semesterId` 的结果。清理限于该范围内缺席的未手动修改同步课程，`null` 仅匹配未绑定学期的课程。手动课程和关联任务保留。学校撤课不写墓碑，重新排课时可再次导入。清理也检查请求前的基线，避免迟到结果删除后来同步的课程。
6. 单模块中任意非法行/版本冲突会回滚该模块全部写入，不发布半份业务结果，保留原最后成功时间。

学校撤课的镜像清理与用户删除不同：镜像清理不写墓碑。清理时任务先保留原关联；随后完整任务输入若明确指向已经不存在的课程外部编号，会将关联置空并继续更新任务。无显式编号的名称匹配、补全型输入则继续保留原关联。这是现有行为，本轮没有改变撤课口径。

首校适配器将空课表、跳过条目或带解析警告的课表报告为 `PARSE_ERROR`，保留旧课表，作业模块仍独立运行。若学校以后能明确识别“确实无课”，需单独约定如何表示。合并层收到空列表时始终保留现有课程。

课程合并在事务内一次读取课程和排课并按课程分组。整组更新复用未变排课的原 ID，包括从 v2 迁移来的 ID。

首期仅支持一所学校的本地数据集。已有同步记录与新适配器 schoolId 不同会返回 `SchoolMismatch`，不混写也不清库；多学校切换/账号数据隔离需 C/E 后续约定数据分区，不能只换 SettingsStore 的学校标记继续合并。

## 节流、重试与状态

自动同步每次都检查会话。模块状态为 `IDLE` 且最后一次成功不足 30 分钟时跳过数据拉取，恰好 30 分钟可重新同步。强制刷新绕过节流。若上一次刷新失败，即使仍有最近成功时间，也会重试该模块。数据拉取成功后才清除模块失败状态。

每次检查/拉取默认超时 30 秒。拉取的临时网络、超时或明确可重试远端错误，在初次之外最多重试 2 次，间隔 500/1000 ms；解析、数据、登录过期和版本冲突不自动重试。重试只发生在失败模块，不重复已成功模块。协程取消向上传播，并将尚在 SYNCING 的记录收敛为 ERROR/INTERRUPTED。

`inserted/updated/protectedCount/missingIdentity` 表示该模块最近一次尝试的结果。进入 SYNCING、会话检查失败或模块失败时四项归零；取消正在读取的模块也保留零计数，避免把上次成功的数量显示为本次结果。业务数据和 `lastSuccessAt` 保留。被节流跳过的模块不重写记录，仍对应它自己的上次尝试。意外落库异常记录模块、异常类型和源码位置，不记录异常正文、SQL 或任务内容。

正式数据层命名为 `IDLE / SYNCING / OFFLINE / EXPIRED / PARTIAL / ERROR`（与 F 草案枚举语义一致）；这是 E 的交付契约，不修改 F 未生效的统计公式。模块记录只用 IDLE/SYNCING/OFFLINE/EXPIRED/ERROR；PARTIAL 由整体汇总派生。IDLE 的 lastSuccessAt 为空表示尚未成功同步，不得显示“同步成功”。

`SyncSummary.modules` 始终包含课表/作业两项及各自 lastSuccessAt。一个成功一个失败显示 PARTIAL；两者离线显示 OFFLINE；会话失效同时标 EXPIRED。断网、过期、部分成功时 Repository 手动操作完全可用。A 的旧演示 `home.SyncStatus.Ready` 不等于此正式枚举，A 接入时需映射并扩充同步中/错误展示。F 直接消费 E 提供的最后成功时间，不在统计层重算。

## 迁移、备份与后续阶段

当前 Room 版本为 5，schema 1/2/3/4/5 随源码提交。`MIGRATION_4_5` 仅新增课程发现缓存表，保留原表，不从缺少学校归属的旧任务推断缓存。`MIGRATION_1_2` 增加墓碑与 requestId 回执表；`MIGRATION_2_3` 将旧区间及单双周准确转换为位图，生成规范文本，条目 teacher 置空以沿用课程默认教师；`MIGRATION_3_4` 仅向 tasks 增加三个可空 TEXT 列，旧记录置空，不猜测学校状态或补写完成时间。保留课程/任务/排课 ID、版本、完成时间、关联、墓碑、请求回执和同步时间，不使用破坏性 fallback。v1 是 E 定义的初始 schema 基线，原 A 内存演示没有已发布的 Room v1 数据库。

旧的单双周与区间交集为空时，迁移保留原排课及空位图，不虚构上课周；新建排课拒绝空周次。旧区间超出 1—64 周或枚举损坏时中止迁移、回滚并保留原库，不截断数据。旧库须核对修复后重新升级。

业务备份须在数据库关闭或取得一致 SQLite 快照后复制，不能单拷贝仍有未合并 WAL 的主文件。恢复测试核对课程任务与回执/墓碑；BYOK 配置和凭据独立存放在 `noBackupFilesDir/byok`，排除在业务备份之外。当前应用沿用原 `allowBackup=false`，没有增加系统云备份或用户导出 UI。

后续 A02/A03/A04 联调：A 接入本轮真实配置接口，F 验证请求端地址绑定和路由，C/D 接入取消/确认及应用级写工具。E 的本地实现与回归结果见本轮交接；R01—R12 的 Agent 整体验收待真实链路接通后执行。

跨学期同编号课程仍依赖 C 提供可靠的学期标识。首校当前返回的课表没有可确认的学年学期，`termTag` 仍为空。日后启用学期前缀时，需同时迁移旧课程的身份并验证本地 `courseId`、任务关联和删除墓碑可延续。

## 当前问题处理状态（2026-12-06）

- **CD-01**：E 已按 D v1.1 实现学校已提交自动完成与落库。D 的任务筛选、提醒对账、F 的完成率继续消费同一个 `completedAt`；本轮增加解析器到 Repository 再到这些消费接口的回归。D 已提供真实作业验收，见 `evidence/d-cd01-verify/verification.md`。
- **CBE-01**：E 已保存来源课程 ID / 名称，并保护用户手动关联。C 已收紧名称裁剪并接入历史作业详情补全，D 已提供多轮设备验证。已有完成时间或 manualDirty 的任务继续整条保护，不回溯补关联。
- **CE-01**：沿用已交付的完整非空快照清理规则。空课表仍保留缓存；要支持清空真实无课学期，C 需明确提供“确实无课”的证据及目标学期范围，再扩展输入契约，不能仅凭空列表删除。
- **跨学期身份**：当前未获得可靠 `termTag`，暂不改现有 externalId。启用前须给旧身份到新身份的确定映射，在同一事务更新课程 externalId 与课程墓碑，保留课程本地 ID、排课和任务关联；映射冲突应整笔回滚。

## 2026-11-23：跨同步课程编号缓存（E 已实现）

C 的 `TaskParse.sourceCourseIds` 现通过 `ModuleResult.Success.sourceCourseIds` 传递到协调器，包含没有作业的课程块。E 将它与本次作业中的来源课程编号取并集，在作业合并的同一事务内保存到 `school_course_cache`。课程暂时消失或成功空结果都不清理缓存；解析失败、网络失败、非法行、版本冲突时不提交新编号。重复编号由联合主键去重。

C 已在 `7e88747` 通过 `repository.knownSourceCourseIds(schoolId)` 获取历史编号，与本次首页课程合并后补抓索引页。读取按学校隔离；现有 SchoolMismatch 守卫继续拒绝直接混写其他学校。该集合是历史发现记录，不代表当前学期课程名单，也不提供账号切换隔离；当前补抓受 C 的课程数量和软时间预算约束；跨账号、跨学期仍属基础版使用边界。

任务的 manualDirty、完成时间及删除墓碑仍按 v1.1 保护。缓存独立保留发现结果，即使对应任务被保护或删除，也不会覆盖或复活任务；它不参与课程页面、任务关联或统计。空编号拒绝整个作业批次，避免把异常编号用于后续请求。

E 的缓存读写与 C 的补抓已接通。C 已修复正常空页提前停止，并增加旧模块课程页兜底、详情补全及已提交状态核验；最新实现和预算见 [C 的学校适配说明](C-学校适配实现说明.md)。仅覆盖已支持的新旧作业模块，不推定测验等其他活动也能导入。真正无课清空、跨账号和跨学期身份仍是基础版边界。

## 2026-12-06：来源课程名保留修复

- 对应 [D 最终包回归 §四](evidence/d-final-regression-2026-12-06/verification.md)：4 条“高级算法原理实践”任务被无课程名的索引结果覆盖，显示变成“未关联课程”。E 已修复完整任务合并分支，来源课程编号/名称缺失时保留旧值；无需数据库迁移。
- 新增 4 项回归：真实索引样例连续同步保留名称且不增加版本；来源缺失时其他业务字段仍能更新；明确新来源正常替换且不串到新任务；后续带名称的来源可补回缺失值。修复前 3 项失败。
- 修复提交 `165aa77`：全仓 **523 项单元测试通过，失败/错误/跳过均为 0**，应用与设备测试 APK 构建成功；英文路径构建副本的 158 个源码、schema 及构建文件已与工作区核对一致，见 [验证记录](evidence/e-provenance-2026-12-06/verification.json)。本轮未运行设备测试。
- 已经被旧包清空的名称，需后续来源再次提供名称才能补回；本次不猜测补写，手动修改及已完成任务仍整条保护。
- 原锁定包 `7353a75` 不包含本修复。按 [最终候选包回归约定](D-最终候选包7场景回归清单.md)，后续由 F 重新锁包并执行门禁，D 用新候选包验证这 4 条任务的课程名在重复同步后仍保留。

## 2026-12-05：E 对 C 两项规则的确认

对应 [C 回报第七节](C-问题处理回报-2026-12-03.md) 的第 1、2 项，E 已确认同意：

1. **课程匹配采用保守规则**：只有明确、唯一对应时才自动关联；不确定时，新任务保持未关联，已有任务保留原关联。保留“下、实验、双语”等课程限定词，不为提高匹配数量而猜测；手动修改及已完成任务继续受保护。
2. **补抓时限按软预算执行**：补抓和提交状态核验各有 6 秒阶段预算，整个作业读取使用 24 秒软预算，与 E 现有 30 秒模块超时配合。预算在请求之间检查，耗尽后不再追加请求，已发出的请求可能稍晚结束；后台读取不阻塞页面操作。6 秒不是整个同步的总时限。

## 2026-12-05：同步问题修复

- **E-1**：完整任务合并传入原有 `courseId` 作为允许保留的关联。回归同时检查同步成功、旧任务标题和版本更新、新任务插入、重复同步不重复写入；另覆盖名称匹配后的删课、学校自动完成和补全型输入。
- **O-1**：同步开始或失败清空旧计数；覆盖读取失败、非法批次回滚、节流窗口内登录过期及取消，保留数据和上次成功时间。
- **O-6**：增加不包含用户内容的异常诊断；用 SQLite 触发器制造真实落库异常，检查批次回滚和日志内容。
- **O-4**：在上面的合并规则中说明学校撤课后的关联行为。O-2 的会话检查、O-3 的整批事务、O-5 的删除保护记录和 O-7 的快照读取沿用现有设计，本轮不新增回收策略或大数据量优化。
- F 提到的 v1→v5 连续升级已有 `StorageRecoveryTest` 正常旧库和空库两项：从 schema v1 创建数据库，经当前迁移链直接打开至 v5，本轮继续回归。

本轮全仓 **518 项单元测试通过，失败/错误/跳过均为 0**（比主线新增 7 项，另加强原删课回归）；应用和设备测试 APK 构建成功。验证结果与修复前复现见 [本轮测试证据](evidence/e-sync-fixes-2026-12-05/verification.json)。测试在英文路径副本执行；本轮没有运行真机测试，F 的候选包复验和最终锁包仍按原计划执行。E 已在 [统计口径勾选单](统计口径-v1.0-全组勾选单.md) 确认现行规则，其他成员状态由各自维护。

## 2026-12-02 收尾交付

恢复样例、复跑步骤及业务数据库与设置/提醒的边界见 [E-基础版数据恢复与操作说明](E-基础版数据恢复与操作说明.md)。对 D 的代码、单测与已有真机证据的交叉复核见 [E-D交叉复核记录-2026-12-02](E-D交叉复核记录-2026-12-02.md)。本轮未变更生产数据库结构或同步口径。基于 `878f070` 全量 441 项单元测试通过，应用与测试 APK 构建成功；D 复核发现一项迟到通知过期守卫问题，详见复核记录。用户已审核并要求分段上传 main；推送前同步远端并重新验证。

## 历史验证与审核

2026-11-23 基于最新主线 `5547104` 验证：全量 **365 项单元测试通过**，失败、错误、跳过均为 0；应用与设备测试 APK 构建成功。新增 `SchoolCourseCacheTest` 6 项，覆盖无作业课程发现、跨同步并集、异常批次回滚、手动保护与删除、学校隔离、关闭重开及 v4→v5 迁移。原有 v1/v2/v3 升级测试继续通过。构建副本位于 `C:\tmp\coursekeeper-e-v5-2j0tpgao`，源码及 schema 已逐文件核对一致。当前无连接设备，本轮未跑真机。用户已审核并要求上传，按数据库迁移、缓存接入与测试、交接文档分段提交；推送前同步远端并重新验证，直接上传 main。

以下为 2026-11-20 已交付版本的历史验证记录：

2026-11-20 基于拉取后的主线 `a87f992` 验证。`:app:testDebugUnitTest` 的 **326 项测试全部通过**（失败、错误、跳过均为 0）；`:app:assembleDebug` 和 `:app:assembleDebugAndroidTest` 构建成功。因工程路径含中文，在 `C:\tmp\coursekeeper-e-v4-a_hhrk1n` 的源码副本构建，已逐文件核对 app 源码与 schema 与工作区一致。

本轮新增 16 项回归：`MigrationV4Test` 2 项验证 v3 空库和有数据库升级，逐表比对原有字段并验证墓碑和请求回执；`TaskSubmissionSyncTest` 14 项验证首次导入、已有待办自动完成、本地时区、非提交状态、来源变更、明确关联、并发手动编辑、手动完成与恢复、删除、模块回滚、身份冲突、迟到结果、关闭重开、解析器到任务筛选/完成率，以及实际闹钟对账撤销。原有 v1/v2 迁移与课表安全清理测试继续通过。

本轮 CD-01 的 E 数据与合并部分已完成；CBE-01 完成来源信息存储，课程映射仍待约定。`adb devices -l` 未发现设备，真机登录与对应作业核验留待联调。本轮已获用户审核后的上传指示，按数据库迁移、同步规则和交接文档分段提交；推送前同步远端主线并重新验证，直接提交 main。

上一轮（2026-11-18，主线 `6605351`）298 项测试与双 APK 构建通过，覆盖空列表、非完整课表、跨学期范围、迟到快照、旧课清理后的任务关联，以及有旧成功时间时的失败重试。

历史验收记录见 [v3 迁移与联调验收](E-v3迁移与联调验收.md)及 [E 成员验收记录](E成员验收记录.md)。
