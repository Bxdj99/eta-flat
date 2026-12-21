package io.github.mangi.eta.ui.markdown.rich

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.ui.markdown.MarkdownStyle
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 分组柱状图（100% Compose `Canvas` 绘制，绝无 WebView / 图表库）。
 *
 * 特性：水平网格线 + Y 轴刻度、X 轴标签（超宽自动省略）、多系列分组柱（圆角顶部）、
 * 点击某一组高亮该组并弹出数值浮标。
 *
 * 本文件同时承载三个图表共享的脚手架（色板解析、坐标轴刻度、文本绘制、卡片外壳、图例），
 * 由 [EtaLineChart] 与 [EtaDonutChart] 直接复用，保证三张图表的视觉语言完全一致。
 */
@Composable
internal fun EtaBarChart(
    spec: ChartBlockSpec,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
) {
    val series = remember(spec.series) { spec.series.filter { entry -> entry.values.any { it.isFinite() } } }
    val groupCount = remember(series, spec.labels) {
        max(spec.labels.size, series.maxOfOrNull { it.values.size } ?: 0)
    }
    val axis = remember(series) { buildChartAxis(series.flatMap { it.values }) }
    val seriesColors = remember(series, style.isDark) {
        series.mapIndexed { index, entry -> parseChartColor(entry.colorHex, style.isDark, index) }
    }
    var selectedGroup by remember(spec) { mutableStateOf<Int?>(null) }

    val density = LocalDensity.current
    val painter = remember { ChartTextPainter() }
    val leftPad = with(density) { 34.dp.toPx() }
    val rightPad = with(density) { 6.dp.toPx() }
    val topPad = with(density) { 10.dp.toPx() }
    val bottomPad = with(density) { 17.dp.toPx() }
    val labelSize = with(density) { 9.5.sp.toPx() }
    val bubbleSize = with(density) { 10.sp.toPx() }
    val bubblePadH = with(density) { 7.dp.toPx() }
    val bubblePadV = with(density) { 4.dp.toPx() }
    val axisGapPx = with(density) { 6.dp.toPx() }
    val barGapPx = with(density) { 1.5.dp.toPx() }
    val barRadiusPx = with(density) { 3.dp.toPx() }
    val labelPadPx = with(density) { 4.dp.toPx() }
    val legendEntries = remember(series, seriesColors) {
        series.mapIndexed { index, entry -> ChartLegendEntry(label = entry.name, color = seriesColors[index]) }
    }
    val gridDash = remember { PathEffect.dashPathEffect(floatArrayOf(4f, 4f), 0f) }
    val gridColor = style.subtleBorderColor.copy(alpha = if (style.isDark) 0.55f else 0.7f)
    val highlightColor = style.strongColor.copy(alpha = if (style.isDark) 0.06f else 0.045f)
    val bubbleBackground = if (style.isDark) Color(0xFF26282E) else Color(0xFFF7F8FA)
    val labels = spec.labels

    ChartCardShell(
        title = spec.title,
        subtitle = spec.subtitle,
        unit = spec.unit,
        style = style,
        modifier = modifier,
    ) {
        if (series.isEmpty() || groupCount <= 0) {
            ChartEmptyHint(style)
            return@ChartCardShell
        }

        if (series.size > 1) {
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
                .height(168.dp)
                .pointerInput(groupCount, labels, leftPad, rightPad) {
                    detectTapGestures { position ->
                        if (groupCount <= 0) return@detectTapGestures
                        val plotWidth = (size.width - leftPad - rightPad).coerceAtLeast(1f)
                        val groupWidth = plotWidth / groupCount
                        val index = floor((position.x - leftPad) / groupWidth).toInt()
                        selectedGroup = when {
                            index !in 0 until groupCount -> null
                            selectedGroup == index -> null
                            else -> index
                        }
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

            val baselineY = yFor(0f).coerceIn(plotTop, plotBottom)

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
                    text = formatAxisTick(tick),
                    x = plotLeft - axisGapPx,
                    centerY = y,
                    color = style.secondaryColor,
                    sizePx = labelSize,
                    align = Paint.Align.RIGHT,
                )
            }

            val groupWidth = plotWidth / groupCount
            val slot = groupWidth * if (series.size > 1) 0.72f else 0.55f
            val barWidth = (((slot - barGapPx * (series.size - 1).coerceAtLeast(0)) / series.size))
                .coerceAtLeast(1f)

            for (group in 0 until groupCount) {
                val groupCenter = plotLeft + (group + 0.5f) * groupWidth
                if (selectedGroup == group) {
                    drawRect(
                        color = highlightColor,
                        topLeft = Offset(groupCenter - groupWidth / 2f, plotTop),
                        size = Size(groupWidth, plotHeight),
                    )
                }

                val slotLeft = groupCenter - slot / 2f
                for (index in series.indices) {
                    val value = series[index].values.getOrNull(group) ?: continue
                    if (!value.isFinite()) continue
                    val left = slotLeft + index * (barWidth + barGapPx)
                    val y = yFor(value)
                    val top = min(y, baselineY)
                    val height = abs(baselineY - y)
                    if (height < 0.6f) {
                        drawRect(
                            color = seriesColors[index].copy(alpha = 0.35f),
                            topLeft = Offset(left, baselineY - 1f),
                            size = Size(barWidth, 1f),
                        )
                    } else {
                        drawTopRoundedBar(
                            color = seriesColors[index],
                            left = left,
                            top = top,
                            width = barWidth,
                            height = height,
                            radius = barRadiusPx,
                        )
                    }
                }
            }

            val labelStride = ceil(groupCount / 8f).toInt().coerceAtLeast(1)
            for (group in 0 until groupCount) {
                if (group % labelStride != 0 && selectedGroup != group) continue
                val label = labels.getOrNull(group) ?: continue
                if (label.isBlank()) continue
                val groupCenter = plotLeft + (group + 0.5f) * groupWidth
                val maxWidth = (groupWidth * labelStride - labelPadPx).coerceAtLeast(8f)
                val text = painter.ellipsize(label, maxWidth, labelSize)
                if (text.isEmpty()) continue
                drawChartText(
                    painter = painter,
                    text = text,
                    x = groupCenter,
                    centerY = plotBottom + bottomPad / 2f,
                    color = if (selectedGroup == group) style.strongColor else style.secondaryColor,
                    sizePx = labelSize,
                    align = Paint.Align.CENTER,
                )
            }

            val selected = selectedGroup
            if (selected != null) {
                val groupCenter = plotLeft + (selected + 0.5f) * groupWidth
                val topmost = series.indices
                    .mapNotNull { index ->
                        series[index].values.getOrNull(selected)
                            ?.takeIf { it.isFinite() }
                            ?.let { yFor(it) }
                    }
                    .minOrNull() ?: baselineY
                val label = labels.getOrNull(selected) ?: "#${selected + 1}"
                val values = series.mapIndexedNotNull { index, entry ->
                    entry.values.getOrNull(selected)
                        ?.takeIf { it.isFinite() }
                        ?.let { value ->
                            val prefix = if (series.size > 1) "${entry.name} " else ""
                            prefix + formatChartValue(value, spec.unit)
                        }
                }
                val bubble = if (values.isEmpty()) label else "$label  ${values.joinToString(" · ")}"
                drawSelectionBubble(
                    painter = painter,
                    text = bubble,
                    anchorX = groupCenter,
                    anchorY = topmost,
                    canvasWidth = size.width,
                    canvasHeight = size.height,
                    background = bubbleBackground,
                    borderColor = style.subtleBorderColor,
                    textColor = style.strongColor,
                    sizePx = bubbleSize,
                    padH = bubblePadH,
                    padV = bubblePadV,
                )
            }
        }
    }
}

