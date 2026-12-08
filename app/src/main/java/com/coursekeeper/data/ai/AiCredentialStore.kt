package com.coursekeeper.data.ai

import android.content.Context
import com.coursekeeper.ai.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.lang.ref.WeakReference
import java.util.UUID

/** E 的真实配置/凭据实现；无网络、业务数据库或 UI 依赖。由 CourseKeeperData 惰性单例持有。 */
class AiCredentialStore internal constructor(
    private val persistence: AiConfigPersistence,
    private val vault: CredentialVault,
) : AiConfigPort, CredentialUiPort {
    private val state = MutableStateFlow(AiConfigSnapshot())
    override val config = state.asStateFlow()
    private val mutex = Mutex()
    private var loaded = false
    private var secret = charArrayOf()
    private var credentialId: String? = null
    private val issuedTokens = mutableListOf<WeakReference<ModelAuthToken>>()
    private var invalidator: (suspend (AiConfigSnapshot) -> Unit)? = null

    internal val authProvider = object : ModelAuthProvider {
        override suspend fun resolveForEndpoint(normalizedEndpoint: String, expectedRevision: Long): ModelAuthToken? =
            mutex.withLock {
                initialize()
                val current = state.value
                if (current.revision != expectedRevision || current.normalizedEndpoint != normalizedEndpoint ||
                    !current.hasConsentedCurrentEndpoint || !current.hasUsableCredential || secret.isEmpty()) null
                else ModelAuthToken(secret).also {
                    issuedTokens.removeAll { ref -> ref.get()?.isClosed() != false }
                    issuedTokens.add(WeakReference(it))
                }
            }
    }

    /** C 接入时安装：在发布新配置前取消请求/作废预览。回调仅使用参数，禁止回调本存储以免锁重入。 */
    internal suspend fun bindRuntimeInvalidator(callback: suspend (AiConfigSnapshot) -> Unit) = mutex.withLock {
        initialize()
        withContext(NonCancellable) { callback(state.value); invalidator = callback }
    }

    suspend fun awaitReady(): AiConfigSnapshot = mutex.withLock { initialize(); state.value }

    private suspend fun initialize() {
        if (loaded) return
        withContext(Dispatchers.IO + NonCancellable) {
            try {
                val stored = persistence.read()
                state.value = stored.snapshot.copy(enabled = false)
                credentialId = stored.credentialId
                var next = stored.snapshot
                if (next.saveMode == ApiKeySaveMode.ENCRYPTED_PERSISTENT && credentialId != null) {
                    require(next.normalizedEndpoint.isNotBlank())
                    secret = vault.read(requireNotNull(credentialId), next.normalizedEndpoint)
                    next = next.copy(credentialStatus = CredentialStatus.ENCRYPTED_SAVED, maskedKeyHint = maskApiKey(String(secret)))
                } else {
                    credentialId = null
                    next = next.copy(enabled = false, credentialStatus = CredentialStatus.MISSING,
                        lastVerifiedConnectionRevision = null, lastVerifiedToolsRevision = null)
                }
                if (!next.isCurrentRevisionVerifiedForAgent) next = next.copy(enabled = false)
                vault.retain(credentialId)
                persistence.write(StoredAiConfig(next, credentialId))
                state.value = next
            } catch (_: Exception) {
                // 不透传 Keystore、磁盘或序列化异常（其中可能带路径或用户输入）。
                discardMemory()
                credentialId = null
                state.value = recoveryState(state.value)
                // 删除残留失败时仍保持禁用；下一次保存/清除会再尝试，绝不触碰课程任务。
                runCatching { vault.retain(null); vault.clearEncryptionKey() }
                runCatching { persistence.write(StoredAiConfig(state.value)) }
            }
            loaded = true
        }
    }

    override suspend fun saveConfig(draft: AiConfigDraft): Result<AiConfigSnapshot> = change {
        val endpoint = normalizeAiBaseUrl(draft.baseUrl).getOrNull() ?: throw InvalidInput()
        input(draft.modelName.isNotBlank())
        val old = state.value
        val moved = endpoint.normalizedEndpoint != old.normalizedEndpoint
        val changed = moved || draft.modelName.trim() != old.modelName || draft.protocol != old.protocol || draft.saveMode != old.saveMode
        if (!changed) return@change old
        val next = old.invalidate().copy(protocol = draft.protocol, baseUrl = endpoint.baseUrl,
            normalizedEndpoint = endpoint.normalizedEndpoint, targetHost = endpoint.targetHost,
            modelName = draft.modelName.trim(), saveMode = draft.saveMode,
            consentedEndpoint = if (moved) null else old.consentedEndpoint)
        commit(next, if (moved) charArrayOf() else secret, recreate = moved || draft.saveMode != old.saveMode)
    }

    override suspend fun recordConsent(normalizedEndpoint: String, expectedRevision: Long): Result<AiConfigSnapshot> = change {
        val current = state.value
        input(current.revision == expectedRevision && normalizedEndpoint.isNotBlank() && current.normalizedEndpoint == normalizedEndpoint)
        commit(current.copy(consentedEndpoint = normalizedEndpoint), secret)
    }

    override suspend fun saveKey(key: SecretKeyInput, saveMode: ApiKeySaveMode, expectedRevision: Long): Result<AiConfigSnapshot> = try {
        change {
            val current = state.value
            input(current.revision == expectedRevision && current.normalizedEndpoint.isNotBlank() && !key.isBlank())
            val replacement = key.peekForAuth().toCharArray()
            try {
                input(replacement.size <= 8_192 && replacement.none { it == '\r' || it == '\n' || it == '\u0000' })
                commit(current.invalidate().copy(saveMode = saveMode), replacement, recreate = true)
            } finally { replacement.fill('\u0000') }
        }
    } finally { key.wipe() }

    override suspend fun clearKey(): Result<AiConfigSnapshot> = change {
        commit(state.value.invalidate(), charArrayOf())
    }

    override suspend fun setEnabled(enabled: Boolean): Result<AiConfigSnapshot> = change {
        val current = state.value
        // 未绑定 C 的取消/确认闸门时不能启用真实 Agent；配置与探测仍可独立工作。
        input(!enabled || current.isCurrentRevisionVerifiedForAgent && invalidator != null)
        commit(current.copy(enabled = enabled), secret, forceInvalidate = !enabled)
    }

    /** 仅给 F 的探测协调层，UI 不持有此接口；迟到结果不修改当前配置。 */
    internal suspend fun recordProbeResult(kind: AiProbeKind, expectedRevision: Long, passed: Boolean): Boolean = mutex.withLock {
        initialize()
        val current = state.value
        if (current.revision != expectedRevision || !current.hasUsableCredential || !current.hasConsentedCurrentEndpoint) return@withLock false
        withContext(Dispatchers.IO + NonCancellable) {
            val updated = when (kind) {
                AiProbeKind.CONNECTION -> current.copy(lastVerifiedConnectionRevision = if (passed) expectedRevision else null)
                AiProbeKind.TOOL_CALLING -> current.copy(lastVerifiedToolsRevision = if (passed) expectedRevision else null)
            }
            try { commit(updated.copy(enabled = current.enabled && passed), secret); true }
            catch (_: Exception) { failClosed(); false }
        }
    }

    private suspend fun change(block: suspend () -> AiConfigSnapshot): Result<AiConfigSnapshot> {
        currentCoroutineContext().ensureActive()
        return mutex.withLock {
            initialize()
            currentCoroutineContext().ensureActive()
            // 一旦开始变更，取消不能把配置、密文与撤销闸门截成半次操作。
            withContext(Dispatchers.IO + NonCancellable) {
                try { Result.success(block()) }
                catch (_: InvalidInput) { Result.failure(IllegalArgumentException("配置已变更或输入无效，请检查后重试")) }
                catch (_: Exception) {
                    failClosed()
                    Result.failure(IllegalStateException("配置或密钥保存失败，请重新填写或清除本机密钥"))
                }
            }
        }
    }

    private suspend fun commit(next: AiConfigSnapshot, replacement: CharArray, recreate: Boolean = false, forceInvalidate: Boolean = false): AiConfigSnapshot {
        val copy = replacement.copyOf()
        val hadPersistedKey = credentialId != null
        try {
            val status = when {
                copy.isEmpty() -> CredentialStatus.MISSING
                next.saveMode == ApiKeySaveMode.SESSION_ONLY -> CredentialStatus.SESSION_ONLY
                else -> CredentialStatus.ENCRYPTED_SAVED
            }
            val projected = next.copy(credentialStatus = status, maskedKeyHint = if (copy.isEmpty()) null else maskApiKey(String(copy)), recoveryErrorMessage = null)
            if (forceInvalidate || projected.revision != state.value.revision || projected.enabled != state.value.enabled) {
                invalidateTokens()
                invalidator?.invoke(projected)
            }
            val id = if (status == CredentialStatus.ENCRYPTED_SAVED) {
                if (!recreate && credentialId != null) credentialId
                else UUID.randomUUID().toString().also { vault.write(it, projected.normalizedEndpoint, copy) }
            } else null
            // 先写新密文，再原子切换元数据指针，最后删除旧密文。崩溃后的孤儿文件在初始化时清理。
            persistence.write(StoredAiConfig(projected, id))
            secret.fill('\u0000'); secret = copy.copyOf(); credentialId = id
            state.value = projected
            vault.retain(id)
            if (id == null && hadPersistedKey) vault.clearEncryptionKey()
            return projected
        } finally { copy.fill('\u0000') }
    }

    private fun AiConfigSnapshot.invalidate() = copy(revision = Math.addExact(revision, 1), enabled = false,
        lastVerifiedConnectionRevision = null, lastVerifiedToolsRevision = null, recoveryErrorMessage = null)
    private fun recoveryState(old: AiConfigSnapshot) = old.copy(enabled = false, credentialStatus = CredentialStatus.RECOVERY_FAILED,
        maskedKeyHint = null, lastVerifiedConnectionRevision = null, lastVerifiedToolsRevision = null,
        recoveryErrorMessage = "本机密钥无法恢复，请重新填写；课程和任务不受影响")
    private fun invalidateTokens() { issuedTokens.forEach { it.get()?.close() }; issuedTokens.clear() }
    private fun discardMemory() { secret.fill('\u0000'); secret = charArrayOf(); invalidateTokens() }
    private suspend fun failClosed() {
        discardMemory()
        state.value = recoveryState(state.value)
        runCatching { invalidator?.invoke(state.value) }
    }

    private class InvalidInput : IllegalArgumentException()
    private fun input(valid: Boolean) { if (!valid) throw InvalidInput() }

    companion object {
        internal fun create(context: Context): AiCredentialStore {
            val root = File(context.applicationContext.noBackupFilesDir, "byok")
            val store = PreferenceAiConfigPersistence.open(File(root, "config.preferences_pb"))
            return AiCredentialStore(store,
                CredentialVault(File(root, "credentials"), AndroidCredentialKeyProvider())).also {
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { it.awaitReady() }
            }
        }
    }
}
