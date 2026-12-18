package com.coursekeeper.agent

import com.coursekeeper.agent.query.AgentQueryTools
import com.coursekeeper.agent.query.QueryTasksParams
import com.coursekeeper.agent.query.SnapshotSource
import com.coursekeeper.agent.query.TaskItem
import com.coursekeeper.agent.query.TaskStatusFilter
import com.coursekeeper.data.DataTestBase
import com.coursekeeper.data.TaskDraft
import com.coursekeeper.data.model.TaskType
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * D 查询→写工具链路集成测试（B `02ebfa5` 只读查询 × D 写工具）。
 *
 * 同一份 Room 内存数据同时喂 [AgentQueryTools]（[SnapshotSource]）与
 * [RepositoryTaskWriteGateway]（[TaskWriteTools]）：证明 B 查询输出的
 * `id`/`version`/`dueAt` 能直接驱动 D 的预览与确认，不依赖 C 的真实
 * session/调度，也不复制 B 的查询算法。
 *
 * 契约依据：`docs/B-A02-只读查询契约-v0.1.md` §七「给 D」——
 * id/expectedVersion 必须取自 TaskItem；dueAt 为分钟口径、写侧补 `:00`；
 * 外部改版后不得复用旧 version。
 */
class QueryWriteLinkTest : DataTestBase() {

    @Test
    fun deletedBetweenQueryAndPreviewIsRejected() = runTest {
        repository.createTask(draft("已删除的报告"))
        val task = queryOneTask()
        repository.deleteTask(task.id, task.version)
        val tools = writeTools()
        val complete = tools.previewComplete(task.id, true, task.version) as TaskWritePreviewResult.Rejected
        val update = tools.previewUpdate(task.id, task.version, draft("新标题")) as TaskWritePreviewResult.Rejected
        assertEquals(TaskWriteError.NOT_FOUND, complete.failure.error)
        assertEquals(TaskWriteError.NOT_FOUND, update.failure.error)
        assertTrue(repository.snapshot().tasks.isEmpty())
    }

    @Test
    fun r03HistorySecondsAreVisibleBeforeMinuteReplacement() = runTest {
        val due = LocalDateTime.of(2026, 12, 20, 18, 30, 45)
        val task = repository.createTask(draft("历史任务").copy(dueAt = due))
        val row = queryOneTask()
        assertEquals("2026-12-20T18:30", row.dueAt)
        val preview = ready(writeTools().previewUpdate(row.id, row.version,
            draft(row.title).copy(dueAt = LocalDateTime.parse(row.dueAt))))
        assertEquals(due, repository.getTask(task.id)!!.dueAt)
        val change = preview.changes.single()
        assertEquals("2026-12-20 18:30:45", change.before)
        assertEquals("2026-12-20 18:30", change.after)
    }

    /** B 的查询工具：直接读同一份仓储快照。 */
    private fun queryTools() = AgentQueryTools(
        snapshots = SnapshotSource { repository.snapshot() },
        today = { LocalDate.now(clock) },
    )

    /** D 的写工具：真实 Repository 网关，时钟与测试时钟一致。 */
    private fun writeTools() = TaskWriteTools(
        gateway = RepositoryTaskWriteGateway(repository),
        now = { LocalDateTime.now(clock) },
    )

    private suspend fun queryOneTask(
        status: TaskStatusFilter = TaskStatusFilter.ALL,
    ): TaskItem {
        val result = queryTools().queryTasks(QueryTasksParams(status = status))
        val data = result.data ?: error("query_tasks 失败：${result.error ?: result.ambiguity}")
        return data.tasks.single()
    }

    private fun ready(result: TaskWritePreviewResult): TaskWritePreview =
        (result as? TaskWritePreviewResult.Ready)?.preview ?: error("expected Ready, got $result")

    // ------------------------------------------------ 1. 查询 id/version → 完成 → 新版本可再查

