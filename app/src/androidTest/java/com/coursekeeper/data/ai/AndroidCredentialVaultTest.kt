package com.coursekeeper.data.ai

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** 使用独立测试别名和目录，不清理应用的正式凭据。 */
@RunWith(AndroidJUnit4::class)
class AndroidCredentialVaultTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val testId = UUID.randomUUID().toString()
    private val keys = AndroidCredentialKeyProvider("coursekeeper.byok.test.$testId")
    private val directory = File(context.noBackupFilesDir, "byok-test-$testId")
    private val vault = CredentialVault(directory, keys)
    private val endpoint = "https://synthetic.example/v1/chat/completions"

    @After fun clean() { keys.clear(); directory.deleteRecursively() }

    @Test fun realKeystoreEncryptsWithRandomIvAndRejectsWrongEndpointOrTampering() {
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        val input = "synthetic-instrumentation-secret".toCharArray()
        try {
            vault.write(first, endpoint, input); vault.write(second, endpoint, input)
            val restored = vault.read(first, endpoint)
            try { assertArrayEquals(input, restored) } finally { restored.fill('\u0000') }
            val firstFile = File(directory, "$first.bin")
            assertFalse(firstFile.readBytes().contentEquals(File(directory, "$second.bin").readBytes()))
            assertFalse(firstFile.readBytes().toString(Charsets.UTF_8).contains(String(input)))
            assertTrue(runCatching { vault.read(first, "https://other.example/chat/completions") }.isFailure)
            val corrupt = firstFile.readBytes().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
            firstFile.writeBytes(corrupt)
            assertTrue(runCatching { vault.read(first, endpoint) }.isFailure)
        } finally { input.fill('\u0000') }
    }

    @Test fun missingKeystoreEntryFailsRecoveryAndNewKeyCanBeSaved() {
        val id = UUID.randomUUID().toString()
        vault.write(id, endpoint, "synthetic-old".toCharArray())
        keys.clear()
        assertTrue(runCatching { vault.read(id, endpoint) }.isFailure)
        vault.retain(null)
        val replacement = UUID.randomUUID().toString()
        vault.write(replacement, endpoint, "synthetic-new".toCharArray())
        val recovered = vault.read(replacement, endpoint)
        try { assertEquals("synthetic-new", String(recovered)) } finally { recovered.fill('\u0000') }
        vault.retain(null); keys.clear()
        assertTrue(directory.listFiles()!!.isEmpty())
    }
}
