# 课程任务管家

本目录是课程任务管家的 Android 项目仓库，由 A 模块演示工程迁移而来。当前首页与任务页已接入同一份真实任务数据；范围、接口和验证结果见 [A 模块接入与验收说明](docs/A-首页真实任务接入-本地说明.md)。原始交付快照保留在团队仓库的 `archive/coursekeeper-a`；统计口径 v1.0（2026-12-05 生效）见 [docs/统计口径与规则-v1.0.md](docs/统计口径与规则-v1.0.md)。

## 当前状态

- 版本 0.2.0，包名统一为 `com.coursekeeper`（原 A 演示为 `com.coursekeeper.a.demo`）；面向用户的操作指引与已知限制见 [用户操作与维护说明](docs/A-用户操作与维护说明.md)。
- 首页（A）、课表（B）、任务与提醒（D）、数据看板与 8 条规则（F）均已接入 E 的 Room v5 本地数据库，共享同一份一致性快照，支持离线查看、手动维护与分钟级时钟自动刷新。
- 首次引导和顶部「导入」菜单保留「手动导入 Excel」「粘贴课程通知」预留入口；基础版不实现对应解析，点击提示待接入。
- 「学校」入口接入 C 的汕头大学官方 WebView 登录（正方教务课表 + MYSTU 双模块作业）、会话检测、过期重登与退出登录（仅清 Cookie，保留本地课程与任务）；同步合并支持学校已提交自动完成（任务规则 v1.1）、`manualDirty` 保护、删除墓碑与规范化课程名自动关联（CBE-01）。
- 首页支持下拉刷新、同步重试、前台自动同步（30 分钟节流）及模块级同步详情弹窗；异常或登录过期时不清空本地数据，不阻塞四页操作。
- 看板已完成 8 条离线规则、压力指数与两张分布图（类型分布横向条形、截止分布 100% 堆叠条，Compose Canvas），并统一「已过截止」与「已逾期」文案口径（统计与规则文档 v1.0 已于 2026-12-05 正式生效）；性能基线已汇总（[基础版性能基线报告](docs/基础版性能基线报告.md)：真机冷启动中位 194.5 ms、P95 207 ms）。**结项锁定提交号 `9fc8810`（2026-12-06 晚重锁；第一轮为 `7353a75`）**：debug 与 release 两个变体各 527 项单测 + 35 项仪器测试全通过，最终包 `coursekeeper-0.2.0-9fc8810-release.apk`（9,218,282 B，CI run 47646623121 构建并用正式密钥库签名，不可调试），SHA-256 `a408f3affb2ce12205dbaf06148741af7c8d94be743321c38aa5a248f766e651`，证书 SHA-256 `c4511df7ba0a9a1315209b3aa6537bf5b704b31d2afb7f2c69f74b3d2bd2f218`。
- **BYOK AI 助手阶段正式验收通过 & 结项（2026-12-26）**：六方模块已全量合龙并锁定最终 BYOK CI release 包 `coursekeeper-0.2.0-1a81ec3-release.apk`（锁定提交 `1a81ec3`，最后代码提交 `7316203`，`9,702,571 B`，SHA-256 `8811183092c384a6de3922201b67451623f66b1a7b8279a6c914c05f432efd5f`，CI run `51092979506`，证书指纹 `c4511df7…`）；debug / release 双变体单测 **680/0**、仪器测试 **70/0**、R01–R12 **12/12 全部双签闭环**（同机 release 冷启动较 `9fc8810` 为 `-0.4% / -0.2%`，切周/保存定量限制与弹窗增强登记入 v1.1）。面向用户的 BYOK 配置指引见 [BYOK 用户配置与使用指南](docs/A-BYOK用户配置与使用指南.md)，其余交付文档见 [已验证协议与兼容模型列表](docs/已验证协议与兼容模型列表-v1.0.md)、[R07 性能对比报告](docs/R07-同机release性能对比报告.md)、[E 凭据与接入说明](docs/E-BYOK凭据与接入说明.md) 与 [BYOK 收官清单](docs/2026-12-11-BYOK收官待完成清单.md)。
- 截至 2026-11-30，最新全仓验证与真机验收记录见 [真机测试总表](docs/真机测试总表.md)、[A 异常与冷启动验收](docs/evidence/a-home-integration/2026-11-30-anomaly.md) 与 [全组精简收尾清单](docs/2026-11-30-全组未完成清单-精简收尾版.md)。

## 环境与版本锁定

| 组件 | 版本／位置 |
|---|---|
| Gradle | 9.6.0（wrapper 锁定，含校验和） |
| Android Gradle Plugin | 9.4.0 |
| Compose Compiler | 2.2.10（AGP 内置 Kotlin，勿额外加 `org.jetbrains.kotlin.android`） |
| Compose BOM | 2026.02.01 |
| compileSdk / targetSdk / minSdk | 37 / 37 / 26；当前 AGP 默认 Build Tools 36.0.0；Platform 37 |
| JDK | 仓库 daemon-JVM 配置锁定 JDK 21；其他 JBR 启动时可能触发 JDK 21 下载 |
| SDK | 本地安装的 Android SDK，由 Android Studio 生成 `local.properties` 指向（已被 gitignore 排除） |

