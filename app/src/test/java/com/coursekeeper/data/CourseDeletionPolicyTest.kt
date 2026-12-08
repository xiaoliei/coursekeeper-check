package com.coursekeeper.data

import com.coursekeeper.data.model.*
import com.coursekeeper.data.sync.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class CourseDeletionPolicyTest : DataTestBase() {
    @Test fun syncCourseRejectsDeletionWithoutChangingDataTombstonesOrReceipts() = runTest {
        val adapter = FakeAdapter().apply {
            courseResult = ModuleResult.Success(listOf(ImportedCourse("c", CourseDraft("学校课程",
                schedules = listOf(ScheduleDraft(1, 1, 2, 1, 16))))))
            taskResult = ModuleResult.Success(listOf(ImportedTask("t", draft(), "c")))
        }
        val sync = coordinator(adapter)
        sync.synchronize()
        val before = repository.snapshot()
        val course = before.courses.single()
        repeat(2) {
            val failure = runCatching { repository.deleteCourse(course.id, course.version, "delete") }.exceptionOrNull()
            assertEquals(DataError.COURSE_DELETE_FORBIDDEN, (failure as DataException).code)
        }
        assertEquals(before, repository.snapshot())
        assertFalse(database.records().deleted(SyncModule.COURSES, RecordSource.SYNC, "c"))
        assertNull(database.records().request("delete"))
        adapter.courseResult = ModuleResult.Success(listOf(ImportedCourse("c", CourseDraft("学校更新课程"))))
        sync.synchronize(true)
        assertEquals("学校更新课程", repository.getCourse(course.id)?.title)
        assertEquals(before.tasks, repository.snapshot().tasks)
    }

    @Test fun manualDeletionRetainsTasksAndReplaysReceiptWithoutTombstone() = runTest {
        val course = repository.createCourse(CourseDraft("手工课程"))
        val task = repository.createTask(draft().copy(courseId = course.id))
        val receipt = repository.deleteCourse(course.id, 1, "delete-manual")
        assertEquals(receipt.copy(replayed = true), repository.deleteCourse(course.id, 1, "delete-manual"))
        assertEquals(course.id, repository.getTask(task.id)?.courseId)
        assertNull(repository.getCourse(course.id))
        database.openHelper.readableDatabase.query("SELECT COUNT(*) FROM tombstones").use {
            assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0))
        }
    }
}
