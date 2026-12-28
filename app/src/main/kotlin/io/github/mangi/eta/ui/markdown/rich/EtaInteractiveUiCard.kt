package io.github.mangi.eta.ui.markdown.rich

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.ui.markdown.MarkdownStyle
import kotlin.math.abs
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 声明式交互表单卡片（`eta-ui` 围栏块）。
 *
 * 设计约束：
 * - 100% Compose 原生绘制，零 WebView、零毛玻璃；唯一外壳是 14dp 圆角的扁平卡片；
 * - 五种控件全部自绘（单选圆环 / 复选方块 / 分段胶囊 / Canvas 滑块 / BasicTextField），
 *   不依赖 Material3，避免在精简构建环境里缺包；
 * - 提交后走 [InteractiveFormStateStore] 落盘并立刻 [RichMarkdownInteractionHost.onSendPrompt]，
 *   重新进入消息流仍呈现「已提交」紧凑态，点「重新修改」可回到展开编辑态并带回上次答案。
 */
@Composable
internal fun EtaInteractiveUiCard(
    spec: InteractiveUiSpec,
    blockOffset: Int,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
) {
    val host = LocalRichMarkdownHost.current
    val messageId = LocalMarkdownMessageId.current
    val formKey = remember(messageId, spec.id, blockOffset) {
        buildRichBlockKey(messageId, spec.id, blockOffset)
    }
    val submitted = host?.formStateStore?.getSubmitted(formKey)
    var editingAgain by remember(formKey) { mutableStateOf(false) }

    if (submitted != null && !editingAgain) {
        SubmittedFormCard(
            spec = spec,
            summary = submitted.summaryText,
            style = style,
            modifier = modifier,
            onReedit = { editingAgain = true },
        )
        return
    }

    // 重新编辑时带回上次答案，否则铺默认值。
    val answers = remember(formKey, editingAgain) {
        mutableStateMapOf<String, List<String>>().apply {
            val restored = if (editingAgain) submitted?.values else null
            if (restored != null) putAll(restored) else seedAnswers(spec, this)
        }
    }

    val hasSubmittableControls = remember(spec.controls) {
        spec.controls.any { it.kind != UiControlKind.Link }
    }
    val missingRequired = spec.controls.any { control ->
        control.kind != UiControlKind.Link &&
            control.required &&
            answers[control.id].orEmpty().none { it.isNotBlank() }
    }

    val cardShape = RoundedCornerShape(14.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(style.codeBackground, cardShape)
            .border(0.5.dp, style.subtleBorderColor, cardShape)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!spec.title.isNullOrBlank() || !spec.description.isNullOrBlank()) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                if (!spec.title.isNullOrBlank()) {
                    Text(
                        text = spec.title,
                        style = MiuixTheme.textStyles.footnote1.copy(
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = style.strongColor,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!spec.description.isNullOrBlank()) {
                    Text(
                        text = spec.description,
                        style = MiuixTheme.textStyles.footnote2.copy(
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                        ),
                        color = style.secondaryColor,
                    )
                }
            }
        }

        spec.controls.forEach { control ->
            key(control.id) {
                ControlSection(
                    control = control,
                    selected = answers[control.id].orEmpty(),
                    style = style,
                    onValueChange = { next -> answers[control.id] = next },
                )
            }
        }

        if (missingRequired) {
            Text(
                text = stringResource(R.string.rich_ui_required_hint),
                style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.5.sp),
                color = MiuixTheme.colorScheme.error,
            )
        }

        val submitLabel = spec.submitLabel?.takeIf { it.isNotBlank() }
            ?: stringResource(R.string.rich_ui_submit_send)

        if (hasSubmittableControls) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.rich_ui_reset),
                    style = MiuixTheme.textStyles.footnote2.copy(
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = style.secondaryColor,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable {
                            answers.clear()
                            seedAnswers(spec, answers)
                        }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )

                Spacer(modifier = Modifier.weight(1f))

                if (host != null) {
                    val summary = RichInteractionFormatter.formatFormSubmission(spec, answers)
                    val canSubmit = !missingRequired && summary.isNotBlank()
                    Text(
                        text = stringResource(R.string.rich_ui_fill_input),
                        style = MiuixTheme.textStyles.footnote2.copy(
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        color = if (summary.isNotBlank()) style.textColor else style.markerColor,
                        modifier = Modifier
                            .clip(CircleShape)
                            .border(0.5.dp, style.subtleBorderColor, CircleShape)
                            .clickable(enabled = summary.isNotBlank()) {
                                host.onFillInput(summary)
                            }
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                    )

                    Text(
                        text = submitLabel,
                        style = MiuixTheme.textStyles.footnote2.copy(
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = if (!canSubmit) style.markerColor else style.codeBackground,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(
                                if (!canSubmit) style.quoteBackground else style.strongColor,
                            )
                            .clickable(enabled = canSubmit) {
                                host.formStateStore.markSubmitted(
                                    formKey,
                                    SubmittedFormRecord(
                                        values = answers.mapValues { (_, v) -> v.toList() },
                                        summaryText = summary,
                                    ),
                                )
                                host.onSendPrompt(summary)
                            }
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                    )
                }
            }
        }
    }
}

