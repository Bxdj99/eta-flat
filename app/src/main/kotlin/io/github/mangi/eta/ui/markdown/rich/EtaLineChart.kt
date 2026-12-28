package io.github.mangi.eta.ui.markdown.rich

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.ui.markdown.MarkdownStyle
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 折线图（100% Compose `Canvas` 绘制）。
 *
 * 特性：柔和半透明渐变填充 + 折线 + 数据点圆点；触摸游标（按住 / 水平拖拽 / 单击）
 * 吸附最近 X 索引，绘制垂直高亮参考线与发光圆环，卡片内实时显示该点 label 与各系列数值。
 */
@Composable
internal fun EtaLineChart(
    spec: ChartBlockSpec,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
) {
    val series = remember(spec.series) { spec.series.filter { entry -> entry.values.any { it.isFinite() } } }
    val pointCount = remember(series, spec.labels) {
        max(spec.labels.size, series.maxOfOrNull { it.values.size } ?: 0)
    }
    val axis = remember(series) { buildChartAxis(series.flatMap { it.values }) }
    val seriesColors = remember(series, style.isDark) {
        series.mapIndexed { index, entry -> parseChartColor(entry.colorHex, style.isDark, index) }
    }
    var cursor by remember(spec) { mutableStateOf<Int?>(null) }

    val density = LocalDensity.current
    val painter = remember { ChartTextPainter() }
    val leftPad = with(density) { 34.dp.toPx() }
    val rightPad = with(density) { 8.dp.toPx() }
    val topPad = with(density) { 12.dp.toPx() }
    val bottomPad = with(density) { 17.dp.toPx() }
    val labelSize = with(density) { 9.5.sp.toPx() }
    val readoutSize = with(density) { 11.sp.toPx() }
    val axisGapPx = with(density) { 6.dp.toPx() }
    val singleDotRadiusPx = with(density) { 7.dp.toPx() }
    val lineStrokePx = with(density) { 1.9.dp.toPx() }
    val dotRadiusPx = with(density) { 2.2.dp.toPx() }
    val glowOuterPx = with(density) { 8.dp.toPx() }
    val glowMidPx = with(density) { 5.6.dp.toPx() }
    val glowCorePx = with(density) { 3.6.dp.toPx() }
    val glowInnerPx = with(density) { 2.8.dp.toPx() }
    val glowStrokePx = with(density) { 1.8.dp.toPx() }
    val cursorPadHPx = with(density) { 6.dp.toPx() }
    val cursorPadVPx = with(density) { 3.dp.toPx() }
    val labelPadPx = with(density) { 4.dp.toPx() }
    val lineStroke = remember(lineStrokePx) { Stroke(width = lineStrokePx, cap = StrokeCap.Round) }
    val glowStroke = remember(glowStrokePx) { Stroke(width = glowStrokePx) }
    val linePath = remember { Path() }
    val fillPath = remember { Path() }
    val legendEntries = remember(series, seriesColors) {
        series.mapIndexed { index, entry -> ChartLegendEntry(label = entry.name, color = seriesColors[index]) }
    }
    val gridDash = remember { PathEffect.dashPathEffect(floatArrayOf(4f, 4f), 0f) }
    val cursorDash = remember { PathEffect.dashPathEffect(floatArrayOf(5f, 4f), 0f) }
    val gridColor = style.subtleBorderColor.copy(alpha = if (style.isDark) 0.55f else 0.7f)
    val labels = spec.labels

    fun indexAt(x: Float, width: Float): Int? {
        if (pointCount <= 0) return null
        val plotLeft = leftPad
        val plotRight = (width - rightPad).coerceAtLeast(plotLeft + 1f)
        val plotWidth = plotRight - plotLeft
        if (plotWidth <= 0f) return null
        if (pointCount == 1) return 0
        val step = plotWidth / (pointCount - 1)
        if (step <= 0f) return 0
        return ((x - plotLeft) / step).roundToInt().coerceIn(0, pointCount - 1)
    }

    ChartCardShell(
        title = spec.title,
        subtitle = spec.subtitle,
        unit = spec.unit,
        style = style,
        modifier = modifier,
    ) {
        if (series.isEmpty() || pointCount <= 0) {
            ChartEmptyHint(style)
            return@ChartCardShell
        }

        val selected = cursor
        if (selected != null) {
            val label = labels.getOrNull(selected) ?: "#${selected + 1}"
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(style.quoteBackground)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = label,
                    style = MiuixTheme.textStyles.footnote2.copy(
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = style.strongColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                series.forEachIndexed { index, entry ->
                    val value = entry.values.getOrNull(selected)
                    Text(
                        text = if (value != null && value.isFinite()) {
                            if (series.size > 1) {
                                "${entry.name} ${formatChartValue(value, spec.unit)}"
                            } else {
                                formatChartValue(value, spec.unit)
                            }
                        } else {
                            "${entry.name} --"
                        },
                        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp),
                        color = if (series.size > 1) seriesColors[index] else style.textColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        } else if (series.size > 1) {
            ChartLegend(
                entries = legendEntries,
                style = style,
                selectedIndex = null,
                onSelect = null,
            )
        }

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(170.dp)
                .pointerInput(pointCount, leftPad, rightPad) {
                    detectTapGestures { position ->
                        val index = indexAt(position.x, size.width.toFloat())
                        cursor = if (index != null && cursor == index) null else index
                    }
                }
                .pointerInput(pointCount, leftPad, rightPad) {
                    detectHorizontalDragGestures(
                        onDragStart = { position ->
                            cursor = indexAt(position.x, size.width.toFloat())
                        },
                        onDragEnd = {},
                        onDragCancel = {},
                    ) { change, _ ->
                        cursor = indexAt(change.position.x, size.width.toFloat())
                        change.consume()
                    }
                },
        ) {
            val plotLeft = leftPad
            val plotRight = (size.width - rightPad).coerceAtLeast(plotLeft + 1f)
            val plotTop = topPad
            val plotBottom = (size.height - bottomPad).coerceAtLeast(plotTop + 1f)
            val plotWidth = plotRight - plotLeft
            val plotHeight = plotBottom - plotTop

            fun yFor(value: Float): Float = plotBottom - axis.fraction(value) * plotHeight
            fun xFor(index: Int): Float = if (pointCount == 1) {
                plotLeft + plotWidth / 2f
            } else {
                plotLeft + index.toFloat() / (pointCount - 1) * plotWidth
            }

            axis.ticks.forEach { tick ->
                val y = yFor(tick)
                drawLine(
                    color = gridColor,
                    start = Offset(plotLeft, y),
                    end = Offset(plotRight, y),
                    strokeWidth = 1f,
                    pathEffect = gridDash,
                )
                drawChartText(
                    painter = painter,
                    text = formatAxisLabel(tick),
                    x = plotLeft - axisGapPx,
                    centerY = y,
                    color = style.secondaryColor,
                    sizePx = labelSize,
                    align = android.graphics.Paint.Align.RIGHT,
                )
            }

            val baselineY = yFor(axis.min.coerceAtMost(0f))
            series.forEachIndexed { index, entry ->
                val color = seriesColors[index]
                val points = ArrayList<Offset>(entry.values.size)
                entry.values.forEachIndexed { position, value ->
                    if (position >= pointCount) return@forEachIndexed
                    if (!value.isFinite()) return@forEachIndexed
                    points.add(Offset(xFor(position), yFor(value)))
                }
                if (points.isEmpty()) return@forEachIndexed

                if (points.size == 1) {
                    drawCircle(
                        color = color.copy(alpha = 0.22f),
                        radius = singleDotRadiusPx,
                        center = points.first(),
                    )
                } else {
                    linePath.rewind()
                    linePath.moveTo(points.first().x, points.first().y)
                    for (pointIndex in 1 until points.size) {
                        linePath.lineTo(points[pointIndex].x, points[pointIndex].y)
                    }
                    fillPath.rewind()
                    fillPath.moveTo(points.first().x, baselineY)
                    for (pointIndex in points.indices) {
                        fillPath.lineTo(points[pointIndex].x, points[pointIndex].y)
                    }
                    fillPath.lineTo(points.last().x, baselineY)
                    fillPath.close()
                    drawPath(
                        path = fillPath,
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                color.copy(alpha = if (style.isDark) 0.30f else 0.20f),
                                color.copy(alpha = 0.02f),
                            ),
                            startY = plotTop,
                            endY = plotBottom,
                        ),
                    )
                    drawPath(
                        path = linePath,
                        color = color,
                        style = lineStroke,
                    )
                }

                points.forEach { point ->
                    drawCircle(color = style.codeBackground, radius = dotRadiusPx + 1f, center = point)
                    drawCircle(color = color, radius = dotRadiusPx, center = point)
                }
            }

            val activeIndex = cursor
            if (activeIndex != null && activeIndex in 0 until pointCount) {
                val x = xFor(activeIndex)
                drawLine(
                    color = style.markerColor,
                    start = Offset(x, plotTop),
                    end = Offset(x, plotBottom),
                    strokeWidth = 1f,
                    pathEffect = cursorDash,
                )
                series.forEachIndexed { index, entry ->
                    val value = entry.values.getOrNull(activeIndex) ?: return@forEachIndexed
                    if (!value.isFinite()) return@forEachIndexed
                    val color = seriesColors[index]
                    val center = Offset(x, yFor(value))
                    drawCircle(color = color.copy(alpha = 0.14f), radius = glowOuterPx, center = center)
                    drawCircle(color = color.copy(alpha = 0.26f), radius = glowMidPx, center = center)
                    drawCircle(
                        color = style.codeBackground,
                        radius = glowCorePx,
                        center = center,
                    )
                    drawCircle(
                        color = color,
                        radius = glowInnerPx,
                        center = center,
                        style = glowStroke,
                    )
                }
                val label = labels.getOrNull(activeIndex) ?: "#${activeIndex + 1}"
                drawCursorBubble(
                    painter = painter,
                    text = label,
                    anchorX = x,
                    canvasWidth = size.width,
                    top = plotTop,
                    style = style,
                    sizePx = readoutSize,
                    padH = cursorPadHPx,
                    padV = cursorPadVPx,
                )
            }

            val labelStride = max(1, kotlin.math.ceil(pointCount / 6f).toInt())
            for (position in 0 until pointCount) {
                if (position % labelStride != 0 && cursor != position) continue
                val label = labels.getOrNull(position) ?: continue
                if (label.isBlank()) continue
                val slot = plotWidth / max(pointCount - 1, 1)
                val maxWidth = (slot * labelStride - labelPadPx).coerceAtLeast(10f)
                val text = painter.ellipsize(label, maxWidth, labelSize)
                if (text.isEmpty()) continue
                drawChartText(
                    painter = painter,
                    text = text,
                    x = xFor(position),
                    centerY = plotBottom + bottomPad / 2f,
                    color = if (cursor == position) style.strongColor else style.secondaryColor,
                    sizePx = labelSize,
                    align = android.graphics.Paint.Align.CENTER,
                )
            }
        }
    }
}

