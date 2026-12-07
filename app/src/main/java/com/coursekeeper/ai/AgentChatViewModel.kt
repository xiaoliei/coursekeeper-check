package com.coursekeeper.ai

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class AgentChatUiState(
    val session: AgentSessionState,
    val confirmation: TaskWriteConfirmationUiState = TaskWriteConfirmationUiState.Idle,
    val error: String? = null,
) {
    override fun toString(): String = "AgentChatUiState(sessionId=${session.sessionId}, phase=${session.phase}, messages=${session.messages.size}, confirmation=$confirmation)"
}

class AgentChatViewModel(
    private val sessionPort: AgentSessionPort,
    private val confirmationController: TaskWriteConfirmationController,
) : ViewModel() {
    private val mutableState = MutableStateFlow(AgentChatUiState(sessionPort.state.value, confirmationController.state.value))
    val uiState = mutableState.asStateFlow()
    private var sendJob: Job? = null
    private var lastPrompt: String? = null

    init {
        viewModelScope.launch {
            sessionPort.state.collect { session ->
                val previous = mutableState.value.session
                if (!session.enabled || session.sessionId != previous.sessionId || session.configRevision != previous.configRevision) {
                    confirmationController.onInvalidated()
                    lastPrompt = null
                }
                mutableState.update { it.copy(session = session) }
                session.pendingConfirmation?.let { handle ->
                    if (session.enabled && handle.sessionId == session.sessionId && handle.configRevision == session.configRevision) confirmationController.show(handle)
                }
            }
        }
        viewModelScope.launch {
            confirmationController.state.collect { state -> mutableState.update { it.copy(confirmation = state) } }
        }
    }
    fun send(prompt: String): Job? {
        val text = prompt.trim()
        val session = sessionPort.state.value
        if (text.isEmpty() || sendJob?.isActive == true || session.phase in busyPhases ||
            confirmationController.state.value is TaskWriteConfirmationUiState.Submitting) return null
        if (!session.enabled) { mutableState.update { it.copy(error = "请先配置并启用 AI") }; return null }
        lastPrompt = text
        confirmationController.dismissResult()
        return action { sessionPort.send(text) }.also { sendJob = it }
    }
    fun stop(): Job {
        sendJob?.cancel()
        return action { sessionPort.cancelCurrentRun(); confirmationController.onInvalidated() }
    }
    fun startNewSession(): Job {
        sendJob?.cancel()
        lastPrompt = null
        return action { sessionPort.startNewSession(); confirmationController.onInvalidated() }
    }
    fun retryLastPrompt(): Job? {
        val current = sessionPort.state.value
        if (current.phase != AgentRunPhase.FAILED || current.messages.lastOrNull()?.canRetry != true) return null
        return lastPrompt?.let(::send)
    }
    fun confirmPendingWrite(): Job = action {
        val handle = (confirmationController.state.value as? TaskWriteConfirmationUiState.AwaitingUser)?.handle ?: return@action
        val runId = sessionPort.state.value.activeRunId
        withContext(NonCancellable) {
            val outcome = confirmationController.confirm() ?: return@withContext
            val summary = when (outcome) {
                is TaskConfirmOutcome.Committed -> successSummary(handle, outcome.result.receipt)
                is TaskConfirmOutcome.Rejected -> taskWriteErrorGuidance(outcome.result.failure.error)
                is TaskConfirmOutcome.AbortedBeforeCommit -> "AI 已关闭或会话已变更，本次确认未提交"
            }
            report(handle, runId, summary, outcome is TaskConfirmOutcome.Committed)
        }
    }
    fun cancelPendingWrite(): Job = action {
        val handle = (confirmationController.state.value as? TaskWriteConfirmationUiState.AwaitingUser)?.handle ?: return@action
        val runId = sessionPort.state.value.activeRunId
        withContext(NonCancellable) {
            if (confirmationController.cancel()) report(handle, runId, "已取消本次写入确认", false)
        }
    }
    fun dismissConfirmationResult() = confirmationController.dismissResult()

    private suspend fun report(handle: PendingConfirmationHandle, runId: String?, summary: String, committed: Boolean) {
        val current = sessionPort.state.value
        if (current.sessionId == handle.sessionId && current.configRevision == handle.configRevision &&
            current.activeRunId == runId && current.pendingConfirmation === handle) {
            sessionPort.reportConfirmationOutcome(handle.binding, summary, committed)
        }
    }
    private fun action(block: suspend () -> Unit): Job = viewModelScope.launch {
        mutableState.update { it.copy(error = null) }
        try { block() }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { mutableState.update { it.copy(error = "操作未完成；已提交的任务结果仍保留，请核对后重试") } }
    }
    private companion object {
        val busyPhases = setOf(AgentRunPhase.WAITING_MODEL, AgentRunPhase.RUNNING_TOOLS, AgentRunPhase.AWAITING_CONFIRMATION, AgentRunPhase.COMMITTING)
    }
}
