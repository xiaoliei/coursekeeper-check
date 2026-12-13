package com.coursekeeper

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.coursekeeper.course.*
import com.coursekeeper.data.ScheduleDraft
import com.coursekeeper.data.model.RecordSource
import com.coursekeeper.ui.theme.CourseKeeperTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class CourseDeletionUiTest {
    @get:Rule val compose = createComposeRule()

    private val course = mutableStateOf(
        CourseSummary(
            id = "c1", title = "示例课程", teacher = null, source = RecordSource.MANUAL, version = 1,
            schedules = listOf(ScheduleDraft(dayOfWeek = 1, startPeriod = 1, endPeriod = 2, weeks = 1L)),
        ),
    )
    private val deleted = mutableListOf<String>()

    private fun openDetail(source: RecordSource) {
        course.value = course.value.copy(source = source)
        val entry = CourseEntry("s1", "c1", "示例课程", 1, 1, 2, null, null)
        compose.setContent {
            CourseKeeperTheme {
                CourseScreen(
                    state = CourseUiState(
                        loading = false, phase = CoursePhase.READY, semesterId = "term",
                        currentWeek = 1, weekCount = 16, viewMode = CourseViewMode.TODAY,
                        days = mapOf(1 to listOf(entry)), courses = listOf(course.value),
                    ),
                    onSelectTab = {}, onPreviousWeek = {}, onNextWeek = {},
                    onSaveSemester = { _, _, _, _ -> }, onSaveCourse = { _, _, _ -> },
                    onDeleteCourse = { target, result -> deleted.add(target.id); result(null) },
                )
            }
        }
        compose.onNodeWithText("详情").performClick()
        compose.onNodeWithText("编辑").assertIsDisplayed()
    }

    @Test fun syncedCourseAllowsEditingOnly() {
        openDetail(RecordSource.SYNC)
        compose.onNodeWithText("删除").assertDoesNotExist()
        compose.onNodeWithText("确认删除").assertDoesNotExist()
        compose.onNodeWithText("编辑").performClick()
        compose.onNodeWithText("编辑课程").assertIsDisplayed()
    }

    @Test fun manualCourseRequiresExplicitConfirmationAndSupportsCancel() {
        openDetail(RecordSource.MANUAL)
        compose.onNodeWithText("删除").performClick()
        compose.onNodeWithText("删除后任务本身保留，但会显示「课程已删除」；即使新建同名课程，也不会自动重新关联。").assertIsDisplayed()
        compose.onNodeWithText("取消").performClick()
        compose.onNodeWithText("确认删除").assertDoesNotExist()
        compose.onNodeWithText("删除").performClick()
        compose.runOnIdle { assertEquals(0, deleted.size) }
        compose.onNodeWithText("确认删除").performClick()
        compose.runOnIdle { assertEquals(listOf("c1"), deleted) }
    }

    @Test fun refreshedSourceClearsPendingConfirmation() {
        openDetail(RecordSource.MANUAL)
        compose.onNodeWithText("删除").performClick()
        compose.runOnIdle { course.value = course.value.copy(source = RecordSource.SYNC) }
        compose.onNodeWithText("编辑").assertIsDisplayed()
        compose.onNodeWithText("确认删除").assertDoesNotExist()
        compose.onNodeWithText("删除").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, deleted.size) }
    }

    @Test fun updatedVersionRequiresFreshConfirmation() {
        openDetail(RecordSource.MANUAL)
        compose.onNodeWithText("删除").performClick()
        compose.onNodeWithText("确认删除").assertIsDisplayed()
        compose.runOnIdle { course.value = course.value.copy(version = 2) }
        compose.onNodeWithText("确认删除").assertDoesNotExist()
        compose.onNodeWithText("删除").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, deleted.size) }
    }

    @Test fun agentSourceDoesNotExposeManualDeletion() {
        openDetail(RecordSource.AGENT)
        compose.onNodeWithText("删除").assertDoesNotExist()
    }
}
