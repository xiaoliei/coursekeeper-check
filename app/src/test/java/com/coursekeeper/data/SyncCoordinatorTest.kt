package com.coursekeeper.data

import com.coursekeeper.data.model.*
import com.coursekeeper.data.sync.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.shadows.ShadowLog
import java.time.Duration
import java.time.LocalDateTime

class SyncCoordinatorTest : DataTestBase() {
    @Test fun duplicateImportsAndUnchangedRefreshKeepIdsVersionsAndSchedulesStable() = runTest {
        val adapter = FakeAdapter().apply {
            courseResult = ModuleResult.Success(listOf(ImportedCourse("course-1", CourseDraft("数据库", schedules = listOf(ScheduleDraft(1, 1, 2, 1, 16))))))
            taskResult = ModuleResult.Success(listOf(ImportedTask("task-1", draft(), "course-1"), ImportedTask("task-1", draft(), "course-1")))
        }
        val sync = coordinator(adapter)
        sync.synchronize()
        val before = repository.snapshot()
        sync.synchronize(force = true)
        val after = repository.snapshot()
        assertEquals(before.courses, after.courses)
        assertEquals(before.schedules, after.schedules)
        assertEquals(before.tasks, after.tasks)
        assertEquals(after.courses.single().id, after.tasks.single().courseId)
    }

    @Test fun changedRemoteFieldsIncrementVersionsAndEmptySuccessNeverClearsCache() = runTest {
        val adapter = FakeAdapter().apply { taskResult = ModuleResult.Success(listOf(ImportedTask("task", draft()))) }
        val sync = coordinator(adapter)
        sync.synchronize()
        val id = repository.snapshot().tasks.single().id
        adapter.taskResult = ModuleResult.Success(listOf(ImportedTask("task", draft("学校更新"))))
        sync.synchronize(true)
        assertEquals(2L, repository.getTask(id)!!.version)
        adapter.taskResult = ModuleResult.Success(emptyList())
        sync.synchronize(true)
        assertEquals("学校更新", repository.getTask(id)!!.title)
    }

    @Test fun userEditsCompletionsAndDeletedImportedTasksAreProtected() = runTest {
        val adapter = FakeAdapter().apply { taskResult = ModuleResult.Success((1..3).map { ImportedTask("task-$it", draft("任务 $it")) }) }
        val sync = coordinator(adapter)
        sync.synchronize()
        val tasks = repository.snapshot().tasks.associateBy { it.externalId }
        repository.updateTask(tasks.getValue("task-1").id, 1, draft("用户修改"))
        repository.setTaskCompleted(tasks.getValue("task-2").id, true, 1)
        repository.deleteTask(tasks.getValue("task-3").id, 1)
        adapter.taskResult = ModuleResult.Success((1..3).map { ImportedTask("task-$it", draft("远程覆盖")) })
        sync.synchronize(true)
        val state = repository.snapshot()
        assertEquals(2, state.tasks.size)
        assertEquals("用户修改", state.tasks.single { it.externalId == "task-1" }.title)
        assertNotNull(state.tasks.single { it.externalId == "task-2" }.completedAt)
        assertEquals(3, state.syncRecords.single { it.module == SyncModule.TASKS }.protectedCount)
    }

    @Test fun malformedModuleRollsBackAllRowsWhileOtherModuleCommits() = runTest {
        val adapter = FakeAdapter().apply {
            courseResult = ModuleResult.Success(listOf(ImportedCourse("c", CourseDraft("成功课表"))))
            taskResult = ModuleResult.Success(listOf(ImportedTask("valid", draft()), ImportedTask("invalid", draft(" "))))
        }
        val result = coordinator(adapter).synchronize() as SyncRunResult.Finished
        assertEquals(SyncStatus.PARTIAL, result.summary.status)
        assertEquals(1, repository.snapshot().courses.size)
        assertTrue(repository.snapshot().tasks.isEmpty())
        assertNull(result.summary.modules.single { it.module == SyncModule.TASKS }.lastSuccessAt)
    }