首次构建若缺少 `platforms;android-37`，AGP 会在许可已接受时自动下载；如失败，用 sdkmanager 安装后重跑。

## 构建与测试

在工程目录执行：

```powershell
.\gradlew.bat :app:testDebugUnitTest   # 先跑单元测试（门禁）
.\gradlew.bat :app:assembleDebug       # 通过后再打调试包（仅日常联调）
.\gradlew.bat :app:assembleRelease     # 正式包：需先在 local.properties 配置 keystore.*，见 docs/F-结项锁包与性能复测清单.md §六
```

- 调试 APK 输出在 `app/build/outputs/apk/debug/app-debug.apk`，签名是各机器自己的 debug 密钥。
- 对外交付的 APK 取 main 上 CI 产出的 `app-release` artifact（固定密钥库签名，不可调试）；它与任何 debug 包签名不同，已装 debug 包的设备须卸载后才能安装。
- JVM 测试覆盖 A 的投影、演示与接入、D 的任务交互以及 E 的数据和同步；本轮验证记录见 [A 本地联调说明](docs/A-首页真实任务接入-本地说明.md)。
- 统一“边界假数据”素材（跨节次、单双周、非连续周、本周/下周区间两侧、截止待定等）在 `app/src/test/java/com/coursekeeper/fakedata/`，供 F 的统计/看板测试与首页投影回归复用；非连续周素材已随 E v3 启用。
- 2026-11-17 完成第 4 周只读接入后，Temurin JDK 21 下 **290 项 JVM 测试、API 37 模拟器 21 项界面／Activity 联调测试全部通过**，应用与测试 APK 构建成功。详见 [A 第 4 周只读接入验收](docs/evidence/a-home-integration/2026-11-17-week4-safe.md)；较早的 [合并修复验收](docs/evidence/a-home-integration/2026-11-17-alignment.md) 为历史结果。
- 2026-11-25 补齐 A 的刷新、重试和前台同步接入，**383 项 JVM、API 37 模拟器 28 项测试全部通过**，应用与测试 APK 构建成功。真实学校账号的手机验收待完成，详见 [A 同步交互验收](docs/evidence/a-home-integration/2026-11-25-sync.md)。
- 设备测试：`.\gradlew.bat :app:connectedDebugAndroidTest`（需模拟器或真机）。
- GitHub Actions 自动构建（`.github/workflows/build.yml`）：`push 到 main` 与任意 PR 都会先跑 `:app:testDebugUnitTest`、通过后再 `:app:assembleDebug`，作为合并门禁。

注意：Windows 下 AGP 可能对含中文的工程路径告警或报错。若遇到，把工程复制到英文路径再构建即可；路径不强制英文，中文路径能正常构建时可直接使用。

## 日常开发流程（编译与测试）

> 通用流程，所有成员按此执行。两条硬性约定：**改完先本地编译并跑测试**、**推送前先拉取远程最新代码并 rebase 解决冲突**。工程路径不强制英文，仅在 Windows 构建报中文路径错误时建议改用英文路径。

### 1. 首次准备

```powershell
# 克隆团队仓库到本地工程目录（路径可含中文；若构建报错再换英文路径）
git clone <团队仓库地址> <本地工程目录>
cd <本地工程目录>
```

- Windows 下若 AGP 报“项目路径包含非 ASCII 字符”，把工程复制到英文路径后构建即可；路径不是硬性要求，能正常构建时用中文路径也可以。
- 用 Android Studio 打开克隆后的目录（不要只打开 `app` 子目录），配置 JDK 21 和本地 Android SDK。仓库的 daemon-JVM 配置会优先选择 JDK 21；如启动用其他 JBR，Gradle 可能需要联网下载 21。
- `local.properties` 由 Android Studio 自动生成，已被 gitignore 排除，不要提交。
- 首次构建会自动下载 Gradle 9.6.0、依赖和缺失的 SDK 组件（需联网；网络慢可先配置镜像）。

### 2. 编译与单元测试

```powershell
cd <你的工程目录>
# Windows PowerShell：JAVA_HOME 指向 Android Studio 自带的 jbr
$env:JAVA_HOME = "<Android Studio 安装目录>\jbr"
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest
```

macOS / Linux 使用 `./gradlew`，参数相同：

