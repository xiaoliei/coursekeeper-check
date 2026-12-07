package com.coursekeeper.ai

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

sealed interface ProbeSlotState {
    data object Idle : ProbeSlotState
    data object Running : ProbeSlotState
    data class Passed(val result: AiProbeResult.Passed) : ProbeSlotState
    data class Failed(val result: AiProbeResult.Failed) : ProbeSlotState
    data object Cancelled : ProbeSlotState
    data object Stale : ProbeSlotState
}

data class AiSettingsUiState(
    val config: AiConfigSnapshot,
    val draft: AiConfigDraft,
    val hasKeyDraft: Boolean = false,
    val keyDraftRevision: Int = 0,
    val maskedKeyHint: String? = null,
    val keyDraftNotice: String? = null,
    val saving: Boolean = false,
    val connectionProbe: ProbeSlotState = ProbeSlotState.Idle,
    val toolProbe: ProbeSlotState = ProbeSlotState.Idle,
    val pendingProbeAfterConsent: AiProbeKind? = null,
    val consentEndpoint: String? = null,
    val message: String? = null,
    val error: String? = null,
) {
    override fun toString(): String = "AiSettingsUiState(revision=${config.revision}, enabled=${config.enabled}, hasKeyDraft=$hasKeyDraft, saving=$saving)"
}