private fun DrawScope.drawTopRoundedBar(
    color: Color,
    left: Float,
    top: Float,
    width: Float,
    height: Float,
    radius: Float,
) {
    val r = minOf(width / 2f, radius, height)
    if (height <= 0f || width <= 0f) return
    drawRoundRect(
        color = color,
        topLeft = Offset(left, top),
        size = Size(width, height),
        cornerRadius = CornerRadius(r, r),
    )
    if (height > r) {
        drawRect(
            color = color,
            topLeft = Offset(left, top + height - r),
            size = Size(width, r),
        )
    }
}

private fun DrawScope.drawSelectionBubble(
    painter: ChartTextPainter,
    text: String,
    anchorX: Float,
    anchorY: Float,
    canvasWidth: Float,
    canvasHeight: Float,
    background: Color,
    borderColor: Color,
    textColor: Color,
    sizePx: Float,
    padH: Float,
    padV: Float,
) {
    if (text.isEmpty()) return
    val textWidth = painter.widthOf(text, sizePx, bold = true)
    val width = (textWidth + padH * 2).coerceAtMost((canvasWidth - 4f).coerceAtLeast(8f))
    val height = sizePx + padV * 2
    val left = (anchorX - width / 2f).coerceIn(0f, (canvasWidth - width).coerceAtLeast(0f))
    val top = (anchorY - height - 6f).coerceIn(0f, (canvasHeight - height).coerceAtLeast(0f))
    val shape = CornerRadius(height / 2f, height / 2f)
    drawRoundRect(background, topLeft = Offset(left, top), size = Size(width, height), cornerRadius = shape)
    drawRoundRect(
        color = borderColor,
        topLeft = Offset(left, top),
        size = Size(width, height),
        cornerRadius = shape,
        style = Stroke(width = 1f),
    )
    drawChartText(
        painter = painter,
        text = text,
        x = left + width / 2f,
        centerY = top + height / 2f,
        color = textColor,
        sizePx = sizePx,
        align = Paint.Align.CENTER,
        bold = true,
    )
}

