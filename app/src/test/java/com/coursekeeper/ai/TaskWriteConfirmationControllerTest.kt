package com.coursekeeper.ai

import com.coursekeeper.agent.*
import com.coursekeeper.data.DataTestBase
import com.coursekeeper.data.TaskDraft
import com.coursekeeper.data.WriteReceipt
import com.coursekeeper.data.model.RecordSource
import com.coursekeeper.data.model.TaskType
import com.coursekeeper.demo.ai.DemoTaskWriteGateway
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime

@OptIn(ExperimentalCoroutinesApi::class)
class TaskWriteConfirmationControllerTest {
    private class CountingPort : TaskWriteConfirmationPort {
        var confirms = 0
        var revokes = 0
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        override suspend fun confirm(handle: PendingConfirmationHandle): TaskConfirmOutcome {
            confirms++; entered.complete(Unit); release.await()
            return TaskConfirmOutcome.Committed(TaskWriteResult.Success(WriteReceipt("created", 1, true)))
        }
        override suspend fun revoke(handle: PendingConfirmationHandle): Boolean { revokes++; return true }
        override suspend fun invalidateAll(newEnabled: Boolean, newSessionId: String, newConfigRevision: Long) = Unit
    }
    private suspend fun handle(tools: TaskWriteTools): PendingConfirmationHandle {
        val preview = (tools.previewCreate(TaskDraft("确认任务", TaskType.HOMEWORK)) as TaskWritePreviewResult.Ready).preview
        return PendingConfirmationHandle(preview, "session", 1)
    }

    @Test fun `concurrent double click submits once and invalidation preserves receipt`() = runTest {
        val port = CountingPort()
        val controller = TaskWriteConfirmationController(port)
        controller.show(handle(TaskWriteTools(DemoTaskWriteGateway())))
        val first = async { controller.confirm() }
        port.entered.await()
        val second = async { controller.confirm() }
        assertNull(second.await())
        controller.onInvalidated()
        assertTrue(controller.state.value is TaskWriteConfirmationUiState.Submitting)
        port.release.complete(Unit)
        assertTrue(first.await() is TaskConfirmOutcome.Committed)
        assertEquals(1, port.confirms)
        val receipt = controller.state.value
        controller.onInvalidated()
        assertEquals(receipt, controller.state.value)
        assertTrue(receipt is TaskWriteConfirmationUiState.Succeeded)
    }

    @Test fun `cancel revokes without confirming and cannot be submitted afterwards`() = runTest {
        val port = CountingPort()
        val controller = TaskWriteConfirmationController(port)
        controller.show(handle(TaskWriteTools(DemoTaskWriteGateway())))
        assertTrue(controller.cancel())
        assertFalse(controller.cancel())
        assertNull(controller.confirm())
        assertEquals(1, port.revokes)
        assertEquals(0, port.confirms)
        assertTrue(controller.state.value is TaskWriteConfirmationUiState.Aborted)
    }

    @Test fun `R08 disable before acquiring gate aborts with zero writes`() = runTest {
        var writes = 0
        val gateway = object : TaskWriteGateway by DemoTaskWriteGateway() {
            override suspend fun create(draft: TaskDraft, requestId: String): WriteReceipt {
                writes++; return WriteReceipt("unexpected", 1, true)
            }
        }
        val tools = TaskWriteTools(gateway)
        val gate = GatedTaskWriteConfirmationPort(tools, true, "session", 1)
        val pending = handle(tools)
        val disabled = CompletableDeferred<Unit>()
        val close = launch { gate.invalidateAll(false, "session", 1); disabled.complete(Unit) }
        val submit = async { disabled.await(); gate.confirm(pending) }
        assertTrue(submit.await() is TaskConfirmOutcome.AbortedBeforeCommit)
        close.join()
        assertEquals(0, writes)
    }

