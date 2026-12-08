package com.coursekeeper.data.ai

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal interface CredentialKeyProvider {
    fun get(create: Boolean): SecretKey
    fun clear()
}

/** 仅用于本应用的凭据加密；API Key 本身不会进入系统密钥库。 */
internal class AndroidCredentialKeyProvider(private val alias: String = "coursekeeper.byok.v1") : CredentialKeyProvider {
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    override fun get(create: Boolean): SecretKey {
        (store().getKey(alias, null) as? SecretKey)?.let { return it }
        check(create) { "Credential key unavailable" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).setRandomizedEncryptionRequired(true).build())
        }.generateKey()
    }
    override fun clear() { store().deleteEntry(alias) }
}

/** 密文与普通配置分开，均位于 noBackupFilesDir。调用方串行持有存储锁。 */
internal class CredentialVault(private val directory: File, private val keys: CredentialKeyProvider) {
    private fun file(id: String): File {
        require(UUID.fromString(id).toString() == id)
        return File(directory, "$id.bin")
    }
    fun write(id: String, endpoint: String, secret: CharArray) {
        check(directory.isDirectory || directory.mkdirs())
        val bytes = String(secret).toByteArray(Charsets.UTF_8)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, keys.get(create = true))
            cipher.updateAAD(binding(id, endpoint))
            val encrypted = cipher.doFinal(bytes)
            val payload = ByteBuffer.allocate(8 + cipher.iv.size + encrypted.size)
                .putInt(1).putInt(cipher.iv.size).put(cipher.iv).put(encrypted).array()
            val atomic = AtomicFile(file(id))
            val output = atomic.startWrite()
            try { output.write(payload); atomic.finishWrite(output) }
            catch (failure: Exception) { atomic.failWrite(output); throw failure }
        } finally { bytes.fill(0) }
    }
    fun read(id: String, endpoint: String): CharArray {
        val atomic = AtomicFile(file(id))
        val bytes = atomic.openRead().use { input ->
            val limited = ByteArray(32_769)
            var count = 0
            while (count < limited.size) {
                val read = input.read(limited, count, limited.size - count)
                if (read < 0) break
                count += read
            }
            require(count in 36..32_768)
            limited.copyOf(count)
        }
        val buffer = ByteBuffer.wrap(bytes)
        require(buffer.int == 1 && buffer.int == 12)
        val iv = ByteArray(12).also { buffer.get(it) }
        val encrypted = ByteArray(buffer.remaining()).also { buffer.get(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keys.get(create = false), GCMParameterSpec(128, iv))
        cipher.updateAAD(binding(id, endpoint))
        val clear = cipher.doFinal(encrypted)
        return try { String(clear, Charsets.UTF_8).toCharArray().also { require(it.isNotEmpty()) } }
        finally { clear.fill(0) }
    }
    /** 清理崩溃前未提交的密文；只处理本凭据专用目录。 */
    fun retain(credentialId: String?) {
        val retained = credentialId?.let { file(it).name }
        if (directory.exists()) {
            val files = checkNotNull(directory.listFiles())
            files.filter { it.name != retained }.forEach { check(it.isFile && it.delete()) }
        }
    }
    fun clearEncryptionKey() = keys.clear()
    private fun binding(id: String, endpoint: String) = "coursekeeper.byok.v1\n$id\n$endpoint".toByteArray(Charsets.UTF_8)
}
