# A 侧 R01 真机回归与 E 侧 Keystore 真机仪器测试验收记录（2026-12-14）

- **执行**：成员 A（刘毅，学号 2024611096）　|　**R01 复核**：待 B 复核　|　**BLK-5 归属**：E（A 真机代跑实证）
- **代码基线**：`main 353eefd`（R01 12 张截图采集于 `353eefd` debug 包；随后合入 A 侧两处小修复——`AiSettingsScreen.kt` 保存/清密钥后收起键盘且空 `Base URL` 不提前红字、`AiScreensUiTest.kt` 二次点击前补滚动——并重编跑通全套本地单测、`lintVitalRelease` 与真机 48/48 仪器测试）
- **真机设备**：vivo V2505A（序列号脱敏，Android 16 / API 36，1440×3200）
- **安全与口径说明**：
  - 本次测试全程使用纯净手动模式与**虚构测试 Key**（`sk-r01-dummy-test-1234`），未输入任何真实 API Key、真实学校账号/密码或教务 Cookie；全部 12 张截图已逐张目视核查，无敏感信息泄露。
  - 未实测项如实标注“未在本轮执行”与覆盖说明，不写“通过”。

---

## 一、真机全套仪器测试（48/48 通过，含 E 侧 Keystore / BLK-5）

### 1.1 E 侧定向 Keystore 验证（解除 BLK-5）

```text
adb shell am instrument -w -e class com.coursekeeper.data.ai.AndroidCredentialVaultTest com.coursekeeper.test/androidx.test.runner.AndroidJUnitRunner

com.coursekeeper.data.ai.AndroidCredentialVaultTest:..

Time: 0.142

OK (2 tests)
```

- **通过（2/2，0.142s）**：真实 Android 16 设备硬件 Keystore 下，AES-GCM 加密存储、读取、清除与恢复失败边界均在真机通过，**BLK-5 解除**（为 R10 补齐真机 Keystore 底层证据）。

### 1.2 全套 48 项真机仪器测试（vivo 开启「后台弹出界面」后实测）

开启 vivo「设置 → 应用管理 → 课程管家 → 权限 → 后台弹出界面」后执行全量测试：首次实测 `47/48` 通过，唯独 `AiScreensUiTest#consentGatesProbesAndBothResultsAreRequiredToEnableAi` 因关闭授权弹窗后搜狗输入法重新弹起遮挡按钮且测试漏写二次滚动而失败；随即在 `AiSettingsScreen.kt` 补齐保存/清密钥后 `focusManager.clearFocus()` 并在 `AiScreensUiTest.kt` 补齐 `scrollTo("开始连接测试")`，重跑本地 `testDebugUnitTest`、`testReleaseUnitTest`（666/666）、`lintVitalRelease` 与真机全套仪器测试全部通过：

```text
adb shell am instrument -w com.coursekeeper.test/androidx.test.runner.AndroidJUnitRunner

com.coursekeeper.CourseDeletionUiTest:.....
com.coursekeeper.HomeCourseUiTest:...
com.coursekeeper.HomeIntegrationTest:..
com.coursekeeper.HomeSummaryUiTest:......
com.coursekeeper.HomeSyncUiTest:........
com.coursekeeper.NavigationTest:............
com.coursekeeper.StatisticsChartsUiTest:......
com.coursekeeper.ai.AiScreensUiTest:....
com.coursekeeper.data.ai.AndroidCredentialVaultTest:..

Time: 77.935

OK (48 tests)
```

---

## 二、A 侧 R01 真机验收逐项结果（无 Key / 关 AI / 清 Key 退化回基础版）

