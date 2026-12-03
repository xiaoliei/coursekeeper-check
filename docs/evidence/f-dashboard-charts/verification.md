# F：看板分布图表交付记录（2026-12-03）

- 基线：`main 5da4001`（本轮在其上实现）　|　成员：F　|　范围：看板「类型分布」「截止分布」两张 Compose Canvas 图表
- 交付目标：关闭 A 对 F 交叉验收的 A-F-09（图表展示），并为 A-F-10（性能报告）保留采样基线
- 不改动：`StatisticsService` / `RuleEngine` / `StatisticsViewModel` / `StatisticsContract`、E 的数据层与迁移、B 的课程数字、任何统计口径

## 一、交付内容

| 文件 | 作用 |
| --- | --- |
| `app/src/main/java/com/coursekeeper/statistics/ChartLayout.kt` | 纯逻辑：比例归一、百分比文案、像素宽度（最大余数 + 最小可见宽度），无 Android 依赖 |
| `app/src/main/java/com/coursekeeper/ui/components/Charts.kt` | Canvas 绘制：类型分布横向条形、截止分布 100% 堆叠条 + 图例 |
| `app/src/main/java/com/coursekeeper/ui/StatisticsScreen.kt` | 两张文字卡片替换为图表卡片（空态、分母说明保留） |
| `app/src/test/java/com/coursekeeper/statistics/ChartLayoutTest.kt` | 14 例：顺序/占比/空数据/取整/最小宽度/越界钳制/零计数剔除/缝隙过宽退化/单档独占 |
| `app/src/androidTest/java/com/coursekeeper/StatisticsChartsUiTest.kt` | 5 例：条形计数、图例三档、单档非零图例保留、无障碍描述、空态 |

## 二、口径对应（与《统计口径与规则 v1.0》一致）

| 图 | 分母 | 边界 |
| --- | --- | --- |
| 类型分布 | `weekTaskCount`（`dueAt ∈ [本周一 00:00, 下周一 00:00)`） | 含已完成、不含截止待定；单测锁定 `sum(typeDistribution.count) == weekTaskCount` |
| 截止分布 | 全部 `dueAt != null` 的任务 | 三档互斥；`已过截止` 含已完成（双口径，文案沿用 `3d08abd` 定稿）；第三档为 `[下周一, 下周一+7)` |

> 文案更正：原设计稿把第三档写作「7 天内」，实现改为「下周」。该档位是按日历周取 `[下周一, 下周一+7)`，不是滚动 7 天；沿用旧看板文案「下周」，避免与「48 小时临期」混淆。

## 三、视觉与实现约定

- 类型分布：固定五类声明顺序（作业→实验报告→社团→部门→其他），不按数量排序，刷新不跳位；行内「标签 60dp + 轨道 + N 项」；非零项最小可见宽度 3dp。
- 截止分布：12dp 圆角轨道，相邻非零档 2dp 白缝，0 值档不占宽不占缝；图例恒定三项（含 0），0 值圆点弱化；三档语义色（红/蓝/绿）。
- 像素宽度用最大余数法取整，保证各段之和恰好等于可用宽度；窄档抬到 4px 可见宽度时从最宽档扣除，总宽不变（单测覆盖）。
- 空态：无本周任务显示「本周暂无截止任务，类型分布待有任务后展示」；无截止任务显示「暂无截止任务」，都不画零长度条。
- 无障碍：Canvas 不参与朗读（`clearAndSetSemantics`），类型行合并语义给出「课程作业 6 项，占本周截止任务 60%」；图例文字可逐项朗读。
- 无动画：看板随分钟 tick 重算，静态绘制避免重绘与测试抖动。

## 四、本轮验证

| 项 | 结果 |
| --- | --- |
| `:app:testDebugUnitTest` | **478 项通过，0 失败 0 错误 0 跳过**（`ChartLayoutTest` 14 例；既有 464 项无回归） |
| `:app:assembleDebug` | 通过；`app/build/outputs/apk/debug/app-debug.apk`，13,999,138 字节，SHA-256 `ad26853889f0ec90134fe3126a3ad547cf084a2a84fb5b212abbe786e6c859f6` |
| `:app:assembleDebugAndroidTest` | 通过（UI 测试 APK 可编译） |
| `:app:connectedDebugAndroidTest`（全量） | **API 37 模拟器（Medium_Phone）35 项通过，0 失败**：`StatisticsChartsUiTest` 6 项（含单档非零图例、TalkBack 防复读用例）+ 既有 29 项 Activity/导航测试无回归 |
| 渲染截图 | [dashboard-charts-emulator-api37.png](dashboard-charts-emulator-api37.png)：固定状态（4/10 完成、类型 6/3/1、截止 2/5/3），供 A 目视参考；[dashboard-charts-empty-api37.png](dashboard-charts-empty-api37.png)：空态（两卡只显示说明文字，无零长条）；[dashboard-charts-single-bucket-api37.png](dashboard-charts-single-bucket-api37.png)：单档非零（整条一色、图例三项含 0 值灰点）。均为审查修复后重截（API 37 模拟器） |
| 真机截图取证 | **待补**：按 `docs/evidence/f-stats-device-verify/scenario.md` 的 6 条任务在设备上录入后截图 |

## 五、交叉审查结论（2026-12-03，两个独立审查）

**总体：可合并，无 Critical/High。** 已按审查意见修复并复测：

1. 截止分布分母注释与文案更正：下下周及以后截止的任务三档不计入，卡片说明改为「已过截止 / 本周 / 下周合计 N 项」（`ChartLayout.kt` KDoc、`StatisticsScreen.kt`）。
2. `typeBars` 剔除 count=0 的防御（当前生产者已剔零，防未来调用方绕过）。
3. `segmentWidths` 前置契约（share 合计=1）与 available≤0 退化、minWidth 贪心局限写入 KDoc。
4. 补 `percentText` 越界钳制、零计数剔除、缝隙过宽退化、单档独占 4 项单测；补 dueDist 单档非零的 UI 测试。
5. `Charts.kt` 主蓝改引用主题 `KeeperBlue`（避免主题色更新后图表脱节）；类型标签加 `TextOverflow.Ellipsis` 兜底；数值列 44→48dp、单行。
6. 修复后强制重跑：**478 项单测全绿**，`assembleDebug` 与 `assembleDebugAndroidTest` 通过。

遗留待真机确认（不阻塞）：~~TalkBack 对合并后的类型行可能在 contentDescription 后复读子文本~~ **已在 VM 场景取证中坐实并修复**（子 Text 收出语义树，TalkBack 只读整行一次；见 `docs/evidence/f-stats-device-verify/vm-2026-12-03/verification.md` §四）。

## 六、待办

1. A 在最终候选包做目视补验，关闭 `A-F交叉验收记录-2026-11-30.md` 的 A-F-09（本文件与三张模拟器截图可作为交付依据）。
2. 真机留档（可选）：`docs/evidence/f-stats-device-verify/` 场景已在 VM 完成取数与核对（见 `vm-2026-12-03/verification.md`），真机复跑仅作留档增强。
3. 性能报告汇总（A-F-10）时补一次「看板页首帧/图表渲染」采样，与 A 的 20 次冷启动样本并列。