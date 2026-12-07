package com.coursekeeper.ai

import com.coursekeeper.agent.TaskWriteError
import com.coursekeeper.agent.TaskWriteFailure
import com.coursekeeper.agent.TaskWriteTool
import com.coursekeeper.data.WriteReceipt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

sealed interface TaskWriteConfirmationUiState {
    data object Idle : TaskWriteConfirmationUiState
    data class AwaitingUser(val handle: PendingConfirmationHandle, val summary: String) : TaskWriteConfirmationUiState {
        override fun toString(): String = "AwaitingUser(handle=$handle)"
    }
    data class Submitting(val handle: PendingConfirmationHandle) : TaskWriteConfirmationUiState
    data class Succeeded(val receipt: WriteReceipt, val summary: String) : TaskWriteConfirmationUiState {
        override fun toString(): String = "Succeeded(version=${receipt.version}, changed=${receipt.changed}, replayed=${receipt.replayed})"
    }
    data class Failed(val error: TaskWriteError?, val message: String) : TaskWriteConfirmationUiState {
        override fun toString(): String = "Failed(error=$error)"
    }
    data class Aborted(val message: String) : TaskWriteConfirmationUiState {
        override fun toString(): String = "Aborted"
    }
}

/** 不持有 Activity；同步抢占 Submitting 防双击，挂起提交不占用 UI 状态锁。 */
class TaskWriteConfirmationController(private val port: TaskWriteConfirmationPort) {
    private val stateLock = Any()
    private val mutableState = MutableStateFlow<TaskWriteConfirmationUiState>(TaskWriteConfirmationUiState.Idle)
    val state = mutableState.asStateFlow()
    private var lastHandled: PendingConfirmationHandle? = null

    fun show(handle: PendingConfirmationHandle) = synchronized(stateLock) {
        if (lastHandled === handle || mutableState.value is TaskWriteConfirmationUiState.Submitting ||
            mutableState.value is TaskWriteConfirmationUiState.AwaitingUser) return@synchronized
        lastHandled = handle
        mutableState.value = TaskWriteConfirmationUiState.AwaitingUser(handle, previewSummary(handle))
    }

    suspend fun confirm(): TaskConfirmOutcome? {
        currentCoroutineContext().ensureActive()
        val handle = synchronized(stateLock) {
            val awaiting = mutableState.value as? TaskWriteConfirmationUiState.AwaitingUser ?: return null
            mutableState.value = TaskWriteConfirmationUiState.Submitting(awaiting.handle)
            awaiting.handle
        }
        // 页面/调用协程取消也不能丢失已经越过闸门的提交回执。
        return withContext(NonCancellable) {
            val outcome = try { port.confirm(handle) }
            catch (cancel: CancellationException) {
                mutableState.value = TaskWriteConfirmationUiState.Failed(null, "确认被中断，请先核对任务状态")
                throw cancel
            } catch (_: Exception) {
                TaskConfirmOutcome.Rejected(com.coursekeeper.agent.TaskWriteResult.Failure(
                    TaskWriteFailure(TaskWriteError.INVALID_FIELD, "提交未完成，请核对任务状态后重新预览"),
                ))
            }
            synchronized(stateLock) {
                mutableState.value = when (outcome) {
                    is TaskConfirmOutcome.Committed -> TaskWriteConfirmationUiState.Succeeded(
                        outcome.result.receipt, successSummary(handle, outcome.result.receipt),
                    )
                    is TaskConfirmOutcome.Rejected -> TaskWriteConfirmationUiState.Failed(
                        outcome.result.failure.error,
                        outcome.result.failure.detail + "\n" + taskWriteErrorGuidance(outcome.result.failure.error),
                    )
                    is TaskConfirmOutcome.AbortedBeforeCommit -> TaskWriteConfirmationUiState.Aborted(outcome.reason)
                }
            }
            outcome
        }
    }

    /** 仅撤销等待用户确认的句柄；Submitting 已交给闸门决定，不伪称撤销已提交写入。 */
    suspend fun cancel(): Boolean {
        val aborted = TaskWriteConfirmationUiState.Aborted("已取消本次确认")
        val handle = synchronized(stateLock) {
            val awaiting = mutableState.value as? TaskWriteConfirmationUiState.AwaitingUser ?: return false
            mutableState.value = aborted
            awaiting.handle
        }
        return withContext(NonCancellable) {
            try { port.revoke(handle); true }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                synchronized(stateLock) {
                    if (mutableState.value === aborted) mutableState.value =
                        TaskWriteConfirmationUiState.Failed(null, "撤销未完成，请关闭 AI 后重试")
                }
                false
            }
        }
    }

    fun onInvalidated() = synchronized(stateLock) {
        if (mutableState.value is TaskWriteConfirmationUiState.AwaitingUser) {
            mutableState.value = TaskWriteConfirmationUiState.Aborted("AI 已关闭或会话已切换，请重新预览")
        }
        // Submitting 继续等待真实结果，Succeeded 保留回执。
    }

    fun dismissResult() = synchronized(stateLock) {
        if (mutableState.value !is TaskWriteConfirmationUiState.AwaitingUser &&
            mutableState.value !is TaskWriteConfirmationUiState.Submitting) mutableState.value = TaskWriteConfirmationUiState.Idle
    }
}

fun taskWriteErrorGuidance(error: TaskWriteError): String = when (error) {
    TaskWriteError.NOT_FOUND -> "任务不存在或已删除，请重新查询任务"
    TaskWriteError.VERSION_CONFLICT -> "任务已被修改，请重新查询并预览，不能覆盖新版本"
    TaskWriteError.EXPIRED_TOKEN -> "确认凭证已过期，请重新预览"
    TaskWriteError.TOKEN_MISMATCH -> "确认凭证无效、已使用或与操作不匹配，请重新预览"
    TaskWriteError.INVALID_FIELD -> "请检查任务字段，修正后重新预览"
}

internal fun previewSummary(handle: PendingConfirmationHandle): String = when (handle.modelView.tool) {
    TaskWriteTool.CREATE -> "新建任务"
    TaskWriteTool.UPDATE -> if (handle.modelView.changes.isEmpty()) "内容一致，确认仍将生成新版本" else "修改任务"
    TaskWriteTool.COMPLETE -> if (handle.modelView.changes.any { it.field == "status" && it.after == "待办" }) "恢复待办" else "标记完成"
}

internal fun successSummary(handle: PendingConfirmationHandle, receipt: WriteReceipt): String = when {
    receipt.replayed -> "该请求此前已处理，本次未重复写入"
    !receipt.changed -> "任务已是目标状态，本次没有变更"
    handle.modelView.tool == TaskWriteTool.CREATE -> "任务已创建"
    handle.modelView.tool == TaskWriteTool.UPDATE && handle.modelView.changes.isEmpty() -> "内容一致，已生成新版本（版本 ${receipt.version}）"
    handle.modelView.tool == TaskWriteTool.UPDATE -> "任务已修改"
    else -> if (handle.modelView.changes.any { it.after == "待办" }) "任务已恢复待办" else "任务已完成"
}
