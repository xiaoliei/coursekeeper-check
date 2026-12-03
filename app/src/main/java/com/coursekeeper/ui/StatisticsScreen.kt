package com.coursekeeper.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coursekeeper.statistics.ChartLayout
import com.coursekeeper.statistics.StatisticsUi
import com.coursekeeper.ui.components.DueDistributionChart
import com.coursekeeper.ui.components.KeeperCard
import com.coursekeeper.ui.components.TypeDistributionChart
import com.coursekeeper.ui.theme.KeeperMuted

/**
 * 数据看板（成员 F）。
 *
 * 消费 StatisticsService 的计算结果，渲染周完成率、类型分布、截止分布、压力指数。
 * 两张分布图为 Compose Canvas 图形（类型分布横向条形、截止分布 100% 堆叠条），
 * 几何与取整在 ChartLayout 里做，本页只负责排版。
 * 8 条规则提示（T07）渲染在压力指数之后。
 */
@Composable
fun StatisticsScreen(state: StatisticsUi?, modifier: Modifier = Modifier, onRetry: () -> Unit = {}) {
    val ui = state ?: return
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("数据看板", fontSize = 25.sp, fontWeight = FontWeight.Bold)
        KeeperCard {
            Text(if (ui.weekTaskCount == 0) "暂无本周任务" else "本周完成 ${ui.weekCompletedCount} / ${ui.weekTaskCount} 项",
                fontWeight = FontWeight.Bold)
            ui.completionRate?.let {
                LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth().height(7.dp))
            }
            Text("按本周截止的任务统计", fontSize = 12.sp, color = KeeperMuted)
        }
        KeeperCard {
            Text("类型分布", fontSize = 14.sp, fontWeight = FontWeight.Bold)
            if (ui.weekTaskCount == 0 || ui.typeDistribution.isEmpty()) {
                Text("本周暂无截止任务，类型分布待有任务后展示", fontSize = 12.sp, color = KeeperMuted)
            } else {
                TypeDistributionChart(ChartLayout.typeBars(ui.typeDistribution, ui.weekTaskCount))
                Text("本周截止任务 ${ui.weekTaskCount} 项 · 含已完成", fontSize = 12.sp, color = KeeperMuted)
            }
        }
        KeeperCard {
            Text("截止分布", fontSize = 14.sp, fontWeight = FontWeight.Bold)
            val dueTotal = ui.dueDist.overdue + ui.dueDist.thisWeek + ui.dueDist.next7Days
            if (dueTotal == 0) {
                Text("暂无截止任务", fontSize = 12.sp, color = KeeperMuted)
            } else {
                DueDistributionChart(ChartLayout.dueSegments(ui.dueDist))
                Text("已过截止 / 本周 / 下周合计 $dueTotal 项 · 含已完成", fontSize = 12.sp, color = KeeperMuted)
            }
        }
        KeeperCard {
            Text("压力指数", fontSize = 14.sp, fontWeight = FontWeight.Bold)
            if (ui.pressureScore == null) {
                Text("暂无压力数据", fontSize = 13.sp, color = KeeperMuted)
            } else {
                Text("${ui.pressureScore} · ${ui.pressureLevel}", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Text(ui.explanation, fontSize = 12.sp, color = KeeperMuted)
            }
        }
        if (ui.notices.isNotEmpty()) {
            KeeperCard {
                Text("提醒", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                ui.notices.forEachIndexed { index, notice ->
                    if (index > 0) HorizontalDivider()
                    // 合并条目的多条规则文案用“；”拼接成一条长串，按分隔符拆行展示，避免整段刷屏。
                    notice.message.split("；").forEachIndexed { line, text ->
                        Text(
                            text,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(
                                top = if (line == 0) 6.dp else 2.dp,
                                bottom = 6.dp,
                            ),
                        )
                    }
                }
            }
        }
        ui.error?.let { message ->
            KeeperCard {
                Text(message, fontSize = 13.sp, color = KeeperMuted)
                Button(onClick = onRetry, modifier = Modifier.padding(top = 8.dp)) {
                    Text("重试")
                }
            }
        }
    }
}
