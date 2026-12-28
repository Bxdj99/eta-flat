package io.github.mangi.eta.ui.markdown.rich

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.ui.markdown.MarkdownStyle
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 环形饼图（100% Compose `Canvas` 绘制）。
 *
 * 特性：带 2dp 间隙的圆环扇区、中心显示总值或选中扇区名称与百分比、
 * 下方彩色圆点图例（名称 / 数值 / 百分比），点击扇区或图例均高亮。
 */
@Composable
internal fun EtaDonutChart(
    spec: ChartBlockSpec,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
) {
    val slices = remember(spec.slices) { spec.slices.filter { it.value.isFinite() && it.value > 0f } }
    val total = remember(slices) { slices.sumOf { it.value.toDouble() }.toFloat() }
    val colors = remember(slices, style.isDark) {
        slices.mapIndexed { index, point -> parseChartColor(point.colorHex, style.isDark, index) }
    }
    var selectedSlice by remember(spec) { mutableStateOf<Int?>(null) }

    val gapDegrees = 2.2f

    ChartCardShell(
        title = spec.title,
        subtitle = spec.subtitle,
        unit = spec.unit,
        style = style,
        modifier = modifier,
    ) {
        if (slices.isEmpty() || !total.isFinite() || total <= 0f) {
            ChartEmptyHint(style)
            return@ChartCardShell
        }

        val fractions = remember(slices, total) {
            slices.map { point ->
                val fraction = (point.value / total).takeIf { it.isFinite() } ?: 0f
                fraction.coerceIn(0f, 1f)
            }
        }
        val selected = selectedSlice
        val activeIndex = selected?.takeIf { it in slices.indices }
        val centerTitle = if (activeIndex != null) {
            "${(fractions[activeIndex] * 100f).toInt()}%"
        } else {
            formatChartValue(total, spec.unit)
        }
        val centerCaption = when {
            activeIndex != null -> slices[activeIndex].label
            spec.unit?.trim() == "%" -> ""
            else -> spec.unit ?: "Total"
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(178.dp),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(178.dp)
                    .pointerInput(slices, fractions) {
                        detectTapGestures { position ->
                            val diameter = min(size.width, size.height).toFloat()
                            val radius = diameter / 2f
                            val stroke = radius * 0.30f
                            val center = Offset(size.width / 2f, size.height / 2f)
                            val dx = position.x - center.x
                            val dy = position.y - center.y
                            val distance = kotlin.math.sqrt(dx * dx + dy * dy)
                            val outer = radius
                            val inner = (radius - stroke).coerceAtLeast(0f)
                            if (distance < inner - 2f || distance > outer + 2f) {
                                selectedSlice = null
                                return@detectTapGestures
                            }
                            var angle = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
                            angle = ((angle + 90f) % 360f + 360f) % 360f
                            var cursor = 0f
                            var hit: Int? = null
                            fractions.forEachIndexed { index, fraction ->
                                val sweep = fraction * 360f
                                if (angle >= cursor && angle < cursor + sweep) hit = index
                                cursor += sweep
                            }
                            selectedSlice = if (hit != null && hit == selectedSlice) null else hit
                        }
                    },
            ) {
                val diameter = min(size.width, size.height)
                val radius = diameter / 2f
                val strokeWidth = radius * 0.30f
                val arcRadius = (radius - strokeWidth / 2f).coerceAtLeast(1f)
                val topLeft = Offset(
                    (size.width - arcRadius * 2f) / 2f,
                    (size.height - arcRadius * 2f) / 2f,
                )
                val arcSize = Size(arcRadius * 2f, arcRadius * 2f)

                var startAngle = -90f
                slices.forEachIndexed { index, _ ->
                    val sweep = fractions[index] * 360f
                    val visible = (sweep - gapDegrees).coerceAtLeast(0.6f)
                    val dimmed = activeIndex != null && activeIndex != index
                    val color = colors[index]
                    drawArc(
                        color = if (dimmed) color.copy(alpha = 0.32f) else color,
                        startAngle = startAngle + gapDegrees / 2f,
                        sweepAngle = min(visible, 359.9f),
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
                    )
                    startAngle += sweep
                }

                if (activeIndex != null) {
                    var offset = 0f
                    for (index in 0 until activeIndex) {
                        offset += fractions[index] * 360f
                    }
                    val mid = -90f + offset + fractions[activeIndex] * 180f
                    val radians = mid * PI.toFloat() / 180f
                    val markerCenter = Offset(
                        x = size.width / 2f + cos(radians) * arcRadius,
                        y = size.height / 2f + sin(radians) * arcRadius,
                    )
                    drawCircle(
                        color = style.codeBackground,
                        radius = strokeWidth * 0.20f,
                        center = markerCenter,
                    )
                }
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Text(
                    text = centerTitle,
                    style = MiuixTheme.textStyles.footnote1.copy(
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = style.strongColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (centerCaption.isNotEmpty()) {
                    Text(
                        text = centerCaption,
                        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.sp),
                        color = style.secondaryColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            }
        }

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            slices.forEachIndexed { index, point ->
                val dimmed = activeIndex != null && activeIndex != index
                val valueLabel = formatChartValue(point.value, spec.unit)
                val percentLabel = "${max(0, (fractions[index] * 100f).toInt())}%"
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                        .clickable { selectedSlice = if (selectedSlice == index) null else index }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .background(
                                color = colors[index].copy(alpha = if (dimmed) 0.35f else 1f),
                                shape = CircleShape,
                            ),
                    )
                    Text(
                        text = point.label,
                        style = MiuixTheme.textStyles.footnote2.copy(
                            fontSize = 11.5.sp,
                            fontWeight = if (activeIndex == index) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        color = if (dimmed) style.secondaryColor else style.textColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (valueLabel != percentLabel) {
                        Text(
                            text = valueLabel,
                            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp),
                            color = if (dimmed) style.markerColor else style.secondaryColor,
                            maxLines = 1,
                        )
                    }
                    Text(
                        text = percentLabel,
                        style = MiuixTheme.textStyles.footnote2.copy(
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        color = if (dimmed) style.markerColor else style.strongColor,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
