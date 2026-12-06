# F 重锁记录（2026-12-06，锁定提交 `9fc8810`）

上一轮锁定 `7353a75` 之后合入了 E 的来源课程名保留修复（`165aa77`）、C 的索引页课程名回退修复（`650a2fc`）和 release 构建配置（`9fc8810`），按清单从头重跑。上一轮记录见 [f-perf-baseline-2026-12-06/verification.md](../f-perf-baseline-2026-12-06/verification.md)。

## 〇、对外包的身份

- **对外包 = CI 构建的 release 包**：GitHub Actions run 47646623121（`9fc8810be16277a272cb1236e7364e986b17a2c2`，push main），artifact `app-release`。
- 大小 **9,218,282 B**，SHA-256 **`a408f3affb2ce12205dbaf06148741af7c8d94be743321c38aa5a248f766e651`**。
- 签名：仅 v2 scheme，证书 SHA-256 **`c4511df7ba0a9a1315209b3aa6537bf5b704b31d2afb7f2c69f74b3d2bd2f218`**（`CN=CourseKeeper`，RSA 2048），`apksigner verify` 通过；不可调试（`aapt2 dump badging` 无 `application-debuggable`，安装后 `run-as` 被拒）。
- 版本：`0.2.0 (versionCode 2, release)`，minSdk 26 / targetSdk 37。
- 归档：`archive/coursekeeper-final/coursekeeper-0.2.0-9fc8810-release.apk`（与上述哈希一致）；模拟器上安装后 `base.apk` 的 SHA-256 也一致。
- 同提交本地 release 构建为 9,218,282 B / `bb0daa2fddfcb957e5449218cbaefc44d8d6cd5400540c20d52cd9dd0f623c6d`，大小与 CI 包相同、哈希不同，不对外。

## 一、门禁

| 项 | 被测对象 | 结果 | 依据 |
| --- | --- | --- | --- |
| `:app:testDebugUnitTest` | 源码（与 APK 无关） | **527 / 0 / 0 / 0**（59 个套件） | 本地 XML 汇总，`--rerun` 强制重跑，时间戳 2026-12-06T12:09:06–12:09:32Z |
| `:app:testReleaseUnitTest` | 源码 | **527 / 0 / 0 / 0**（59 个套件） | 同上，时间戳 12:09:35–12:09:59Z；CI 同一提交该步骤亦为 success |
| `:app:connectedDebugAndroidTest` | **本地 debug 构建**，非 CI 包 | **35 / 0 / 0 / 0**（API 37 Medium_Phone） | 本地 XML，时间戳 2026-12-06T12:16:53Z |
| `:app:assembleDebug` / `:app:assembleRelease` | CI | 通过 | run 47646623121，`success` |
| release 签名校验 | CI | 通过 | CI 内 `apksigner verify` 并比对证书指纹；下载后本机复核一致 |
| CI 包安装与冒烟 | **CI release 包** | 通过 | 见 §三 |

> 仪器测试仍然没有在 CI 包上执行：测试 APK 必须与被测包同签名，CI 的正式密钥库只在 runner 内使用。35 项仪器测试的结论只代表同一提交的本地 debug 构建。

## 二、性能（模拟器，方向性）

环境与上一轮相同：`sdk_gphone64_x86_64`（AVD `Medium_Phone`）/ API 37 / 1080×2400 / `-gpu host` / 三项动画缩放 0 / 通知权限预授；数据为同一份 [6 条任务库](../f-stats-device-verify/vm-2026-12-03/ck.db)，库名 `coursekeeper.db`；首次启动点「先手动使用」。设备时区为 GMT+8，采样在周日 20:2x，与上一轮同为周日。采样脚本沿用 [perf.py](../f-perf-baseline-2026-12-06/perf.py)。

**release 包不能 `run-as`**，灌数据的方法：用正式密钥库在本机临时签一个可调试的 debug 包，装入测试库并过完引导，再 `adb install -r` 覆盖安装 CI release 包（签名相同，数据保留）。该临时包只在本机模拟器上用过，采样结束后已删除。

