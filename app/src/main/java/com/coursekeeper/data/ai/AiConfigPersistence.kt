package com.coursekeeper.data.ai

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.*
import com.coursekeeper.ai.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import java.io.File

internal class StoredAiConfig(val snapshot: AiConfigSnapshot, val credentialId: String? = null) {
    override fun toString() = "StoredAiConfig(revision=${snapshot.revision})"
}

internal interface AiConfigPersistence {
    suspend fun read(): StoredAiConfig
    suspend fun write(value: StoredAiConfig)
}

/** 非敏感元数据。Key 明文、尾号及密文均不写入 Preferences。 */
internal class PreferenceAiConfigPersistence(private val store: DataStore<Preferences>) : AiConfigPersistence {
    override suspend fun read(): StoredAiConfig {
        val p = store.data.first()
        val base = p[BASE].orEmpty()
        val endpoint = if (base.isEmpty()) null else normalizeAiBaseUrl(base).getOrThrow()
        val revision = p[REVISION] ?: 0
        require(revision >= 0)
        return StoredAiConfig(AiConfigSnapshot(
            revision = revision, enabled = p[ENABLED] ?: false,
            protocol = p[PROTOCOL]?.let(AiProtocol::valueOf) ?: AiProtocol.OPENAI_COMPATIBLE_CHAT_COMPLETIONS,
            baseUrl = endpoint?.baseUrl.orEmpty(), normalizedEndpoint = endpoint?.normalizedEndpoint.orEmpty(),
            targetHost = endpoint?.targetHost.orEmpty(), modelName = p[MODEL].orEmpty(),
            saveMode = p[MODE]?.let(ApiKeySaveMode::valueOf) ?: ApiKeySaveMode.SESSION_ONLY,
            consentedEndpoint = p[CONSENT], lastVerifiedConnectionRevision = p[CONNECTION],
            lastVerifiedToolsRevision = p[TOOLS],
        ), p[CREDENTIAL])
    }
    override suspend fun write(value: StoredAiConfig) {
        val s = value.snapshot
        store.edit { p ->
            p.clear()
            p[REVISION] = s.revision; p[ENABLED] = s.enabled; p[PROTOCOL] = s.protocol.name
            p[BASE] = s.baseUrl; p[MODEL] = s.modelName; p[MODE] = s.saveMode.name
            s.consentedEndpoint?.let { p[CONSENT] = it }
            s.lastVerifiedConnectionRevision?.let { p[CONNECTION] = it }
            s.lastVerifiedToolsRevision?.let { p[TOOLS] = it }
            value.credentialId?.let { p[CREDENTIAL] = it }
        }
    }
    companion object {
        /** 损坏时仅重建本文件；业务库、学校设置及正常配置不在处理范围内。 */
        internal fun open(file: File, scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())) =
            PreferenceAiConfigPersistence(PreferenceDataStoreFactory.create(
                corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                scope = scope, produceFile = { file },
            ))

        private val REVISION = longPreferencesKey("revision")
        private val ENABLED = booleanPreferencesKey("enabled")
        private val PROTOCOL = stringPreferencesKey("protocol")
        private val BASE = stringPreferencesKey("base_url")
        private val MODEL = stringPreferencesKey("model")
        private val MODE = stringPreferencesKey("save_mode")
        private val CONSENT = stringPreferencesKey("consented_endpoint")
        private val CONNECTION = longPreferencesKey("verified_connection_revision")
        private val TOOLS = longPreferencesKey("verified_tools_revision")
        private val CREDENTIAL = stringPreferencesKey("credential_file_id")
    }
}
