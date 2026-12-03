# C 修复与真机验证：提交栏有文件但无「已提交」字样（2026-12-03 晚）

- 起因：D 第三次复验（`ab7bb9b`）补记缺口——老模块已提交页只列文件、**没有「已提交」字样**，解析返回 null，任务一直显示「已逾期」。
- 设备：REDMI K80 `24117RK2CC`（Android 17 / API 37），`install -r` 保留数据
- 版本：`ab7bb9b` + 本次解析修复（未提交前的构建），21 条任务 / 10 门课

## 一、修法

`MyStuTaskParser.parseTaskDetail` 增加一条判据：提交区存在提交文件链接即 `SUBMITTED`。

```text
pluginfile.php/<course>/mod_assign(ment)/submission/<id>/<file>
```

顺序：`没有提交任何文件/未提交/没有作业` → `NOT_SUBMITTED`；`草稿` → `DRAFT`（草稿箱也可能有文件，不判已提交）；
有提交文件链接 → `SUBMITTED`；`已提交` 文案 → `SUBMITTED`；其余 null（保守）。

D 的两个脱敏样例已入测试资源：`mystu-detail-submitted-files.html`（有文件、无文案）、`mystu-detail-unsubmitted.html`（无文件）。

## 二、真机结果

| # | 检查项 | 结果 |
|---|---|---|
| 1 | 修复前 | `软件工程实验报告一`（306298）显示「已逾期 · 11/8 23:59」（`01-before-overdue.png`） |
| 2 | 同步 | 登录恢复后一次同步成功：TASKS `inserted=0, updated=1, protected=9`，`status=IDLE` |
| 3 | 修复后（待办） | 报告一从待办消失，待办 7 → **6**（`02-after-pending.png`） |
| 4 | 修复后（已完成） | 报告一出现在「已完成」，`schoolSubmission=SUBMITTED`、`completedAt=2026-12-03T21:09:14`、`version=4`（`03-after-done.png`） |
| 5 | 保护不变 | 手动完成/`manualDirty` 任务（第一章、第二章、前端、js、Web第三次等）原样；`protected=9` |
| 6 | 其他逾期项 | `实验二及实验三补交`、`报告4及5` 仍待办：前者详情页确为「没有提交任何文件」，后者未截止 |

DB 逐字段核对（本机 `device-evidence/2026-12-03-t7/after.db`）：

```
306298  软件工程实验报告一
  dueAt=2026-11-08T23:59  schoolSubmission=SUBMITTED
  completedAt=2026-12-03T21:09:14  sourceCourseName=[2026秋] 软件工程 杨晓毅/蔡浩  version=4
```

## 三、边界

- 只认「提交区有文件」或页面出现「已提交」；没有文件、也没有文案的在线文本提交仍按未知处理（不猜）。
- 草稿优先：草稿页即使有文件链接也保持 `DRAFT`。
- 该修复只影响解析；`manualDirty` / `completedAt != null` 的整条保护不变。

## 四、D 第四轮 P3：草稿作用域收紧（同日晚）

D 提出：`草稿` 在整页文本匹配且排在文件链接前，若已提交页的帮助文案/导航出现「草稿」，会误判 `DRAFT` → 漏自动完成。按 D 的约束只缩范围、不换序：

- `草稿` 只在提交控件区块（`#userfiles`、`class~=submissionstatus`）内判定；
- 判定顺序不变：未提交 → 草稿 → 文件链接 → 已提交；
- 新增构造用例：正文含「草稿」但提交区有文件 → `SUBMITTED`；
- 真机回归（22:00 同步）：`TASKS inserted=0, updated=0, protected=10`，报告一保持已完成（version 4）、309125 仍 `NOT_SUBMITTED`，无回归。

## 五、文件

| 文件 | 内容 |
|---|---|
| `01-before-overdue.png` | 修复前：报告一显示「已逾期 · 11/8 23:59」 |
| `02-after-pending.png` | 修复后：待办 6 项，报告一已移出 |
| `03-after-done.png` | 修复后：报告一在「已完成」，共 15 项 |

本机原始证据（不入仓）：`device-evidence/2026-12-03-t7/`（DB、UI dump、截图）。