```bash
cd <你的工程目录>
export JAVA_HOME="<Android Studio 的 jbr 路径>"
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

- 只编译可去掉 `:app:testDebugUnitTest`；单测报告在 `app/build/reports/tests/testDebugUnitTest/index.html`。
- 只跑某个测试：`.\gradlew.bat :app:testDebugUnitTest --tests "com.coursekeeper.DemoHomeGatewayTest"`。
- 各成员的模块测试统一放在 `app/src/test`（JVM）与 `app/src/androidTest`（界面），按模块包名新增。

### 3. Android Studio 日常开发

- Open 选择工程目录，Gradle JDK 配置为 JDK 21，等待 Gradle Sync 完成。
- 点 Run 即编译并安装到当前模拟器或真机；提交前先完成第 2 节的编译与单元测试。

### 4. 界面（设备）测试

需要模拟器或真机；模拟器用 Android Studio 的 Device Manager 创建（API 26+ 即可，API 37 已验证）。

```powershell
cd <你的工程目录>
$env:JAVA_HOME = "<Android Studio 安装目录>\jbr"
.\gradlew.bat :app:connectedDebugAndroidTest
```

### 5. 提交与推送（先 rebase，后推送）

推荐每人使用本人分支开发（如 `feat/statistics`、`feat/task-reminder`），`main` 始终保持可构建。

```powershell
# 1) 提交本地改动
git add -A
git commit -m "feat: 简要说明改动"

# 2) 推送前必须先拉取远程最新代码并 rebase（重点；等价于 git pull --rebase origin main）
git fetch origin
git rebase origin/main

# 3) 有冲突时：逐个文件解决 -> 标记已解决 -> 继续 rebase
git add <冲突文件>
git rebase --continue
# 想放弃本次 rebase 可执行：git rebase --abort

# 4) rebase 完成后重新编译并跑测试，确认没有引入问题
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest

# 5) 推送个人分支
git push -u origin <你的分支>
```

- **推送前必须 `fetch` + `rebase` 到远程 `main` 最新提交**，冲突在本地解决完再推送；未同步时不要直接 push。
- 每次开始改动前建议先执行 `git fetch origin && git rebase origin/main`，减少后续冲突。
- 不要提交 `build/`、`.gradle/`、`local.properties`、密钥或个人配置（`.gitignore` 已覆盖，提交前用 `git status` 自查）。
- 已推送过的个人分支在 rebase 后如需再次推送，使用 `git push --force-with-lease`；共享分支 `main` 禁止强制推送。
- 通过 PR/MR 合并到 `main`，合并前按分工计划由指定成员交叉评审。

### 6. 换机说明

新机器把仓库克隆/复制到本地工程目录（遇中文路径构建报错再换英文路径），安装 Android Studio 并配置 JDK 21 与 Android SDK；首次构建 Gradle 会按 `gradle-wrapper.properties` 和 `app/build.gradle.kts` 自动下载发行版、依赖与缺失的 SDK 组件（需网络）。

## 目录结构

```text
coursekeeper/
├── app/src/main/java/com/coursekeeper/
│   ├── MainActivity.kt        # 组合根，团队各模块接入点
│   ├── agent/                 # 后期 Agent 写工具切片与契约（D，基础版未接线）
│   ├── course/                # 课表、周次计算与冲突检测（B）
│   ├── data/                  # Room v5 数据库、Repository 与同步编排（E）
│   ├── demo/                  # 公共假数据与演示网关（A）
│   ├── home/                  # 首页契约、投影与同步控制（A）
│   ├── reminder/              # 本地闹钟提醒与自启引导（D）
│   ├── school/                # 学校官方 WebView 登录与页面解析（C）
│   ├── statistics/            # 统计计算、压力指数与 8 条离线规则（F）
│   ├── task/                  # 任务页、业务校验与批量操作（D）
│   └── ui/                    # AppShell 导航、首页、看板、公共组件与主题（A / F）
├── app/src/test/              # JVM 单元测试与边界假数据
├── app/src/androidTest/       # Compose 界面与设备测试
├── .github/workflows/         # GitHub Actions 自动构建（先测后构）
└── docs/                      # 计划书、规则文档、交接与真机验收证据
```

## 各成员接入指引

| 成员 | 接入内容 | 入口 |
|---|---|---|
| A | 首页真实任务投影、公共导航与状态；消费 B/D/E/F 接口 | `home/RepositoryHomeGateway.kt`、`MainActivity.kt` |
| B | 替换课表占位页，提供 `CourseService`（周次、节次、冲突） | `AppShell.kt` 中 `DemoCourses` |
| C | 学校登录、会话检测、课表/作业解析；结果结构化后交 E 合并 | `school/`、`SchoolLoginSheet`、顶栏「学校」入口 |
| D | 维护已接入的真实任务页，继续实现通知 | `task/TaskScreen.kt`、`TaskViewModel.kt` 与共享 `TaskGateway` |
| E | 维护 Room、Repository 与同步状态及后续迁移 | `CourseKeeperData` 为首页与任务页提供同一个数据源 |
| F | 替换数据占位页，实现统计、规则、压力指数与构建检查 | `AppShell.kt` 中 `DemoStatistics` |

页面先使用统一假数据推进，接口确认后逐项联调；正式写操作由 D、E 补齐校验、版本冲突、去重与事务。

## 假数据说明

DemoHomeGateway 的时钟固定为 **2026-11-09 09:50**，用于 Preview、测试与独立演示，内存数据重启还原。公共工程的 MainActivity 使用真实 Repository、设备日期和持久化引导状态，不灌入这些演示记录，不显示“15 门课程／压力 40”等样例值。
