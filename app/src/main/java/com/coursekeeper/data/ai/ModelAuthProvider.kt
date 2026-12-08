package com.coursekeeper.data.ai

/** 仅交给 F 的网络层，UI 与对话上下文使用脱敏的 AiConfigSnapshot。 */
internal interface ModelAuthProvider {
    suspend fun resolveForEndpoint(normalizedEndpoint: String, expectedRevision: Long): ModelAuthToken?
}

/** 短期鉴权副本，用完 close；配置变更或关闭 AI 会使尚未消费的副本失效。 */
internal class ModelAuthToken(secret: CharArray) : AutoCloseable {
    private val chars = secret.copyOf()
    private var closed = false
    @Synchronized internal fun isClosed() = closed
    fun <T> useForAuthorization(action: (String) -> T): T {
        val header = synchronized(this) {
            check(!closed) { "Credential no longer available" }
            ("Bearer " + String(chars)).also { close() }
        }
        // 外部请求构造不持有凭据锁，清除/切换不能被调用方的等待阻塞。
        return action(header)
    }
    @Synchronized override fun close() { chars.fill('\u0000'); closed = true }
    override fun toString() = "ModelAuthToken(***)"
}