/** 已提交紧凑态：标题 + 徽章 + 摘要 + 重新修改。 */
@Composable
private fun SubmittedFormCard(
    spec: InteractiveUiSpec,
    summary: String,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
    onReedit: () -> Unit,
) {
    val cardShape = RoundedCornerShape(14.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(style.codeBackground, cardShape)
            .border(0.5.dp, style.subtleBorderColor, cardShape)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = spec.title?.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.rich_ui_submitted_badge),
                style = MiuixTheme.textStyles.footnote1.copy(
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = style.strongColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.rich_ui_submitted_badge),
                style = MiuixTheme.textStyles.footnote2.copy(
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = MiuixTheme.colorScheme.primary,
                maxLines = 1,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.12f))
                    .border(
                        width = 0.5.dp,
                        color = MiuixTheme.colorScheme.primary.copy(alpha = 0.25f),
                        shape = CircleShape,
                    )
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }

        if (summary.isNotBlank()) {
            Text(
                text = summary,
                style = MiuixTheme.textStyles.footnote2.copy(
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                ),
                color = style.textColor,
                maxLines = 6,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Text(
            text = stringResource(R.string.rich_ui_reedit),
            style = MiuixTheme.textStyles.footnote2.copy(
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = style.secondaryColor,
            modifier = Modifier
                .clip(CircleShape)
                .border(0.5.dp, style.subtleBorderColor, CircleShape)
                .clickable(onClick = onReedit)
                .padding(horizontal = 12.dp, vertical = 7.dp),
        )
    }
}

/** 单个控件的标签 + 描述 + 具体交互体。 */
@Composable
private fun ControlSection(
    control: UiControlSpec,
    selected: List<String>,
    style: MarkdownStyle,
    onValueChange: (List<String>) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = control.label,
                style = MiuixTheme.textStyles.footnote1.copy(
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = style.textColor,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (control.required) {
                Spacer(modifier = Modifier.width(3.dp))
                Text(
                    text = "*",
                    style = MiuixTheme.textStyles.footnote2.copy(
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = MiuixTheme.colorScheme.error,
                )
            }
            when (control.kind) {
                UiControlKind.Checkbox -> if (selected.isNotEmpty()) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.rich_ui_selected_count, selected.size),
                        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp),
                        color = style.secondaryColor,
                        maxLines = 1,
                    )
                }
                else -> Unit
            }
        }

        if (!control.description.isNullOrBlank()) {
            Text(
                text = control.description,
                style = MiuixTheme.textStyles.footnote2.copy(
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                ),
                color = style.secondaryColor,
            )
        }

        when (control.kind) {
            UiControlKind.Radio -> OptionList(
                control = control,
                selected = selected,
                style = style,
                multiSelect = false,
                onToggle = { value ->
                    onValueChange(if (selected.contains(value)) emptyList() else listOf(value))
                },
            )
            UiControlKind.Checkbox -> OptionList(
                control = control,
                selected = selected,
                style = style,
                multiSelect = true,
                onToggle = { value ->
                    onValueChange(
                        if (selected.contains(value)) selected - value else selected + value,
                    )
                },
            )
            UiControlKind.Segmented -> SegmentedRow(
                control = control,
                selected = selected,
                style = style,
                onSelect = { value -> onValueChange(listOf(value)) },
            )
            UiControlKind.Slider -> SliderRow(
                control = control,
                selected = selected,
                style = style,
                onValueChange = { text -> onValueChange(listOf(text)) },
            )
            UiControlKind.TextInput -> TextInputRow(
                control = control,
                selected = selected,
                style = style,
                onValueChange = { text -> onValueChange(listOf(text)) },
            )
            UiControlKind.Link -> LinkActionRow(
                control = control,
                style = style,
            )
        }
    }
}

