package com.coursekeeper.data

import com.coursekeeper.agent.*
import com.coursekeeper.data.model.*
import com.coursekeeper.data.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime

/** R05：真实写工具、Repository 与学校同步共享同一份 Room 数据。 */
class AgentSyncIsolationTest : DataTestBase() {
    private fun tools() = TaskWriteTools(RepositoryTaskWriteGateway(repository), { LocalDateTime.now(clock) })
    private fun ready(result: TaskWritePreviewResult) = (result as TaskWritePreviewResult.Ready).preview

    @Test fun schoolAndManualUpdatesBothInvalidatePreviouslyPreviewedAgentWrites() = runTest {
        val adapter = FakeAdapter().apply { taskResult = ModuleResult.Success(listOf(ImportedTask("t", draft()))) }
        val sync = coordinator(adapter)
        sync.synchronize()
        val original = repository.snapshot().tasks.single()
        val agent = tools()
        val old = ready(agent.previewUpdate(original.id, original.version, draft("AI 标题")))
        adapter.taskResult = ModuleResult.Success(listOf(ImportedTask("t", draft("学校新标题"))))
        sync.synchronize(true)
        assertEquals(TaskWriteError.VERSION_CONFLICT, (agent.confirm(old.token) as TaskWriteResult.Failure).failure.error)
        val updated = repository.getTask(original.id)!!
        assertEquals("学校新标题", updated.title)
        val newer = ready(agent.previewComplete(updated.id, true, updated.version))
        repository.updateTask(updated.id, updated.version, draft("用户新标题"))
        assertEquals(TaskWriteError.VERSION_CONFLICT, (agent.confirm(newer.token) as TaskWriteResult.Failure).failure.error)
        val final = repository.getTask(original.id)!!
        assertEquals("用户新标题", final.title)
        assertNull(final.completedAt)
        assertEquals(original.version + 2, final.version)
    }

    @Test fun agentThenManualEditDuringSchoolFetchPreservesNewestLocalData() = runTest {
        val adapter = FakeAdapter().apply { taskResult = ModuleResult.Success(listOf(ImportedTask("t", draft()))) }
        val sync = coordinator(adapter)
        sync.synchronize()
        val original = repository.snapshot().tasks.single()
        val agent = tools()
        val preview = ready(agent.previewUpdate(original.id, original.version, draft("AI 确认修改")))
        adapter.taskResult = ModuleResult.Success(listOf(ImportedTask("t", draft("学校迟到内容"))))
        adapter.beforeTasks = {
            val committed = (agent.confirm(preview.token) as TaskWriteResult.Success).receipt
            repository.updateTask(original.id, committed.version, draft("用户最后修改"))
        }
        // 回调访问 Room 的真实执行器，不能让测试虚拟时钟提前触发模块超时。
        val result = withContext(Dispatchers.Default) { sync.synchronize(true) } as SyncRunResult.Finished
        val record = result.summary.modules.single { it.module == SyncModule.TASKS }
        assertEquals(SyncStatus.IDLE, record.status)
        assertEquals(1, record.protectedCount)
        val final = repository.getTask(original.id)!!
        assertEquals("用户最后修改", final.title)
        assertTrue(final.manualDirty)
        assertEquals(original.version + 2, final.version)
        assertTrue(agent.confirm(preview.token) is TaskWriteResult.Failure)
        assertEquals(final, repository.getTask(original.id))
    }

    @Test fun concurrentManualAndAgentWritersHaveExactlyOneWinner() = runTest {
        val original = repository.createTask(draft())
        val agent = tools()
        val preview = ready(agent.previewUpdate(original.id, original.version, draft("AI 修改")))
        val start = CompletableDeferred<Unit>()
        val manual = async(Dispatchers.Default) { start.await(); runCatching { repository.updateTask(original.id, original.version, draft("手动修改")) } }
        val ai = async(Dispatchers.Default) { start.await(); agent.confirm(preview.token) }
        start.complete(Unit)
        val manualResult = manual.await()
        val agentResult = ai.await()
        assertEquals(1, listOf(manualResult.isSuccess, agentResult is TaskWriteResult.Success).count { it })
        if (manualResult.isFailure) assertEquals(DataError.VERSION_CONFLICT, (manualResult.exceptionOrNull() as DataException).code)
        if (agentResult is TaskWriteResult.Failure) assertEquals(TaskWriteError.VERSION_CONFLICT, agentResult.failure.error)
        val final = repository.getTask(original.id)!!
        assertEquals(original.version + 1, final.version)
        assertEquals(if (manualResult.isSuccess) "手动修改" else "AI 修改", final.title)
    }
}