    @Test fun conflictingRemoteIdentitiesRejectWholeModuleAndMissingIdentityIsDeferred() = runTest {
        val adapter = FakeAdapter().apply { taskResult = ModuleResult.Success(listOf(ImportedTask(null, draft()))) }
        val sync = coordinator(adapter)
        sync.synchronize()
        assertEquals(1, repository.snapshot().syncRecords.single { it.module == SyncModule.TASKS }.missingIdentity)
        adapter.taskResult = ModuleResult.Success(listOf(ImportedTask("same", draft("a")), ImportedTask("same", draft("b"))))
        sync.synchronize(true)
        assertTrue(repository.snapshot().tasks.isEmpty())
        assertEquals(SyncStatus.ERROR, repository.snapshot().syncRecords.single { it.module == SyncModule.TASKS }.status)
    }

    @Test fun throttleBoundaryForcedRefreshAndSessionChecksAreIndependent() = runTest {
        val adapter = FakeAdapter()
        val sync = coordinator(adapter)
        sync.synchronize()
        clock.current += Duration.ofMinutes(29)
        val skipped = sync.synchronize() as SyncRunResult.Finished
        assertEquals(SyncModule.entries.toSet(), skipped.throttled)
        assertEquals(1, adapter.taskCalls)
        assertEquals(2, adapter.checks)
        sync.synchronize(true)
        assertEquals(2, adapter.taskCalls)
        clock.current += Duration.ofMinutes(30)
        sync.synchronize()
        assertEquals(3, adapter.taskCalls)
    }

    @Test fun retriesStopAfterTwoAndOnlyFailedModuleIsFetchedNextTime() = runTest {
        val adapter = FakeAdapter().apply { taskResult = ModuleResult.Failure(SyncFailure.TIMEOUT, retryable = true) }
        val sync = coordinator(adapter)
        val partial = sync.synchronize() as SyncRunResult.Finished
        assertEquals(SyncStatus.PARTIAL, partial.summary.status)
        assertEquals(1, adapter.courseCalls)
        assertEquals(3, adapter.taskCalls)
        adapter.taskResult = ModuleResult.Success(emptyList())
        sync.synchronize()
        assertEquals(1, adapter.courseCalls)
        assertEquals(4, adapter.taskCalls)
    }

    @Test fun expiryWithinThrottleShowsBannerAndManualWritesStillWork() = runTest {
        val adapter = FakeAdapter()
        val sync = coordinator(adapter)
        sync.synchronize()
        adapter.session = SessionState.EXPIRED
        assertEquals(SyncStatus.EXPIRED, (sync.synchronize() as SyncRunResult.Finished).summary.status)
        repository.createTask(draft())
        assertEquals(1, repository.snapshot().tasks.size)
        assertEquals(1, adapter.taskCalls)
        adapter.session = SessionState.VALID
        assertEquals(SyncStatus.IDLE, (sync.synchronize() as SyncRunResult.Finished).summary.status)
    }

    @Test fun failedManualRefreshIsRetriedEvenWithRecentSuccess() = runTest {
        val adapter = FakeAdapter()
        val sync = coordinator(adapter)
        sync.synchronize()
        adapter.courseResult = ModuleResult.Failure(SyncFailure.PARSE_ERROR)
        adapter.taskResult = ModuleResult.Success(listOf(ImportedTask("t", draft("课表失败时仍可导入作业"))))
        sync.synchronize(force = true)
        assertEquals("课表失败时仍可导入作业", repository.snapshot().tasks.single().title)

        val failedAgain = sync.synchronize() as SyncRunResult.Finished
        assertEquals(setOf(SyncModule.TASKS), failedAgain.throttled)
        assertEquals(SyncFailure.PARSE_ERROR.name,
            failedAgain.summary.modules.single { it.module == SyncModule.COURSES }.errorCode)
        assertEquals(3, adapter.courseCalls)
        assertEquals(2, adapter.taskCalls)

        adapter.courseResult = ModuleResult.Success(emptyList())
        assertEquals(SyncStatus.IDLE, (sync.synchronize() as SyncRunResult.Finished).summary.status)
    }

    @Test fun networkFailurePreservesDataAndLastSuccessfulTime() = runTest {
        val adapter = FakeAdapter().apply { taskResult = ModuleResult.Success(listOf(ImportedTask("t", draft()))) }
        val sync = coordinator(adapter)
        sync.synchronize()
        val before = repository.snapshot()
        clock.current += Duration.ofHours(1)
        adapter.session = SessionState.OFFLINE
        assertEquals(SyncStatus.OFFLINE, (sync.synchronize() as SyncRunResult.Finished).summary.status)
        assertEquals(before.tasks, repository.snapshot().tasks)
        assertEquals(before.syncRecords.map { it.lastSuccessAt }, repository.snapshot().syncRecords.map { it.lastSuccessAt })
    }