// ═══════════════════════════ 共享图表脚手架 ═══════════════════════════
// 由 EtaBarChart / EtaLineChart / EtaDonutChart 三处共用：色板、色值解析、数值格式、
// 坐标轴刻度、Canvas 文本绘制、卡片外壳与图例。修改此处会同时影响三张图表。

internal class ChartTextPainter {
    val paint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun widthOf(text: String, sizePx: Float, bold: Boolean = false): Float {
        paint.textSize = sizePx
        paint.isFakeBoldText = bold
        return paint.measureText(text)
    }

    fun ellipsize(text: String, maxWidth: Float, sizePx: Float): String {
        if (maxWidth <= 0f) return ""
        paint.textSize = sizePx
        paint.isFakeBoldText = false
        if (paint.measureText(text) <= maxWidth) return text
        var end = text.length
        while (end > 0 && paint.measureText(text.substring(0, end) + "…") > maxWidth) end--
        return if (end <= 0) "" else text.substring(0, end) + "…"
    }
}

internal fun DrawScope.drawChartText(
    painter: ChartTextPainter,
    text: String,
    x: Float,
    centerY: Float,
    color: Color,
    sizePx: Float,
    align: Paint.Align = Paint.Align.LEFT,
    bold: Boolean = false,
) {
    if (text.isEmpty()) return
    drawIntoCanvas { canvas ->
        val paint = painter.paint
        paint.textSize = sizePx
        paint.textAlign = align
        paint.isFakeBoldText = bold
        paint.color = color.toArgb()
        val baseline = centerY - (paint.ascent() + paint.descent()) / 2f
        canvas.nativeCanvas.drawText(text, x, baseline, paint)
    }
}

private val LightSeriesColors = listOf(
    Color(0xFF2563EB),
    Color(0xFF7C3AED),
    Color(0xFF059669),
    Color(0xFFD97706),
    Color(0xFFDC2626),
    Color(0xFF0891B2),
    Color(0xFFDB2777),
    Color(0xFF65A30D),
)

private val DarkSeriesColors = listOf(
    Color(0xFF60A5FA),
    Color(0xFFA78BFA),
    Color(0xFF34D399),
    Color(0xFFFBBF24),
    Color(0xFFF87171),
    Color(0xFF22D3EE),
    Color(0xFFF472B6),
    Color(0xFFA3E635),
)

