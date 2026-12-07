package com.coursekeeper.ai

import com.coursekeeper.agent.TaskWriteError
import com.coursekeeper.agent.TaskWriteFailure
import com.coursekeeper.agent.TaskWriteResult
import com.coursekeeper.agent.TaskWriteTools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** R08：先取得锁且校验通过的确认允许完成；后到的关闭等待这笔提交结束。 */
class GatedTaskWriteConfirmationPort(
    private val tools: TaskWriteTools,
    initialEnabled: Boolean = false,
    initialSessionId: String = "",
    initialConfigRevision: Long = 0L,
) : TaskWriteConfirmationPort {
    private val commitMutex = Mutex()
    private var enabled = initialEnabled
    private var sessionId = initialSessionId
    private var configRevision = initialConfigRevision

    override suspend fun invalidateAll(newEnabled: Boolean, newSessionId: String, newConfigRevision: Long) {
        commitMutex.withLock {
            enabled = newEnabled
            sessionId = newSessionId
            configRevision = newConfigRevision
            tools.revokeAll()
        }
    }

    override suspend fun revoke(handle: PendingConfirmationHandle): Boolean = commitMutex.withLock {
        tools.revoke(handle.rawPreviewForConfirm().token)
    }

    override suspend fun confirm(handle: PendingConfirmationHandle): TaskConfirmOutcome = commitMutex.withLock {
        if (!enabled || sessionId != handle.sessionId || configRevision != handle.configRevision) {
            return@withLock TaskConfirmOutcome.AbortedBeforeCommit("AI 已关闭或会话已切换，操作已取消，未写入数据")
        }
        withContext(NonCancellable) {
            try {
                val raw = handle.rawPreviewForConfirm()
                when (val result = tools.confirm(raw.token, handle.binding)) {
                    is TaskWriteResult.Success -> TaskConfirmOutcome.Committed(result)
                    is TaskWriteResult.Failure -> TaskConfirmOutcome.Rejected(result)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // 不透传存储异常及其 message，防止日志、路径或凭证混入界面。
                TaskConfirmOutcome.Rejected(TaskWriteResult.Failure(TaskWriteFailure(
                    TaskWriteError.INVALID_FIELD, "提交未完成，请先核对任务状态，再重新预览。",
                )))
            }
        }
    }
}