| 子项 | 检查点 | 实测结果 | 证据 |
|---|---|---|---|
| **R01-1 懒加载与纯净入口** | 全新安装进入手动模式，未点 AI 前不初始化 BYOK 存储与网络对象 | **通过**：首页展示手动模式初始态，顶栏显示「AI」（关闭态）；`run-as com.coursekeeper ls -la no_backup/byok` 返回 `No such file or directory`，证实真正懒加载（0 初始化） | `01-home-manual-no-ai.png` |
| **R01-2a 初始配置页与默认开关** | 首次进入 AI 配置页：默认关闭、默认「仅本次运行保存」、未通过双测试不可开启、无演示模式横幅 | **通过**：总开关关闭且禁用；默认选中「仅本次运行保存（默认）」；生产真实装配无 Demo 横幅 | `02-ai-settings-initial.png` |
| **R01-2b 非 HTTPS 拦截** | 输入 `http://jw.stu.edu.cn` 校验是否拦截 | **通过**：页面实时红字拦截「模型接口仅允许 HTTPS」，不可保存 | `03-ai-https-reject.png` |
| **R01-2c 仅保存不联网与掩码** | 填 `https://api.deepseek.com` + `deepseek-flash` + 虚构 Key `sk-r01-dummy-test-1234` 并保存 | **通过**：仅保存配置与密钥，不自动发起网络请求；连接/工具测试保持「未测试」；页面仅显示「密钥仅在本次运行中可用」「已保存密钥：••••1234」「密钥草稿已清除」，界面 0 明文 | `04-ai-config-saved-masked.png` |
| **R01-2d 拒绝数据授权 0 请求** | 触发数据接收方与费用告知弹窗并点「暂不同意」 | **通过**：弹窗清晰披露 `目标域名：api.deepseek.com` 与 `https://api.deepseek.com/chat/completions`；点「暂不同意」直接关闭，未触发任何测试或网络请求 | `05-ai-consent-dialog.png` |
| **R01-2e 关闭态对话页占位** | 进入 AI 对话页确认关闭态体验与阻断提示 | **通过**：展示「AI 已关闭」「关闭 AI 不影响首页、课表、任务和统计四个基础页面。」及「前往配置」按钮 | `06-ai-chat-disabled.png` |
| **R01-3 基础四页与手动维护** | AI 关闭下完成学期设置、手动建课、手动建任务、勾选完成、统计看板与首页联动 | **通过**：设学期 `2026-09-07 / 20 周`（第 15 教学周），新增手工课 `Algorithm-R01`（周一 1–2 节，1–16 周，课表显示 1 条排课）；新建任务 `R01-Homework-1` 与 `R01-Lab-2` 并勾选完成 `R01-Homework-1`（`version 1→2`）；统计看板显示「压力指数 8 · 轻松 / 今日课程较多」；首页同步显示「第 15 教学周」「今日课程 1（Algorithm-R01 · 第 1-2 节）」「今日已完成 1」与待办 `R01-Lab-2` | `07-courses-manual.png`、`08-tasks-created.png`、`09-statistics-updated.png`、`10-home-after-ops.png` |
| **R01-4a 清除本机密钥与 0 残留** | 点击「清除本机密钥」，校验 UI 与私有目录无明文残留 | **通过**：界面恢复「尚未保存密钥」；`run-as com.coursekeeper grep -rn sk-r01-dummy no_backup/byok` 命中 0 条；`no_backup/byok` 仅存不含密钥的 `config.preferences_pb`（177 B） | `11-ai-key-cleared.png` |
| **R01-4b 强杀冷重启业务数据留存** | `am force-stop com.coursekeeper` 后冷启动，对比界面与 SQLite（`db+wal+shm`）及崩溃日志 | **通过**：重启后首页与强杀前完全一致；重启前后 SQLite 数据逐项一致（见下方对账）；`logcat -b crash -d` 为空（**0 条 FATAL**） | `12-home-after-restart.png` + 下方 DB 对账 |
| **补充项：教务同步与通知** | 本轮纯净手动环境未登录真实教务账号、未设截止时间触发系统通知 | **未在本轮重复执行（已有证据覆盖）**：① 真实教务三轮同步链路已于基础版 `9fc8810` 真机闭环（见 `docs/evidence/a-release-9fc8810-2026-12-07/`），将在 R06（老包升级）与 R05（同步并发）真机复验；② 提醒槽位注册与完成撤排已于 `main 2eb3067` 的 D R04 真机闭环（见 `docs/evidence/d-r04-2026-12-11/verification.md` R04-10）及单测覆盖 | 见关联证据路径 |

---

## 三、清 Key 与强杀冷重启 SQLite 对账（debug `run-as`，`db+wal+shm` 同拉）

强杀前与冷重启后两次拉库对比结果**完全一致**：

- `semesters`：1 条（`startDate=2026-09-07`，`totalWeeks=20`）
- `courses`：1 条（`name=Algorithm-R01`，`source=MANUAL`）
- `course_schedules`：1 条（周一第 1–2 节，1–16 周）
- `tasks`：2 条
  - `R01-Homework-1`：`status=COMPLETED`，`version=2`，`completedAt` 非空
  - `R01-Lab-2`：`status=PENDING`，`version=1`，`completedAt=null`
- 清除密钥后 `no_backup/byok/`：仅 `config.preferences_pb`（177 B），`grep` 搜索测试 Key 子串 `sk-r01-dummy` 命中 **0 条**
- 崩溃日志：`adb logcat -b crash -d` **0 条 FATAL / ANR**

---

## 四、真机实测顺手修复的小问题（已验证）

1. **焦点回弹与测试稳定性**：`AiSettingsScreen.kt` 点击「保存配置 / 保存密钥 / 清除本机密钥」时调用 `focusManager.clearFocus()` 收起软键盘，避免关闭授权弹窗后输入法回弹遮挡按钮；`AiScreensUiTest.kt` 二次点击「开始连接测试」前补齐 `scrollTo("开始连接测试")`。
2. **空地址红字时机（原 `02-ai-settings-initial.png` 观察项）**：`AiSettingsScreen.kt` 调整为 `Base URL` 非空时才实时展示下方格式校验红字（为空直接点击保存仍正常拦截报错）。

---

## 五、证据文件清单

- `01-home-manual-no-ai.png`：冷启动手动模式首页（AI 关闭，`no_backup/byok` 未创建）
- `02-ai-settings-initial.png`：首次进入 AI 配置页（默认关闭、默认仅本次运行保存、无 Demo 横幅）
- `03-ai-https-reject.png`：`http://jw.stu.edu.cn` 非 HTTPS 实时红字拦截
- `04-ai-config-saved-masked.png`：保存配置与虚构 Key 后（掩码 `••••1234`、草稿已清除、测试未自动发起）
- `05-ai-consent-dialog.png`：数据接收方与费用告知弹窗（展示目标域名与接口地址，点暂不同意 0 请求）
- `06-ai-chat-disabled.png`：AI 关闭态进入对话页（不阻断基础四页）
- `07-courses-manual.png`：AI 关闭态设学期与手动新增课程 `Algorithm-R01`（第 15 周 1 条排课）
- `08-tasks-created.png`：AI 关闭态手动新建两项任务 `R01-Homework-1`、`R01-Lab-2`
- `09-statistics-updated.png`：统计看板联动更新（压力指数 8 · 轻松）
- `10-home-after-ops.png`：首页联动更新（第 15 教学周、今日课程 1、今日已完成 1、待办 `R01-Lab-2`）
- `11-ai-key-cleared.png`：点击「清除本机密钥」后恢复「尚未保存密钥」
- `12-home-after-restart.png`：`am force-stop` 强杀冷重启后首页业务数据完整留存