    @Test fun `R08 disable during commit waits and preserves completed write`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var writes = 0
        val memory = DemoTaskWriteGateway()
        val gateway = object : TaskWriteGateway by memory {
            override suspend fun create(draft: TaskDraft, requestId: String): WriteReceipt {
                entered.complete(Unit); release.await()
                return memory.create(draft, requestId).also { writes++ }
            }
        }
        val tools = TaskWriteTools(gateway)
        val gate = GatedTaskWriteConfirmationPort(tools, true, "session", 1)
        val controller = TaskWriteConfirmationController(gate)
        controller.show(handle(tools))
        val submit = async { controller.confirm() }
        entered.await()
        val close = async { gate.invalidateAll(false, "next-session", 2) }
        runCurrent()
        assertFalse(close.isCompleted)
        controller.onInvalidated()
        assertTrue(controller.state.value is TaskWriteConfirmationUiState.Submitting)
        release.complete(Unit)
        assertTrue(submit.await() is TaskConfirmOutcome.Committed)
        close.await()
        controller.onInvalidated()
        assertTrue(controller.state.value is TaskWriteConfirmationUiState.Succeeded)
        assertEquals(1, writes)
        assertEquals(3, memory.snapshot().tasks.size)
        assertTrue(gate.confirm(handle(tools)) is TaskConfirmOutcome.AbortedBeforeCommit)
        assertEquals(1, writes)
    }

    @Test fun `every confirmation state redacts tokens and mismatch is not expiry`() = runTest {
        val handle = handle(TaskWriteTools(DemoTaskWriteGateway()))
        val token = handle.rawPreviewForConfirm().token
        val states = listOf(
            TaskWriteConfirmationUiState.Idle,
            TaskWriteConfirmationUiState.AwaitingUser(handle, token),
            TaskWriteConfirmationUiState.Submitting(handle),
            TaskWriteConfirmationUiState.Succeeded(WriteReceipt("id", 1, true), token),
            TaskWriteConfirmationUiState.Failed(TaskWriteError.TOKEN_MISMATCH, token),
            TaskWriteConfirmationUiState.Aborted(token),
        )
        assertFalse(handle.toString().contains(token))
        states.forEach { assertFalse(it.toString().contains(token)) }
        TaskWriteError.entries.forEach { assertTrue(taskWriteErrorGuidance(it).isNotBlank()) }
        assertFalse(taskWriteErrorGuidance(TaskWriteError.TOKEN_MISMATCH).contains("过期"))
        assertTrue(taskWriteErrorGuidance(TaskWriteError.EXPIRED_TOKEN).contains("过期"))
    }
}

/** 继承仓内 Robolectric + 内存 Room 范式，真实走 RepositoryTaskWriteGateway。 */
class TaskWriteConfirmationRoomTest : DataTestBase() {
    private fun tools() = TaskWriteTools(RepositoryTaskWriteGateway(repository), { LocalDateTime.now(clock) })
    private fun ready(result: TaskWritePreviewResult) = (result as TaskWritePreviewResult.Ready).preview
    private fun controller(tools: TaskWriteTools, preview: TaskWritePreview) =
        TaskWriteConfirmationController(GatedTaskWriteConfirmationPort(tools, true, "room", 1)).also {
            it.show(PendingConfirmationHandle(preview, "room", 1))
        }

    @Test fun `confirmed create is stored as AGENT and receipt remains after invalidation`() = runTest {
        val tools = tools()
        val controller = controller(tools, ready(tools.previewCreate(draft("Agent 作业"))))
        assertTrue(repository.snapshot().tasks.isEmpty())
        val result = controller.confirm() as TaskConfirmOutcome.Committed
        assertEquals(RecordSource.AGENT, repository.getTask(result.result.receipt.id)!!.source)
        assertEquals(1, repository.snapshot().tasks.size)
        controller.onInvalidated()
        assertTrue(controller.state.value is TaskWriteConfirmationUiState.Succeeded)
    }

    @Test fun `clearing due time highlights null and warns before cancelling reminders`() = runTest {
        val task = repository.createTask(draft("有截止").copy(dueAt = LocalDateTime.now(clock).plusDays(2)))
        val tools = tools()
        val preview = ready(tools.previewUpdate(task.id, task.version, draft("有截止").copy(dueAt = null)))
        val change = preview.changes.single { it.field == "dueAt" }
        assertNotNull(change.before)
        assertNull(change.after)
        assertTrue(preview.risks.any { "提醒将取消" in it })
        assertNotNull(repository.getTask(task.id)!!.dueAt)
        assertTrue(controller(tools, preview).confirm() is TaskConfirmOutcome.Committed)
        assertNull(repository.getTask(task.id)!!.dueAt)
    }

    @Test fun `external update causes version conflict without overwriting`() = runTest {
        val task = repository.createTask(draft("原始"))
        val tools = tools()
        val controller = controller(tools, ready(tools.previewUpdate(task.id, task.version, draft("AI 修改"))))
        repository.updateTask(task.id, task.version, draft("外部修改"))
        val result = controller.confirm() as TaskConfirmOutcome.Rejected
        assertEquals(TaskWriteError.VERSION_CONFLICT, result.result.failure.error)
        assertEquals(TaskWriteError.VERSION_CONFLICT, (controller.state.value as TaskWriteConfirmationUiState.Failed).error)
        assertEquals("外部修改", repository.getTask(task.id)!!.title)
        assertEquals(task.version + 1, repository.getTask(task.id)!!.version)
    }

    @Test fun `expired preview fails without inserting a task`() = runTest {
        val tools = tools()
        val controller = controller(tools, ready(tools.previewCreate(draft())))
        clock.current = clock.current.plusSeconds(301)
        val result = controller.confirm() as TaskConfirmOutcome.Rejected
        assertEquals(TaskWriteError.EXPIRED_TOKEN, result.result.failure.error)
        assertTrue(repository.snapshot().tasks.isEmpty())
    }
}
