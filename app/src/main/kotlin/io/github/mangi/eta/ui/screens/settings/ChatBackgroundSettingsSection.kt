package io.github.mangi.eta.ui.screens.settings

import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.ChatBackgroundSettings
import io.github.mangi.eta.data.model.ChatBackgroundType
import io.github.mangi.eta.data.model.ChatChromeStyle
import io.github.mangi.eta.data.model.ChatMessageSurfaceStyle
import io.github.mangi.eta.ui.app.LocalAppearanceSettings
import io.github.mangi.eta.ui.components.chat.shell.ChatBackgroundLayer
import io.github.mangi.eta.ui.components.chat.shell.ChatBackgroundPreset
import io.github.mangi.eta.ui.components.chat.shell.ChatBackgroundPresets
import io.github.mangi.eta.ui.components.chat.shell.presetSwatchBrush
import io.github.mangi.eta.ui.components.chat.shell.rememberFlatChatPalette
import io.github.mangi.eta.ui.components.chat.shell.resolveChatMessageCardBorder
import io.github.mangi.eta.ui.components.chat.shell.resolveChatMessageCardSurface
import io.github.mangi.eta.ui.components.chat.shell.resolveFlatChromeBorderBrush
import io.github.mangi.eta.ui.components.chat.shell.resolveFlatChromeFillAlpha
import kotlin.math.abs
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 外观设置里的「聊天背景」分组。
 *
 * 交互原则：
 * - 顶部小窗就是真实渲染管线（直接复用 [ChatBackgroundLayer]），滑块一动立刻看到最终效果；
 * - 所有取值都经过 `onUpdate` 回写持久层，这里不持有第二份状态，避免设置页与聊天页不同步；
 * - 滑块和分段控件全部自绘（Canvas + pointerInput），不引入 Material3，也不依赖 Miuix Slider 的版本差异。
 */
