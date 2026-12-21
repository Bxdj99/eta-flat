package io.github.mangi.eta.ui.components.chat.shell

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import io.github.mangi.eta.R

/**
 * 聊天背景渐变预设：全部取低饱和、低对比的柔和区间，
 * 目的是让消息卡片始终压得住背景文字，而不是把聊天流变成视觉噪声。
 *
 * 每套预设给两组颜色 —— 浅色主题用更浅的下限，深色主题用更沉的暗端，
 * 由 [brushFor] 按当前主题择一铺成对角线渐变。
 */
internal data class ChatBackgroundPreset(
    val id: String,
    val labelRes: Int,
    val lightColors: List<Color>,
    val darkColors: List<Color>,
)

internal object ChatBackgroundPresets {

    val mistBlue = ChatBackgroundPreset(
        id = "mist_blue",
        labelRes = R.string.chat_bg_preset_mist_blue,
        lightColors = listOf(
            Color(0xFFF4F8FD),
            Color(0xFFE8F0FA),
            Color(0xFFDDE9F6),
        ),
        darkColors = listOf(
            Color(0xFF141821),
            Color(0xFF171D29),
            Color(0xFF1A2230),
        ),
    )

    val twilightViolet = ChatBackgroundPreset(
        id = "twilight_violet",
        labelRes = R.string.chat_bg_preset_twilight_violet,
        lightColors = listOf(
            Color(0xFFF8F5FD),
            Color(0xFFF0EAF9),
            Color(0xFFE6DDF4),
        ),
        darkColors = listOf(
            Color(0xFF17141F),
            Color(0xFF1C1828),
            Color(0xFF221C31),
        ),
    )

    val warmSand = ChatBackgroundPreset(
        id = "warm_sand",
        labelRes = R.string.chat_bg_preset_warm_sand,
        lightColors = listOf(
            Color(0xFFFDF9F2),
            Color(0xFFF8F0E4),
            Color(0xFFF2E6D5),
        ),
        darkColors = listOf(
            Color(0xFF1C1915),
            Color(0xFF221E19),
            Color(0xFF29241D),
        ),
    )

    val celadonFog = ChatBackgroundPreset(
        id = "celadon_fog",
        labelRes = R.string.chat_bg_preset_celadon_fog,
        lightColors = listOf(
            Color(0xFFF3FAF7),
            Color(0xFFE8F4EE),
            Color(0xFFDCEBE3),
        ),
        darkColors = listOf(
            Color(0xFF131A17),
            Color(0xFF17201C),
            Color(0xFF1B2621),
        ),
    )

    val deepNebula = ChatBackgroundPreset(
        id = "deep_nebula",
        labelRes = R.string.chat_bg_preset_deep_nebula,
        lightColors = listOf(
            Color(0xFFF1F3FA),
            Color(0xFFE6E9F5),
            Color(0xFFD8DDF0),
        ),
        darkColors = listOf(
            Color(0xFF0E1018),
            Color(0xFF131622),
            Color(0xFF1A1D2E),
        ),
    )

    /** 展示与查找顺序固定，第一套同时作为 [findPreset] 的兜底。 */
    val all: List<ChatBackgroundPreset> = listOf(
        mistBlue,
        twilightViolet,
        warmSand,
        celadonFog,
        deepNebula,
    )

    /** 找不到（含 null / 空白 / 手改过的脏 id）一律回退第一套，调用侧不必判空。 */
    fun findPreset(id: String): ChatBackgroundPreset =
        all.firstOrNull { it.id == id } ?: all.first()

    /** 对角线线性渐变：Compose 默认 start=Zero / end=Infinite 即为左上到右下的对角铺展。 */
    fun brushFor(preset: ChatBackgroundPreset, isDark: Boolean): Brush {
        val colors = if (isDark) {
            preset.darkColors.ifEmpty { preset.lightColors }
        } else {
            preset.lightColors.ifEmpty { preset.darkColors }
        }
        return when (colors.size) {
            0 -> Brush.linearGradient(colors = listOf(Color.Transparent, Color.Transparent))
            1 -> Brush.linearGradient(colors = listOf(colors.first(), colors.first()))
            else -> Brush.linearGradient(colors = colors)
        }
    }
}
