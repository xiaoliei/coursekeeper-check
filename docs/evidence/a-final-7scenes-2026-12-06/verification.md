# A：最终候选包 4 场景真机回归（① / ④ / ⑤ / ⑦）

- **执行人**：成员 A（`vivo V2505A`，Android 16 / API 36，本人学校账号；登录由用户本人在官方页面输入，Agent 未接触密码）
- **日期**：2026-12-06 15:24–16:18
- **被测包**：锁定提交 `7353a75` 的 F 归档 CI 原包（`coursekeeper-0.2.0-7353a75-debug.apk`，`versionName=0.2.0 / versionCode=2`，大小 `13,711,109` 字节，机内 `pm path` + `sha256sum` 实核 `a1d97335077ee9ab92be2c25e731639282985f5ca74db1f40e9c3766aff44fc4`，与 F 锁包记录一字节不差）
- **安装口径说明**：因 F 的 CI 包为 GitHub runner debug 签名，与 A 手机 11-30 本机旧包签名不同，本次首次装入 CI 包时已卸载旧包清库全新安装；随后在登录入库并完成学期设置后，使用同一份 CI 原包（`a1d97335…`）执行 `adb install -r` 完成真实覆盖安装保数据验证（见场景 ⑦）。

---

## 一、执行总览

| 场景 | 结论 | 核心数据核对（前 → 后） | 证据截图 |
| --- | --- | --- | --- |
| **① 登录与全量同步** | ✅ 通过 | 首登入库 `10 课 / 13 排课 / 14 任务（待办 9 / 已完成 5）` → 补抓软件工程历史作业 `+5` 至 `19 任务（待办 14 / 已完成 5，dupExt=0，cache=12）` → 稳态刷新 `COURSES 0/0`、`TASKS 0/0 / protected=5`；过期重登后 `IDLE` 且 `0/0`，`tombstones=0` | `01-expired-banner.png`、`02-relogin-recovered.png`、`15-partial-logout-banner.png`、`16-partial-sync-details.png` |
| **④ 课表与学期** | ✅ 通过 | `semesters 0 → 1`（`2026-09-07 / 20 周`）；第 13 周 `10 条排课`、周日 `12/6` 高亮；加手动冲突课 `ConflictTest` 后 `11 课 / 14 排课`，冲突提示 `⚠ 与「武术(2)」时间冲突：3-16 第 3-4 节`；翻至第 14 周 `12 条排课` 后横竖屏旋转状态不丢；删除临时手动课后恢复 `10 课 / 13 排课 / tombstones=0` | `03-courses-unset.png`、`04-courses-week13.png`、`05-courses-conflict.png`、`06-courses-week14.png`、`07-courses-landscape.png`、`08-courses-today-empty.png` |
| **⑤ 首页与看板一致性** | ✅ 通过 | 库内 `1 学期 / 10 课 / 13 排课 / 19 任务（待办 14 / 已完成 5）` 与四页完全一致：首页与课表均 `今日 0 课 / 本周 9 门课`、首页与看板均 `本周完成 1 / 2 项` 与 `压力指数 50 · 适中`；看板类型分布 `课程作业 1 / 实验报告 1`、截止分布 `已过截止 14 / 本周 0 / 下周 2`（含已完成）与提醒区 `9 项已逾期`（不含已完成）满足 `14 - 5 = 9` | `03-courses-unset.png`、`08-courses-today-empty.png`、`09-home-overview.png`、`10-tasks-list.png`、`11-stats-charts-top.png`、`12-stats-pressure-rules.png` |
| **⑦ 异常与恢复** | ✅ 通过 | 断网离线 `COURSES/TASKS OFFLINE` 不清库 → 联网重试恢复 `IDLE`；同包 `adb install -r` 覆盖安装（`lastUpdateTime 15:24:38 → 16:12:36`）前后 `1 学期 / 10 课 / 13 排课 / 19 任务` 摘要哈希完全一致；同步中退出登录 cleanly 中断为 `TASKS ERROR/INTERRUPTED`（不卡 `SYNCING`、计数清零），数据零丢失且退出后刷新弹出选校框无旧闭包回归 | `13-offline-banner.png`、`14-after-overwrite-install.png`、`15-partial-logout-banner.png`、`16-partial-sync-details.png` |

