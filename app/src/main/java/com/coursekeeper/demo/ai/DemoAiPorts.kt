package com.coursekeeper.demo.ai

import com.coursekeeper.ai.*
import com.coursekeeper.agent.*
import com.coursekeeper.data.*
import com.coursekeeper.data.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalDateTime
import java.util.concurrent.atomic.AtomicLong

/** 离线演示：模拟持久化也只在内存中，不连接网络、Keystore 或用户数据库。 */
class DemoAiBundle {
    private val now = LocalDateTime.of(2026, 12, 7, 9, 0)
    val taskGateway = DemoTaskWriteGateway { now }
    private val tokenIds = AtomicLong()
    val taskWriteTools = TaskWriteTools(taskGateway, { now }, { "demo-token-${tokenIds.incrementAndGet()}" })
    val confirmationPort: TaskWriteConfirmationPort = GatedTaskWriteConfirmationPort(taskWriteTools)
    private val configState = MutableStateFlow(AiConfigSnapshot())
    private val session = DemoSession()
    private val settings = DemoSettings()
    val configPort: AiConfigPort = settings
    val credentialPort: CredentialUiPort = settings
    val probePort: AiProbePort = settings
    val sessionPort: AgentSessionPort = session

    private inner class DemoSettings : AiConfigPort, CredentialUiPort, AiProbePort {
        override val config = configState.asStateFlow()
        private val mutex = Mutex()
        private var key = charArrayOf()
        // 仅模拟密文是否存在；不表示真实加密存储。
        private var simulatedDiskCopy: CharArray? = null
        private val attempts = mutableMapOf<AiProbeKind, Long>()

        private fun discardKey() { key.fill('\u0000'); key = charArrayOf(); simulatedDiskCopy?.fill('\u0000'); simulatedDiskCopy = null }
        private fun migrate(mode: ApiKeySaveMode) {
            simulatedDiskCopy?.fill('\u0000')
            simulatedDiskCopy = if (mode == ApiKeySaveMode.ENCRYPTED_PERSISTENT && key.isNotEmpty()) key.copyOf() else null
        }
        private fun status(mode: ApiKeySaveMode) = when {
            key.isEmpty() -> CredentialStatus.MISSING
            mode == ApiKeySaveMode.SESSION_ONLY -> CredentialStatus.SESSION_ONLY
            else -> CredentialStatus.ENCRYPTED_SAVED
        }
        private fun AiConfigSnapshot.invalidate() = copy(revision = revision + 1, enabled = false,
            lastVerifiedConnectionRevision = null, lastVerifiedToolsRevision = null, recoveryErrorMessage = null)

        private suspend fun change(block: () -> AiConfigSnapshot): Result<AiConfigSnapshot> = try {
            val updated = mutex.withLock { block().also { configState.value = it } }
            session.onConfigOrEnabledChanged(updated.revision, updated.enabled)
            Result.success(updated)
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { Result.failure(IllegalStateException("配置操作失败，请检查输入或重新读取当前配置")) }

        override suspend fun saveConfig(draft: AiConfigDraft): Result<AiConfigSnapshot> = change {
            val endpoint = normalizeAiBaseUrl(draft.baseUrl).getOrThrow()
            require(draft.modelName.isNotBlank())
            val old = configState.value
            val endpointChanged = endpoint.normalizedEndpoint != old.normalizedEndpoint
            val changed = endpointChanged || draft.protocol != old.protocol || draft.modelName.trim() != old.modelName || draft.saveMode != old.saveMode
            if (endpointChanged) discardKey()
            migrate(draft.saveMode)
            val base = if (changed) old.invalidate() else old
            base.copy(protocol = draft.protocol, baseUrl = endpoint.baseUrl, normalizedEndpoint = endpoint.normalizedEndpoint,
                targetHost = endpoint.targetHost, modelName = draft.modelName.trim(), saveMode = draft.saveMode,
                credentialStatus = status(draft.saveMode), maskedKeyHint = if (key.isEmpty()) null else maskApiKey(String(key)),
                consentedEndpoint = if (endpointChanged) null else old.consentedEndpoint)
        }
        override suspend fun recordConsent(normalizedEndpoint: String, expectedRevision: Long): Result<AiConfigSnapshot> = change {
            val current = configState.value
            require(current.revision == expectedRevision && normalizedEndpoint.isNotBlank() && normalizedEndpoint == current.normalizedEndpoint)
            current.copy(consentedEndpoint = normalizedEndpoint)
        }
        override suspend fun saveKey(key: SecretKeyInput, saveMode: ApiKeySaveMode, expectedRevision: Long): Result<AiConfigSnapshot> = try {
            change {
                val current = configState.value
                require(current.revision == expectedRevision && current.normalizedEndpoint.isNotBlank() && !key.isBlank())
                val replacement = key.peekForAuth().toCharArray()
                discardKey()
                this.key = replacement
                migrate(saveMode)
                current.invalidate().copy(saveMode = saveMode, credentialStatus = status(saveMode), maskedKeyHint = maskApiKey(String(replacement)))
            }
        } finally { key.wipe() }
        override suspend fun clearKey(): Result<AiConfigSnapshot> = change {
            discardKey()
            configState.value.invalidate().copy(credentialStatus = CredentialStatus.MISSING, maskedKeyHint = null)
        }
        override suspend fun setEnabled(enabled: Boolean): Result<AiConfigSnapshot> = change {
            val current = configState.value
            require(!enabled || current.isCurrentRevisionVerifiedForAgent)
            current.copy(enabled = enabled)
        }
        override suspend fun testConnection(configRevision: Long) = probe(AiProbeKind.CONNECTION, configRevision)
        override suspend fun testToolCalling(configRevision: Long) = probe(AiProbeKind.TOOL_CALLING, configRevision)

        private suspend fun probe(kind: AiProbeKind, revision: Long): AiProbeResult {
            val attempt = mutex.withLock { ((attempts[kind] ?: 0) + 1).also { attempts[kind] = it } }
            yield() // 让本地 UI/测试能够在完成前取消，不产生任何网络调用。
            val result = mutex.withLock {
                currentCoroutineContext().ensureActive()
                val current = configState.value
                val code = when {
                    revision != current.revision || attempts[kind] != attempt -> AiProbeErrorCode.STALE_CONFIG
                    current.normalizedEndpoint.isBlank() || current.modelName.isBlank() -> AiProbeErrorCode.INVALID_URL
                    !current.hasUsableCredential -> AiProbeErrorCode.MISSING_KEY
                    !current.hasConsentedCurrentEndpoint -> AiProbeErrorCode.CONSENT_REQUIRED
                    String(key).contains("invalid", true) -> AiProbeErrorCode.AUTH_FAILED
                    String(key).contains("quota", true) -> AiProbeErrorCode.QUOTA_EXCEEDED
                    kind == AiProbeKind.TOOL_CALLING && current.modelName.contains("no-tools", true) -> AiProbeErrorCode.TOOL_CALL_UNSUPPORTED
                    else -> null
                }
                if (code != null) {
                    if (revision == current.revision && attempts[kind] == attempt) configState.value =
                        if (kind == AiProbeKind.CONNECTION) current.copy(enabled = false, lastVerifiedConnectionRevision = null)
                        else current.copy(enabled = false, lastVerifiedToolsRevision = null)
                    AiProbeResult.Failed(kind, revision, code, when (code) {
                        AiProbeErrorCode.AUTH_FAILED -> "密钥鉴权失败，请替换密钥"
                        AiProbeErrorCode.QUOTA_EXCEEDED -> "服务账户额度不足"
                        AiProbeErrorCode.TOOL_CALL_UNSUPPORTED -> "模型不支持工具调用，不能启用 Agent"
                        AiProbeErrorCode.CONSENT_REQUIRED -> "请先确认接收方与费用告知"
                        AiProbeErrorCode.STALE_CONFIG -> "配置已变更，请重新测试"
                        else -> "请先保存有效配置与密钥"
                    }, false)
                } else {
                    configState.value = if (kind == AiProbeKind.CONNECTION) current.copy(lastVerifiedConnectionRevision = revision)
                        else current.copy(lastVerifiedToolsRevision = revision)
                    AiProbeResult.Passed(kind, revision, 0, usage(current), if (kind == AiProbeKind.CONNECTION) "演示连接通过" else "演示工具能力通过")
                }
            }
            val latest = configState.value
            session.onConfigOrEnabledChanged(latest.revision, latest.enabled)
            return result
        }
    }

    private fun usage(config: AiConfigSnapshot): TokenUsage? = if (config.modelName.contains("no-usage", true)) null else TokenUsage(8, 2, 10)

    private inner class DemoSession : AgentSessionPort {
        private val mutex = Mutex()
        private val ids = AtomicLong()
        private val mutableState = MutableStateFlow(AgentSessionState("demo-session-0", 0, false))
        override val state = mutableState.asStateFlow()
        private var activeJob: Job? = null

        override suspend fun onConfigOrEnabledChanged(configRevision: Long, enabled: Boolean) {
            mutex.withLock {
                val config = configState.value
                if (config.revision != configRevision || config.enabled != enabled) return
                if (state.value.configRevision == configRevision && state.value.enabled == enabled) return
                activeJob?.cancel()
                val id = "demo-session-${ids.incrementAndGet()}"
                confirmationPort.invalidateAll(enabled, id, configRevision)
                mutableState.value = AgentSessionState(id, configRevision, enabled)
            }
        }
        override suspend fun startNewSession(reason: String?) = reset(clearMessages = true)
        override suspend fun cancelCurrentRun() = reset(clearMessages = false)
        private suspend fun reset(clearMessages: Boolean) {
            mutex.withLock {
                activeJob?.cancel()
                val old = state.value
                val id = "demo-session-${ids.incrementAndGet()}"
                confirmationPort.invalidateAll(old.enabled, id, old.configRevision)
                mutableState.value = old.copy(sessionId = id, activeRunId = null, pendingConfirmation = null,
                    phase = if (clearMessages) AgentRunPhase.IDLE else AgentRunPhase.CANCELLED,
                    messages = if (clearMessages) emptyList() else old.messages, statusHint = null, lastError = null,
                    modelRequestCountInRun = 0, toolRoundCountInRun = 0)
            }
        }
        override suspend fun reportConfirmationOutcome(binding: TaskWriteBinding, outcomeSummary: String, committed: Boolean) {
            mutex.withLock {
                val current = state.value
                if (current.pendingConfirmation?.binding != binding) return
                mutableState.value = current.copy(pendingConfirmation = null, phase = AgentRunPhase.IDLE,
                    messages = current.messages + message(AgentMessageRole.SYSTEM_NOTICE, outcomeSummary), statusHint = null)
            }
        }

        override suspend fun send(prompt: String) {
            val ownerJob = currentCoroutineContext()[Job]
            val start = mutex.withLock {
                val current = state.value
                check(current.enabled && configState.value.isCurrentRevisionVerifiedForAgent)
                check(current.phase !in setOf(AgentRunPhase.WAITING_MODEL, AgentRunPhase.RUNNING_TOOLS, AgentRunPhase.AWAITING_CONFIRMATION, AgentRunPhase.COMMITTING))
                activeJob = ownerJob
                current.copy(activeRunId = "demo-run-${ids.incrementAndGet()}", phase = AgentRunPhase.WAITING_MODEL,
                    messages = current.messages + message(AgentMessageRole.USER, prompt), pendingConfirmation = null,
                    lastError = null, modelRequestCountInRun = 1, toolRoundCountInRun = 0).also { mutableState.value = it }
            }
            var issued: PendingConfirmationHandle? = null
            try {
                yield()
                val error = when {
                    "限流" in prompt -> AiProbeErrorCode.RATE_LIMITED
                    "超时" in prompt -> AiProbeErrorCode.NETWORK_OR_TIMEOUT
                    else -> null
                }
                val clarify = "下周三" in prompt || "重名" in prompt
                var preview: TaskWritePreviewResult? = null
                var trace: String? = null
                var answer = ""
                if (error != null) answer = if (error == AiProbeErrorCode.RATE_LIMITED) "模型服务限流，请稍后重试" else "模型请求超时，请稍后重试"
                else if (clarify) answer = "请先确认具体日期或目标任务，澄清前不会生成写入预览。"
                else {
                    val snapshot = taskGateway.snapshot()
                    val task = snapshot.tasks.first()
                    when {
                        "新建" in prompt || "添加" in prompt -> { preview = taskWriteTools.previewCreate(TaskDraft("演示新增任务", TaskType.HOMEWORK, now.plusDays(2))); trace = "create_task" }
                        "清空" in prompt || "修改" in prompt -> { preview = taskWriteTools.previewUpdate(task.id, task.version, TaskDraft(task.title, task.type, null, task.courseId)); trace = "update_task" }
                        "完成" in prompt -> { preview = taskWriteTools.previewComplete(task.id, true, task.version); trace = "complete_task" }
                        "课" in prompt -> { answer = snapshot.courses.joinToString("、") { it.title }; trace = "query_courses" }
                        else -> { answer = snapshot.tasks.filter { it.completedAt == null }.joinToString("、") { it.title }.ifBlank { "暂无待办任务" }; trace = "query_tasks" }
                    }
                }
                when (val result = preview) {
                    is TaskWritePreviewResult.Ready -> { issued = PendingConfirmationHandle(result.preview, start.sessionId, start.configRevision); answer = "请核对写入预览，只有点击确认才会保存。" }
                    is TaskWritePreviewResult.Rejected -> answer = result.failure.detail
                    null -> Unit
                }
                mutex.withLock {
                    currentCoroutineContext().ensureActive()
                    val current = state.value
                    if (current.sessionId != start.sessionId || current.configRevision != start.configRevision || current.activeRunId != start.activeRunId || !current.enabled) {
                        issued?.let { confirmationPort.revoke(it) }
                        return
                    }
                    val tokenUsage = usage(configState.value)
                    mutableState.value = current.copy(
                        phase = when { error != null || preview is TaskWritePreviewResult.Rejected -> AgentRunPhase.FAILED; clarify -> AgentRunPhase.CLARIFYING; issued != null -> AgentRunPhase.AWAITING_CONFIRMATION; else -> AgentRunPhase.IDLE },
                        pendingConfirmation = issued, toolRoundCountInRun = if (trace == null) 0 else 1,
                        lastError = if (error != null) answer else null,
                        messages = current.messages + AgentMessage("demo-message-${ids.incrementAndGet()}", AgentMessageRole.ASSISTANT, answer,
                            trace?.let { listOf(AgentToolTrace(it, if (issued == null) "查询或操作已处理" else "已生成待确认预览")) } ?: emptyList(),
                            tokenUsage, tokenUsage == null, error, error != null),
                    )
                }
            } catch (cancel: CancellationException) {
                withContext(NonCancellable) { issued?.let { confirmationPort.revoke(it) } }
                throw cancel
            } finally {
                withContext(NonCancellable) { mutex.withLock { if (activeJob === ownerJob) activeJob = null } }
            }
        }
        private fun message(role: AgentMessageRole, text: String) = AgentMessage("demo-message-${ids.incrementAndGet()}", role, text)
    }
}

/** 与用户数据完全隔离；保留版本检查和 requestId 去重语义，供真实 D 工具演示。 */
class DemoTaskWriteGateway(private val now: () -> LocalDateTime = { LocalDateTime.of(2026, 12, 7, 9, 0) }) : TaskWriteGateway {
    private val mutex = Mutex()
    private val courses = listOf(CourseRecord("demo-course-1", "软件工程"), CourseRecord("demo-course-2", "数据库原理"))
    private val tasks = linkedMapOf(
        "demo-task-1" to TaskRecord("demo-task-1", "软件工程报告", TaskType.LAB_REPORT, now().plusDays(2), "demo-course-1"),
        "demo-task-2" to TaskRecord("demo-task-2", "数据库练习", TaskType.HOMEWORK, now().plusDays(3), "demo-course-2"),
    )
    private val receipts = mutableMapOf<String, Pair<List<Any?>, WriteReceipt>>()
    private var nextId = 0
    override suspend fun snapshot(): TaskWriteSnapshot = mutex.withLock { TaskWriteSnapshot(tasks.values.toList(), courses) }
    private fun validate(draft: TaskDraft, retainedCourseId: String? = null): TaskDraft {
        if (draft.title.isBlank()) throw DataException(DataError.EMPTY_TITLE)
        if (draft.title.trim().length > 60) throw DataException(DataError.TITLE_TOO_LONG)
        if (draft.courseId != null && draft.courseId != retainedCourseId && courses.none { it.id == draft.courseId }) throw DataException(DataError.COURSE_NOT_FOUND)
        return draft.copy(title = draft.title.trim())
    }
    private fun task(id: String, version: Long): TaskRecord {
        val task = tasks[id] ?: throw DataException(DataError.TASK_NOT_FOUND)
        if (task.version != version) throw DataException(DataError.VERSION_CONFLICT)
        return task
    }
    private suspend fun write(requestId: String, signature: List<Any?>, block: () -> WriteReceipt): WriteReceipt = mutex.withLock {
        receipts[requestId]?.let { previous ->
            if (previous.first != signature) throw DataException(DataError.REQUEST_ID_REUSED)
            return@withLock previous.second.copy(replayed = true)
        }
        block().also { receipts[requestId] = signature to it }
    }
    override suspend fun create(draft: TaskDraft, requestId: String): WriteReceipt = write(requestId, listOf("create", draft)) {
        val clean = validate(draft)
        val id = "demo-created-${++nextId}"
        tasks[id] = TaskRecord(id, clean.title, clean.type, clean.dueAt, clean.courseId, source = RecordSource.AGENT)
        WriteReceipt(id, 1, true)
    }
    override suspend fun update(id: String, expectedVersion: Long, changes: TaskDraft, requestId: String): WriteReceipt = write(requestId, listOf("update", id, expectedVersion, changes)) {
        val old = task(id, expectedVersion)
        val clean = validate(changes, old.courseId)
        val updated = old.copy(title = clean.title, type = clean.type, dueAt = clean.dueAt, courseId = clean.courseId, version = old.version + 1, manualDirty = true)
        tasks[id] = updated
        WriteReceipt(id, updated.version, true)
    }
    override suspend fun setCompleted(id: String, completed: Boolean, expectedVersion: Long, requestId: String): WriteReceipt = write(requestId, listOf("complete", id, completed, expectedVersion)) {
        val old = task(id, expectedVersion)
        if ((old.completedAt != null) == completed) WriteReceipt(id, old.version, false)
        else {
            val updated = old.copy(completedAt = if (completed) now() else null, version = old.version + 1, manualDirty = true)
            tasks[id] = updated
            WriteReceipt(id, updated.version, true)
        }
    }
}