    @Test fun manualWriteDuringNetworkRequestIsNeverOverwritten() = runTest {
        val adapter = FakeAdapter().apply { taskResult = ModuleResult.Success(listOf(ImportedTask("t", draft()))) }
        val sync = coordinator(adapter)
        sync.synchronize()
        val task = repository.snapshot().tasks.single()
        adapter.beforeTasks = { repository.updateTask(task.id, 1, draft("并发手动修改")) }
        adapter.taskResult = ModuleResult.Success(listOf(ImportedTask("t", draft("迟到的远程数据"))))
        // Use real time while the injected second writer runs on Room's executor.
        withContext(Dispatchers.Default) { sync.synchronize(true) }
        assertEquals("并发手动修改", repository.getTask(task.id)!!.title)
    }

    @Test fun overlappingRefreshIsCoalescedAndCancellationLeavesNoSyncingState() = runTest {
        val entered = CompletableDeferred<Unit>()
        val adapter = FakeAdapter().apply { beforeCourses = { entered.complete(Unit); awaitCancellation() } }
        val sync = coordinator(adapter)
        val running = launch { sync.synchronize(true) }
        entered.await()
        assertEquals(SyncRunResult.InProgress, sync.synchronize(true))
        running.cancelAndJoin()
        assertFalse(repository.snapshot().syncRecords.any { it.status == SyncStatus.SYNCING })
        adapter.beforeCourses = {}
        assertTrue(sync.synchronize(true) is SyncRunResult.Finished)
    }

    @Test fun switchingSchoolCannotMergeIntoExistingSchoolCache() = runTest {
        val adapter = FakeAdapter()
        coordinator(adapter).synchronize()
        adapter.schoolId = "another-school"
        assertEquals(SyncRunResult.SchoolMismatch, coordinator(adapter).synchronize(true))
        assertEquals(1, adapter.courseCalls)
    }

    @Test fun resyncAfterDeletingImportedCourseUpdatesAndInsertsTasksWhileRetainingAssociation() = runTest {
        val adapter = FakeAdapter().apply {
            courseResult = ModuleResult.Success(listOf(ImportedCourse("c", CourseDraft("课程"))))
            taskResult = ModuleResult.Success(listOf(ImportedTask("t", draft(), "c")))
        }
        val sync = coordinator(adapter)
        sync.synchronize()
        val course = repository.snapshot().courses.single()
        val task = repository.snapshot().tasks.single()
        repository.deleteCourse(course.id, course.version)
        adapter.taskResult = ModuleResult.Success(listOf(
            ImportedTask("t", draft("学校修改标题"), "c"),
            ImportedTask("new", draft("新增作业"), "c"),
        ))
        val result = sync.synchronize(true) as SyncRunResult.Finished
        val record = result.summary.modules.single { it.module == SyncModule.TASKS }
        assertEquals(SyncStatus.IDLE, record.status)
        assertNull(record.errorCode)
        assertEquals(1, record.updated)
        assertEquals(1, record.inserted)
        val after = repository.snapshot()
        assertTrue(after.courses.isEmpty())
        val updated = after.tasks.single { it.externalId == "t" }
        assertEquals(task.id, updated.id)
        assertEquals("学校修改标题", updated.title)
        assertEquals(task.version + 1, updated.version)
        assertEquals(course.id, updated.courseId)
        // A new task cannot inherit another task's dangling course association.
        assertNull(after.tasks.single { it.externalId == "new" }.courseId)

        val repeated = sync.synchronize(true) as SyncRunResult.Finished
        val repeatedRecord = repeated.summary.modules.single { it.module == SyncModule.TASKS }
        assertEquals(SyncStatus.IDLE, repeatedRecord.status)
        assertEquals(0, repeatedRecord.inserted)
        assertEquals(0, repeatedRecord.updated)
        assertEquals(after.tasks, repository.snapshot().tasks)
    }

