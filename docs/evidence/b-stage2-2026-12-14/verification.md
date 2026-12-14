# B 阶段二独立自测与阶段三联调评估

2026-12-14 · main 353eefd · Debug · 生产代码未改动，另含本地新增的调度字段测试

**自动化 141 项通过，失败 0，跳过 0。阶段二 2.7 仍缺真机复核。阶段三可立即开展，暂不能整体验收。**

## 核验范围

已从 GitHub 获取 main，远端与本地基线一致。以下进度只代表已合入 main 的实现和仓库中的记录。ADB 未发现物理设备。本轮使用 API 37 只读模拟器和本地虚构数据，未连接真实模型服务。

| 编号 | 实测内容与结论 | 证据 |
|---|---|---|
| 2.1–2.2 | 原查询 15 项通过。日期和周次过滤、未设学期、学期外、关键词、空结果均有覆盖。新增调度测试验证第 1 周位图字符串 7 对应 1-3 周。 | [查询](xml/com.coursekeeper.agent.query.AgentQueryToolsTest.xml) |
| 2.3 | 验证任务状态、类型、课程名回退和截止待定排除。新增同日起止日期用例，23:59:59 的任务入选并输出 23:59。 | [调度](xml/com.coursekeeper.ai.AgentRuntimeTest.xml) |
| 2.4 | 未设学期按日期查询返回 NO_SEMESTER，同标题任务返回 DUPLICATE_TITLE 和候选。未据此判定对话一定反问。 | [查询](xml/com.coursekeeper.agent.query.AgentQueryToolsTest.xml) |
| 2.5 | 新增 realQueriesExposeOnlyWhitelistedToolFields，逐层断言课程、排课、任务 JSON 键集合，虚构账号标记、教务内部 ID 和提交 HTML 均未出现在工具消息中。未验证 HTTP 请求或用户自由输入的文本。 | [调度](xml/com.coursekeeper.ai.AgentRuntimeTest.xml) |
| 2.6 | 内存 Room 共用仓储。查询返回的 id 和 version 驱动完成、全量更新，确认后版本递增，外部编辑后旧版本被拒绝，预览不落库。 | [读写联测](xml/com.coursekeeper.agent.QueryWriteLinkTest.xml) |
| 2.7 | 模拟器 5 项通过，覆盖同步课编辑禁删、手工课取消和确认、来源变化、版本变化、AGENT 禁删。真机操作和截图待补。 | [UI](xml/com.coursekeeper.CourseDeletionUiTest.xml) |
| 2.8 | CourseKeeperData 将 repository.snapshot() 注入 AgentQueryTools。AgentToolSchema 解码，AgentRuntime 调用两个查询工具。新增测试用模拟模型连续请求课程与任务，核对后续模型输入中的真实工具输出。 | [绑定](xml/com.coursekeeper.ai.AgentRuntimeBindingTest.xml) |

136 项 JVM 测试包含课程 66、查询 15、读写联测 4、写工具及单例 33、调度及绑定 18。另有 5 项 Android UI 测试。各项覆盖存在交叉，未重复计数。[XML 目录](xml/) 保留用例和耗时，移除主机名、环境属性及标准输出与错误流。

## 阶段三决策

| 协作方 | 已有证据 | 仍需完成 |
|---|---|---|
| B + C | 生产工具注册、解码、两项查询回传均可用。AgentRuntime 将 ambiguity 写入工具消息，提示模型先反问。 | 生产调度未见显式切换 CLARIFYING。用重名任务触发歧义，再让模拟模型直接请求完成，断言不生成预览、不写入。用户补充后重新查询唯一目标。 |
| B + D | a4e6c7f 的 4 项 Room 联测本轮全部通过。[D 的 R04 真机记录](../d-r04-2026-12-11/verification.md) 已记录重名反问和未写入。 | 复核查询后任务被删除时的失败提示与零误写。D 的一次反问记录不能证明所有模型响应都受状态约束。 |
| B + C + D | 分段链路已验证。 | 在同一会话准备两条同名、不同截止日期的任务，按日期澄清，确认前核对零写入，确认后重新查询，验证只改目标且版本递增。保留状态、预览和回查证据。 |

B 侧待对齐：当前同名课程按列表返回，重名任务候选未执行原提案的 10 条上限。候选只有 ID 和标题，D 已记录难以区分的问题。建议与 C 确认候选展示及缩小范围的方式。上述结果不替代 R03、R11 真机验收。

## 复现

在项目根目录运行，第二条命令需连接测试设备。

~~~powershell
.\gradlew.bat :app:testDebugUnitTest --tests 'com.coursekeeper.agent.*' --tests 'com.coursekeeper.ai.AgentRuntime*' --tests 'com.coursekeeper.course.*'
.\gradlew.bat :app:connectedDebugAndroidTest '-Pandroid.testInstrumentationRunnerArguments.class=com.coursekeeper.CourseDeletionUiTest'
~~~
