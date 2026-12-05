package com.coursekeeper.statistics

import com.coursekeeper.data.model.DataSnapshot
import com.coursekeeper.data.model.TaskType
import java.time.LocalDateTime

/**
 * 统计服务契约（成员 F）。
 *
 * 口径依据《统计口径与规则 v1.0》：首页与看板共用同一套统计，F 定“算什么”，
 * 任务数据来自 E（DataSnapshot/Repository），课程侧四个数字由 B 的 CourseService 提供、
 * F 只消费不重算。下列类型均为 v1.0 §1/§4 的落地表达，随 v1.0 生效。
 */
data class CourseStats(
    val todayLessonCount: Int = 0,
    val todayPeriodCount: Int = 0,
    val weekCourseCount: Int = 0,
    val weekEntryCount: Int = 0,
)

/** 课程统计来源。由 B 的 RepositoryCourseService 实现。 */
interface CourseStatsSource {
    fun summary(snapshot: DataSnapshot, now: LocalDateTime): CourseStats
}

/** 本周任务按类型分布的一项。label 与 D 的类型文案一致（TaskType.label）。 */
data class TypeSlice(
    val type: TaskType,
    val label: String,
    val count: Int,
)

/** 截止分布（互斥分区，均含已完成、均不含截止待定）。 */
data class DueDistribution(
    val overdue: Int = 0,
    val thisWeek: Int = 0,
    val next7Days: Int = 0,
)

/** 首页与看板共用统计结果（v1.0 §4）。 */
data class StatisticsUi(
    val weekTaskCount: Int = 0,
    val weekCompletedCount: Int = 0,
    val completionRate: Float? = null,
    val typeDistribution: List<TypeSlice> = emptyList(),
    val dueDist: DueDistribution = DueDistribution(),
    val pressureScore: Int? = null,
    val pressureLevel: String = "",
    val explanation: String = "",
    val error: String? = null,
    val notices: List<RuleNotice> = emptyList(),
)

/**
 * 看板规则提示（v1.0 §3，8 条规则的看板条目）。
 *
 * - `ruleId` 为 v1.0 §3 表格的规则编号 1–8；`priority` 越小越靠前（5 逾期最高）；
 * - `message` 为按模板渲染好的最终文案（已含任务名截断与“等 N 项”合并）；
 * - `relatedTaskIds` 为命中的任务，供合并与测试断言（同任务多条命中已合并为一条）。
 */
data class RuleNotice(
    val ruleId: Int,
    val priority: Int,
    val message: String,
    val relatedTaskIds: List<String> = emptyList(),
)