---

## 二、逐场景核对明细

### 场景 ①：登录与全量同步

1. **首登全量入库与历史补抓**：15:25 用户在学校官方页登录并完成首轮同步，`COURSES IDLE (inserted=10)`、`TASKS IDLE (inserted=14)`，共入库 10 门课、13 条排课、14 条任务（待办 9 / 已完成 5），`tombstones=0`。15:52 手动刷新补抓「软件工程」历史作业 5 条（`309125`、`306298`、`307468`、`307652`、`308661`），任务增至 19 条（待办 14 / 已完成 5，`dupExt=0`，`school_course_cache=12`）。
2. **稳态二次同步幂等**：15:54 再次手动刷新，`COURSES IDLE (inserted=0, updated=0)`、`TASKS IDLE (inserted=0, updated=0, protectedCount=5)`，任务摘要哈希 `07b29a8a04e31b82` 与课程摘要哈希 `6b96da02e438c92c` 均零变化。
3. **过期态 → 官方页重新登录 → 全量同步**：强制停止并仅清理 WebView `Cookies` 后冷启动（`TotalTime=200 ms`），App 实连学校会话检测返回 `EXPIRED`，首页展示非阻断横幅「登录已过期 · 现有数据已保留」（`01-expired-banner.png`），1 学期 / 10 课 / 13 排课 / 19 任务完整保留。用户点击「重新登录」在官方页完成登录后自动全量同步，`COURSES 0/0`、`TASKS 0/0 / protected=5`，横幅消失（`02-relogin-recovered.png`），摘要哈希 `032c76f12554c1a5` 零变化。
4. **部分成功不谎报成功**：在课表已完成、作业进行中时中断，首页明确展示非阻断横幅「部分数据同步未完成 · 已有数据可继续使用」（`15-partial-logout-banner.png`），「查看详情」弹窗展示「课表 · 已同步（16:17）」与「作业 · 同步失败 · 上次同步已中断」（`16-partial-sync-details.png`），且失败模块计数已按 E `c969fb3` 正确清零为 `0`。

### 场景 ④：课表与学期

1. **未设学期与设置生效**：初始未设学期时展示「待设置学期」与「设置学期起始日」引导（`03-courses-unset.png`）。设置起始日 `2026-09-07`、总周数 `20` 后立即生效，课表显示「第 13 周 · 11 月 30 日 - 12 月 6 日」「10 条排课」，周日 `12/6` 蓝底高亮（`04-courses-week13.png`）。
2. **加课与冲突提示**：手动添加 `ConflictTest`（周一第 3–4 节，1–16 周），保存不被拦截，顶部显示 `⚠ 与「武术(2)」时间冲突：3-16 第 3-4 节`，两张重叠卡片均带红点提示（`05-courses-conflict.png`），库内 `courses=11 / schedules=14`。
3. **翻周、今日高亮与旋转**：点「下周」切至第 14 周（`12 月 7 日 - 12 月 13 日`），显示 `12 条排课`（双周周三「编译原理」出现，非本周的 `12/13` 不高亮，`06-courses-week14.png`）；横屏旋转（`07-courses-landscape.png`）再旋回竖屏后仍停在第 14 周、`12 条排课`，状态不丢。删除临时测试课 `ConflictTest` 后恢复 `10 课 / 13 排课 / tombstones=0`；切「今日」视图显示 `今日 0 条 / 今天没有课程`（`08-courses-today-empty.png`）。
4. **边界说明**：跨零点停留刷新已在 B 的 2026-12-04 真机验收（`docs/B-交叉验收A-回报-2026-12-04.md`）中通过，本次白天回归未等待零点。

### 场景 ⑤：首页与看板一致性

基于同一数据库快照（`1 学期 2026-09-07/20 周`、`10 课`、`13 排课`、`19 任务：待办 14 / 已完成 5`、`tombstones=0`）逐页核对：

