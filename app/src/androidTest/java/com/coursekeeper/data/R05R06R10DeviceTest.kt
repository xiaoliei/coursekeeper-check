package com.coursekeeper.data

import android.content.ContentValues
import android.content.pm.ApplicationInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.coursekeeper.agent.RepositoryTaskWriteGateway
import com.coursekeeper.agent.TaskWriteError
import com.coursekeeper.agent.TaskWritePreview
import com.coursekeeper.agent.TaskWritePreviewResult
import com.coursekeeper.agent.TaskWriteTools
import com.coursekeeper.ai.AiConfigDraft
import com.coursekeeper.ai.AiProbeErrorCode
import com.coursekeeper.ai.AiProbeKind
import com.coursekeeper.ai.AiProtocol
import com.coursekeeper.ai.ApiKeySaveMode
import com.coursekeeper.ai.CredentialStatus
import com.coursekeeper.ai.GatedTaskWriteConfirmationPort
import com.coursekeeper.ai.PendingConfirmationHandle
import com.coursekeeper.ai.SecretKeyInput
import com.coursekeeper.ai.TaskConfirmOutcome
import com.coursekeeper.data.ai.AiCredentialStore
import com.coursekeeper.data.ai.AndroidCredentialKeyProvider
import com.coursekeeper.data.ai.CredentialVault
import com.coursekeeper.data.ai.ModelAdapter
import com.coursekeeper.data.ai.PreferenceAiConfigPersistence
import com.coursekeeper.data.local.CourseKeeperDatabase
import com.coursekeeper.data.model.SyncModule
import com.coursekeeper.data.model.SyncStatus
import com.coursekeeper.data.model.TaskType
import com.coursekeeper.data.sync.ImportedCourse
import com.coursekeeper.data.sync.ImportedTask
import com.coursekeeper.data.sync.ModuleResult
import com.coursekeeper.data.sync.SchoolAdapter
import com.coursekeeper.data.sync.SessionState
import com.coursekeeper.data.sync.SyncCoordinator
import com.coursekeeper.data.sync.SyncRunResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * E 成员 A05 真机仪器验收套件（R05 / R06 / R10）。
 *
 * - 全程使用独立临时磁盘 SQLite 数据库、独立 `noBackupFilesDir` 测试目录、独立 Android Keystore 测试别名，
 *   以及设备内本地 HTTPS MockWebServer（内存临时证书，不落盘、不改生产信任配置）；
 * - 不使用任何真实 API Key、真实学校账号/密码或教务 Cookie，测试结束后自动清理所有临时文件与测试密钥。
 */