private fun formatAxisLabel(tick: Float): String = when {
    !tick.isFinite() -> "--"
    abs(tick - tick.roundToInt()) < 0.001f && abs(tick) < 100_000f -> tick.roundToInt().toString()
    abs(tick) >= 1_000f -> formatChartValue(tick)
    else -> String.format(java.util.Locale.US, "%.1f", tick)
}

private fun DrawScope.drawCursorBubble(
    painter: ChartTextPainter,
    text: String,
    anchorX: Float,
    canvasWidth: Float,
    top: Float,
    style: MarkdownStyle,
    sizePx: Float,
    padH: Float,
    padV: Float,
) {
    if (text.isEmpty()) return
    val width = (painter.widthOf(text, sizePx, bold = true) + padH * 2)
        .coerceAtMost((canvasWidth - 4f).coerceAtLeast(8f))
    val height = sizePx + padV * 2
    val left = (anchorX - width / 2f).coerceIn(0f, (canvasWidth - width).coerceAtLeast(0f))
    val background = if (style.isDark) Color(0xFF26282E) else Color(0xFFF7F8FA)
    val radius = androidx.compose.ui.geometry.CornerRadius(height / 2f, height / 2f)
    drawRoundRect(
        color = background,
        topLeft = Offset(left, top),
        size = androidx.compose.ui.geometry.Size(width, height),
        cornerRadius = radius,
    )
    drawRoundRect(
        color = style.subtleBorderColor,
        topLeft = Offset(left, top),
        size = androidx.compose.ui.geometry.Size(width, height),
        cornerRadius = radius,
        style = Stroke(width = 1f),
    )
    drawChartText(
        painter = painter,
        text = text,
        x = left + width / 2f,
        centerY = top + height / 2f,
        color = style.strongColor,
        sizePx = sizePx,
        align = android.graphics.Paint.Align.CENTER,
        bold = true,
    )
}
