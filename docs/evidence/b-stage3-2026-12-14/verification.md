# B 阶段三报告 · 查询、澄清与写入联调

2026-12-14　|　基线 main 353eefd 加本地阶段二、三改动　|　Debug

**当前进度：阶段三本地自动化通过，下一步是 C、D 复核和阶段四真机验收。** 已从 GitHub 确认 main 无更新。联调请使用包含本报告的提交或后续版本，353eefd 不包含本次修复。ADB 未检测到物理设备，未使用外部模型、真实学生数据或凭据。

## 已完成到哪里

| 工作 | 结果 | 证据 |
|---|---|---|
| 第一阶段 · 课程删除保护 | 已推送 353eefd。同步课无删除入口，手工课保留二次确认。 | [阶段二 UI 复测](../b-stage2-2026-12-14/xml/com.coursekeeper.CourseDeletionUiTest.xml) |
| 第二阶段 · 独立自测 | 136 项 JVM 和 5 项模拟器测试通过。2.7 物理设备截图待补。 | [阶段二报告](../b-stage2-2026-12-14/verification.md) |
| 3.1 B+C | 真实查询与调度、非法日期和周次、未设学期、同名课程按日期澄清通过。 | [调度 19 项](xml/com.coursekeeper.ai.AgentRuntimeTest.xml) · [查询 17 项](xml/com.coursekeeper.agent.query.AgentQueryToolsTest.xml) |
| 3.2 B+D | 内存 Room 验证修改、完成、时间格式、版本冲突。新增删除后修改和完成均返回 NOT_FOUND，未恢复已删除记录。 | [读写 5 项](xml/com.coursekeeper.agent.QueryWriteLinkTest.xml) |
| 3.3 B+C+D | 脚本模拟模型输出，实际运行 AgentRuntime、AgentQueryTools、确认闸门、TaskWriteTools 和 Room 仓储。完整场景通过。 | [跨模块用例](xml/com.coursekeeper.ai.ClarificationRoomTest.xml) |
| 第四、五阶段 | R03、R11 真机结论待填。现有 XML 已归档，最终提交、群内回报待完成。 | [D 历史 R04](../d-r04-2026-12-11/verification.md) 仅作参考 |

### 关键实验：两条同名“报告”，截止日分别为 12 月 16 日和 17 日

1. 模型同一批先请求完成 17 日任务、再查询“报告”。调度先处理查询，进入 CLARIFYING，无预览，数据库不变。
2. 模型跳过重新查询，直接提交 16 日任务的正确 ID 和版本。仍反问，无写入。
3. 查询限定 16 日，却提交 17 日的 ID。仍反问，两条记录不变。
4. 再次按 16 日查询，从工具消息读取唯一目标的 ID 和版本。进入 AWAITING_CONFIRMATION，确认前数据库仍不变。
5. 测试调用确认闸门并回报结果。会话回到 IDLE，回查 16 日任务已完成，版本增加 1；17 日记录全部字段不变。

本次对候选数量采用展示最多 10 条、本地保留全部 ID 的方案，避免第 11 条无法通过日期重查。课程关键词命中同名课程时新增 DUPLICATE_COURSE。未带关键词的课表保留全部课程。相同课程、截止日和标题仍可能不足以区分目标，此时应继续缩小范围或手动处理。当前只保留一个待澄清问题，切换无关任务可新开会话。

## 阻塞与分工

| 优先级 | 谁负责 | 需要的行动和完成标准 |
|---|---|---|
| P0 | B（本人） | 让团队取得含本地改动的同一版本，记录提交号和安装包摘要。连接物理设备后补 BLK-6 两类课程截图，主测 R03、R11。 |
| P0 | C | 复核 AgentRuntime 的同批先读后写、澄清恢复、新会话清理和多问题切换。用真实模型确认能按补充条件重查，未明确目标不预览。与 B 验证 R11 拒绝授权零请求、配置切换和迟到响应隔离。 |
| P0 | D | 使用同一安装包配合 B 做 R03。对比手动和对话的修改、完成、历史秒值预览，确认并发改版及删除均不误写。回传预览与落库前后对照。 |
| P1 | A、F | A 确认验收包与矩阵归档口径。B 配合 A 的 R01 和 F 的 R07；这两项不阻塞本地联测。 |

以上为待协调事项，尚未向队友发送通知。脚本模型能证明指定调用序列的行为，不能证明真实模型理解用户意图，也不能证明实际网络请求符合 R11。阶段四需补同一设备、同一包的截图与脱敏记录。

## 复现与证据

本轮 22 个测试类共 **191 项通过，0 失败，0 跳过**。课程 66 项、agent 包 55 项、ai 包 70 项。与阶段二有重复覆盖，不能相加。[XML 目录](xml/) 已移除环境属性、主机名和标准输出。未跑全仓所有套件。

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest --tests 'com.coursekeeper.agent.*' --tests 'com.coursekeeper.ai.*' --tests 'com.coursekeeper.course.*'
```

调试包位于 `app/build/outputs/apk/debug/app-debug.apk`。SHA-256 为 `D1996798710DCFA708DE0D770B0C319FB5853F5FC557FC434E10A8054325AF80`。
