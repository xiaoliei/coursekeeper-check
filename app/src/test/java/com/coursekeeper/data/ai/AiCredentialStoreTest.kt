package com.coursekeeper.data.ai

import com.coursekeeper.ai.*
import com.coursekeeper.data.CourseDraft
import com.coursekeeper.data.DataTestBase
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.UUID
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class AiCredentialStoreTest : DataTestBase() {
    private val directory by lazy { File(context.cacheDir, "byok-test-${UUID.randomUUID()}").apply { mkdirs() } }
    private val keys = TestKeys()
    private val persistence = MemoryConfig()
    private val vault by lazy { CredentialVault(File(directory, "credentials"), keys) }
    private fun store() = AiCredentialStore(persistence, vault)
    private fun config(url: String = "https://model.example/v1", mode: ApiKeySaveMode = ApiKeySaveMode.SESSION_ONLY,
        model: String = "test-model") = AiConfigDraft(AiProtocol.OPENAI_COMPATIBLE_CHAT_COMPLETIONS, url, model, mode)
    private suspend fun prepare(s: AiCredentialStore, mode: ApiKeySaveMode = ApiKeySaveMode.SESSION_ONLY): AiConfigSnapshot {
        val configured = s.saveConfig(config(mode = mode)).getOrThrow()
        s.saveKey(SecretKeyInput(TEST_KEY), mode, configured.revision).getOrThrow()
        val latest = s.config.value
        return s.recordConsent(latest.normalizedEndpoint, latest.revision).getOrThrow()
    }
    @After fun cleanFiles() { directory.deleteRecursively() }

    @Test fun sessionKeyNeedsConsentNeverTouchesDiskAndDisappearsOnRecreation() = runTest {
        val s = store()
        val configured = s.saveConfig(config()).getOrThrow()
        val input = SecretKeyInput(TEST_KEY)
        val saved = s.saveKey(input, ApiKeySaveMode.SESSION_ONLY, configured.revision).getOrThrow()
        assertTrue(input.isBlank()); assertEquals("", input.peekForAuth())
        assertNull(s.authProvider.resolveForEndpoint(saved.normalizedEndpoint, saved.revision))
        s.recordConsent(saved.normalizedEndpoint, saved.revision).getOrThrow()
        val token = requireNotNull(s.authProvider.resolveForEndpoint(saved.normalizedEndpoint, saved.revision))
        assertEquals("ModelAuthToken(***)", token.toString())
        assertEquals("Bearer $TEST_KEY", token.useForAuthorization { it })
        assertTrue(runCatching { token.useForAuthorization { it } }.isFailure)
        assertTrue(File(directory, "credentials").listFiles().orEmpty().isEmpty())
        assertEquals(0, keys.accesses)
        assertFalse(s.config.value.toString().contains(TEST_KEY))
        assertFalse(persistence.value.toString().contains(TEST_KEY))
        val restarted = store().awaitReady()
        assertEquals(CredentialStatus.MISSING, restarted.credentialStatus)
        assertFalse(restarted.enabled)
    }

    @Test fun encryptedKeyAndVerifiedConfigSurviveActualPreferencesRecreationWithoutPlaintext() = runTest {
        val preferenceFile = File(directory, "config.preferences_pb")
        val firstJob = SupervisorJob()
        val secondJob = SupervisorJob()
        fun disk(job: Job) = PreferenceAiConfigPersistence.open(preferenceFile, CoroutineScope(Dispatchers.IO + job))
        try {
            val first = AiCredentialStore(disk(firstJob), vault)
            val before = prepare(first, ApiKeySaveMode.ENCRYPTED_PERSISTENT)
            first.bindRuntimeInvalidator { }
            assertTrue(first.recordProbeResult(AiProbeKind.CONNECTION, before.revision, true))
            assertTrue(first.recordProbeResult(AiProbeKind.TOOL_CALLING, before.revision, true))
            first.setEnabled(true).getOrThrow()
            firstJob.cancelAndJoin()
            directory.walkTopDown().filter { it.isFile }.forEach {
                assertFalse("Plaintext in ${it.name}", it.readBytes().toString(Charsets.UTF_8).contains(TEST_KEY))
            }
            val second = AiCredentialStore(disk(secondJob), vault)
            val restored = second.awaitReady()
            assertEquals(before.revision, restored.revision)
            assertEquals(CredentialStatus.ENCRYPTED_SAVED, restored.credentialStatus)
            assertTrue(restored.enabled)
            assertTrue(restored.isCurrentRevisionVerifiedForAgent)
            assertEquals("Bearer $TEST_KEY", requireNotNull(second.authProvider.resolveForEndpoint(
                restored.normalizedEndpoint, restored.revision)).useForAuthorization { it })
        } finally { firstJob.cancelAndJoin(); secondJob.cancelAndJoin() }
    }

    @Test fun saveModeChangesMigrateCurrentKeyAndRemoveDiskCopyImmediately() = runTest {
        val s = store()
        val initial = prepare(s)
        val persistent = s.saveConfig(config(mode = ApiKeySaveMode.ENCRYPTED_PERSISTENT)).getOrThrow()
        assertEquals(initial.revision + 1, persistent.revision)
        assertEquals(CredentialStatus.ENCRYPTED_SAVED, persistent.credentialStatus)
        assertEquals(1, File(directory, "credentials").listFiles()!!.size)
        val session = s.saveConfig(config()).getOrThrow()
        assertEquals(CredentialStatus.SESSION_ONLY, session.credentialStatus)
        assertTrue(File(directory, "credentials").listFiles()!!.isEmpty())
        assertEquals("Bearer $TEST_KEY", requireNotNull(s.authProvider.resolveForEndpoint(session.normalizedEndpoint, session.revision)).useForAuthorization { it })
        assertEquals(CredentialStatus.MISSING, store().awaitReady().credentialStatus)
    }

    @Test fun pathChangeClearsKeyConsentAndOldLeasesAndRejectsStaleSaves() = runTest {
        val s = store()
        val before = prepare(s, ApiKeySaveMode.ENCRYPTED_PERSISTENT)
        val lease = requireNotNull(s.authProvider.resolveForEndpoint(before.normalizedEndpoint, before.revision))
        val after = s.saveConfig(config("https://model.example/another", ApiKeySaveMode.ENCRYPTED_PERSISTENT)).getOrThrow()
        assertEquals(before.revision + 1, after.revision)
        assertNull(after.consentedEndpoint)
        assertNull(after.maskedKeyHint)
        assertEquals(CredentialStatus.MISSING, after.credentialStatus)
        assertTrue(lease.isClosed())
        assertNull(s.authProvider.resolveForEndpoint(before.normalizedEndpoint, before.revision))
        assertTrue(File(directory, "credentials").listFiles()!!.isEmpty())
        val stale = SecretKeyInput(TEST_KEY)
        assertTrue(s.saveKey(stale, ApiKeySaveMode.ENCRYPTED_PERSISTENT, before.revision).isFailure)
        assertTrue(stale.isBlank())
        assertEquals(after, s.config.value)
        assertTrue(s.recordConsent(before.normalizedEndpoint, after.revision).isFailure)
    }

    @Test fun modelChangeKeepsKeyButInvalidatesOldProbeResultsAndEnablement() = runTest {
        val s = store()
        val before = prepare(s)
        s.bindRuntimeInvalidator { }
        s.recordProbeResult(AiProbeKind.CONNECTION, before.revision, true)
        assertTrue(s.setEnabled(true).isFailure)
        s.recordProbeResult(AiProbeKind.TOOL_CALLING, before.revision, true)
        assertTrue(s.setEnabled(true).getOrThrow().enabled)
        val after = s.saveConfig(config(model = "other-model")).getOrThrow()
        assertFalse(after.enabled)
        assertEquals(before.consentedEndpoint, after.consentedEndpoint)
        assertEquals(CredentialStatus.SESSION_ONLY, after.credentialStatus)
        assertNull(after.lastVerifiedConnectionRevision)
        assertFalse(s.recordProbeResult(AiProbeKind.TOOL_CALLING, before.revision, true))
        assertEquals(after, s.config.value)
    }

    @Test fun invalidInputsLeaveWorkingCredentialIntactAndWipeCallerBuffer() = runTest {
        val s = store()
        val before = prepare(s)
        assertTrue(s.saveConfig(config("http://model.example")).isFailure)
        assertTrue(s.saveConfig(config(model = " ")).isFailure)
        val injection = SecretKeyInput("secret\r\nAuthorization: other")
        assertTrue(s.saveKey(injection, before.saveMode, before.revision).isFailure)
        assertTrue(injection.isBlank())
        assertEquals(before, s.config.value)
        assertNotNull(s.authProvider.resolveForEndpoint(before.normalizedEndpoint, before.revision))
    }

    @Test fun clearKeyPersistsAbsenceAndPreservesBusinessData() = runTest {
        repository.createCourse(CourseDraft("原课程")); repository.createTask(draft("原任务"))
        val business = repository.snapshot()
        val s = store()
        val before = prepare(s, ApiKeySaveMode.ENCRYPTED_PERSISTENT)
        val lease = requireNotNull(s.authProvider.resolveForEndpoint(before.normalizedEndpoint, before.revision))
        val cleared = s.clearKey().getOrThrow()
        assertTrue(lease.isClosed()); assertFalse(cleared.enabled)
        assertEquals(before.revision + 1, cleared.revision)
        assertNull(persistence.value.credentialId)
        assertTrue(File(directory, "credentials").listFiles()!!.isEmpty())
        assertEquals(CredentialStatus.MISSING, store().awaitReady().credentialStatus)
        assertEquals(business, repository.snapshot())
    }

    @Test fun corruptCiphertextRequiresRefillWithoutTouchingBusinessDataAndCanRecover() = runTest {
        repository.createTask(draft())
        val business = repository.snapshot()
        val initial = prepare(store(), ApiKeySaveMode.ENCRYPTED_PERSISTENT)
        File(directory, "credentials").listFiles()!!.single().writeBytes(byteArrayOf(1, 2, 3))
        val restarted = store()
        val failed = restarted.awaitReady()
        assertEquals(CredentialStatus.RECOVERY_FAILED, failed.credentialStatus)
        assertEquals(initial.baseUrl, failed.baseUrl)
        assertFalse(failed.enabled)
        assertNull(restarted.authProvider.resolveForEndpoint(initial.normalizedEndpoint, initial.revision))
        val recovered = restarted.saveKey(SecretKeyInput(TEST_KEY), ApiKeySaveMode.ENCRYPTED_PERSISTENT, failed.revision).getOrThrow()
        assertEquals(CredentialStatus.ENCRYPTED_SAVED, recovered.credentialStatus)
        assertEquals(business, repository.snapshot())
    }

    @Test fun lostKeystoreKeyAndOrphanCiphertextAreHandledOnRestart() = runTest {
        prepare(store(), ApiKeySaveMode.ENCRYPTED_PERSISTENT)
        val orphan = UUID.randomUUID().toString()
        vault.write(orphan, "https://unused.example/chat/completions", "synthetic-only".toCharArray())
        assertEquals(2, File(directory, "credentials").listFiles()!!.size)
        assertEquals(CredentialStatus.ENCRYPTED_SAVED, store().awaitReady().credentialStatus)
        assertEquals(1, File(directory, "credentials").listFiles()!!.size)
        keys.clear()
        assertEquals(CredentialStatus.RECOVERY_FAILED, store().awaitReady().credentialStatus)
        assertTrue(File(directory, "credentials").listFiles()!!.isEmpty())
    }

    @Test fun ciphertextCannotBeReboundToAnotherEndpointOrFileIdentity() = runTest {
        val id = UUID.randomUUID().toString()
        vault.write(id, "https://a.example/chat/completions", TEST_KEY.toCharArray())
        assertTrue(runCatching { vault.read(id, "https://b.example/chat/completions") }.isFailure)
        val other = UUID.randomUUID().toString()
        File(directory, "credentials/$id.bin").copyTo(File(directory, "credentials/$other.bin"))
        assertTrue(runCatching { vault.read(other, "https://a.example/chat/completions") }.isFailure)
    }

    @Test fun persistenceFailureDisablesUseAndNeverExposesUnderlyingExceptionOrKey() = runTest {
        val s = store()
        val before = prepare(s)
        val lease = requireNotNull(s.authProvider.resolveForEndpoint(before.normalizedEndpoint, before.revision))
        persistence.failWrites = true
        val input = SecretKeyInput(TEST_KEY)
        val failure = s.saveKey(input, ApiKeySaveMode.ENCRYPTED_PERSISTENT, before.revision).exceptionOrNull()!!
        assertFalse(failure.toString().contains(TEST_KEY)); assertNull(failure.cause)
        assertTrue(input.isBlank()); assertTrue(lease.isClosed())
        assertEquals(CredentialStatus.RECOVERY_FAILED, s.config.value.credentialStatus)
        assertNull(s.authProvider.resolveForEndpoint(before.normalizedEndpoint, before.revision))
        persistence.failWrites = false
        s.clearKey().getOrThrow()
        assertTrue(File(directory, "credentials").listFiles()!!.isEmpty())
    }

    @Test fun runtimeRevocationCompletesBeforePublishingNewConfigAndWaitingCancellationWipesInput() = runTest {
        val s = store()
        val before = prepare(s)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        s.bindRuntimeInvalidator { next ->
            if (next.revision != before.revision) {
                assertEquals(before, s.config.value)
                entered.complete(Unit); release.await()
            }
        }
        val clearing = launch { s.clearKey().getOrThrow() }
        entered.await()
        val input = SecretKeyInput(TEST_KEY)
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) { s.saveKey(input, before.saveMode, before.revision) }
        waiting.cancelAndJoin()
        assertTrue(input.isBlank())
        release.complete(Unit); clearing.join()
        assertEquals(CredentialStatus.MISSING, s.config.value.credentialStatus)
    }

    @Test fun alreadyDisabledStateStillRevokesTokensAndEnablingRequiresRuntimeBinding() = runTest {
        val s = store()
        val current = prepare(s)
        s.recordProbeResult(AiProbeKind.CONNECTION, current.revision, true)
        s.recordProbeResult(AiProbeKind.TOOL_CALLING, current.revision, true)
        assertTrue(s.setEnabled(true).isFailure)
        val lease = requireNotNull(s.authProvider.resolveForEndpoint(current.normalizedEndpoint, current.revision))
        s.setEnabled(false).getOrThrow()
        assertTrue(lease.isClosed())
        var callbacks = 0
        s.bindRuntimeInvalidator { callbacks++ }
        s.setEnabled(true).getOrThrow()
        assertTrue(s.recordProbeResult(AiProbeKind.CONNECTION, current.revision, false))
        assertFalse(s.config.value.enabled)
        assertEquals(3, callbacks)
    }

    @Test fun authorizationConsumerCannotHoldUpClearingCredentials() = runTest {
        val s = store()
        val current = prepare(s)
        val token = requireNotNull(s.authProvider.resolveForEndpoint(current.normalizedEndpoint, current.revision))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val consumer = async(Dispatchers.Default) {
            token.useForAuthorization { header ->
                entered.complete(Unit)
                runBlocking { release.await() }
                assertEquals("Bearer $TEST_KEY", header)
            }
        }
        try {
            entered.await()
            withContext(Dispatchers.Default) { withTimeout(5_000) { s.clearKey().getOrThrow() } }
            assertEquals(CredentialStatus.MISSING, s.config.value.credentialStatus)
        } finally { release.complete(Unit); consumer.await() }
    }

    @Test fun corruptPreferencesResetOnlyAiConfigurationAndAllowFreshSave() = runTest {
        repository.createTask(draft("保留业务数据"))
        val before = repository.snapshot()
        val preferenceFile = File(directory, "broken.preferences_pb").apply { writeBytes(byteArrayOf(-1, -1, 7)) }
        val orphan = UUID.randomUUID().toString()
        vault.write(orphan, "https://previous.example/chat/completions", TEST_KEY.toCharArray())
        val job = SupervisorJob()
        try {
            val disk = PreferenceAiConfigPersistence.open(preferenceFile, CoroutineScope(Dispatchers.IO + job))
            val recovered = AiCredentialStore(disk, vault)
            assertEquals(AiConfigSnapshot(), recovered.awaitReady())
            assertTrue(File(directory, "credentials").listFiles()!!.isEmpty())
            assertEquals(CredentialStatus.ENCRYPTED_SAVED, prepare(recovered, ApiKeySaveMode.ENCRYPTED_PERSISTENT).credentialStatus)
            assertEquals(before, repository.snapshot())
        } finally { job.cancelAndJoin() }
    }

    private class MemoryConfig : AiConfigPersistence {
        var value = StoredAiConfig(AiConfigSnapshot())
        var failWrites = false
        override suspend fun read() = value
        override suspend fun write(value: StoredAiConfig) {
            if (failWrites) throw IOException("Synthetic failure $TEST_KEY")
            this.value = value
        }
    }
    internal class TestKeys : CredentialKeyProvider {
        private var key: SecretKey? = null
        var accesses = 0
        override fun get(create: Boolean): SecretKey {
            accesses++
            return key ?: if (create) KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { key = it }
            else error("Synthetic lost key")
        }
        override fun clear() { key = null }
    }
    private companion object { const val TEST_KEY = "test-only-synthetic-secret-123456" }
}