- **首页**（`09-home-overview.png`）：`第 13 教学周`、`今日课程 0`、`今日截止 0`、`今日已完成 5`、`1 / 2 项本周任务已完成`、`本周课程 9 门`、`压力指数 50 · 适中`。
- **课表**（`04-courses-week13.png`、`08-courses-today-empty.png`）：第 13 周 `10 条排课`（其中「操作系统原理」周二/周四 2 条，去重后恰好 9 门）、`今日 0 条`，与首页完全一致。
- **任务清单**（`10-tasks-list.png`）：`待办 14 项 · 已完成 5 项`（14 + 5 = 19），MYSTU 独有课「高级算法原理实践」4 条回退展示学校课程名。
- **数据看板**（`11-stats-charts-top.png`、`12-stats-pressure-rules.png`）：
  - `本周完成 1 / 2 项`（与首页一致）；
  - **类型分布** Canvas 横向条形图：`课程作业 1 项（50%）`、`实验报告 1 项（50%）`，底注 `本周截止任务 2 项 · 含已完成`；
  - **截止分布** Canvas 100% 堆叠条：`已过截止 14`、`本周 0`（灰点弱化、不占宽）、`下周 2`，底注 `已过截止 / 本周 / 下周合计 16 项 · 含已完成`（另 3 条为 12-31 与 01-15 远期任务，16 + 3 = 19）；
  - **压力指数**：`50 · 适中`（`本周任务较集中；存在逾期任务`，与首页一致）；
  - **提醒区双口径**：`有 9 项任务已逾期`（前 3 项 + `等 9 项`），与「已过截止 14（含 5 条已完成）」满足 `14 - 5 = 9`。
- **空状态**：实机覆盖未设学期空态（`03-courses-unset.png`）、今日无课空态（`08-courses-today-empty.png`）及截止分布零值档弱化（`11-stats-charts-top.png`）；全空库两张图表空态另由 F 模拟器证据 `docs/evidence/f-dashboard-charts/dashboard-charts-empty-api37.png` 覆盖。

### 场景 ⑦：异常与恢复

1. **断网同步失败 → 恢复网络重试**：开启飞行模式后点击「刷新」，首页弹出非阻断横幅「当前离线 · 已有数据可继续使用」与提示「课表：网络不可用；作业：网络不可用」（`13-offline-banner.png`），`COURSES`/`TASKS` 均记为 `OFFLINE`，本地 `10 课 / 13 排课 / 19 任务` 摘要哈希零变化。关闭飞行模式恢复 5G 后点击「重试同步」，两模块恢复 `IDLE`，离线横幅自动消除。
   - *无害观察记录*：复核库快照发现 `308335 第四次实践项目` 在不同同步轮次间 `schoolSubmission` 曾在 `NOT_SUBMITTED ↔ DRAFT` 切换（受详情核验轮转/预算影响），但始终 `completedAt=null`、`manualDirty=0` 保持待办，未发生误自动完成。
2. **覆盖安装保留数据**：以同一份 CI 归档原包（`a1d97335…`）执行 `adb install -r`，系统 `firstInstallTime=15:24:38` 保持不变、`lastUpdateTime` 更新为 `16:12:36`；冷启动打开首页后（`14-after-overwrite-install.png`），库内 `1 学期 / 10 课 / 13 排课 / 19 任务` 与摘要哈希（`tasksDigest=032c76f12554c1a5`、`coursesDigest=6b96da02e438c92c`）与安装前完全一致。
3. **同步中退出登录**：触发手动「刷新」进入「正在同步」态约 1.2 秒后，立即进入顶栏「学校 → 退出登录」；在途 `TASKS` 干净中止为 `ERROR / INTERRUPTED`（不残留 `SYNCING`、计数清零），1 学期 / 10 课 / 13 排课 / 19 任务完整保留（`15-partial-logout-banner.png`、`16-partial-sync-details.png`）；退出后再次点击「刷新」正确弹出「选择学校」登录框，确认此前 `AppShell` 闭包修复无回归。

---

## 三、结语与环境恢复

测试完成后已确认设备 `airplane_mode=disabled`、`accelerometer_rotation=1`，全部临时测试课已清理。本轮结论仅限 A 本人设备与账号，同步回填至 `docs/真机测试总表.md`、`docs/D-最终候选包7场景回归清单.md` 与 `docs/A-用户操作与维护说明.md`。