    @Test fun deletedNameLinkedCourseDoesNotBlockSchoolCompletion() = runTest {
        val imported = ImportedTask("t", draft(), sourceCourseName = "课程")
        val adapter = FakeAdapter().apply {
            courseResult = ModuleResult.Success(listOf(ImportedCourse("c", CourseDraft("课程"))))
            taskResult = ModuleResult.Success(listOf(imported))
        }
        val sync = coordinator(adapter)
        sync.synchronize()
        val before = repository.snapshot()
        val course = before.courses.single()
        assertEquals(course.id, before.tasks.single().courseId)
        repository.deleteCourse(course.id, course.version)
        adapter.taskResult = ModuleResult.Success(listOf(imported.copy(schoolSubmission = "SUBMITTED")))

        val result = sync.synchronize(true) as SyncRunResult.Finished
        val record = result.summary.modules.single { it.module == SyncModule.TASKS }
        assertEquals(SyncStatus.IDLE, record.status)
        assertEquals(1, record.updated)
        val task = repository.snapshot().tasks.single()
        assertEquals(course.id, task.courseId)
        assertEquals(LocalDateTime.now(clock), task.completedAt)
        assertEquals(2L, task.version)
        assertFalse(task.manualDirty)
    }

    @Test fun partialFieldsAfterCourseDeletionKeepAssociationAndCompleteTask() = runTest {
        val imported = ImportedTask("t", draft(), "c")
        val adapter = FakeAdapter().apply {
            courseResult = ModuleResult.Success(listOf(ImportedCourse("c", CourseDraft("课程"))))
            taskResult = ModuleResult.Success(listOf(imported))
        }
        val sync = coordinator(adapter)
        sync.synchronize()
        val course = repository.snapshot().courses.single()
        repository.deleteCourse(course.id, course.version)
        adapter.taskResult = ModuleResult.Success(listOf(imported.copy(
            fields = draft("来源页简写标题"), fieldsComplete = false, schoolSubmission = "SUBMITTED",
        )))

        val result = sync.synchronize(true) as SyncRunResult.Finished
        val record = result.summary.modules.single { it.module == SyncModule.TASKS }
        assertEquals(SyncStatus.IDLE, record.status)
        assertEquals(1, record.updated)
        val task = repository.snapshot().tasks.single()
        assertEquals(course.id, task.courseId)
        assertEquals(imported.fields.title, task.title)
        assertEquals(LocalDateTime.now(clock), task.completedAt)
        assertEquals(2L, task.version)
    }

    @Test fun failedFetchClearsPreviousCountsWhileKeepingDataAndLastSuccess() = runTest {
        val adapter = FakeAdapter()
        val sync = primeSuccessfulCounts(adapter)
        val before = repository.snapshot()
        val previous = before.syncRecords.single { it.module == SyncModule.TASKS }
        clock.current += Duration.ofMinutes(1)
        adapter.beforeTasks = {
            val running = repository.snapshot().syncRecords.single { it.module == SyncModule.TASKS }
            assertEquals(SyncStatus.SYNCING, running.status)
            assertZeroCounts(running)
        }
        adapter.taskResult = ModuleResult.Failure(SyncFailure.PARSE_ERROR)

        // The fake fetch reads Room on its executor; do not advance its timeout with the test clock.
        val result = withContext(Dispatchers.Default) { sync.synchronize(true) } as SyncRunResult.Finished
        val failed = result.summary.modules.single { it.module == SyncModule.TASKS }
        assertEquals(SyncFailure.PARSE_ERROR.name, failed.errorCode)
        assertEquals(SyncStatus.PARTIAL, result.summary.status)
        assertZeroCounts(failed)
        assertEquals(previous.lastSuccessAt, failed.lastSuccessAt)
        assertEquals(clock.instant(), failed.lastAttemptAt)
        assertEquals(before.tasks, repository.snapshot().tasks)
    }

