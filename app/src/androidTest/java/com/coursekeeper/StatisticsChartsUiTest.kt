package com.coursekeeper

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.coursekeeper.data.model.TaskType
import com.coursekeeper.statistics.DueDistribution
import com.coursekeeper.statistics.StatisticsUi
import com.coursekeeper.statistics.TypeSlice
import com.coursekeeper.ui.StatisticsScreen
import com.coursekeeper.ui.theme.CourseKeeperTheme
import org.junit.Rule
import org.junit.Test

/** 固定状态下的看板图表展示（不接学校、不写库）。 */
class StatisticsChartsUiTest {

    @get:Rule val compose = createComposeRule()

    private fun show(ui: StatisticsUi) {
        compose.setContent { CourseKeeperTheme { StatisticsScreen(ui) } }
    }

    private val chartUi = StatisticsUi(
        weekTaskCount = 10,
        weekCompletedCount = 4,
        completionRate = 0.4f,
        typeDistribution = listOf(
            TypeSlice(TaskType.HOMEWORK, "课程作业", 6),
            TypeSlice(TaskType.LAB_REPORT, "实验报告", 4),
        ),
        dueDist = DueDistribution(overdue = 2, thisWeek = 5, next7Days = 3),
    )

    @Test
    fun typeChartShowsBarsCountsAndDenominatorCaption() {
        show(chartUi)
        compose.onNodeWithText("类型分布").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("课程作业 6 项，占本周截止任务 60%").assertExists()
        compose.onNodeWithContentDescription("实验报告 4 项，占本周截止任务 40%").assertExists()
        compose.onNodeWithText("本周截止任务 10 项 · 含已完成").assertExists()
    }

    @Test
    fun typeRowReadsOnceWithoutChildTextDuplication() {
        show(chartUi)
        // 行内子文本已从语义树收掉，TalkBack 只朗读整行 contentDescription 一遍。
        compose.onNodeWithText("课程作业").assertDoesNotExist()
        compose.onNodeWithText("6 项").assertDoesNotExist()
    }

    @Test
    fun dueChartShowsThreeLegendEntriesAndCaption() {
        show(chartUi)
        compose.onNodeWithText("截止分布").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("已过截止 2").assertExists()
        compose.onNodeWithText("本周 5").assertExists()
        compose.onNodeWithText("下周 3").assertExists()
        compose.onNodeWithText("已过截止 / 本周 / 下周合计 10 项 · 含已完成").assertExists()
    }

    @Test
    fun dueChartWithSingleNonZeroBucketStillShowsFullLegend() {
        show(
            chartUi.copy(
                weekTaskCount = 5,
                weekCompletedCount = 2,
                completionRate = 0.4f,
                typeDistribution = listOf(TypeSlice(TaskType.HOMEWORK, "课程作业", 5)),
                dueDist = DueDistribution(thisWeek = 5),
            ),
        )
        compose.onNodeWithText("截止分布").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("已过截止 0").assertExists()
        compose.onNodeWithText("本周 5").assertExists()
        compose.onNodeWithText("下周 0").assertExists()
        compose.onNodeWithText("已过截止 / 本周 / 下周合计 5 项 · 含已完成").assertExists()
    }

    @Test
    fun typeBarCarriesAccessibleShareDescription() {
        show(chartUi)
        compose.onNodeWithContentDescription("课程作业 6 项，占本周截止任务 60%").assertExists()
    }

    @Test
    fun emptyStatesReplaceChartsWithoutZeroBars() {
        show(StatisticsUi(weekTaskCount = 0, dueDist = DueDistribution()))
        compose.onNodeWithText("本周暂无截止任务，类型分布待有任务后展示").assertExists()
        compose.onNodeWithText("暂无截止任务").assertExists()
        compose.onNodeWithText("本周截止任务 0 项 · 含已完成").assertDoesNotExist()
        compose.onNodeWithText("共 0 项有截止任务 · 含已完成").assertDoesNotExist()
    }
}