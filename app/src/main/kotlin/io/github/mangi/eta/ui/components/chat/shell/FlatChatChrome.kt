package io.github.mangi.eta.ui.components.chat.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.data.model.ChatBackgroundSettings
import io.github.mangi.eta.data.model.ChatBackgroundType
import io.github.mangi.eta.ui.app.LocalAppearanceSettings

internal fun resolveFlatChromeFillAlpha(
    chatBg: ChatBackgroundSettings,
    isDark: Boolean,
): Float {
    if (chatBg.type == ChatBackgroundType.NONE) return 1f
    val factor = if (isDark) 0.72f else 0.78f
    return (chatBg.cardAlpha * factor).coerceIn(0.46f, 0.76f)
}

internal fun resolveFlatInputFillAlpha(
    chatBg: ChatBackgroundSettings,
    isDark: Boolean,
): Float {
    if (chatBg.type == ChatBackgroundType.NONE) return 1f
    val factor = if (isDark) 0.84f else 0.88f
    return (chatBg.cardAlpha * factor).coerceIn(0.62f, 0.86f)
}

internal fun resolveFlatChromeBorderBrush(
    palette: FlatChatPalette,
    hasCustomBg: Boolean,
): Brush {
    if (!hasCustomBg) {
        return Brush.verticalGradient(listOf(palette.borderSubtle, palette.borderSubtle))
    }
    return Brush.verticalGradient(
        0f to Color.White.copy(alpha = if (palette.isDark) 0.24f else 0.78f),
        0.5f to Color.White.copy(alpha = if (palette.isDark) 0.08f else 0.24f),
        1f to if (palette.isDark) Color.White.copy(alpha = 0.04f) else Color.Black.copy(alpha = 0.07f),
    )
}

/**
 * 极简扁平圆形操作钮：无壁纸时纯色底 + 轻柔弥散阴影；启用聊天壁纸且开启自适应时
 * 自动切换为联动壁纸透明度的轻透底色 + 顶部高光渐变描边，去掉“白贴纸”突兀感。
 */
@Composable
internal fun FlatCircleIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    enabled: Boolean = true,
    adaptToChatBackground: Boolean = false,
    contentDescription: String? = null,
    palette: FlatChatPalette = rememberFlatChatPalette(),
    content: @Composable BoxScope.() -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val chatBg = LocalAppearanceSettings.current.chatBackground
    val useAdaptiveSurface = adaptToChatBackground && chatBg.type != ChatBackgroundType.NONE
    val fillColor = if (useAdaptiveSurface) {
        palette.surfaceElevated.copy(alpha = resolveFlatChromeFillAlpha(chatBg, palette.isDark))
    } else {
        palette.surfaceElevated
    }
    val elevation = when {
        useAdaptiveSurface && palette.isDark -> 1.dp
        useAdaptiveSurface -> 1.5.dp
        palette.isDark -> 2.dp
        else -> 4.dp
    }
    val shadowColor = if (useAdaptiveSurface) {
        palette.shadowColor.copy(alpha = palette.shadowColor.alpha * 0.5f)
    } else {
        palette.shadowColor
    }
    val semanticsModifier = if (contentDescription != null) {
        Modifier.semantics { this.contentDescription = contentDescription }
    } else {
        Modifier
    }
    val borderModifier = if (useAdaptiveSurface) {
        Modifier.border(0.75.dp, resolveFlatChromeBorderBrush(palette, hasCustomBg = true), CircleShape)
    } else {
        Modifier.border(0.5.dp, palette.borderSubtle, CircleShape)
    }
    Box(
        modifier = modifier
            .size(size)
            .shadow(
                elevation = elevation,
                shape = CircleShape,
                ambientColor = shadowColor,
                spotColor = shadowColor,
            )
            .clip(CircleShape)
            .background(fillColor, CircleShape)
            .then(borderModifier)
            .then(semanticsModifier)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
        content = content,
    )
}

/**
 * 极简顶栏背景容器：默认无壁纸时为纯色不透明无缝顶栏（无黑线、长截屏零重影），启用自定义背景时透出底层壁纸。
 */
@Composable
internal fun FlatTopBarContainer(
    modifier: Modifier = Modifier,
    palette: FlatChatPalette = rememberFlatChatPalette(),
    content: @Composable BoxScope.() -> Unit,
) {
    val bgType = LocalAppearanceSettings.current.chatBackground.type
    val bgModifier = when (bgType) {
        ChatBackgroundType.NONE -> Modifier.background(palette.pageBackground)
        ChatBackgroundType.PRESET_GRADIENT -> Modifier
        ChatBackgroundType.CUSTOM_IMAGE -> {
            val topTint = if (palette.isDark) Color.Black else Color(0xFFF8F9FC)
            Modifier.background(
                Brush.verticalGradient(
                    0f to topTint.copy(alpha = if (palette.isDark) 0.48f else 0.42f),
                    0.55f to topTint.copy(alpha = if (palette.isDark) 0.20f else 0.16f),
                    1f to Color.Transparent,
                ),
            )
        }
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .then(bgModifier),
        content = content,
    )
}

/**
 * 极简扁平悬浮输入胶囊容器修饰符：大圆角（26dp）+ 轻阴影 + 细描边；
 * 启用自定义背景时自动切换半透自适应材质与高光描边。
 */
internal fun Modifier.flatInputContainer(
    palette: FlatChatPalette,
    borderColor: Color = palette.borderSubtle,
    borderWidth: Dp = 0.75.dp,
    cornerRadius: Dp = 26.dp,
    chatBackground: ChatBackgroundSettings = ChatBackgroundSettings(),
    useHighlightBorder: Boolean = false,
): Modifier {
    val shape = RoundedCornerShape(cornerRadius)
    val hasCustomBg = chatBackground.type != ChatBackgroundType.NONE
    val fillColor = if (hasCustomBg) {
        palette.surfaceElevated.copy(alpha = resolveFlatInputFillAlpha(chatBackground, palette.isDark))
    } else {
        palette.surfaceElevated
    }
    val elevation = when {
        hasCustomBg && palette.isDark -> 1.5.dp
        hasCustomBg -> 2.5.dp
        palette.isDark -> 3.dp
        else -> 6.dp
    }
    val shadowColor = if (hasCustomBg) {
        palette.shadowColor.copy(alpha = palette.shadowColor.alpha * 0.5f)
    } else {
        palette.shadowColor
    }
    val borderModifier = if (hasCustomBg && useHighlightBorder) {
        Modifier.border(borderWidth, resolveFlatChromeBorderBrush(palette, hasCustomBg = true), shape)
    } else {
        Modifier.border(borderWidth, borderColor, shape)
    }
    return this
        .shadow(
            elevation = elevation,
            shape = shape,
            ambientColor = shadowColor,
            spotColor = shadowColor,
        )
        .clip(shape)
        .background(fillColor, shape)
        .then(borderModifier)
}

/**
 * 悬浮回底按钮（极简扁平样式）。
 */
@Composable
internal fun FlatScrollToBottomButton(
    onClick: () -> Unit,
    contentDescription: String,
    modifier: Modifier = Modifier,
    palette: FlatChatPalette = rememberFlatChatPalette(),
    icon: @Composable BoxScope.() -> Unit,
) {
    FlatCircleIconButton(
        onClick = onClick,
        size = 40.dp,
        adaptToChatBackground = true,
        contentDescription = contentDescription,
        palette = palette,
        modifier = modifier,
        content = icon,
    )
}
