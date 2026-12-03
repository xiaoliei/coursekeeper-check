package com.coursekeeper.statistics

import com.coursekeeper.data.model.TaskType
import kotlin.math.roundToInt

/**
 * 看板图表几何（成员 F，纯逻辑，无 Android/Compose 依赖）。
 *
 * 只把 [StatisticsUi] 里已经算好的数字转成画图用的比例与像素宽度，**不重算任何统计**：
 * - 类型分布分母为本周截止任务数 [StatisticsUi.weekTaskCount]（含已完成、不含截止待定）；
 * - 截止分布分母为三档之和（已过截止 + 本周 + 下周；下下周及以后截止的任务三档都不计入，
 *   与 StatisticsService.dueDistribution 一致），三档互斥，`overdue` 含已完成（「已过截止」口径）。
 * 比例与像素取整放在这里，Compose 只负责按结果绘制，便于单测锁定。
 */
object ChartLayout {

    /** 类型分布的一行。顺序固定为 [TaskType] 声明顺序，避免刷新后条形跳位；零计数项剔除，防止画出空条。 */
    fun typeBars(items: List<TypeSlice>, total: Int): List<TypeBar> {
        if (total <= 0) return emptyList()
        return items
            .filter { it.count > 0 }
            .sortedBy { it.type.ordinal }
            .map { TypeBar(it.type, it.label, it.count, it.count.toFloat() / total) }
    }

    /** 截止分布恒为三档（含 0），图例需要把「下周 0」也展示给用户。 */
    fun dueSegments(dist: DueDistribution): List<DueSegment> {
        val total = dist.overdue + dist.thisWeek + dist.next7Days
        fun share(count: Int) = if (total <= 0) 0f else count.toFloat() / total
        return listOf(
            DueSegment(DueBucket.OVERDUE, dist.overdue, share(dist.overdue)),
            DueSegment(DueBucket.THIS_WEEK, dist.thisWeek, share(dist.thisWeek)),
            DueSegment(DueBucket.NEXT_WEEK, dist.next7Days, share(dist.next7Days)),
        )
    }

    /** 占比文案（语义朗读与测试断言用），四舍五入到整数百分比。 */
    fun percentText(share: Float): String =
        "${(share.coerceIn(0f, 1f) * 100).roundToInt()}%"

    /**
     * 把三档比例换算成像素宽（最大余数法，保证各段之和精确等于可用宽度）。
     *
     * 前置契约：[segments] 的 share 合计须为 1（调用方 [dueSegments] 已保证）。
     * - 只给 `count > 0` 的档位分配宽度，也不为 0 值档位预留缝隙；
     * - available ≤ 0（Canvas 宽度不够扣缝隙）时返回全 0，调用方只画轨道底色；
     * - 窄于 [minWidthPx] 的非零档位抬到最小可见宽度，差额从最宽档位扣除，总和不变；
     *   极端窄条下单 donor 贪心可能放弃抬升，但总和仍守恒。
     */
    fun segmentWidths(
        segments: List<DueSegment>,
        totalWidthPx: Int,
        gapPx: Int,
        minWidthPx: Int,
    ): List<Int> {
        val widths = MutableList(segments.size) { 0 }
        val active = segments.indices.filter { segments[it].count > 0 }
        if (active.isEmpty() || totalWidthPx <= 0) return widths

        val available = totalWidthPx - gapPx * (active.size - 1)
        if (available <= 0) return widths

        val raw = segments.map { it.share.coerceAtLeast(0f) * available }
        raw.forEachIndexed { index, value -> widths[index] = value.toInt() }

        var remainder = available - widths.sum()
        // 余数优先给小数部分最大的档位；0 值档位不参与。
        val order = active.sortedByDescending { raw[it] - widths[it] }
        var cursor = 0
        while (remainder > 0 && order.isNotEmpty()) {
            widths[order[cursor % order.size]]++
            remainder--
            cursor++
        }

        // 最小可见宽度：非零档位被压到 0-3px 时几乎不可见，从最宽档位借宽度补足。
        repeat(active.size) {
            for (index in active) {
                if (widths[index] >= minWidthPx) continue
                val donor = active.maxByOrNull { widths[it] } ?: continue
                val delta = minWidthPx - widths[index]
                if (donor == index || widths[donor] - delta < minWidthPx) continue
                widths[index] += delta
                widths[donor] -= delta
            }
        }
        return widths
    }
}

data class TypeBar(
    val type: TaskType,
    val label: String,
    val count: Int,
    val share: Float,
)

data class DueSegment(
    val bucket: DueBucket,
    val count: Int,
    val share: Float,
)

/** 截止分布三档。文案沿用已定稿的「已过截止」，不得写回“已逾期”（与提醒区口径不同）。 */
enum class DueBucket(val label: String) {
    OVERDUE("已过截止"),
    THIS_WEEK("本周"),
    NEXT_WEEK("下周"),
}