package com.coursekeeper.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coursekeeper.data.model.TaskType
import com.coursekeeper.statistics.ChartLayout
import com.coursekeeper.statistics.DueBucket
import com.coursekeeper.statistics.DueSegment
import com.coursekeeper.statistics.TypeBar
import com.coursekeeper.ui.theme.KeeperBlue
import com.coursekeeper.ui.theme.KeeperInk
import com.coursekeeper.ui.theme.KeeperMuted

/**
 * 看板图表（成员 F）。
 *
 * 只负责把 [ChartLayout] 算好的比例画出来：类型分布用横向条形，截止分布用 100% 堆叠条。
 * Canvas 本身不参与无障碍朗读（避免与图例文字重复），类型分布每行给一句合并语义。
 * 无动画：看板每分钟随 tick 重算一次，静态绘制最省事也最稳定。
 */
@Composable
fun TypeDistributionChart(bars: List<TypeBar>, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        bars.forEach { bar ->
            Row(
                Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
                    contentDescription = "${bar.label} ${bar.count} 项，占本周截止任务 " +
                        ChartLayout.percentText(bar.share)
                },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    bar.label,
                    fontSize = 13.sp,
                    color = KeeperInk,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    // 行语义已由 contentDescription 完整描述（含占比）；子文本保留在语义树里
                    // 会被 TalkBack 追加复读一遍，这里收掉只留视觉。
                    modifier = Modifier.width(60.dp).clearAndSetSemantics {},
                )
                Canvas(
                    Modifier.weight(1f).height(10.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .clearAndSetSemantics {},
                ) {
                    drawRect(TrackColor)
                    val minWidth = 3.dp.toPx()
                    val width = minOf(size.width, maxOf(minWidth, size.width * bar.share))
                    drawRect(typeColor(bar.type), size = Size(width, size.height))
                }
                Text(
                    "${bar.count} 项",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = KeeperInk,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    modifier = Modifier.width(48.dp).clearAndSetSemantics {},
                )
            }
        }
    }
}

@Composable
fun DueDistributionChart(segments: List<DueSegment>, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Canvas(
            Modifier.fillMaxWidth().height(12.dp)
                .clip(RoundedCornerShape(6.dp))
                .clearAndSetSemantics {},
        ) {
            drawRect(TrackColor)
            val gap = 2.dp.toPx().toInt()
            val widths = ChartLayout.segmentWidths(
                segments,
                totalWidthPx = size.width.toInt(),
                gapPx = gap,
                minWidthPx = 4.dp.toPx().toInt(),
            )
            var x = 0f
            segments.forEachIndexed { index, segment ->
                val width = widths[index]
                if (width <= 0) return@forEachIndexed
                drawRect(
                    dueColor(segment.bucket),
                    topLeft = Offset(x, 0f),
                    size = Size(width.toFloat(), size.height),
                )
                x += width
                if (segments.drop(index + 1).any { it.count > 0 }) x += gap
            }
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            segments.forEach { segment ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        Modifier.size(8.dp).background(
                            if (segment.count > 0) dueColor(segment.bucket) else ZeroDotColor,
                            CircleShape,
                        ),
                    )
                    Text("${segment.bucket.label} ${segment.count}", fontSize = 12.sp, color = KeeperMuted)
                }
            }
        }
    }
}

private val TrackColor = Color(0xFFEEF2F8)
private val ZeroDotColor = Color(0xFFC9D2E0)

/** 任务类型固定配色（对白底 ≥3:1）；行内始终有文字标签，颜色不是唯一编码。主蓝引用主题色。 */
private val TypeColors = mapOf(
    TaskType.HOMEWORK to KeeperBlue,
    TaskType.LAB_REPORT to Color(0xFF7A5AF8),
    TaskType.CLUB to Color(0xFFC85C8E),
    TaskType.WORK to Color(0xFFC98A1F),
    TaskType.OTHER to Color(0xFF8A97AB),
)

/** 截止档语义色：红=已过截止、蓝=本周（主题色）、绿=下周。 */
private val DueColors = mapOf(
    DueBucket.OVERDUE to Color(0xFFE5484D),
    DueBucket.THIS_WEEK to KeeperBlue,
    DueBucket.NEXT_WEEK to Color(0xFF21856C),
)

private fun typeColor(type: TaskType): Color = TypeColors[type] ?: ZeroDotColor

private fun dueColor(bucket: DueBucket): Color = DueColors[bucket] ?: ZeroDotColor