@RunWith(AndroidJUnit4::class)
class R05R06R10DeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val clock = Clock.fixed(Instant.parse("2026-12-22T09:00:00Z"), ZoneOffset.UTC)
    private val createdDbs = mutableListOf<String>()
    private val createdDirs = mutableListOf<File>()
    private val createdKeyProviders = mutableListOf<AndroidCredentialKeyProvider>()

    @After
    fun tearDown() {
        createdKeyProviders.forEach { runCatching { it.clear() } }
        createdKeyProviders.clear()
        createdDirs.forEach { runCatching { it.deleteRecursively() } }
        createdDirs.clear()
        createdDbs.forEach { runCatching { context.deleteDatabase(it) } }
        createdDbs.clear()
    }

    // ==================== R05：手动 / 教务同步 / Agent 交错并发与版本冲突 ====================

    @Test
    fun r05SchoolSyncAndManualEditsInvalidateStaleAgentPreviews() = runBlocking {
        val (db, repo) = openTempRepo("r05-stale")
        try {
            val adapter = ControlledAdapter().apply {
                taskResult = ModuleResult.Success(listOf(ImportedTask("r05-t1", draft("初始同步任务"))))
            }
            val sync = SyncCoordinator(repo, adapter, clock)
            sync.synchronize(force = true)
            val original = repo.snapshot().tasks.single()

            val tools = TaskWriteTools(RepositoryTaskWriteGateway(repo), { LocalDateTime.now(clock) })
            val gate = GatedTaskWriteConfirmationPort(tools, initialEnabled = true, initialSessionId = "s1", initialConfigRevision = 1L)

            val staleUpdatePreview = ready(tools.previewUpdate(original.id, original.version, draft("AI 旧预览标题")))
            val staleHandle = PendingConfirmationHandle(staleUpdatePreview, sessionId = "s1", configRevision = 1L)

            adapter.taskResult = ModuleResult.Success(listOf(ImportedTask("r05-t1", draft("学校同步更新标题"))))
            sync.synchronize(force = true)

            val firstOutcome = gate.confirm(staleHandle)
            assertTrue("学校同步更新后旧预览必须拒写", firstOutcome is TaskConfirmOutcome.Rejected)
            assertEquals(TaskWriteError.VERSION_CONFLICT, (firstOutcome as TaskConfirmOutcome.Rejected).result.failure.error)

            val afterSync = repo.getTask(original.id)!!
            assertEquals("学校同步更新标题", afterSync.title)
            assertEquals(original.version + 1, afterSync.version)

            val completePreview = ready(tools.previewComplete(afterSync.id, true, afterSync.version))
            val completeHandle = PendingConfirmationHandle(completePreview, sessionId = "s1", configRevision = 1L)
            repo.updateTask(afterSync.id, afterSync.version, draft("用户手动最新标题"))

            val secondOutcome = gate.confirm(completeHandle)
            assertTrue("手动修改后旧预览必须拒写", secondOutcome is TaskConfirmOutcome.Rejected)
            assertEquals(TaskWriteError.VERSION_CONFLICT, (secondOutcome as TaskConfirmOutcome.Rejected).result.failure.error)

            val finalTask = repo.getTask(original.id)!!
            assertEquals("用户手动最新标题", finalTask.title)
            assertNull(finalTask.completedAt)
            assertEquals(original.version + 2, finalTask.version)
        } finally {
            db.close()
        }
    }

    @Test
    fun r05ConcurrentManualAndAgentWritesHaveExactlyOneWinner() = runBlocking {
        val (db, repo) = openTempRepo("r05-race")
        try {
            val original = repo.createTask(draft("并发基线任务"))
            val tools = TaskWriteTools(RepositoryTaskWriteGateway(repo), { LocalDateTime.now(clock) })
            val gate = GatedTaskWriteConfirmationPort(tools, initialEnabled = true, initialSessionId = "s2", initialConfigRevision = 1L)
            val preview = ready(tools.previewUpdate(original.id, original.version, draft("AI 并发修改")))
            val handle = PendingConfirmationHandle(preview, sessionId = "s2", configRevision = 1L)

            val start = CompletableDeferred<Unit>()
            val manualJob = async(Dispatchers.IO) {
                start.await()
                runCatching { repo.updateTask(original.id, original.version, draft("手动并发修改")) }
            }
            val agentJob = async(Dispatchers.IO) {
                start.await()
                gate.confirm(handle)
            }
            start.complete(Unit)

            val manualResult = manualJob.await()
            val agentOutcome = agentJob.await()
            val winners = listOf(manualResult.isSuccess, agentOutcome is TaskConfirmOutcome.Committed).count { it }
            assertEquals("同版本并发写入必须有且仅有一方成功", 1, winners)

            if (manualResult.isFailure) {
                assertEquals(DataError.VERSION_CONFLICT, (manualResult.exceptionOrNull() as DataException).code)
            }
            if (agentOutcome is TaskConfirmOutcome.Rejected) {
                assertEquals(TaskWriteError.VERSION_CONFLICT, agentOutcome.result.failure.error)
            } else {
                assertTrue(agentOutcome is TaskConfirmOutcome.Committed)
            }

            val finalTask = repo.getTask(original.id)!!
            assertEquals(original.version + 1, finalTask.version)
            assertEquals(if (manualResult.isSuccess) "手动并发修改" else "AI 并发修改", finalTask.title)
        } finally {
            db.close()
        }
    }

    @Test
    fun r05AgentAndManualEditsDuringSchoolFetchAreProtectedFromStaleSync() = runBlocking {
        val (db, repo) = openTempRepo("r05-interleave")
        try {
            val adapter = ControlledAdapter().apply {
                taskResult = ModuleResult.Success(listOf(ImportedTask("r05-t2", draft("同步原任务"))))
            }
            val sync = SyncCoordinator(repo, adapter, clock)
            sync.synchronize(force = true)
            val original = repo.snapshot().tasks.single()

            val tools = TaskWriteTools(RepositoryTaskWriteGateway(repo), { LocalDateTime.now(clock) })
            val gate = GatedTaskWriteConfirmationPort(tools, initialEnabled = true, initialSessionId = "s3", initialConfigRevision = 1L)
            val preview = ready(tools.previewUpdate(original.id, original.version, draft("AI 已确认内容")))
            val handle = PendingConfirmationHandle(preview, sessionId = "s3", configRevision = 1L)

            adapter.taskResult = ModuleResult.Success(listOf(ImportedTask("r05-t2", draft("迟到学校同步内容"))))
            adapter.beforeTasks = {
                val committed = gate.confirm(handle)
                assertTrue(committed is TaskConfirmOutcome.Committed)
                val receipt = (committed as TaskConfirmOutcome.Committed).result.receipt
                repo.updateTask(original.id, receipt.version, draft("用户最终手动内容"))
            }

            val syncResult = withContext(Dispatchers.IO) { sync.synchronize(force = true) } as SyncRunResult.Finished
            val taskModule = syncResult.summary.modules.single { it.module == SyncModule.TASKS }
            assertEquals(SyncStatus.IDLE, taskModule.status)
            assertEquals(1, taskModule.protectedCount)

            val finalTask = repo.getTask(original.id)!!
            assertEquals("用户最终手动内容", finalTask.title)
            assertTrue(finalTask.manualDirty)
            assertEquals(original.version + 2, finalTask.version)

            val replayOutcome = gate.confirm(handle)
            assertTrue("已消费预览不可重复提交", replayOutcome is TaskConfirmOutcome.Rejected)
            assertEquals(finalTask, repo.getTask(original.id))
        } finally {
            db.close()
        }
    }

    // ==================== R06：基础版升级无损、关闭 AI 可用与业务备份恢复 ====================

    @Test
    fun r06V1BaselineWithRecordsMigratesLosslesslyAndWorksWithAiDisabled() = runBlocking {
        val dbName = newDbName("r06-v1-records")
        createV1BaselineDatabase(dbName, withRecords = true)

        val upgraded = CourseKeeperDatabase.open(context, dbName)
        try {
            val repo = CourseKeeperRepository(upgraded, clock)
            val state = repo.snapshot()
            assertEquals("retained-term", state.semesters.single().id)
            assertEquals(3L, state.semesters.single().version)
            assertEquals("retained-course", state.courses.single().id)
            assertEquals(4L, state.courses.single().version)
            assertEquals("retained-schedule", state.schedules.single().id)
            assertEquals("retained-course", state.schedules.single().courseId)
            assertEquals("1,3,5,7,9,11,13,15", state.schedules.single().weeksText)
            assertNull(state.schedules.single().teacher)

            val retained = state.tasks.single()
            assertEquals("retained-id", retained.id)
            assertEquals(7L, retained.version)
            assertEquals("deleted-course", retained.courseId)
            assertNotNull(retained.completedAt)
            assertNull(retained.dueAt)
            assertTrue(retained.manualDirty)

            // AI 未初始化 / 关闭状态下，基础维护与幂等请求完全可用。
            val created = repo.createTask(draft("升级后手动新增任务"), requestId = "r06-create-1")
            val replayed = repo.createTask(draft("升级后手动新增任务"), requestId = "r06-create-1")
            assertTrue(replayed.replayed)
            assertEquals(created.id, replayed.id)
            assertEquals(2, repo.snapshot().tasks.size)
        } finally {
            upgraded.close()
        }
    }

    @Test
    fun r06EmptyV1BaselineMigratesCleanlyWithoutInventingRecords() = runBlocking {
        val dbName = newDbName("r06-v1-empty")
        createV1BaselineDatabase(dbName, withRecords = false)

        val upgraded = CourseKeeperDatabase.open(context, dbName)
        try {
            val repo = CourseKeeperRepository(upgraded, clock)
            val state = repo.snapshot()
            assertTrue(state.semesters.isEmpty())
            assertTrue(state.courses.isEmpty())
            assertTrue(state.schedules.isEmpty())
            assertTrue(state.tasks.isEmpty())

            repo.createTask(draft("空库升级后新建任务"))
            assertEquals(1, repo.snapshot().tasks.size)
        } finally {
            upgraded.close()
        }
    }

    @Test
    fun r06ConsistentBusinessBackupRestoreExcludesByokAndPreservesData() = runBlocking {
        val srcName = newDbName("r06-backup-src")
        val dstName = newDbName("r06-backup-dst")
        val byokDir = newNoBackupDir("r06-byok-excluded")
        val keys = newTestKeyProvider("r06")
        val storeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        var db = CourseKeeperDatabase.open(context, srcName)
        try {
            // 在独立的 noBackupFilesDir 中同时写入一条加密 BYOK 凭据，验证业务库备份不包含它。
            val credStore = AiCredentialStore(
                PreferenceAiConfigPersistence.open(File(byokDir, "config.preferences_pb"), storeScope),
                CredentialVault(File(byokDir, "credentials"), keys),
            )
            val cfg = credStore.saveConfig(AiConfigDraft(
                AiProtocol.OPENAI_COMPATIBLE_CHAT_COMPLETIONS,
                "https://synthetic.example/v1",
                "r06-model",
                ApiKeySaveMode.ENCRYPTED_PERSISTENT,
            )).getOrThrow()
            credStore.saveKey(SecretKeyInput(SYNTHETIC_KEY), ApiKeySaveMode.ENCRYPTED_PERSISTENT, cfg.revision).getOrThrow()

            var repo = CourseKeeperRepository(db, clock)
            val adapter = ControlledAdapter().apply {
                courseResult = ModuleResult.Success(listOf(ImportedCourse(
                    "c-backup",
                    CourseDraft("备份恢复课程", schedules = listOf(ScheduleDraft(1, 1, 2, 1, 16))),
                )))
                taskResult = ModuleResult.Success(listOf(
                    ImportedTask("t-deleted", draft("将被删除的同步任务"), "c-backup"),
                    ImportedTask(
                        "t-submitted",
                        draft("学校已提交自动完成"),
                        "c-backup",
                        sourceCourseId = "sc-1001",
                        sourceCourseName = "来源课程名",
                        schoolSubmission = "SUBMITTED",
                    ),
                ), sourceCourseIds = setOf("sc-1001", "sc-empty"))
            }
            SyncCoordinator(repo, adapter, clock).synchronize(force = true)

            val toDelete = repo.snapshot().tasks.single { it.externalId == "t-deleted" }
            repo.deleteTask(toDelete.id, toDelete.version)
            val manualDraft = draft("本地手动完成任务").copy(courseId = repo.snapshot().courses.single().id)
            val manual = repo.createTask(manualDraft, requestId = "r06-manual-req")
            repo.setTaskCompleted(manual.id, true, 1L)

            val expectedSnapshot = repo.snapshot()
            val expectedCache = repo.knownSourceCourseIds(adapter.schoolId)
            assertEquals(setOf("sc-1001", "sc-empty"), expectedCache)

            // 一致关闭 SQLite 后复制业务数据库文件（不复制 noBackupFilesDir/byok）。
            db.close()
            val srcFile = context.getDatabasePath(srcName)
            val dstFile = context.getDatabasePath(dstName)
            assertFalse("业务数据库字节流绝不能包含测试 API Key", srcFile.readBytes().toString(Charsets.UTF_8).contains(SYNTHETIC_KEY))
            srcFile.copyTo(dstFile, overwrite = true)

            db = CourseKeeperDatabase.open(context, dstName)
            repo = CourseKeeperRepository(db, clock)
            assertEquals(expectedSnapshot, repo.snapshot())
            assertEquals(expectedCache, repo.knownSourceCourseIds(adapter.schoolId))

            val replay = repo.createTask(manualDraft, requestId = "r06-manual-req")
            assertTrue(replay.replayed)
            assertEquals(manual.id, replay.id)
            assertEquals(manual.version, replay.version)

            // 恢复后再次同步：墓碑仍然生效，已删同步任务不复活，手动完成记录不回退。
            SyncCoordinator(repo, adapter, clock).synchronize(force = true)
            assertEquals(expectedSnapshot.tasks, repo.snapshot().tasks)
            assertNotNull(repo.getTask(manual.id)!!.completedAt)
        } finally {
            db.close()
            storeScope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
        }
    }

    // ==================== R10：掩码、Keystore、清除、恢复失败、改地址与跨域阻断 ====================

    @Test
    fun r10MaskingRealKeystorePersistenceRestartAndClearKeyPreserveBusinessData() = runBlocking {
        val (db, repo) = openTempRepo("r10-business")
        val byokDir = newNoBackupDir("r10-persist")
        val keys = newTestKeyProvider("r10-persist")
        val prefFile = File(byokDir, "config.preferences_pb")
        val credDir = File(byokDir, "credentials")

        val scope1 = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val scope2 = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            repo.createCourse(CourseDraft("R10 业务保留课程"))
            repo.createTask(draft("R10 业务保留任务"))
            val businessBefore = repo.snapshot()

            // 1. 默认 SESSION_ONLY：掩码展示、输入擦除、不落盘密文。
            val store1 = AiCredentialStore(
                PreferenceAiConfigPersistence.open(prefFile, scope1),
                CredentialVault(credDir, keys),
            )
            val cfg1 = store1.saveConfig(AiConfigDraft(
                AiProtocol.OPENAI_COMPATIBLE_CHAT_COMPLETIONS,
                "https://synthetic.example/v1",
                "r10-model",
                ApiKeySaveMode.SESSION_ONLY,
            )).getOrThrow()
            val secretInput = SecretKeyInput(SYNTHETIC_KEY)
            val savedSession = store1.saveKey(secretInput, ApiKeySaveMode.SESSION_ONLY, cfg1.revision).getOrThrow()
            assertTrue("SecretKeyInput 消费后必须立即擦除", secretInput.isBlank())
            assertEquals(CredentialStatus.SESSION_ONLY, savedSession.credentialStatus)
            assertNotNull(savedSession.maskedKeyHint)
            assertFalse(savedSession.maskedKeyHint!!.contains(SYNTHETIC_KEY))
            assertFalse(savedSession.toString().contains(SYNTHETIC_KEY))
            assertTrue("SESSION_ONLY 绝不在磁盘落密文", credDir.listFiles().orEmpty().isEmpty())

            // 2. 切换为 ENCRYPTED_PERSISTENT（真实 Android Keystore AES-GCM），同意并开启 AI。
            val migrated = store1.saveConfig(AiConfigDraft(
                AiProtocol.OPENAI_COMPATIBLE_CHAT_COMPLETIONS,
                "https://synthetic.example/v1",
                "r10-model",
                ApiKeySaveMode.ENCRYPTED_PERSISTENT,
            )).getOrThrow()
            assertEquals(CredentialStatus.ENCRYPTED_SAVED, migrated.credentialStatus)
            assertEquals(1, credDir.listFiles().orEmpty().size)

            val consented = store1.recordConsent(migrated.normalizedEndpoint, migrated.revision).getOrThrow()
            store1.bindRuntimeInvalidator { }
            assertTrue(store1.recordProbeResult(AiProbeKind.CONNECTION, consented.revision, true))
            assertTrue(store1.recordProbeResult(AiProbeKind.TOOL_CALLING, consented.revision, true))
            assertTrue(store1.setEnabled(true).getOrThrow().enabled)

            scope1.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
            byokDir.walkTopDown().filter { it.isFile }.forEach { file ->
                assertFalse("磁盘文件 ${file.name} 绝不能包含明文 Key", file.readBytes().toString(Charsets.UTF_8).contains(SYNTHETIC_KEY))
            }

            // 3. 模拟进程重启：重新打开 DataStore + 真实 Android Keystore 自动解密恢复。
            val store2 = AiCredentialStore(
                PreferenceAiConfigPersistence.open(prefFile, scope2),
                CredentialVault(credDir, keys),
            )
            val restored = store2.awaitReady()
            assertEquals(CredentialStatus.ENCRYPTED_SAVED, restored.credentialStatus)
            assertTrue(restored.enabled)
            assertTrue(restored.isCurrentRevisionVerifiedForAgent)
            val token = requireNotNull(store2.authProvider.resolveForEndpoint(restored.normalizedEndpoint, restored.revision))
            assertEquals("ModelAuthToken(***)", token.toString())
            assertEquals("Bearer $SYNTHETIC_KEY", token.useForAuthorization { it })
            assertTrue("一次性鉴权令牌用后必须不可再次读取", runCatching { token.useForAuthorization { it } }.isFailure)

            // 4. 清除本机密钥：AI 关闭、密文删除、业务课程任务完全不受影响。
            val cleared = store2.clearKey().getOrThrow()
            assertFalse(cleared.enabled)
            assertEquals(CredentialStatus.MISSING, cleared.credentialStatus)
            assertNull(cleared.maskedKeyHint)
            assertTrue(credDir.listFiles().orEmpty().isEmpty())
            assertEquals(businessBefore, repo.snapshot())
        } finally {
            scope1.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
            scope2.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
            db.close()
        }
    }

    @Test
    fun r10EndpointPathChangeClearsKeyConsentAndBlocksOldLease() = runBlocking {
        val byokDir = newNoBackupDir("r10-move")
        val keys = newTestKeyProvider("r10-move")
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val credDir = File(byokDir, "credentials")
            val store = AiCredentialStore(
                PreferenceAiConfigPersistence.open(File(byokDir, "config.preferences_pb"), scope),
                CredentialVault(credDir, keys),
            )
            val cfg = store.saveConfig(AiConfigDraft(
                AiProtocol.OPENAI_COMPATIBLE_CHAT_COMPLETIONS,
                "https://synthetic.example/v1",
                "r10-model",
                ApiKeySaveMode.ENCRYPTED_PERSISTENT,
            )).getOrThrow()
            val keyed = store.saveKey(SecretKeyInput(SYNTHETIC_KEY), ApiKeySaveMode.ENCRYPTED_PERSISTENT, cfg.revision).getOrThrow()
            val consented = store.recordConsent(keyed.normalizedEndpoint, keyed.revision).getOrThrow()

            val oldLease = requireNotNull(store.authProvider.resolveForEndpoint(consented.normalizedEndpoint, consented.revision))
            assertFalse(oldLease.isClosed())

            // 非 HTTPS 地址必须被拒且不破坏现有有效凭据。
            assertTrue(store.saveConfig(AiConfigDraft(
                AiProtocol.OPENAI_COMPATIBLE_CHAT_COMPLETIONS,
                "http://jw.stu.edu.cn",
                "r10-model",
                ApiKeySaveMode.ENCRYPTED_PERSISTENT,
            )).isFailure)

            // 同域改路径：立即清空旧 Key、授权、密文并作废旧令牌。
            val moved = store.saveConfig(AiConfigDraft(
                AiProtocol.OPENAI_COMPATIBLE_CHAT_COMPLETIONS,
                "https://synthetic.example/v2",
                "r10-model",
                ApiKeySaveMode.ENCRYPTED_PERSISTENT,
            )).getOrThrow()
            assertEquals(consented.revision + 1, moved.revision)
            assertEquals(CredentialStatus.MISSING, moved.credentialStatus)
            assertNull(moved.consentedEndpoint)
            assertNull(moved.maskedKeyHint)
            assertTrue(oldLease.isClosed())
            assertNull(store.authProvider.resolveForEndpoint(consented.normalizedEndpoint, consented.revision))
            assertTrue(credDir.listFiles().orEmpty().isEmpty())

            val staleInput = SecretKeyInput(SYNTHETIC_KEY)
            assertTrue(store.saveKey(staleInput, ApiKeySaveMode.ENCRYPTED_PERSISTENT, consented.revision).isFailure)
            assertTrue("失败分支也必须擦除 SecretKeyInput", staleInput.isBlank())
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
        }
    }

    @Test
    fun r10CorruptedCiphertextTriggersRecoveryFailedWithoutTouchingBusinessData() = runBlocking {
        val (db, repo) = openTempRepo("r10-recovery")
        val byokDir = newNoBackupDir("r10-recovery")
        val keys = newTestKeyProvider("r10-recovery")
        val prefFile = File(byokDir, "config.preferences_pb")
        val credDir = File(byokDir, "credentials")

        val scope1 = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val scope2 = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            repo.createCourse(CourseDraft("恢复失败保留课程"))
            repo.createTask(draft("恢复失败保留任务"))
            val businessBefore = repo.snapshot()

            val store1 = AiCredentialStore(
                PreferenceAiConfigPersistence.open(prefFile, scope1),
                CredentialVault(credDir, keys),
            )
            val cfg = store1.saveConfig(AiConfigDraft(
                AiProtocol.OPENAI_COMPATIBLE_CHAT_COMPLETIONS,
                "https://synthetic.example/v1",
                "r10-model",
                ApiKeySaveMode.ENCRYPTED_PERSISTENT,
            )).getOrThrow()
            store1.saveKey(SecretKeyInput(SYNTHETIC_KEY), ApiKeySaveMode.ENCRYPTED_PERSISTENT, cfg.revision).getOrThrow()
            scope1.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()

            // 篡改密文文件最后一个字节，模拟密文损坏 / 解密失败。
            val cipherFile = credDir.listFiles()!!.single()
            val corrupted = cipherFile.readBytes().apply { this[lastIndex] = (last().toInt() xor 0xFF).toByte() }
            cipherFile.writeBytes(corrupted)

            val store2 = AiCredentialStore(
                PreferenceAiConfigPersistence.open(prefFile, scope2),
                CredentialVault(credDir, keys),
            )
            val recovered = store2.awaitReady()
            assertEquals(CredentialStatus.RECOVERY_FAILED, recovered.credentialStatus)
            assertFalse(recovered.enabled)
            assertNotNull(recovered.recoveryErrorMessage)
            assertFalse(recovered.recoveryErrorMessage!!.contains(byokDir.absolutePath))
            assertFalse(recovered.recoveryErrorMessage!!.contains(SYNTHETIC_KEY))
            assertEquals("凭据恢复失败绝不能清空课程和任务", businessBefore, repo.snapshot())

            // 重新填写新 Key 可恢复正常保存。
            val fixed = store2.saveKey(SecretKeyInput("sk-r10-replacement-5678"), ApiKeySaveMode.ENCRYPTED_PERSISTENT, recovered.revision).getOrThrow()
            assertEquals(CredentialStatus.ENCRYPTED_SAVED, fixed.credentialStatus)
            assertNull(fixed.recoveryErrorMessage)
        } finally {
            scope1.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
            scope2.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
            db.close()
        }
    }

    @Test
    fun r10BackupExclusionManifestAndCrossOriginRedirectBlocked() = runBlocking {
        // 1. 核验 Manifest 备份排除（allowBackup=false）与凭据目录位于系统自动排除的 noBackupFilesDir。
        val appFlags = context.applicationInfo.flags
        assertEquals("AndroidManifest 必须保持 android:allowBackup=\"false\"", 0, appFlags and ApplicationInfo.FLAG_ALLOW_BACKUP)
        val byokDir = newNoBackupDir("r10-redirect")
        assertTrue(byokDir.canonicalPath.startsWith(context.noBackupFilesDir.canonicalPath))

        // 2. 启动两台设备内本地 HTTPS MockWebServer，验证 302 跨域跳转被阻断且不转发 Authorization。
        val localhost = InetAddress.getByName("127.0.0.1").hostAddress!!
        val cert = HeldCertificate.Builder()
            .addSubjectAlternativeName(localhost)
            .addSubjectAlternativeName("localhost")
            .build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()

        val serverOrigin = MockWebServer().apply { useHttps(serverTls.sslSocketFactory(), false) }
        val serverTarget = MockWebServer().apply { useHttps(serverTls.sslSocketFactory(), false) }
        val keys = newTestKeyProvider("r10-redirect")
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            serverOrigin.start(InetAddress.getByName("127.0.0.1"), 0)
            serverTarget.start(InetAddress.getByName("127.0.0.1"), 0)

            val targetUrl = serverTarget.url("/steal").toString()
            serverOrigin.enqueue(MockResponse().setResponseCode(302).addHeader("Location", targetUrl))
            serverTarget.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

            val store = AiCredentialStore(
                PreferenceAiConfigPersistence.open(File(byokDir, "config.preferences_pb"), scope),
                CredentialVault(File(byokDir, "credentials"), keys),
            )
            val baseUrl = serverOrigin.url("/v1").toString().removeSuffix("/")
            val cfg = store.saveConfig(AiConfigDraft(
                AiProtocol.OPENAI_COMPATIBLE_CHAT_COMPLETIONS,
                baseUrl,
                "r10-model",
                ApiKeySaveMode.ENCRYPTED_PERSISTENT,
            )).getOrThrow()
            val keyed = store.saveKey(SecretKeyInput(SYNTHETIC_KEY), ApiKeySaveMode.ENCRYPTED_PERSISTENT, cfg.revision).getOrThrow()
            val consented = store.recordConsent(keyed.normalizedEndpoint, keyed.revision).getOrThrow()

            val tlsClient = OkHttpClient.Builder()
                .sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager)
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build()
            val adapter = ModelAdapter(store.authProvider, client = tlsClient)
            val result = adapter.chatCompletion(
                normalizedEndpoint = consented.normalizedEndpoint,
                configRevision = consented.revision,
                model = consented.modelName,
                messages = listOf(ModelAdapter.Message(role = "user", content = "ping")),
                maxTokens = 64,
                allowEmptyContent = true,
            )

            assertTrue("跨域重定向必须返回 Failure", result is ModelAdapter.CompletionResult.Failure)
            val failure = result as ModelAdapter.CompletionResult.Failure
            assertEquals(AiProbeErrorCode.REDIRECT_BLOCKED, failure.code)
            assertFalse(failure.retryable)
            assertEquals(1, serverOrigin.requestCount)
            assertEquals("跨域跳转目标站必须收到 0 次请求，严禁转发 Authorization", 0, serverTarget.requestCount)
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
            runCatching { serverOrigin.shutdown() }
            runCatching { serverTarget.shutdown() }
        }
    }

    // ==================== 辅助工具 ====================

    private fun newDbName(prefix: String): String = "$prefix-${UUID.randomUUID()}.db".also { createdDbs += it }

    private fun openTempRepo(prefix: String): Pair<CourseKeeperDatabase, CourseKeeperRepository> {
        val db = CourseKeeperDatabase.open(context, newDbName(prefix))
        return db to CourseKeeperRepository(db, clock)
    }

    private fun newNoBackupDir(prefix: String): File =
        File(context.noBackupFilesDir, "byok-test-$prefix-${UUID.randomUUID()}").apply { mkdirs() }.also { createdDirs += it }

    private fun newTestKeyProvider(prefix: String): AndroidCredentialKeyProvider =
        AndroidCredentialKeyProvider("coursekeeper.byok.test.$prefix.${UUID.randomUUID()}").also { createdKeyProviders += it }

    private fun draft(title: String) = TaskDraft(title = title, type = TaskType.HOMEWORK, dueAt = null, courseId = null)

    private fun ready(result: TaskWritePreviewResult): TaskWritePreview = (result as TaskWritePreviewResult.Ready).preview

    /** 按 `app/schemas/.../1.json` 精确构造基础版 v1 SQLite 表，验证真实 Android 设备上的 v1→v5 迁移。 */
    private fun createV1BaselineDatabase(dbName: String, withRecords: Boolean) {
        context.openOrCreateDatabase(dbName, 0, null).use { old ->
            old.execSQL("CREATE TABLE IF NOT EXISTS `semesters` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `startsOn` TEXT, `weekCount` INTEGER NOT NULL, `version` INTEGER NOT NULL, PRIMARY KEY(`id`))")
            old.execSQL("CREATE TABLE IF NOT EXISTS `periods` (`semesterId` TEXT NOT NULL, `number` INTEGER NOT NULL, `startsAt` TEXT NOT NULL, `endsAt` TEXT NOT NULL, PRIMARY KEY(`semesterId`, `number`), FOREIGN KEY(`semesterId`) REFERENCES `semesters`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)")
            old.execSQL("CREATE TABLE IF NOT EXISTS `courses` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `semesterId` TEXT, `teacher` TEXT, `source` TEXT NOT NULL, `externalId` TEXT, `version` INTEGER NOT NULL, `manualDirty` INTEGER NOT NULL, PRIMARY KEY(`id`))")
            old.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_courses_source_externalId` ON `courses` (`source`, `externalId`)")
            old.execSQL("CREATE TABLE IF NOT EXISTS `schedules` (`id` TEXT NOT NULL, `courseId` TEXT NOT NULL, `dayOfWeek` INTEGER NOT NULL, `startPeriod` INTEGER NOT NULL, `endPeriod` INTEGER NOT NULL, `startWeek` INTEGER NOT NULL, `endWeek` INTEGER NOT NULL, `weekPattern` TEXT NOT NULL, `location` TEXT, PRIMARY KEY(`id`), FOREIGN KEY(`courseId`) REFERENCES `courses`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)")
            old.execSQL("CREATE INDEX IF NOT EXISTS `index_schedules_courseId` ON `schedules` (`courseId`)")
            old.execSQL("CREATE TABLE IF NOT EXISTS `tasks` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `type` TEXT NOT NULL, `dueAt` TEXT, `courseId` TEXT, `completedAt` TEXT, `source` TEXT NOT NULL, `externalId` TEXT, `version` INTEGER NOT NULL, `manualDirty` INTEGER NOT NULL, PRIMARY KEY(`id`))")
            old.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_tasks_source_externalId` ON `tasks` (`source`, `externalId`)")
            old.execSQL("CREATE INDEX IF NOT EXISTS `index_tasks_courseId` ON `tasks` (`courseId`)")
            old.execSQL("CREATE INDEX IF NOT EXISTS `index_tasks_dueAt` ON `tasks` (`dueAt`)")
            old.execSQL("CREATE TABLE IF NOT EXISTS `sync_records` (`module` TEXT NOT NULL, `schoolId` TEXT, `status` TEXT NOT NULL, `lastAttemptAt` TEXT, `lastSuccessAt` TEXT, `errorCode` TEXT, `inserted` INTEGER NOT NULL, `updated` INTEGER NOT NULL, `protectedCount` INTEGER NOT NULL, `missingIdentity` INTEGER NOT NULL, PRIMARY KEY(`module`))")
            old.execSQL("CREATE TABLE IF NOT EXISTS `data_revision` (`id` INTEGER NOT NULL, `revision` INTEGER NOT NULL, PRIMARY KEY(`id`))")

            if (withRecords) {
                old.insertOrThrow("semesters", null, ContentValues().apply {
                    put("id", "retained-term"); put("name", "秋季"); put("startsOn", "2026-09-07")
                    put("weekCount", 20); put("version", 3L)
                })
                old.insertOrThrow("courses", null, ContentValues().apply {
                    put("id", "retained-course"); put("title", "旧同步课程"); put("semesterId", "retained-term")
                    putNull("teacher"); put("source", "SYNC"); put("externalId", "old-course-1")
                    put("version", 4L); put("manualDirty", 0)
                })
                old.insertOrThrow("schedules", null, ContentValues().apply {
                    put("id", "retained-schedule"); put("courseId", "retained-course"); put("dayOfWeek", 1)
                    put("startPeriod", 1); put("endPeriod", 2); put("startWeek", 1); put("endWeek", 16)
                    put("weekPattern", "ODD"); put("location", "教学楼")
                })
                old.insertOrThrow("tasks", null, ContentValues().apply {
                    put("id", "retained-id"); put("title", "旧手动保护任务"); put("type", "LAB_REPORT")
                    putNull("dueAt"); put("courseId", "deleted-course"); put("completedAt", "2026-11-09T00:00")
                    put("source", "SYNC"); put("externalId", "stable-ext-1"); put("version", 7L); put("manualDirty", 1)
                })
            }
            old.version = 1
        }
    }

    private class ControlledAdapter(override val schoolId: String = "synthetic-school") : SchoolAdapter {
        var courseResult: ModuleResult<ImportedCourse> = ModuleResult.Success(emptyList())
        var taskResult: ModuleResult<ImportedTask> = ModuleResult.Success(emptyList())
        var beforeTasks: (suspend () -> Unit)? = null

        override suspend fun checkSession(): SessionState = SessionState.VALID
        override suspend fun fetchCourses(): ModuleResult<ImportedCourse> = courseResult
        override suspend fun fetchTasks(): ModuleResult<ImportedTask> {
            beforeTasks?.invoke()
            return taskResult
        }
    }

    companion object {
        private const val SYNTHETIC_KEY = "sk-r10-synthetic-device-test-9876"
    }
}
