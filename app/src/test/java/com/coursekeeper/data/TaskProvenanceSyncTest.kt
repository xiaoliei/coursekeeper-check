package com.coursekeeper.data

import com.coursekeeper.data.model.SyncModule
import com.coursekeeper.data.model.SyncStatus
import com.coursekeeper.data.sync.ImportedTask
import com.coursekeeper.data.sync.ModuleResult
import com.coursekeeper.data.sync.SyncRunResult
import com.coursekeeper.school.MyStuTaskParser
import com.coursekeeper.task.courseLabel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime

class TaskProvenanceSyncTest : DataTestBase() {
    private val sourceName = "[2026秋] 高级算法原理实践 张三/李四"

    private fun namedTask() = ImportedTask(
        "assignment", draft(), sourceCourseId = "38486", sourceCourseName = sourceName,
        schoolSubmission = "NOT_SUBMITTED",
    )

    @Test fun namelessIndexRowsKeepStoredCourseLabelsWithoutVersionChurn() = runTest {
        val html = javaClass.classLoader!!.getResourceAsStream("school/mystu-assign-index-rows.html")!!
            .bufferedReader().use { it.readText() }
        val rows = MyStuTaskParser().parseTaskIndex(html, courseId = "38486", courseName = null).tasks
        assertEquals(4, rows.size)
        assertTrue(rows.all { it.fieldsComplete && it.sourceCourseName == null })
        val adapter = FakeAdapter().apply {
            taskResult = ModuleResult.Success(rows.map { it.copy(sourceCourseName = sourceName) })
        }
        val sync = coordinator(adapter)
        sync.synchronize()
        val before = repository.snapshot()
        assertEquals(4, before.tasks.size)
        assertTrue(before.courses.isEmpty())
        assertTrue(before.tasks.all { it.courseId == null && it.courseLabel(before.courses) == "高级算法原理实践" })

        // D 真机路径：完整索引结果有作业字段、来源编号，但没有课程名。
        adapter.taskResult = ModuleResult.Success(rows)
        repeat(2) {
            val result = sync.synchronize(true) as SyncRunResult.Finished
            val record = result.summary.modules.single { it.module == SyncModule.TASKS }
            assertEquals(SyncStatus.IDLE, record.status)
            assertNull(record.errorCode)
            assertEquals(0, record.updated)
            assertEquals(0, record.inserted)
            val after = repository.snapshot()
            assertEquals(before.tasks, after.tasks)
            assertTrue(after.tasks.all { it.courseLabel(after.courses) == "高级算法原理实践" })
        }
    }

    @Test fun missingProvenanceKeepsOnlySourceFieldsWhileBusinessFieldsStillUpdate() = runTest {
        val initial = namedTask().copy(
            fields = draft().copy(dueAt = LocalDateTime.of(2026, 12, 10, 15, 45)),
            schoolSubmission = "DRAFT",
        )
        val adapter = FakeAdapter().apply { taskResult = ModuleResult.Success(listOf(initial)) }
        val sync = coordinator(adapter)
        sync.synchronize()
        val before = repository.snapshot().tasks.single()
        // 来源缺失不代表要清空它；完整输入中的截止与状态仍按原有规则更新。
        adapter.taskResult = ModuleResult.Success(listOf(initial.copy(
            fields = draft("学校更新标题"), sourceCourseId = null, sourceCourseName = null,
            schoolSubmission = null,
        )))
        val result = sync.synchronize(true) as SyncRunResult.Finished
        val record = result.summary.modules.single { it.module == SyncModule.TASKS }
        assertEquals(SyncStatus.IDLE, record.status)
        assertEquals(1, record.updated)
        val after = repository.snapshot().tasks.single()
        assertEquals(before.id, after.id)
        assertEquals(before.sourceCourseId, after.sourceCourseId)
        assertEquals(before.sourceCourseName, after.sourceCourseName)
        assertEquals("学校更新标题", after.title)
        assertNull(after.dueAt)
        assertNull(after.schoolSubmission)
        assertNull(after.completedAt)
        assertNull(after.courseId)
        assertFalse(after.manualDirty)
        assertEquals(before.version + 1, after.version)
        sync.synchronize(true)
        assertEquals(after, repository.snapshot().tasks.single())
    }

    @Test fun explicitProvenanceChangesApplyWithoutLeakingIntoNewTasks() = runTest {
        val initial = namedTask()
        val adapter = FakeAdapter().apply { taskResult = ModuleResult.Success(listOf(initial)) }
        val sync = coordinator(adapter)
        sync.synchronize()
        val before = repository.snapshot().tasks.single()
        adapter.taskResult = ModuleResult.Success(listOf(
            initial.copy(sourceCourseId = "40000", sourceCourseName = "[2026秋] 机器学习 李四"),
            ImportedTask("new", draft("新作业")),
        ))
        val result = sync.synchronize(true) as SyncRunResult.Finished
        val record = result.summary.modules.single { it.module == SyncModule.TASKS }
        assertEquals(SyncStatus.IDLE, record.status)
        assertEquals(1, record.updated)
        assertEquals(1, record.inserted)
        val tasks = repository.snapshot().tasks
        val updated = tasks.single { it.id == before.id }
        assertEquals("40000", updated.sourceCourseId)
        assertEquals("[2026秋] 机器学习 李四", updated.sourceCourseName)
        assertEquals(before.version + 1, updated.version)
        val added = tasks.single { it.externalId == "new" }
        assertNull(added.sourceCourseId)
        assertNull(added.sourceCourseName)
        assertNull(added.courseId)
        assertEquals("未关联课程", added.courseLabel(emptyList()))
        assertEquals(setOf("38486", "40000"), repository.knownSourceCourseIds(adapter.schoolId))
    }

    @Test fun laterNamedSourceRestoresMissingNameAndSubsequentNamelessSyncKeepsIt() = runTest {
        val named = namedTask()
        val nameless = named.copy(sourceCourseName = null)
        val adapter = FakeAdapter().apply { taskResult = ModuleResult.Success(listOf(nameless)) }
        val sync = coordinator(adapter)
        sync.synchronize()
        val before = repository.snapshot().tasks.single()
        assertNull(before.sourceCourseName)
        assertEquals("未关联课程", before.courseLabel(emptyList()))

        adapter.taskResult = ModuleResult.Success(listOf(named))
        sync.synchronize(true)
        val restored = repository.snapshot().tasks.single()
        assertEquals(before.id, restored.id)
        assertEquals(sourceName, restored.sourceCourseName)
        assertEquals("高级算法原理实践", restored.courseLabel(emptyList()))
        assertEquals(before.version + 1, restored.version)

        adapter.taskResult = ModuleResult.Success(listOf(nameless))
        val result = sync.synchronize(true) as SyncRunResult.Finished
        val record = result.summary.modules.single { it.module == SyncModule.TASKS }
        assertEquals(SyncStatus.IDLE, record.status)
        assertEquals(0, record.updated)
        assertEquals(restored, repository.snapshot().tasks.single())
    }
}
