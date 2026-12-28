package io.github.mangi.eta.agent.overlay.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.data.model.ChatChromeStyle
import io.github.mangi.eta.ui.app.LocalAppearanceSettings
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Immutable
internal data class AgentOverlaySurfaceStyle(
    val isDark: Boolean,
    val isLiquidGlass: Boolean,
    val capsuleFill: Color,
    val capsuleSheenBrush: Brush?,
    val capsuleBorderBrush: Brush,
    val capsuleBorderWidth: Dp,
    val capsuleShadowElevation: Dp,
    val capsuleShadowColor: Color,
    val controlFill: Color,
    val controlBorderColor: Color,
    val resultCardFill: Color,
    val resultCardBorderBrush: Brush,
    val resultCardShadowElevation: Dp,
    val stageFrameFill: Color,
    val stageFrameBorder: Color,
)

internal fun resolveAgentOverlaySurfaceStyle(
    isDark: Boolean,
    isLiquidGlass: Boolean,
): AgentOverlaySurfaceStyle {
    val capsuleFill = when {
        isDark && isLiquidGlass -> Color(0xC2141720)
        isDark -> Color(0xF2171A21)
        isLiquidGlass -> Color(0xD4FFFFFF)
        else -> Color(0xF7FFFFFF)
    }
    val capsuleSheenBrush = if (isLiquidGlass) {
        Brush.verticalGradient(
            0f to Color.White.copy(alpha = if (isDark) 0.13f else 0.34f),
            0.55f to Color.Transparent,
            1f to Color.Transparent,
        )
    } else {
        null
    }
    val capsuleBorderBrush = if (isLiquidGlass) {
        Brush.verticalGradient(
            0f to Color.White.copy(alpha = if (isDark) 0.34f else 0.88f),
            0.5f to Color.White.copy(alpha = if (isDark) 0.12f else 0.34f),
            1f to if (isDark) Color.White.copy(alpha = 0.05f) else Color.Black.copy(alpha = 0.08f),
        )
    } else {
        Brush.verticalGradient(
            0f to Color.White.copy(alpha = if (isDark) 0.18f else 0.72f),
            1f to if (isDark) Color.White.copy(alpha = 0.06f) else Color.Black.copy(alpha = 0.08f),
        )
    }
    val resultCardFill = when {
        isDark && isLiquidGlass -> Color(0xD814171F)
        isDark -> Color(0xFA171A21)
        isLiquidGlass -> Color(0xE0FAFBFD)
        else -> Color(0xFAFFFFFF)
    }
    return AgentOverlaySurfaceStyle(
        isDark = isDark,
        isLiquidGlass = isLiquidGlass,
        capsuleFill = capsuleFill,
        capsuleSheenBrush = capsuleSheenBrush,
        capsuleBorderBrush = capsuleBorderBrush,
        capsuleBorderWidth = if (isLiquidGlass) 0.85.dp else 0.65.dp,
        capsuleShadowElevation = if (isLiquidGlass) 8.dp else 6.dp,
        capsuleShadowColor = Color.Black.copy(alpha = if (isDark) 0.42f else 0.14f),
        controlFill = when {
            isDark && isLiquidGlass -> Color(0x1EFFFFFF)
            isDark -> Color(0x16FFFFFF)
            isLiquidGlass -> Color(0x1011141A)
            else -> Color(0x0D11141A)
        },
        controlBorderColor = when {
            isDark && isLiquidGlass -> Color(0x26FFFFFF)
            isDark -> Color(0x14FFFFFF)
            isLiquidGlass -> Color(0x20000000)
            else -> Color(0x12000000)
        },
        resultCardFill = resultCardFill,
        resultCardBorderBrush = capsuleBorderBrush,
        resultCardShadowElevation = 12.dp,
        stageFrameFill = if (isDark) Color(0xCC0D1016) else Color(0x1411141A),
        stageFrameBorder = if (isDark) Color(0x28FFFFFF) else Color(0x1A000000),
    )
}

@Composable
internal fun rememberAgentOverlaySurfaceStyle(): AgentOverlaySurfaceStyle {
    val isDark = MiuixTheme.colorScheme.background.luminance() < 0.5f
    val isLiquidGlass = LocalAppearanceSettings.current.chatChromeStyle == ChatChromeStyle.LIQUID_GLASS
    return remember(isDark, isLiquidGlass) {
        resolveAgentOverlaySurfaceStyle(
            isDark = isDark,
            isLiquidGlass = isLiquidGlass,
        )
    }
}