    @Test fun invalidBatchClearsPreviousCountsAndRollsBackAllTaskChanges() = runTest {
        val adapter = FakeAdapter()
        val sync = primeSuccessfulCounts(adapter)
        val before = repository.snapshot()
        clock.current += Duration.ofMinutes(1)
        adapter.taskResult = ModuleResult.Success(listOf(
            ImportedTask("changed", draft("不能提交的批次更新")),
            ImportedTask("invalid", draft(" ")),
        ))

        val result = sync.synchronize(true) as SyncRunResult.Finished
        val failed = result.summary.modules.single { it.module == SyncModule.TASKS }
        assertEquals(SyncStatus.ERROR, failed.status)
        assertEquals(SyncFailure.INVALID_DATA.name, failed.errorCode)
        assertZeroCounts(failed)
        assertEquals(before.syncRecords.single { it.module == SyncModule.TASKS }.lastSuccessAt, failed.lastSuccessAt)
        assertEquals(before.tasks, repository.snapshot().tasks)
    }

    @Test fun expiredSessionClearsPreviousCountsEvenWithinThrottleWindow() = runTest {
        val adapter = FakeAdapter()
        val sync = primeSuccessfulCounts(adapter)
        val before = repository.snapshot()
        clock.current += Duration.ofMinutes(1)
        adapter.session = SessionState.EXPIRED

        val result = sync.synchronize() as SyncRunResult.Finished
        assertEquals(SyncStatus.EXPIRED, result.summary.status)
        assertEquals(2, adapter.taskCalls)
        result.summary.modules.forEach { failed ->
            assertZeroCounts(failed)
            assertEquals(before.syncRecords.single { it.module == failed.module }.lastSuccessAt, failed.lastSuccessAt)
            assertEquals(clock.instant(), failed.lastAttemptAt)
        }
        assertEquals(before.tasks, repository.snapshot().tasks)
    }

    @Test fun cancelledFetchClearsPreviousCountsAndKeepsLastSuccess() = runTest {
        val adapter = FakeAdapter()
        val sync = primeSuccessfulCounts(adapter)
        val before = repository.snapshot()
        clock.current += Duration.ofMinutes(1)
        val entered = CompletableDeferred<Unit>()
        adapter.beforeTasks = { entered.complete(Unit); awaitCancellation() }
        val running = launch { sync.synchronize(true) }
        entered.await()
        running.cancelAndJoin()

        val after = repository.snapshot()
        val interrupted = after.syncRecords.single { it.module == SyncModule.TASKS }
        assertEquals(SyncStatus.ERROR, interrupted.status)
        assertEquals(SyncFailure.INTERRUPTED.name, interrupted.errorCode)
        assertZeroCounts(interrupted)
        assertEquals(before.syncRecords.single { it.module == SyncModule.TASKS }.lastSuccessAt, interrupted.lastSuccessAt)
        assertEquals(before.tasks, after.tasks)
    }