@Composable
internal fun ChatBackgroundSettingsSection(
    settings: ChatBackgroundSettings,
    hasCustomWallpaper: Boolean,
    onUpdate: ((ChatBackgroundSettings) -> ChatBackgroundSettings) -> Unit,
    onPickCustomWallpaper: () -> Unit,
    onResetDefault: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
    val palette = rememberFlatChatPalette()
    val showAdvanced = settings.type != ChatBackgroundType.NONE

    Column(modifier = modifier.fillMaxWidth()) {
        SmallTitle(text = stringResource(R.string.appearance_group_chat_background))

        Card(
            modifier = Modifier
                .padding(horizontal = 12.dp)
                .padding(bottom = 12.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                BackgroundPreview(
                    settings = settings,
                    isDark = isDark,
                )

                PresetSelector(
                    settings = settings,
                    isDark = isDark,
                    onUpdate = onUpdate,
                )

                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    ActionRow(
                        title = stringResource(R.string.chat_bg_pick_album),
                        highlighted = hasCustomWallpaper && settings.type == ChatBackgroundType.CUSTOM_IMAGE,
                        onClick = onPickCustomWallpaper,
                    )
                    ActionRow(
                        title = stringResource(R.string.chat_bg_reset_default),
                        highlighted = false,
                        onClick = onResetDefault,
                    )
                }

                if (showAdvanced) {
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            ValueSlider(
                                label = stringResource(R.string.chat_bg_blur_label),
                                value = settings.blurDp,
                                valueRange = 0f..24f,
                                display = formatDp(settings.blurDp),
                                isDark = isDark,
                                onValueChange = { next ->
                                    onUpdate { it.copy(blurDp = next) }
                                },
                            )
                        }

                        ValueSlider(
                            label = stringResource(R.string.chat_bg_dim_label),
                            value = settings.dimAlpha,
                            valueRange = 0f..0.65f,
                            display = formatPercent(settings.dimAlpha),
                            isDark = isDark,
                            onValueChange = { next ->
                                onUpdate { it.copy(dimAlpha = next) }
                            },
                        )

                        SurfaceStyleSelector(
                            settings = settings,
                            isDark = isDark,
                            onUpdate = onUpdate,
                        )

                        if (settings.surfaceStyle == ChatMessageSurfaceStyle.TRANSLUCENT_CARD) {
                            ValueSlider(
                                label = stringResource(R.string.chat_bg_card_alpha_label),
                                value = settings.cardAlpha,
                                valueRange = 0.55f..0.96f,
                                display = formatPercent(settings.cardAlpha),
                                isDark = isDark,
                                onValueChange = { next ->
                                    onUpdate { it.copy(cardAlpha = next) }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 实时预览小窗：直接跑真实背景层 + 一上一下两条示例气泡。 */
@Composable
private fun BackgroundPreview(
    settings: ChatBackgroundSettings,
    isDark: Boolean,
) {
    val previewShape = RoundedCornerShape(16.dp)
    val palette = rememberFlatChatPalette()
    val chromeStyle = LocalAppearanceSettings.current.chatChromeStyle
    val cardSurface = resolveChatMessageCardSurface(settings, isDark)
    val cardBorder = resolveChatMessageCardBorder(settings, isDark)
    val fallbackSurface = if (isDark) Color(0xFF26272B) else Color(0xFFFFFFFF)
    val hasCustomBg = settings.type != ChatBackgroundType.NONE
    val previewButtonFill = if (hasCustomBg) {
        val alpha = if (chromeStyle == ChatChromeStyle.LIQUID_GLASS) {
            if (isDark) 0.42f else 0.50f
        } else {
            resolveFlatChromeFillAlpha(settings, isDark)
        }
        palette.surfaceElevated.copy(alpha = alpha)
    } else {
        palette.surfaceElevated
    }
    val previewButtonBorder = resolveFlatChromeBorderBrush(palette, hasCustomBg)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(168.dp)
            .clip(previewShape)
            .border(0.5.dp, if (isDark) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.08f), previewShape),
    ) {
        ChatBackgroundLayer(settings = settings, modifier = Modifier.fillMaxSize())

        // 微缩浮层顶栏示意：直观展示按钮轻透度及标题与壁纸的融合效果
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(16.dp)
                    .clip(CircleShape)
                    .background(previewButtonFill, CircleShape)
                    .border(0.6.dp, previewButtonBorder, CircleShape),
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(9.dp))
                    .then(
                        if (chromeStyle == ChatChromeStyle.LIQUID_GLASS && hasCustomBg) {
                            Modifier
                                .background(previewButtonFill, RoundedCornerShape(9.dp))
                                .border(0.6.dp, previewButtonBorder, RoundedCornerShape(9.dp))
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        } else {
                            Modifier
                        },
                    ),
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 48.dp, height = 5.dp)
                        .clip(CircleShape)
                        .background(palette.textPrimary.copy(alpha = 0.55f)),
                )
            }
            Box(
                modifier = Modifier
                    .size(16.dp)
                    .clip(CircleShape)
                    .background(previewButtonFill, CircleShape)
                    .border(0.6.dp, previewButtonBorder, CircleShape),
            )
        }

        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 34.dp, end = 12.dp),
        ) {
            Text(
                text = stringResource(R.string.chat_bg_preview_user),
                style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
                color = if (isDark) Color(0xFF0D0D0D) else Color(0xFFFFFFFF),
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (isDark) Color(0xFFF2F2F2) else Color(0xFF2B2B31))
                    .padding(horizontal = 9.dp, vertical = 5.dp),
            )
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
        ) {
            val surface = cardSurface ?: if (settings.type == ChatBackgroundType.NONE) {
                fallbackSurface
            } else {
                Color.Transparent
            }
            Column(
                modifier = Modifier
                    .clip(RoundedCornerShape(13.dp))
                    .background(surface)
                    .then(
                        if (cardSurface == null) {
                            Modifier
                        } else {
                            Modifier.border(0.5.dp, cardBorder, RoundedCornerShape(13.dp))
                        },
                    )
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = stringResource(R.string.chat_bg_preview_ai),
                    style = MiuixTheme.textStyles.footnote2.copy(
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = if (isDark) Color(0xFF9A9AA6) else Color(0xFF6E6E80),
                    maxLines = 1,
                )
                Text(
                    text = "Wrap it up, keep it short.",
                    style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
                    color = if (isDark) Color(0xFFF2F2F2) else Color(0xFF1A1A1F),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** 预设横滑选择器：默认纯色胶囊 + 5 套渐变圆形色标。 */
@Composable
private fun PresetSelector(
    settings: ChatBackgroundSettings,
    isDark: Boolean,
    onUpdate: ((ChatBackgroundSettings) -> ChatBackgroundSettings) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NoneChip(
            selected = settings.type == ChatBackgroundType.NONE,
            isDark = isDark,
            onClick = {
                onUpdate { it.copy(type = ChatBackgroundType.NONE) }
            },
        )

        ChatBackgroundPresets.all.forEach { preset ->
            PresetSwatch(
                preset = preset,
                selected = settings.type == ChatBackgroundType.PRESET_GRADIENT && settings.presetId == preset.id,
                isDark = isDark,
                onClick = {
                    onUpdate { current ->
                        val switchingIntoGradient = current.type != ChatBackgroundType.PRESET_GRADIENT
                        current.copy(
                            type = ChatBackgroundType.PRESET_GRADIENT,
                            presetId = preset.id,
                            dimAlpha = if (switchingIntoGradient) 0f else current.dimAlpha,
                            surfaceStyle = if (switchingIntoGradient) {
                                ChatMessageSurfaceStyle.TRANSPARENT
                            } else {
                                current.surfaceStyle
                            },
                        )
                    }
                },
            )
        }
    }
}

@Composable
private fun NoneChip(
    selected: Boolean,
    isDark: Boolean,
    onClick: () -> Unit,
) {
    val shape = CircleShape
    Text(
        text = stringResource(R.string.chat_bg_none),
        style = MiuixTheme.textStyles.footnote2.copy(
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        ),
        color = if (selected) {
            if (isDark) Color(0xFF0D0D0D) else Color(0xFFFFFFFF)
        } else if (isDark) {
            Color(0xFF9A9AA6)
        } else {
            Color(0xFF6E6E80)
        },
        maxLines = 1,
        modifier = Modifier
            .height(34.dp)
            .clip(shape)
            .background(
                if (selected) {
                    if (isDark) Color(0xFFF2F2F2) else Color(0xFF2B2B31)
                } else {
                    if (isDark) Color.White.copy(alpha = 0.06f) else Color.Black.copy(alpha = 0.045f)
                },
            )
            .border(
                width = 0.5.dp,
                color = if (selected) Color.Transparent
                else if (isDark) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.075f),
                shape = shape,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}

@Composable
private fun PresetSwatch(
    preset: ChatBackgroundPreset,
    selected: Boolean,
    isDark: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(presetSwatchBrush(preset, isDark), CircleShape)
            .border(
                width = if (selected) 2.dp else 0.5.dp,
                color = if (selected) {
                    MiuixTheme.colorScheme.primary
                } else if (isDark) {
                    Color.White.copy(alpha = 0.14f)
                } else {
                    Color.Black.copy(alpha = 0.10f)
                },
                shape = CircleShape,
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Canvas(modifier = Modifier.size(14.dp)) {
                val stroke = size.minDimension * 0.22f
                val w = size.width
                val h = size.height
                drawLine(
                    color = Color.White,
                    start = Offset(w * 0.08f, h * 0.52f),
                    end = Offset(w * 0.38f, h * 0.82f),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = Color.White,
                    start = Offset(w * 0.38f, h * 0.82f),
                    end = Offset(w * 0.94f, h * 0.20f),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
            }
        }
    }
}

@Composable
private fun ActionRow(
    title: String,
    highlighted: Boolean,
    onClick: () -> Unit,
) {
    val palette = rememberFlatChatPalette()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (highlighted) MiuixTheme.colorScheme.primary.copy(alpha = 0.08f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MiuixTheme.textStyles.footnote1.copy(
                fontSize = 13.sp,
                fontWeight = if (highlighted) FontWeight.Medium else FontWeight.Normal,
            ),
            color = if (highlighted) MiuixTheme.colorScheme.primary else palette.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

/** 消息材质分段切换：无底板 / 轻透明底板 / 纯色卡片。 */
@Composable
private fun SurfaceStyleSelector(
    settings: ChatBackgroundSettings,
    isDark: Boolean,
    onUpdate: ((ChatBackgroundSettings) -> ChatBackgroundSettings) -> Unit,
) {
    val options = listOf(
        ChatMessageSurfaceStyle.TRANSPARENT to stringResource(R.string.chat_bg_surface_transparent),
        ChatMessageSurfaceStyle.TRANSLUCENT_CARD to stringResource(R.string.chat_bg_surface_translucent),
        ChatMessageSurfaceStyle.SOLID_CARD to stringResource(R.string.chat_bg_surface_solid),
    )
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Text(
            text = stringResource(R.string.chat_bg_surface_style_label),
            style = MiuixTheme.textStyles.footnote2.copy(
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = if (isDark) Color(0xFF9A9AA6) else Color(0xFF6E6E80),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(9.dp))
                .background(if (isDark) Color.White.copy(alpha = 0.05f) else Color.Black.copy(alpha = 0.04f))
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            options.forEach { (style, label) ->
                val active = settings.surfaceStyle == style
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(7.dp))
                        .background(
                            if (active) {
                                if (isDark) Color(0xFFF2F2F2) else Color(0xFF2B2B31)
                            } else {
                                Color.Transparent
                            },
                        )
                        .clickable {
                            onUpdate { it.copy(surfaceStyle = style) }
                        }
                        .padding(vertical = 7.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = MiuixTheme.textStyles.footnote2.copy(
                            fontSize = 12.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = if (active) {
                            if (isDark) Color(0xFF0D0D0D) else Color(0xFFFFFFFF)
                        } else if (isDark) {
                            Color(0xFF9A9AA6)
                        } else {
                            Color(0xFF6E6E80)
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** 自绘数值滑块：与 EtaInteractiveUiCard 的 Slider 同源写法，不引入 Material3。 */
@Composable
private fun ValueSlider(
    label: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    display: String,
    isDark: Boolean,
    onValueChange: (Float) -> Unit,
) {
    val span = (valueRange.endInclusive - valueRange.start).takeIf { it.isFinite() && it > 0f } ?: 1f
    val fraction = ((value - valueRange.start) / span).coerceIn(0f, 1f)
    val density = LocalDensity.current
    val trackHeight = with(density) { 5.dp.toPx() }
    val knobRadius = with(density) { 9.dp.toPx() }
    val activeColor = MiuixTheme.colorScheme.primary
    val trackColor = if (isDark) Color.White.copy(alpha = 0.16f) else Color.Black.copy(alpha = 0.10f)
    val knobFill = if (isDark) Color(0xFF1E1F22) else Color(0xFFFFFFFF)

    fun commit(x: Float, width: Float) {
        if (width <= 0f) return
        val next = valueRange.start + (x / width).coerceIn(0f, 1f) * span
        onValueChange(next.coerceIn(valueRange.start, valueRange.endInclusive))
    }

    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MiuixTheme.textStyles.footnote2.copy(
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = if (isDark) Color(0xFF9A9AA6) else Color(0xFF6E6E80),
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = display,
                style = MiuixTheme.textStyles.footnote2.copy(
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = if (isDark) Color(0xFFF2F2F2) else Color(0xFF0D0D0D),
                maxLines = 1,
            )
        }

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(28.dp)
                .pointerInput(valueRange) {
                    detectTapGestures { offset ->
                        commit(offset.x, size.width.toFloat())
                    }
                }
                .pointerInput(valueRange) {
                    detectDragGestures { change, _ ->
                        commit(change.position.x, size.width.toFloat())
                        change.consume()
                    }
                },
        ) {
            val centerY = size.height / 2f
            val usable = (size.width - knobRadius * 2f).coerceAtLeast(1f)
            val startX = knobRadius
            val knobX = startX + usable * fraction
            val top = centerY - trackHeight / 2f

            drawRoundRect(
                color = trackColor,
                topLeft = Offset(startX, top),
                size = Size(usable, trackHeight),
                cornerRadius = CornerRadius(trackHeight / 2f, trackHeight / 2f),
            )
            if (fraction > 0f) {
                drawRoundRect(
                    color = activeColor,
                    topLeft = Offset(startX, top),
                    size = Size(usable * fraction, trackHeight),
                    cornerRadius = CornerRadius(trackHeight / 2f, trackHeight / 2f),
                )
            }
            drawCircle(color = activeColor, radius = knobRadius, center = Offset(knobX, centerY))
            drawCircle(
                color = knobFill,
                radius = knobRadius * 0.52f,
                center = Offset(knobX, centerY),
            )
        }
    }
}

private fun formatDp(value: Float): String {
    val rounded = value.roundToInt()
    return if (abs(value - rounded) < 0.05f) "${rounded}dp" else "${((value * 10f).roundToInt() / 10f)}dp"
}

private fun formatPercent(value: Float): String = "${(value * 100f).roundToInt()}%"