    @Test
    fun `query id and version drive complete and the new version is queryable`() = runTest {
        val task = repository.createTask(draft("实验报告"))
        val fromQuery = queryOneTask()

        assertEquals("查询与写入必须是同一份数据", task.id, fromQuery.id)
        assertEquals(task.version, fromQuery.version)
        assertFalse(fromQuery.completed)

        val tools = writeTools()
        val preview = ready(tools.previewComplete(fromQuery.id, true, fromQuery.version))
        val receipt = (tools.confirm(preview.token) as TaskWriteResult.Success).receipt

        assertEquals("回执版本 = 旧+1", fromQuery.version + 1, receipt.version)
        assertTrue(receipt.changed)

        // 再次 query 能读到新 version 与完成态（PENDING 过滤会排除已完成，故用 ALL）
        val afterWrite = queryOneTask(TaskStatusFilter.ALL)
        assertEquals(receipt.version, afterWrite.version)
        assertTrue(afterWrite.completed)
    }

    // ------------------------------------------------ 2. dueAt 分钟口径：查询 → 解析 → 与记录一致

    @Test
    fun `query dueAt uses minute format and parses back to the stored record`() = runTest {
        val due = LocalDateTime.of(2026, 12, 20, 18, 30)
        repository.createTask(draft("带截止").copy(dueAt = due))
        val fromQuery = queryOneTask()

        val wire = requireNotNull(fromQuery.dueAt)
        assertTrue("yyyy-MM-ddTHH:mm 无秒", Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}""").matches(wire))
        assertEquals("2026-12-20T18:30", wire)

        // 写侧按契约补 :00 后与 TaskRecord.dueAt 完全一致
        val parsed = LocalDateTime.parse(wire)
        assertEquals(due, parsed)
        assertEquals(due, repository.getTask(fromQuery.id)!!.dueAt)
    }

    // ------------------------------------------------ 3. 查询后外部改版：旧 version 拒写、0 覆盖

    @Test
    fun `stale query version is rejected after an external edit`() = runTest {
        val task = repository.createTask(draft("原标题"))
        val fromQuery = queryOneTask()

        // 查询之后、预览之前，用户手动改了一次
        repository.updateTask(task.id, fromQuery.version, draft("外部修改"))

        val rejected = writeTools().previewUpdate(
            fromQuery.id,
            fromQuery.version,
            draft("AI 修改"),
        ) as TaskWritePreviewResult.Rejected
        assertEquals(TaskWriteError.VERSION_CONFLICT, rejected.failure.error)

        val stored = repository.getTask(task.id)!!
        assertEquals("不覆盖外部修改", "外部修改", stored.title)
        assertEquals("外部修改产生的新版本保留", fromQuery.version + 1, stored.version)
        assertEquals(1, repository.snapshot().tasks.size)
    }

    // ------------------------------------------------ 4. 查询驱动全量替换 update

    @Test
    fun `query result drives a full replacement update without early writes`() = runTest {
        val due = LocalDateTime.of(2026, 12, 21, 9, 0)
        val task = repository.createTask(draft("原标题").copy(dueAt = due))
        val fromQuery = queryOneTask()

        // 模型侧按 TaskItem 拼出完整 draft（全量替换语义）
        val fullDraft = TaskDraft(
            title = "新标题",
            type = TaskType.LAB_REPORT,
            dueAt = fromQuery.dueAt?.let(LocalDateTime::parse),
            courseId = fromQuery.courseId,
        )
        val tools = writeTools()
        val preview = ready(tools.previewUpdate(fromQuery.id, fromQuery.version, fullDraft))

        assertEquals("预览阶段 0 写入：任务数不变", 1, repository.snapshot().tasks.size)
        assertEquals("预览阶段原字段不变", "原标题", repository.getTask(task.id)!!.title)

        val receipt = (tools.confirm(preview.token) as TaskWriteResult.Success).receipt
        val stored = repository.getTask(task.id)!!
        assertEquals("新标题", stored.title)
        assertEquals(TaskType.LAB_REPORT, stored.type)
        assertEquals(due, stored.dueAt)
        assertEquals(fromQuery.version + 1, receipt.version)
        assertEquals(fromQuery.version + 1, stored.version)
    }
}
