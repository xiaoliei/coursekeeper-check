package com.coursekeeper.statistics

import com.coursekeeper.data.model.TaskType
import com.coursekeeper.fakedata.BoundaryFixtures
import com.coursekeeper.task.label
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 看板图表几何测试（纯 JVM）。
 *
 * 锁定三件事：比例分母与统计口径一致、像素取整后各段之和不变、空数据不产出条形。
 */
class ChartLayoutTest {

    private fun slice(type: TaskType, count: Int) = TypeSlice(type, type.label, count)

    // ---- 类型分布 ----

    @Test
    fun typeBarsFollowTaskTypeOrderAndNormalizeShares() {
        val bars = ChartLayout.typeBars(
            listOf(slice(TaskType.CLUB, 1), slice(TaskType.HOMEWORK, 6), slice(TaskType.LAB_REPORT, 3)),
            total = 10,
        )
        assertEquals(
            listOf(TaskType.HOMEWORK, TaskType.LAB_REPORT, TaskType.CLUB),
            bars.map { it.type },
        )
        assertEquals("课程作业", bars[0].label)
        assertEquals(0.6f, bars[0].share, 0.0001f)
        assertEquals(1f, bars.sumOf { it.share.toDouble() }.toFloat(), 0.0001f)
    }

    @Test
    fun typeBarsAreEmptyWhenNoTaskDueThisWeek() {
        assertTrue(ChartLayout.typeBars(listOf(slice(TaskType.HOMEWORK, 1)), total = 0).isEmpty())
    }

    @Test
    fun typeBarsDropZeroCountSlicesEvenIfCallerPassesThem() {
        val bars = ChartLayout.typeBars(listOf(slice(TaskType.HOMEWORK, 6), slice(TaskType.CLUB, 0)), total = 6)
        assertEquals(listOf(TaskType.HOMEWORK), bars.map { it.type })
        assertEquals(1f, bars[0].share, 0f)
    }

    @Test
    fun typeBarsKeepEveryCountSoBarsSumToWeekTotal() {
        val ui = StatisticsService.compute(BoundaryFixtures.taskDateBoundary(), CourseStats(), BoundaryFixtures.NOW)
        val bars = ChartLayout.typeBars(ui.typeDistribution, ui.weekTaskCount)
        assertEquals(ui.weekTaskCount, ui.typeDistribution.sumOf { it.count })
        assertEquals(ui.weekTaskCount, bars.sumOf { it.count })
        assertEquals(1f, bars.sumOf { it.share.toDouble() }.toFloat(), 0.0001f)
    }

    // ---- 截止分布 ----

    @Test
    fun dueSegmentsAlwaysExposeThreeBucketsIncludingZero() {
        val segments = ChartLayout.dueSegments(DueDistribution(overdue = 2, thisWeek = 5, next7Days = 0))
        assertEquals(listOf(DueBucket.OVERDUE, DueBucket.THIS_WEEK, DueBucket.NEXT_WEEK), segments.map { it.bucket })
        assertEquals("已过截止", segments[0].bucket.label)
        assertEquals(2f / 7f, segments[0].share, 0.0001f)
        assertEquals(0f, segments[2].share, 0f)
        assertEquals(1f, segments.sumOf { it.share.toDouble() }.toFloat(), 0.0001f)
    }

    @Test
    fun dueSegmentsWithoutDatedTaskHaveZeroShares() {
        val segments = ChartLayout.dueSegments(DueDistribution())
        assertEquals(3, segments.size)
        assertTrue(segments.all { it.share == 0f })
    }

    // ---- 占比文案 ----

    @Test
    fun percentTextRoundsToWholePercent() {
        assertEquals("50%", ChartLayout.percentText(0.5f))
        assertEquals("12%", ChartLayout.percentText(0.123f))
        assertEquals("100%", ChartLayout.percentText(1f))
        assertEquals("0%", ChartLayout.percentText(0f))
    }

    @Test
    fun percentTextClampsOutOfRangeShares() {
        assertEquals("0%", ChartLayout.percentText(-0.5f))
        assertEquals("100%", ChartLayout.percentText(1.5f))
    }

    // ---- 像素宽度 ----

    @Test
    fun segmentWidthsSumToAvailableWidth() {
        val segments = ChartLayout.dueSegments(DueDistribution(1, 1, 1))
        val widths = ChartLayout.segmentWidths(segments, totalWidthPx = 100, gapPx = 2, minWidthPx = 4)
        assertEquals(96, widths.sum())
        assertEquals(listOf(32, 32, 32), widths)
    }

    @Test
    fun zeroBucketsTakeNoWidthAndNoGap() {
        val segments = ChartLayout.dueSegments(DueDistribution(overdue = 2, thisWeek = 0, next7Days = 5))
        val widths = ChartLayout.segmentWidths(segments, totalWidthPx = 100, gapPx = 2, minWidthPx = 4)
        assertEquals(0, widths[1])
        assertEquals(98, widths.sum())
        assertTrue(widths[0] > 0 && widths[2] > 0)
    }

    @Test
    fun tinyBucketKeepsMinimumVisibleWidthWithoutChangingTotal() {
        val segments = ChartLayout.dueSegments(DueDistribution(overdue = 98, thisWeek = 2, next7Days = 0))
        val widths = ChartLayout.segmentWidths(segments, totalWidthPx = 100, gapPx = 2, minWidthPx = 4)
        assertEquals(98, widths.sum())
        assertTrue("窄档需要至少 4px 才可见", widths[1] >= 4)
        assertTrue(widths[0] > 0)
    }

    @Test
    fun allZeroBucketsProduceNoWidth() {
        val segments = ChartLayout.dueSegments(DueDistribution())
        val widths = ChartLayout.segmentWidths(segments, totalWidthPx = 100, gapPx = 2, minWidthPx = 4)
        assertEquals(listOf(0, 0, 0), widths)
    }

    @Test
    fun gapsTooWideForCanvasDegenerateToAllZero() {
        val segments = ChartLayout.dueSegments(DueDistribution(1, 1, 1))
        val widths = ChartLayout.segmentWidths(segments, totalWidthPx = 3, gapPx = 2, minWidthPx = 4)
        assertEquals(listOf(0, 0, 0), widths)
    }

    @Test
    fun singleNonZeroBucketTakesFullWidthWithoutGap() {
        val segments = ChartLayout.dueSegments(DueDistribution(thisWeek = 5))
        val widths = ChartLayout.segmentWidths(segments, totalWidthPx = 100, gapPx = 2, minWidthPx = 4)
        assertEquals(100, widths.sum())
        assertEquals(100, widths[1])
        assertEquals(0, widths[0])
        assertEquals(0, widths[2])
    }
}