@Composable
private fun LinkActionRow(
    control: UiControlSpec,
    style: MarkdownStyle,
) {
    val uriHandler = LocalUriHandler.current
    val targetUrl = control.url ?: return
    val actionLabel = control.buttonText ?: stringResource(R.string.link_confirm_open_app)
    val accent = MiuixTheme.colorScheme.primary
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(accent.copy(alpha = 0.12f))
            .border(0.5.dp, accent.copy(alpha = 0.30f), RoundedCornerShape(12.dp))
            .clickable { uriHandler.openUri(targetUrl) }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = actionLabel,
            style = MiuixTheme.textStyles.footnote1.copy(
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            color = accent,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = targetUrl,
            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp),
            color = style.secondaryColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1.4f),
        )
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
            contentDescription = null,
            tint = accent,
            modifier = Modifier.size(16.dp),
        )
    }
}

/** 单选 / 复选共用的圆角选项列表。 */
@Composable
private fun OptionList(
    control: UiControlSpec,
    selected: List<String>,
    style: MarkdownStyle,
    multiSelect: Boolean,
    onToggle: (String) -> Unit,
) {
    val rowShape = RoundedCornerShape(10.dp)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        control.options.forEach { option ->
            val checked = selected.contains(option.value)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(rowShape)
                    .background(if (checked) style.quoteBackground else style.codeBackground)
                    .border(
                        width = 0.5.dp,
                        color = if (checked) {
                            MiuixTheme.colorScheme.primary.copy(alpha = 0.45f)
                        } else {
                            style.subtleBorderColor
                        },
                        shape = rowShape,
                    )
                    .clickable { onToggle(option.value) }
                    .padding(horizontal = 11.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SelectionIndicator(checked = checked, multiSelect = multiSelect, style = style)
                Spacer(modifier = Modifier.width(9.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = option.label,
                        style = MiuixTheme.textStyles.footnote1.copy(
                            fontSize = 12.5.sp,
                            fontWeight = if (checked) FontWeight.Medium else FontWeight.Normal,
                        ),
                        color = if (checked) style.strongColor else style.textColor,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!option.description.isNullOrBlank()) {
                        Text(
                            text = option.description,
                            style = MiuixTheme.textStyles.footnote2.copy(
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                            ),
                            color = style.secondaryColor,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/** 单选圆环 / 复选方块，纯自绘，避免依赖 Material 图标包。 */
@Composable
private fun SelectionIndicator(
    checked: Boolean,
    multiSelect: Boolean,
    style: MarkdownStyle,
) {
    val accent = MiuixTheme.colorScheme.primary
    val shape = if (multiSelect) RoundedCornerShape(4.dp) else CircleShape
    Box(
        modifier = Modifier
            .size(16.dp)
            .clip(shape)
            .background(if (checked) accent else style.codeBackground, shape)
            .border(
                width = if (checked) 0.dp else 1.dp,
                color = if (checked) accent else style.subtleBorderColor,
                shape = shape,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (checked) {
            Canvas(modifier = Modifier.size(9.dp)) {
                val stroke = size.minDimension * 0.22f
                val w = size.width
                val h = size.height
                drawLine(
                    color = style.codeBackground,
                    start = Offset(w * 0.10f, h * 0.52f),
                    end = Offset(w * 0.40f, h * 0.82f),
                    strokeWidth = stroke,
                    cap = androidx.compose.ui.graphics.StrokeCap.Round,
                )
                drawLine(
                    color = style.codeBackground,
                    start = Offset(w * 0.40f, h * 0.82f),
                    end = Offset(w * 0.92f, h * 0.20f),
                    strokeWidth = stroke,
                    cap = androidx.compose.ui.graphics.StrokeCap.Round,
                )
            }
        }
    }
}

/** 分段胶囊条：一行均分，2~4 个短选项之间平滑切换。 */
@Composable
private fun SegmentedRow(
    control: UiControlSpec,
    selected: List<String>,
    style: MarkdownStyle,
    onSelect: (String) -> Unit,
) {
    val containerShape = RoundedCornerShape(9.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(containerShape)
            .background(style.quoteBackground, containerShape)
            .border(0.5.dp, style.subtleBorderColor, containerShape)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        control.options.forEach { option ->
            val active = selected.contains(option.value)
            val segmentShape = RoundedCornerShape(7.dp)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(segmentShape)
                    .background(if (active) style.strongColor else style.quoteBackground)
                    .clickable { onSelect(option.value) }
                    .padding(vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = option.label,
                    style = MiuixTheme.textStyles.footnote2.copy(
                        fontSize = 12.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = if (active) style.codeBackground else style.secondaryColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Canvas 自绘水平滑块：按 min/max/step 对齐，实时显示数值与单位。 */
@Composable
private fun SliderRow(
    control: UiControlSpec,
    selected: List<String>,
    style: MarkdownStyle,
    onValueChange: (String) -> Unit,
) {
    val span = (control.max - control.min).takeIf { it.isFinite() && it > 0f } ?: 1f
    val step = control.step.takeIf { it.isFinite() && it > 0f } ?: 1f
    val current = selected.firstOrNull()?.toFloatOrNull()?.takeIf { it.isFinite() }
        ?: control.min
    val fraction = ((current - control.min) / span).coerceIn(0f, 1f)
    val density = LocalDensity.current
    val trackHeight = with(density) { 5.dp.toPx() }
    val knobRadius = with(density) { 8.dp.toPx() }
    val activeColor = MiuixTheme.colorScheme.primary
    val trackColor = style.subtleBorderColor
    val knobColor = style.codeBackground

    fun valueAt(x: Float, width: Float) {
        if (width <= 0f) return
        val raw = control.min + (x / width).coerceIn(0f, 1f) * span
        val snapped = control.min + ((raw - control.min) / step).roundToInt() * step
        val clamped = snapped.coerceIn(control.min, control.max)
        onValueChange(formatSliderValue(clamped))
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Canvas(
            modifier = Modifier
                .weight(1f)
                .height(26.dp)
                .pointerInput(control.id, control.min, control.max, control.step) {
                    detectTapGestures { offset ->
                        valueAt(offset.x, size.width.toFloat())
                    }
                }
                .pointerInput(control.id, control.min, control.max, control.step) {
                    detectDragGestures { change, _ ->
                        valueAt(change.position.x, size.width.toFloat())
                        change.consume()
                    }
                },
        ) {
            val centerY = size.height / 2f
            val usable = (size.width - knobRadius * 2f).coerceAtLeast(1f)
            val startX = knobRadius
            val knobX = startX + usable * fraction
            val trackTop = centerY - trackHeight / 2f

            drawRoundRect(
                color = trackColor,
                topLeft = Offset(startX, trackTop),
                size = Size(usable, trackHeight),
                cornerRadius = CornerRadius(trackHeight / 2f, trackHeight / 2f),
            )
            if (fraction > 0f) {
                drawRoundRect(
                    color = activeColor,
                    topLeft = Offset(startX, trackTop),
                    size = Size(usable * fraction, trackHeight),
                    cornerRadius = CornerRadius(trackHeight / 2f, trackHeight / 2f),
                )
            }
            drawCircle(color = activeColor, radius = knobRadius, center = Offset(knobX, centerY))
            drawCircle(color = knobColor, radius = knobRadius * 0.55f, center = Offset(knobX, centerY))
        }

        Text(
            text = sliderLabel(current, control),
            style = MiuixTheme.textStyles.footnote2.copy(
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = style.strongColor,
            maxLines = 1,
        )
    }
}

/** 单行 / 多行输入框，圆角描边，占位符走主题次色。 */
@Composable
private fun TextInputRow(
    control: UiControlSpec,
    selected: List<String>,
    style: MarkdownStyle,
    onValueChange: (String) -> Unit,
) {
    val text = selected.firstOrNull().orEmpty()
    val fieldShape = RoundedCornerShape(10.dp)
    val placeholder = control.placeholder?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.rich_ui_input_placeholder)
    val textStyle = MiuixTheme.textStyles.body2.copy(
        fontSize = 13.sp,
        lineHeight = 19.sp,
        color = style.textColor,
    )

    BasicTextField(
        value = text,
        onValueChange = onValueChange,
        textStyle = textStyle,
        cursorBrush = SolidColor(MiuixTheme.colorScheme.primary),
        singleLine = !control.multiline,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .clip(fieldShape)
            .background(style.quoteBackground, fieldShape)
            .border(0.5.dp, style.subtleBorderColor, fieldShape)
            .padding(horizontal = 11.dp, vertical = 9.dp),
        decorationBox = { inner ->
            if (text.isEmpty()) {
                Text(
                    text = placeholder,
                    style = textStyle.copy(color = style.secondaryColor),
                    maxLines = if (control.multiline) 3 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            inner()
        },
    )
}

private fun seedAnswers(spec: InteractiveUiSpec, into: MutableMap<String, List<String>>) {
    spec.controls.forEach { control ->
        val seeded = when (control.kind) {
            UiControlKind.Radio, UiControlKind.Segmented -> {
                control.defaultValue?.takeIf { it.isNotBlank() }?.let { listOf(it) }.orEmpty()
            }
            UiControlKind.Checkbox -> control.defaultValues.filter { it.isNotBlank() }
            UiControlKind.Slider -> {
                val raw = control.defaultValue
                    ?.toFloatOrNull()
                    ?.takeIf { it.isFinite() }
                    ?.coerceIn(control.min, control.max)
                    ?: control.min
                listOf(formatSliderValue(raw))
            }
            UiControlKind.TextInput -> {
                control.defaultValue?.takeIf { it.isNotBlank() }?.let { listOf(it) }.orEmpty()
            }
            UiControlKind.Link -> emptyList()
        }
        if (seeded.isNotEmpty()) into[control.id] = seeded
    }
}

private fun sliderLabel(value: Float, control: UiControlSpec): String {
    val number = formatSliderValue(value)
    val unit = control.unit?.trim()?.takeIf { it.isNotEmpty() }
    return if (unit != null) "$number $unit" else number
}

private fun formatSliderValue(value: Float): String {
    if (!value.isFinite()) return "0"
    val rounded = value.roundToInt()
    return if (abs(value - rounded) < 0.0001f) {
        rounded.toString()
    } else {
        ((value * 100f).roundToInt() / 100f).toString()
    }
}

/** 供外部布局复用的控件默认值快照（只读）。 */
internal fun interactiveUiDefaults(spec: InteractiveUiSpec): Map<String, List<String>> {
    val out = LinkedHashMap<String, List<String>>()
    seedAnswers(spec, out)
    return out
}