/** 明文草稿只存在私有缓冲区；配置保存与付费探测完全分开。 */
class AiSettingsViewModel(
    private val configPort: AiConfigPort,
    private val credentialPort: CredentialUiPort,
    private val probePort: AiProbePort,
    private val onConfigOrEnabledChanged: suspend (Long, Boolean) -> Unit = { _, _ -> },
) : ViewModel() {
    private val initial = configPort.config.value
    private val mutableState = MutableStateFlow(AiSettingsUiState(initial, initial.toDraft(), maskedKeyHint = initial.maskedKeyHint))
    val uiState = mutableState.asStateFlow()
    private var keyDraft = charArrayOf()
    private val jobs = mutableMapOf<AiProbeKind, Job>()
    private val generations = mutableMapOf<AiProbeKind, Long>()
    private var consentJob: Job? = null
    private var consentRevision: Long? = null

    init { viewModelScope.launch { configPort.config.collect { applySnapshot(it) } } }

    fun updateDraft(draft: AiConfigDraft) {
        val old = mutableState.value.draft
        if (old == draft) return
        if (old.baseUrl != draft.baseUrl &&
            normalizeAiBaseUrl(old.baseUrl).getOrNull()?.normalizedEndpoint != normalizeAiBaseUrl(draft.baseUrl).getOrNull()?.normalizedEndpoint) clearKeyDraft()
        resetProbes()
        dismissConsent()
        mutableState.update { it.copy(draft = draft, error = null) }
    }
    fun setBaseUrl(value: String) = updateDraft(mutableState.value.draft.copy(baseUrl = value))
    fun setModelName(value: String) = updateDraft(mutableState.value.draft.copy(modelName = value))
    fun setSaveMode(value: ApiKeySaveMode) = updateDraft(mutableState.value.draft.copy(saveMode = value))
    fun setProtocol(value: AiProtocol) = updateDraft(mutableState.value.draft.copy(protocol = value))

    fun onKeyDraftChanged(value: String) {
        keyDraft.fill('\u0000')
        keyDraft = value.toCharArray()
        mutableState.update {
            it.copy(
                hasKeyDraft = keyDraft.isNotEmpty(),
                keyDraftRevision = it.keyDraftRevision + 1,
                keyDraftNotice = null,
                error = null,
            )
        }
    }
    /** 仅供本地输入框受控读取，不能写入可恢复状态或日志。 */
    fun currentKeyDraftForField(): String = String(keyDraft)
    fun clearKeyDraft() {
        val hadDraft = keyDraft.isNotEmpty()
        keyDraft.fill('\u0000')
        keyDraft = charArrayOf()
        mutableState.update {
            it.copy(
                hasKeyDraft = false,
                keyDraftRevision = it.keyDraftRevision + 1,
                keyDraftNotice = if (hadDraft) "密钥草稿已清除" else it.keyDraftNotice,
            )
        }
    }

    fun saveConfig(): Job? {
        val draft = mutableState.value.draft
        val endpointCheck = normalizeAiBaseUrl(draft.baseUrl)
        if (endpointCheck.isFailure) {
            mutableState.update { it.copy(error = endpointCheck.exceptionOrNull()?.message ?: "请输入有效的 HTTPS 接口地址") }
            return null
        }
        if (draft.modelName.isBlank()) {
            mutableState.update { it.copy(error = "请填写模型名称") }
            return null
        }
        return mutate("配置已保存，请主动执行测试", replaceDraft = true) { configPort.saveConfig(draft) }
    }
    fun saveKey(): Job? {
        if (mutableState.value.saving) return null
        val config = configPort.config.value
        if (config.normalizedEndpoint.isBlank()) {
            mutableState.update { it.copy(error = "请先保存有效的接口地址和模型名称") }
            return null
        }
        val input = SecretKeyInput(String(keyDraft))
        if (input.isBlank()) {
            input.wipe()
            mutableState.update { it.copy(error = "请先输入 API Key") }
            return null
        }
        val targetMode = mutableState.value.draft.saveMode
        clearKeyDraft()
        val job = mutate("密钥已保存，请重新测试") {
            try { credentialPort.saveKey(input, targetMode, config.revision) }
            finally { input.wipe() }
        }
        // launch 尚未执行就被取消时也要擦除入参。
        if (job == null) input.wipe() else job.invokeOnCompletion { input.wipe() }
        return job
    }
    fun clearKey(): Job? {
        clearKeyDraft()
        resetProbes()
        return mutate("本机密钥已清除，服务商密钥需另行撤销") { credentialPort.clearKey() }
    }
    fun setEnabled(enabled: Boolean): Job? {
        if (enabled && !configPort.config.value.isCurrentRevisionVerifiedForAgent) {
            mutableState.update { it.copy(error = "请先完成当前配置的连接与工具能力测试") }
            return null
        }
        if (!enabled) { resetProbes(); dismissConsent() }
        return mutate(if (enabled) "AI 已开启" else "AI 已关闭", allowBusy = !enabled) { configPort.setEnabled(enabled) }
    }

    fun requestProbe(kind: AiProbeKind) {
        val config = configPort.config.value
        val problem = when {
            normalizeAiBaseUrl(config.baseUrl).isFailure || config.modelName.isBlank() -> AiProbeErrorCode.INVALID_URL to "请先保存有效配置"
            config.toDraft() != mutableState.value.draft -> AiProbeErrorCode.STALE_CONFIG to "请先保存配置修改"
            !config.hasUsableCredential -> AiProbeErrorCode.MISSING_KEY to "请先保存可用密钥"
            else -> null
        }
        if (problem != null) {
            slot(kind, ProbeSlotState.Failed(AiProbeResult.Failed(kind, config.revision, problem.first, problem.second, false)))
        } else if (!config.hasConsentedCurrentEndpoint) {
            consentRevision = config.revision
            mutableState.update { it.copy(pendingProbeAfterConsent = kind, consentEndpoint = config.normalizedEndpoint) }
        } else launchProbe(kind, config.revision)
    }

    fun confirmConsentAndContinue(): Job? {
        val kind = mutableState.value.pendingProbeAfterConsent ?: return null
        val endpoint = mutableState.value.consentEndpoint ?: return null
        val revision = consentRevision ?: return null
        mutableState.update { it.copy(pendingProbeAfterConsent = null, consentEndpoint = null) }
        consentJob?.cancel()
        return viewModelScope.launch {
            try {
                configPort.recordConsent(endpoint, revision).getOrThrow()
                currentCoroutineContext().ensureActive()
                if (configPort.config.value.revision == revision) launchProbe(kind, revision)
                else slot(kind, ProbeSlotState.Stale)
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { mutableState.update { it.copy(error = "授权未保存或配置已变更，请重新确认接收方") } }
        }.also { consentJob = it }
    }
    fun dismissConsent() {
        consentJob?.cancel()
        consentRevision = null
        mutableState.update { it.copy(pendingProbeAfterConsent = null, consentEndpoint = null) }
    }
    fun cancelProbe(kind: AiProbeKind) {
        generations[kind] = (generations[kind] ?: 0) + 1
        jobs.remove(kind)?.cancel()
        slot(kind, ProbeSlotState.Cancelled)
    }

    private fun launchProbe(kind: AiProbeKind, revision: Long) {
        cancelProbe(kind)
        val generation = generations.getValue(kind)
        slot(kind, ProbeSlotState.Running)
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = if (kind == AiProbeKind.CONNECTION) probePort.testConnection(revision) else probePort.testToolCalling(revision)
                currentCoroutineContext().ensureActive()
                if (generations[kind] != generation) return@launch
                val resultRevision = when (result) {
                    is AiProbeResult.Passed -> result.configRevision
                    is AiProbeResult.Failed -> result.configRevision
                    is AiProbeResult.Cancelled -> result.configRevision
                }
                if (configPort.config.value.revision != revision || resultRevision != revision) slot(kind, ProbeSlotState.Stale)
                else slot(kind, when (result) {
                    is AiProbeResult.Passed -> ProbeSlotState.Passed(result)
                    is AiProbeResult.Failed -> ProbeSlotState.Failed(result)
                    is AiProbeResult.Cancelled -> ProbeSlotState.Cancelled
                })
            } catch (cancel: CancellationException) {
                if (generations[kind] == generation) slot(kind, ProbeSlotState.Cancelled)
                throw cancel
            } catch (_: Exception) {
                if (generations[kind] == generation) slot(kind, ProbeSlotState.Failed(
                    AiProbeResult.Failed(kind, revision, AiProbeErrorCode.UNKNOWN, "测试未完成，请稍后重试", true),
                ))
            } finally { if (generations[kind] == generation) jobs.remove(kind) }
        }
        jobs[kind] = job
        job.start()
    }
    private fun slot(kind: AiProbeKind, value: ProbeSlotState) {
        mutableState.update { if (kind == AiProbeKind.CONNECTION) it.copy(connectionProbe = value) else it.copy(toolProbe = value) }
    }
    private fun resetProbes() {
        AiProbeKind.entries.forEach { cancelProbe(it); slot(it, ProbeSlotState.Idle) }
    }
    private fun applySnapshot(config: AiConfigSnapshot, replaceDraft: Boolean = false) {
        val old = mutableState.value
        if (config.revision != old.config.revision) { resetProbes(); dismissConsent() }
        if (config.normalizedEndpoint != old.config.normalizedEndpoint) clearKeyDraft()
        mutableState.update { it.copy(
            config = config, maskedKeyHint = config.maskedKeyHint,
            draft = if (replaceDraft || old.draft == old.config.toDraft()) config.toDraft() else it.draft,
        ) }
    }
    private fun mutate(message: String, replaceDraft: Boolean = false, allowBusy: Boolean = false, action: suspend () -> Result<AiConfigSnapshot>): Job? {
        if (mutableState.value.saving && !allowBusy) return null
        mutableState.update { it.copy(saving = true, error = null) }
        return viewModelScope.launch {
            try {
                action().getOrThrow()
                val current = configPort.config.value
                applySnapshot(current, replaceDraft)
                onConfigOrEnabledChanged(current.revision, current.enabled)
                mutableState.update { it.copy(message = message) }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { mutableState.update { it.copy(error = "操作未完成，请检查配置后重试") } }
            finally { mutableState.update { it.copy(saving = false) } }
        }
    }
    override fun onCleared() {
        clearKeyDraft()
        consentJob?.cancel()
        jobs.values.forEach { it.cancel() }
        super.onCleared()
    }
}

private fun AiConfigSnapshot.toDraft() = AiConfigDraft(protocol, baseUrl, modelName, saveMode)