| 指标（中位 / P95） | **CI release 包** | 同提交 debug 包（同场对照） | 上一轮 CI debug 包 `7353a75` |
| --- | --- | --- | --- |
| 冷启动 10 次（丢弃 2 次预热） | **771 / 858.5 ms** | 2955 / 3027.4 ms | 2939 / 3150 ms |
| 首次进入看板 首帧 | **63.7 / 124.3 ms** | 148.9 / 159.0 ms | 164.5 / 195.1 ms |
| 从首页切回看板 首帧 | **52.7 / 77.0 ms** | 111.4 / 116.2 ms | 118.7 / 142.8 ms |
| 首次 − 切回（一次性数据成本） | ≈11 ms | ≈38 ms | ≈46 ms |

- release 包冷启动 10 次样本（ms）：853 / 700 / 787 / 794 / 731 / 863 / 751 / 675 / 763 / 779，全部 `LaunchState=COLD`。
- debug 对照组样本（ms）：最小 2843、最大 3053；原始数据见下方两个 JSON。
- 每次导航 4–5 帧，无持续重绘；最大帧 155.7 ms（首次）/ 83.8 ms（切回）。

**读数注意**

1. **release 包明显快于 debug 包，差距来自构建类型而非宿主机负载**：对照组是同一台模拟器、同一份数据、同一个提交的 debug 包，紧接着 release 采样之后跑，结果与上一轮 CI debug 包一致（2955 对 2939 ms）。debuggable 应用的运行时优化受限，是已知现象。
2. **模拟器数字仍只作方向性**：release 包冷启动约为上一轮真机数字的 4 倍（771 对 194.5 ms），帧耗时绝对值不能用于 16.6 ms 预算判定。
3. **真机未采样 release 包**：A 的真机 20 次样本采集于 11-30 的 debug 构建。
4. 帧指标为 `FrameCompleted − Vsync`，与 12-03 首采的 `FrameCompleted − IntendedVsync` 不完全同源。

原始数据：[release 包](dashboard-frames-vm-10runs-release.json)、[debug 对照](dashboard-frames-vm-10runs-debug-control.json)。

## 三、CI release 包冒烟（通过）

| 检查 | 结果 |
| --- | --- |
| 覆盖安装 | 在带数据的 debug 包上 `adb install -r` Success，数据保留（首页显示 T1-overdue） |
| 不可调试 | `run-as com.coursekeeper` 返回 `package not debuggable` |
| 首页 | 今日截止 0、今日已完成 0，近期截止列出 T1-overdue（已逾期），与数据一致 |
| 课表 | 未设学期态：「尚未设置学期 / 0 条排课」 |
| 任务 | 「待办 5 项 · 已完成 1 项」，列表可见 |
| 数据看板 | 见 §四 |
| 崩溃 | `logcat -b crash` 中 FATAL EXCEPTION 0 条 |

截图：[首页](01-home.png)、[课表](02-timetable.png)、[任务](03-tasks.png)、[看板上半屏](04-dashboard-top.png)、[看板下半屏](05-dashboard-lower.png)。

## 四、看板数字手工核对（通过）

同一份 6 任务库按周日 12-06 口径推算，与 release 包 UI 无障碍树逐项比对：

| 指标 | 手工推算 | 实际 | 结果 |
| --- | --- | --- | --- |
| 本周进度 | 1 / 4 | 本周完成 1 / 4 项 | ✅ |
| 类型分布 | 4 类各 1 项、各 25% | 课程作业 / 实验报告 / 社团活动 / 其他 各 1 项、25% | ✅ |
| 截止分布 | 5 / 0 / 1，合计 6 | 5 / 0 / 1，合计 6 | ✅ |
| 压力指数 | 50 · 适中 | 50 · 适中 | ✅ |
| 压力原因 | 本周任务较集中；存在逾期任务 | 同 | ✅ |
| 提醒区 | 规则 5、规则 6、规则 8 | 三条文案逐字一致 | ✅ |

## 五、未覆盖

- release 包未在真机上运行；真机 7 场景回归由 A/D 用 CI release 包执行。
- release 包未跑仪器测试（见 §一）。
- 未开混淆与资源压缩；开启需另配 keep 规则并真机验证。