/** 明暗两套高辨识度色板：亮色主题用更沉的墨色，暗色主题用更高的明度。 */
internal fun seriesPaletteColor(index: Int, isDark: Boolean): Color {
    val palette = if (isDark) DarkSeriesColors else LightSeriesColors
    return palette[index.mod(palette.size)]
}

/** 解析 `#RGB` / `#RRGGBB` / `#AARRGGBB`；任何异常输入安全回落到序列色。 */
internal fun parseChartColor(hex: String?, isDark: Boolean, index: Int): Color {
    val fallback = seriesPaletteColor(index, isDark)
    val raw = hex?.trim().orEmpty()
    if (raw.isEmpty()) return fallback
    val body = raw.removePrefix("#")
    val expanded = when (body.length) {
        3, 4 -> body.map { "$it$it" }.joinToString("")
        else -> body
    }
    if (expanded.length != 6 && expanded.length != 8) return fallback
    val value = expanded.toLongOrNull(16) ?: return fallback
    return if (expanded.length == 6) Color(value or 0xFF000000L) else Color(value)
}

/** 图表数值文本：`1.2k` / `3.4M` / 整数直出 / 一位小数，非有限值显示 `--`。 */
internal fun formatChartValue(value: Float, unit: String? = null): String {
    if (!value.isFinite()) return "--"
    val magnitude = abs(value)
    val body = when {
        magnitude >= 1_000_000f -> "${trimDecimal(value / 1_000_000f)}M"
        magnitude >= 10_000f -> "${trimDecimal(value / 1_000f)}k"
        magnitude >= 1f && abs(value - value.roundToInt()) < 0.05f -> value.roundToInt().toString()
        magnitude >= 1f -> trimDecimal(value)
        magnitude == 0f -> "0"
        else -> trimDecimal(value)
    }
    return if (unit.isNullOrBlank()) body else "$body$unit"
}

private fun formatAxisTick(tick: Float): String = when {
    !tick.isFinite() -> "--"
    abs(tick - tick.roundToInt()) < 0.001f -> tick.roundToInt().toString()
    abs(tick) >= 100f -> trimDecimal(tick)
    else -> String.format(Locale.US, "%.1f", tick)
}

private fun trimDecimal(value: Float): String {
    if (!value.isFinite()) return "--"
    val rounded = (value * 10f).roundToInt() / 10f
    return if (abs(rounded - rounded.roundToInt()) < 0.0001f) {
        rounded.roundToInt().toString()
    } else {
        String.format(Locale.US, "%.1f", rounded)
    }
}

/** 归一化后的坐标轴：`min`/`max` 恒有限且 `max > min`，`ticks` 至多 12 个、严格递增。 */
internal data class ChartAxis(
    val min: Float,
    val max: Float,
    val ticks: List<Float>,
) {
    val span: Float get() = (max - min).takeIf { it.isFinite() && it > 1e-6f } ?: 1f

    fun fraction(value: Float): Float {
        if (!value.isFinite()) return 0f
        return ((value - min) / span).coerceIn(0f, 1f)
    }
}

/**
 * 把任意数值序列（含全 0、单点、负数、极值）折算成可直接绘制的轴。
 * 全程 `isFinite` 兜底，绝不产生 NaN / Infinity / 除零。
 */
internal fun buildChartAxis(values: List<Float>, tickCount: Int = 4): ChartAxis {
    val finite = values.filter { it.isFinite() }
    val rawMax = finite.maxOrNull() ?: 0f
    val rawMin = finite.minOrNull() ?: 0f
    val upper = if (rawMax > 0f) rawMax else if (rawMax < 0f) 0f else 1f
    val lower = if (rawMin < 0f) rawMin else 0f

    var span = upper - lower
    if (!span.isFinite() || span <= 1e-6f) {
        span = abs(upper).takeIf { it > 1e-6f && it.isFinite() } ?: 1f
    }
    val step = niceStep(span / tickCount.coerceIn(2, 6))
    val rawMinTick = floor(lower / step) * step
    val rawMaxTick = ceil(upper / step) * step
    val axisMin = if (rawMinTick.isFinite()) rawMinTick else 0f
    var axisMax = if (rawMaxTick.isFinite()) rawMaxTick else axisMin + step
    if (!axisMax.isFinite() || axisMax <= axisMin) axisMax = axisMin + step

    val ticks = ArrayList<Float>(8)
    var tick = axisMin
    var guard = 0
    while (tick <= axisMax + step * 0.5f && guard < 12) {
        ticks.add(tick)
        tick += step
        guard++
    }
    if (ticks.size < 2) {
        ticks.clear()
        ticks.add(axisMin)
        ticks.add(axisMax)
    }
    return ChartAxis(min = axisMin, max = axisMax, ticks = ticks)
}