    @Test fun unexpectedMergeFailureLogsLocationWithoutPrivateDataAndRollsBack() = runTest {
        val privateText = "private-task-marker"
        database.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER reject_test_task BEFORE INSERT ON tasks
            WHEN NEW.externalId = 'blocked'
            BEGIN SELECT RAISE(ABORT, 'private-task-marker'); END
        """.trimIndent())
        val adapter = FakeAdapter().apply {
            taskResult = ModuleResult.Success(listOf(
                ImportedTask("valid", draft()), ImportedTask("blocked", draft(privateText)),
            ))
        }
        ShadowLog.clear()

        val result = coordinator(adapter).synchronize() as SyncRunResult.Finished
        val failed = result.summary.modules.single { it.module == SyncModule.TASKS }
        assertEquals(SyncFailure.INVALID_DATA.name, failed.errorCode)
        assertZeroCounts(failed)
        assertTrue(repository.snapshot().tasks.isEmpty())
        val diagnostic = ShadowLog.getLogsForTag("SyncCoordinator").single()
        assertTrue(diagnostic.msg.contains("module=TASKS"))
        assertTrue(diagnostic.msg.contains("type="))
        assertTrue(diagnostic.msg.contains("com.coursekeeper."))
        assertFalse(diagnostic.msg.contains(privateText))
        assertNull(diagnostic.throwable)
    }

    @Test fun staleCoursesAbsentFromRemoteAreRemovedOnSyncAndUserEditsSurvive() = runTest {
        val schedule = ScheduleDraft(2, 3, 4, 1, 16)
        val adapter = FakeAdapter().apply {
            courseResult = ModuleResult.Success(listOf(
                ImportedCourse("course-1", CourseDraft("WEB应用技术", schedules = listOf(ScheduleDraft(4, 6, 7, 3, 18)))),
                // 此前导入过别的课表留下的课程：新课表里没有，同步后必须消失，否则会
                // 与新课表产生假冲突（实测“大学生人生哲学八讲”问题）。
                ImportedCourse("course-2", CourseDraft("大学生人生哲学八讲", schedules = listOf(schedule))),
                // 用户手动编辑过的同步课程视为本地意图，不清理。
                ImportedCourse("course-3", CourseDraft("手动改过", schedules = listOf(schedule))),
            ))
        }
        val sync = coordinator(adapter)
        sync.synchronize()
        val ids = repository.snapshot().courses.associateBy { it.externalId }
        repository.updateCourse(ids.getValue("course-3").id, 1, CourseDraft("手动改过", schedules = listOf(schedule)))

        val manual = repository.createCourse(CourseDraft("手动课", schedules = listOf(schedule)))
        val linked = repository.createTask(draft("原关联任务").copy(courseId = ids.getValue("course-2").id))
        repository.deleteCourse(ids.getValue("course-1").id, 1)
        adapter.courseResult = ModuleResult.Success(listOf(
            ImportedCourse("course-1", CourseDraft("WEB应用技术", schedules = listOf(ScheduleDraft(4, 6, 7, 3, 18)))),
        ), completeSnapshot = true)
        sync.synchronize(true)

        assertEquals(setOf(manual.id, ids.getValue("course-3").id), repository.snapshot().courses.map { it.id }.toSet())
        assertTrue(repository.snapshot().schedules.none { it.courseId == ids.getValue("course-2").id })
        assertEquals(ids.getValue("course-2").id, repository.getTask(linked.id)?.courseId)
    }

    @Test fun removedStaleCourseLeavesNoTombstoneSoSchoolCanBringItBack() = runTest {
        val adapter = FakeAdapter().apply {
            courseResult = ModuleResult.Success(listOf(ImportedCourse("c", CourseDraft("课程"))))
        }
        val sync = coordinator(adapter)
        sync.synchronize()
        adapter.courseResult = ModuleResult.Success(listOf(ImportedCourse("other", CourseDraft("保留课程"))), completeSnapshot = true)
        sync.synchronize(true)
        assertEquals(listOf("other"), repository.snapshot().courses.map { it.externalId })
        // 清理不写墓碑：学校之后重新排课时下一次同步仍会照常导入。
        adapter.courseResult = ModuleResult.Success(listOf(ImportedCourse("c", CourseDraft("课程"))))
        sync.synchronize(true)
        assertEquals(setOf("c", "other"), repository.snapshot().courses.map { it.externalId }.toSet())
    }

    @Test fun onlyNonemptyCompleteSnapshotsCanDeleteAbsentCoursesInTheirScope() = runTest {
        repository.saveSemester(SemesterRecord("old-term", "旧学期", null, 20), emptyList(), null)
        val oldTerm = ImportedCourse("old", CourseDraft("旧学期课", semesterId = "old-term"))
        val current = ImportedCourse("current", CourseDraft("当前课程", schedules = listOf(ScheduleDraft(2, 3, 4, 1, 16))))
        val adapter = FakeAdapter().apply { courseResult = ModuleResult.Success(listOf(oldTerm, current)) }
        val sync = coordinator(adapter)
        sync.synchronize()
        val before = repository.snapshot()

        val newCourse = ImportedCourse("new", CourseDraft("新课程"))
        for (result in listOf(ModuleResult.Success(emptyList(), completeSnapshot = true),
            ModuleResult.Success(listOf(newCourse)), ModuleResult.Success(listOf(oldTerm, newCourse), completeSnapshot = true))) {
            adapter.courseResult = result
            sync.synchronize(true)
            assertTrue(repository.snapshot().courses.containsAll(before.courses))
            assertEquals(before.schedules, repository.snapshot().schedules)
        }

        adapter.courseResult = ModuleResult.Success(listOf(newCourse), completeSnapshot = true)
        sync.synchronize(true)
        assertEquals(setOf("old", "new"), repository.snapshot().courses.map { it.externalId }.toSet())
        assertTrue(repository.snapshot().schedules.isEmpty())
    }

    @Test fun lateCourseSnapshotCannotPruneCoursesCommittedAfterItsBaseline() = runTest {
        val current = ImportedCourse("c", CourseDraft("原课程"))
        val late = FakeAdapter().apply { courseResult = ModuleResult.Success(listOf(current)) }
        val sync = coordinator(late)
        sync.synchronize()
        val newer = FakeAdapter().apply {
            courseResult = ModuleResult.Success(listOf(current, ImportedCourse("new", CourseDraft("新同步课程"))), completeSnapshot = true)
        }
        late.beforeCourses = { coordinator(newer).synchronize(true) }
        late.courseResult = ModuleResult.Success(listOf(current.copy(fields = CourseDraft("迟到的改名"))), completeSnapshot = true)
        val result = withContext(Dispatchers.Default) { sync.synchronize(true) } as SyncRunResult.Finished

        assertEquals(SyncFailure.VERSION_CONFLICT.name, result.summary.modules.single { it.module == SyncModule.COURSES }.errorCode)
        assertEquals(setOf("原课程", "新同步课程"), repository.snapshot().courses.map { it.title }.toSet())
    }

    @Test fun staleSyncBaselineRejectsALateResponseAfterAnotherSyncCommitted() = runTest {
        val adapter = FakeAdapter().apply { taskResult = ModuleResult.Success(listOf(ImportedTask("t", draft()))) }
        val sync = coordinator(adapter)
        sync.synchronize()
        val newerAdapter = FakeAdapter().apply {
            taskResult = ModuleResult.Success(listOf(ImportedTask("t", draft("已提交的新版本"))))
        }
        adapter.beforeTasks = { coordinator(newerAdapter).synchronize(true) }
        adapter.taskResult = ModuleResult.Success(listOf(ImportedTask("t", draft("迟到的旧版本"))))
        withContext(Dispatchers.Default) { sync.synchronize(true) }
        val snapshot = repository.snapshot()
        assertEquals("已提交的新版本", snapshot.tasks.single().title)
        assertEquals(2L, snapshot.tasks.single().version)
        assertEquals(SyncFailure.VERSION_CONFLICT.name, snapshot.syncRecords.single { it.module == SyncModule.TASKS }.errorCode)
    }

    @Test fun eachFetchTimeoutIsBoundedAndParseFailuresNeverRetry() = runTest {
        val adapter = FakeAdapter().apply { beforeTasks = { delay(1_000) } }
        val sync = SyncCoordinator(repository, adapter, clock, requestTimeoutMillis = 50, retryDelayMillis = 0)
        sync.synchronize()
        assertEquals(3, adapter.taskCalls)
        assertEquals(SyncFailure.TIMEOUT.name, repository.snapshot().syncRecords.single { it.module == SyncModule.TASKS }.errorCode)
        adapter.beforeTasks = {}
        adapter.taskResult = ModuleResult.Failure(SyncFailure.PARSE_ERROR, retryable = true)
        sync.synchronize(true)
        assertEquals(4, adapter.taskCalls)
        repository.createTask(draft("网络故障仍能保存"))
        assertEquals(1, repository.snapshot().tasks.size)
    }

    private suspend fun primeSuccessfulCounts(adapter: FakeAdapter): SyncCoordinator {
        adapter.taskResult = ModuleResult.Success(listOf(
            ImportedTask("protected", draft()), ImportedTask("changed", draft()),
        ))
        val sync = coordinator(adapter)
        sync.synchronize()
        val protected = repository.snapshot().tasks.single { it.externalId == "protected" }
        repository.updateTask(protected.id, protected.version, draft("手动保留"))
        adapter.taskResult = ModuleResult.Success(listOf(
            ImportedTask("protected", draft("学校数据")), ImportedTask("changed", draft("学校更新")),
            ImportedTask("new", draft("新增作业")), ImportedTask(null, draft("无标识作业")),
        ))
        val result = sync.synchronize(true) as SyncRunResult.Finished
        val record = result.summary.modules.single { it.module == SyncModule.TASKS }
        assertEquals(SyncStatus.IDLE, record.status)
        assertEquals(listOf(1, 1, 1, 1), listOf(record.inserted, record.updated, record.protectedCount, record.missingIdentity))
        return sync
    }

    private fun assertZeroCounts(record: SyncRecord) =
        assertEquals(listOf(0, 0, 0, 0), listOf(record.inserted, record.updated, record.protectedCount, record.missingIdentity))
}
