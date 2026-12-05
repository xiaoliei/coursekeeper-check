# C 收尾验证：导入中断、正式包不落盘、弱网与统计确认（2026-12-05）

- 设备：REDMI K80 `24117RK2CC`（`zorn`），Android 17 / API 37
- 包：`com.coursekeeper` 0.2.0（versionCode 2）；debug 与 release 均用本机 debug 签名，`install -r` 覆盖安装保留数据
- 账号：C 本人；学校会话有效
- 代码基线：`main a932850`（含 C 的 P2 收尾与 20 条核验轮转用例）
- 数据基线：任务 21、课程 10、已完成 16（`completedAt` 非空）

## 一、C-01：导入中断 / 旋转

代码未改（2026-11-17 的取消复位逻辑）；本轮补真机三条中断路径。

| 场景 | 操作 | 结果 |
| --- | --- | --- |
| 旋转 | 「重新登录」→ 进入「正在读取学校数据」后旋转到横屏 | 旋转后短时间内仍显示「正在读取」；同步取消完成后回到「学校连接」（已连接、可重新登录），**不再停在正在读取**；App 未崩溃 |
| 系统返回 | 导入中按返回键 | 弹层关闭，App 仍在首页前台；重新点「学校」→「学校连接」，不是「正在读取」 |
| 关闭 | 导入中点「关闭」 | 重新点「学校」→「学校连接」，不是「正在读取」 |
| 正常重登 | 不打断，等待导入完成 | 显示「导入完成」；任务 21 / 课程 10 / 已完成 16 不变 |

三条中断路径前后数据库计数均为 **21 / 10 / 16**，无丢任务、无重复、无新增失败记录。恢复态截图：[02-school-connected-recovered.png](02-school-connected-recovered.png)。

边界：旋转会取消当次导入（弹层协程随界面销毁），复位到可选校/重登状态；用户需再点一次「重新登录」，这是既有口径，不在本轮改代码。

## 二、C-02：正式包不保存原始页面

- `assembleRelease` 通过（离线环境跳过 lint；lint 仅缺缓存，与产物无关）。
- 产物 `app-release.apk`：`android:debuggable` 属性 **0 处**；同代码 debug 包为 **1 处**（`aapt2 dump xmltree`）。`run-as com.coursekeeper` 返回 `package not debuggable`。
- 为覆盖安装验证，release 临时用本机 debug 签名（仅本机验证，不改仓库构建配置；正式发布仍应使用正式签名）。
- 安装 release 后启动 → 走代理刷新同步，代理记录 `CONNECT jw.stu.edu.cn:443`、`CONNECT my.stu.edu.cn:443`；同步结束 `sync_records` 两模块均 `IDLE`、`errorCode=null`。
- 原始页面目录 `sync-debug`：同步前 **368** 个文件，release 同步后仍 **368** 个，最新文件时间未变（17:21）。
- 弱网（见第三节）下同样保持 **368**，release 全程未写原始网页。

## 三、弱网与大量作业核验

### 3.1 弱网

- 方法：PC 起 HTTP/HTTPS CONNECT 代理（每块 0.35s 延迟），`adb reverse tcp:8888` + 设备全局代理 `127.0.0.1:8888`；release 包在有效会话下刷新同步。
- 结果：点刷新后 **23.3s** 回到空闲，提示「同步完成」；任务 21 / 课程 10 / 已完成 16 不变；`sync_records` 两模块 `IDLE`、无错误；`sync-debug` 仍 368（release 不落盘）。
- 说明：24s 软预算把首页/快照/补抓/核验的总耗时压在 E 的 30s 模块超时内；本次 23.3s 是含代理延迟的端到端观测，不是硬上限承诺。

### 3.2 大量作业核验

- 设备账号当前 `schoolSubmission=SUBMITTED` 仅 4 条，无法在真机构造「超过 8 条」的样本；本轮用 JVM 用例覆盖：20 条 `SUBMITTED` 在 3 轮同步内被轮转全部核验（`manySubmittedTasksAreCoveredAcrossThreeSyncs`）。
- 设备侧验证的是同一条链路的正常规模：详情核验、索引页核验、同步完成、数据不变；超预算时单轮记 `UNKNOWN`（不自动完成）由单测锁定。

## 四、统计规则确认

- 已在《[统计口径-v1.0-全组勾选单](../../统计口径-v1.0-全组勾选单.md)》C 行勾选「同意」。
- 依据：学校侧 `dueAt` 缺失就是截止待定，不进周窗口/时间类规则；只有详情核验后的 `SUBMITTED` 才写 `completedAt=同步时刻`，草稿与未提交不会计入完成；日期按设备本地时区、00:00 日界，与 C 的解析口径一致。

## 五、产物与限制

- release 产物：9,201,898 B，SHA-256 `17AC4F93…7DB47`；debug 包仍保持可调试，用于后续取证。
- 本机验证用的 release 是 debug 签名，不能替代正式签名/正式渠道包；正式包不落盘的最终结论以 `debuggable=false` + 本文件的真机同步证据为准。
- 弱网为 USB 代理逐块延迟，不等同于运营商高丢包/高抖动；未做丢包测试。
- 设备账号只有 4 条 `SUBMITTED`，「>8 条」只在 JVM 层覆盖。

## 六、原始记录

- [release-info.txt](release-info.txt)：APK 大小/哈希、manifest `debuggable` 计数、签名证书。
- [proxy-c02.log](proxy-c02.log)：release 同步的 CONNECT 记录。
- [proxy-weak.log](proxy-weak.log)：弱网同步的 CONNECT 记录（含系统进程小米服务，非本 App）。
- 设备原始数据库、截图原图只留本机，未入仓。