private fun niceStep(raw: Float): Float {
    if (!raw.isFinite() || raw <= 0f) return 1f
    val exponent = floor(log10(raw.toDouble())).toInt()
    val power = 10.0.pow(exponent).toFloat()
    if (!power.isFinite() || power <= 0f) return 1f
    val fraction = raw / power
    val nice = when {
        fraction <= 1f -> 1f
        fraction <= 2f -> 2f
        fraction <= 2.5f -> 2.5f
        fraction <= 5f -> 5f
        else -> 10f
    }
    val step = nice * power
    return if (step.isFinite() && step > 0f) step else 1f
}

internal data class ChartLegendEntry(
    val label: String,
    val color: Color,
    val trailing: String? = null,
)

/** 极简扁平卡片外壳：标题 / 副标题 / 单位，统一 14dp 圆角与 0.5dp 描边。 */
@Composable
internal fun ChartCardShell(
    title: String?,
    subtitle: String?,
    unit: String?,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val hasHeader = !title.isNullOrBlank() || !subtitle.isNullOrBlank() || !unit.isNullOrBlank()
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(style.codeBackground)
            .border(0.5.dp, style.subtleBorderColor, RoundedCornerShape(14.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        if (hasHeader) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    if (!title.isNullOrBlank()) {
                        Text(
                            text = title,
                            style = MiuixTheme.textStyles.footnote1.copy(
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = style.strongColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            text = subtitle,
                            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.5.sp),
                            color = style.secondaryColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (!unit.isNullOrBlank()) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = unit,
                        style = MiuixTheme.textStyles.footnote2.copy(
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        color = style.secondaryColor,
                        maxLines = 1,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(style.quoteBackground)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
        }
        content()
    }
}

/** 图例行：每行 3 条，圆点 + 名称（+ 可选尾随数值），可点击高亮。 */
@Composable
internal fun ChartLegend(
    entries: List<ChartLegendEntry>,
    style: MarkdownStyle,
    selectedIndex: Int?,
    onSelect: ((Int) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    if (entries.isEmpty()) return
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        entries.chunked(3).forEachIndexed { rowIndex, row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                row.forEachIndexed { columnIndex, entry ->
                    val index = rowIndex * 3 + columnIndex
                    val dimmed = selectedIndex != null && selectedIndex != index
                    Row(
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .clip(RoundedCornerShape(6.dp))
                            .then(
                                if (onSelect != null) {
                                    Modifier.clickable { onSelect(index) }
                                } else {
                                    Modifier
                                },
                            )
                            .padding(vertical = 1.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(entry.color.copy(alpha = if (dimmed) 0.4f else 1f)),
                        )
                        Text(
                            text = entry.label,
                            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.5.sp),
                            color = if (dimmed) style.secondaryColor else style.textColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!entry.trailing.isNullOrBlank()) {
                            Text(
                                text = entry.trailing,
                                style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.5.sp),
                                color = if (dimmed) style.markerColor else style.secondaryColor,
                                maxLines = 1,
                            )
                        }
                    }
                }
                repeat(3 - row.size) {
                    Spacer(modifier = Modifier.weight(1f, fill = false))
                }
            }
        }
    }
}

@Composable
internal fun ChartEmptyHint(style: MarkdownStyle) {
    Text(
        text = "No data",
        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.5.sp),
        color = style.secondaryColor,
        modifier = Modifier.padding(vertical = 20.dp),
    )
}
