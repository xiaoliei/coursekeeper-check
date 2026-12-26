# 课程任务管家 (CourseKeeper)

![Platform](https://img.shields.io/badge/Android-minSdk%2026%20%7C%20targetSdk%2037-3DDC84)
![Language](https://img.shields.io/badge/Kotlin-Jetpack%20Compose%20%2B%20Room%20v5-7F52FF)
![Version](https://img.shields.io/badge/Release-0.2.0%20(1a81ec3)-blue)
![Tests](https://img.shields.io/badge/Tests-680%20JVM%20%7C%2070%20Instrumented-brightgreen)

面向高校学生的原生 Android 离线优先课表与任务管理应用（包名 `com.coursekeeper`），内置官方网页登录同步（首批适配汕头大学教务与学习平台）、本地截止提醒与统计看板，并提供默认关闭、自带密钥（BYOK）的受控 AI 任务助手。

项目已完成基础版与 BYOK 集成版两期交付验收并封版结项，无自建后端服务，全部课程、排课与任务数据持久化于本机 SQLite（Room v5）。

---

## 核心特性

- **离线优先四页工作台**：首页、课表、任务清单与数据看板共享同一份 Room v5 一致性快照；缓存秒开，断网或未登录学校账号时可完整手动维护课表、任务与学期设置。
- **官方网页同步与手动修改保护**：通过官方 WebView 登录学校平台（正方教务课表 + MYSTU 作业），应用不读取、不存储学校明文密码；同步合并支持已提交自动完成、`manualDirty` 手动修改保护、删除墓碑与规范化课程名关联，异常或登录过期时不清空本地数据。
- **本地提醒与离线看板**：按任务截止时间自动调度截止前 24 小时与 1 小时本地闹钟提醒（完成/删除自动撤排，未授精确闹钟权限自动降级）；数据看板提供本周完成率、类型分布/截止分布 Compose Canvas 图表、压力指数与 8 条本地离线规则。
- **默认关闭的 BYOK AI 助手**：支持 OpenAI 兼容 Chat Completions 工具调用协议；首次启动零初始化，须依次完成数据接收方与费用告知同意、连接测试与工具能力测试双通过后方可启用总开关，关闭或清除本机密钥后一键无损退回基础版。
- **受控写闸门与凭据隔离**：只读查询与日期/周次/冲突计算完全由确定性本地代码执行；所有任务写入（新建/修改/完成）必须经模态确认弹窗人工确认，空截止时间高亮标示「将清空」，并带乐观锁版本校验与 `requestId` 幂等防重；API Key 默认仅存内存，可选 Android Keystore AES-GCM 加密存放在 `noBackupFilesDir/byok/`（`allowBackup="false"`），独立 `OkHttpClient` 强制禁止 HTTP 重定向与教务 Cookie 共享。

---

## 架构总览与关键设计

```mermaid
flowchart TD
    ui["UI 层 (AppShell / 首页 / 课表 / 任务 / 看板 / AI 配置与对话)"]
    school["school (官方 WebView 登录与 HTML 解析)"]
    course["course (周次计算与排课冲突检测)"]
    task["task / reminder (任务校验与本地闹钟调度)"]
    stats["statistics (压力指数 / 8 条离线规则 / 图表投影)"]
    ai["ai (AgentRuntime / 状态机 / 写确认控制器与闸门)"]
    agent["agent (只读查询 query / 预览与确认写工具)"]
    data["data (Room v5 / Repository / SyncCoordinator)"]
    byok["data/ai (AiCredentialStore / Keystore Vault / ModelAdapter)"]

    ui --> course
    ui --> task
    ui --> stats
    ui --> school
    ui --> ai
    school --> data
    course --> data
    task --> data
    stats --> data
    ai --> agent
    ai --> byok
    agent --> data
```

### 关键工程权衡

1. **AI 模块真·惰性装配**：`MainActivity` 与 `HomeDataOwner` 启动期不构造 `AiSettingsViewModel`、`AgentChatViewModel`、`OkHttpClient`、Keystore 实例或 `TaskWriteTools`，仅在用户主动进入 AI 入口时按需初始化，确保关闭 AI 时对基础版冷启动零拖累。
2. **读写分离与不可绕过的提交闸门**：模型仅能调用 `agent/query` 只读工具与 `TaskWriteTools` 预览接口，无法触达 `confirm`；预览签发的单次内存 token 绑定操作指纹与预期版本号，并经 `GatedTaskWriteConfirmationPort` 与关闭 AI / 切换配置互斥，防止等待模型、等待确认或提交瞬间产生迟到误写。
3. **凭据窄口与最小数据外发**：API Key 明文永不进入 Compose 状态、日志或提示词上下文，仅通过内部一次性 `ModelAuthToken` 注入请求头并用后擦除；向模型发送的载荷严格限于最小字段白名单，不包含学校密码、验证码、教务 Cookie 或完整数据库。
4. **同步课禁删止血**：针对基础版删除同步课写入永久墓碑的风险，集成版在数据层与课表页限制仅 `MANUAL` 手工课允许删除，避免误删后无法重新同步导回。

---

## 交付版本与实测基线

### 最终锁包与门禁结果

| 项目 | 基础版基线（2026-12-07） | BYOK 集成版终签（2026-12-26） |
|---|---|---|
| 锁定提交号 | `9fc8810` | `1a81ec3`（最后代码提交 `7316203`，`app/` 零代码漂移） |
| 正式 release APK | `coursekeeper-0.2.0-9fc8810-release.apk`（`9,218,282 B`） | `coursekeeper-0.2.0-1a81ec3-release.apk`（`9,702,571 B`） |
| APK SHA-256 | `a408f3affb2ce12205dbaf06148741af7c8d94be743321c38aa5a248f766e651` | `8811183092c384a6de3922201b67451623f66b1a7b8279a6c914c05f432efd5f` |
| CI 签名门禁 | CI run `47646623121`（证书 `c4511df7…`） | CI run `51092979506`（证书 `c4511df7…`） |
| JVM 单元测试（Debug / Release） | 各 `527 / 0`（59 套件） | 各 `680 / 0`（77 套件） |
| 设备仪器测试 | `35 / 0` | `70 / 0`（含 Keystore、R05/R06/R08/R10/R12 与 UI 用例） |
| 专项验收矩阵 | 基础版 7/7 场景真机闭环 | BYOK R01–R12 **12/12** 双签闭环 |

### 冷启动性能实测（正式签名 release 包，非预热 COLD，n = 20）

| 测试设备与系统 | 对比对象 | 中位数 | P95 | 相对基础版变化 |
|---|---|---:|---:|---|
| Xiaomi `23113RKC6C`（Android 14，同机同会话） | `9fc8810` 基础版基线 | 233.0 ms | 248.1 ms | — |
| Xiaomi `23113RKC6C`（Android 14，同机同会话） | `1a81ec3` BYOK · AI 关闭 | 232.0 ms | 243.1 ms | -0.4% / -2.0% |
| Xiaomi `23113RKC6C`（Android 14，同机同会话） | `1a81ec3` BYOK · AI 空闲 | 232.5 ms | 244.5 ms | -0.2% / -1.5% |
| vivo `V2505A`（Android 16，基础版权威冷启动） | `9fc8810` 基础版基线 | 105.5 ms | 112.0 ms | 远优于 ≤300 ms 目标 |

---

## 快速开始与测试复现

### 环境要求

- **JDK**：21（仓库 daemon-JVM 配置锁定 JDK 21）
- **Android SDK**：`compileSdk 37` / `targetSdk 37` / `minSdk 26`（AGP 9.4.0，Build Tools 36.0.0）
- **Gradle**：9.6.0（使用仓库自带 Wrapper，无需手动安装）
- **Compose**：Compose Compiler 2.2.10 / Compose BOM 2026.02.01

> Windows 提示：若 AGP 因仓库路径含非 ASCII 字符报错，将工程移至英文路径再构建即可。`local.properties` 已被 `.gitignore` 忽略，无需提交。

### 编译与测试命令

```powershell
# 1. 运行 Debug / Release JVM 单元测试（共 680 项）
.\gradlew.bat :app:testDebugUnitTest :app:testReleaseUnitTest

# 2. 静态检查并构建调试包（输出至 app/build/outputs/apk/debug/app-debug.apk）
.\gradlew.bat :app:lintVitalRelease :app:assembleDebug

# 3. 连接真机或 API 26+ 模拟器运行全部仪器测试（共 70 项）
.\gradlew.bat :app:connectedDebugAndroidTest

# 4. 本地构建正式签名 release 包（需先在 local.properties 配置 keystore.*，详见锁包清单 §六）
.\gradlew.bat :app:assembleRelease
```

macOS / Linux 将 `.\gradlew.bat` 替换为 `./gradlew`。

### CI 门禁流程（`.github/workflows/build.yml`）

- 任意 PR 与 `main` 推送：先执行 `:app:testDebugUnitTest`，通过后再执行 `:app:assembleDebug` 并上传 `app-debug` 产物。
- `main` 分支推送：额外从 GitHub Secrets 还原正式密钥库，执行 `:app:testReleaseUnitTest`、`:app:assembleRelease`，通过 `apksigner verify --print-certs` 校验正式证书指纹 `c4511df7…`，最后上传 `app-release` 产物。

> 换包提示：CI `app-release` 包与本地 `debug` 包签名不同，已装 `debug` 包的设备须卸载后安装；同正式签名 release 包支持直接覆盖升级并保留本地数据库。

---

## 文档索引

| 类别 | 文档 | 说明 |
|---|---|---|
| 使用指南 | [用户操作与维护说明（基础版）](docs/A-用户操作与维护说明.md) | 首次引导、学校登录同步、手动维护、学期与通知提醒说明 |
| 使用指南 | [BYOK 用户配置与使用指南](docs/A-BYOK用户配置与使用指南.md) | 四步配置、实测模型示例、双测试、写确认、密钥清除与排查速查 |
| 协议与安全 | [A01 BYOK 协议与接口契约（v1.0）](docs/A01-BYOK协议与接口契约草案-v0.1.md) | 六方冻结的模块接口、错误码、状态机与 R01–R12 验收矩阵 |
| 协议与安全 | [已验证协议与兼容模型列表（v1.0）](docs/已验证协议与兼容模型列表-v1.0.md) | DeepSeek / 智谱实测组合、URL 规范化、重定向阻断与错误分项表 |
| 协议与安全 | [E：BYOK 凭据与接入说明](docs/E-BYOK凭据与接入说明.md) | Keystore AES-GCM 加密、清除恢复、备份排除与 R05/R06/R10 记录 |
| 业务规则 | [课程与周次规则（v1.0）](docs/课程与周次规则-v1.0.md) · [任务字段与通知规则（v1.0）](docs/任务字段与通知规则-v1.0.md) · [统计口径与规则（v1.0）](docs/统计口径与规则-v1.0.md) | 确定性业务规则与 8 条离线提醒计算口径 |
| 性能与结项 | [R07 同机 release 性能对比报告](docs/R07-同机release性能对比报告.md) · [基础版性能基线报告](docs/基础版性能基线报告.md) | 同机冷启动定量基线与测量边界 |
| 性能与结项 | [BYOK 收官终签清单](docs/2026-12-11-BYOK收官待完成清单.md) · [F 结项锁包清单](docs/F-结项锁包与性能复测清单.md) | R01–R12 证据索引、最终锁包哈希与门禁记录 |
