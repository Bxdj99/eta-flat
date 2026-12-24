package io.github.mangi.eta.data.model

import kotlin.math.roundToInt
import kotlinx.serialization.Serializable

const val MIN_INTERFACE_SCALE = 0.75f
const val MAX_INTERFACE_SCALE = 1.20f
const val DEFAULT_INTERFACE_SCALE = 1.0f

@Serializable
enum class ChatBackgroundType(val persistedValue: String) {
    NONE("none"),
    PRESET_GRADIENT("preset_gradient"),
    CUSTOM_IMAGE("custom_image");

    companion object {
        fun fromPersistedValue(value: String?): ChatBackgroundType =
            entries.firstOrNull { it.persistedValue == value } ?: NONE
    }
}

@Serializable
enum class ChatMessageSurfaceStyle(val persistedValue: String) {
    TRANSPARENT("transparent"),
    SOLID_CARD("solid_card"),
    TRANSLUCENT_CARD("translucent_card");

    companion object {
        fun fromPersistedValue(value: String?): ChatMessageSurfaceStyle =
            entries.firstOrNull { it.persistedValue == value } ?: SOLID_CARD
    }
}

@Serializable
data class ChatBackgroundSettings(
    val type: ChatBackgroundType = ChatBackgroundType.NONE,
    val presetId: String = "mist_blue",
    val customImagePath: String? = null,
    val blurDp: Float = 0f,
    val dimAlpha: Float = 0.16f,
    val surfaceStyle: ChatMessageSurfaceStyle = ChatMessageSurfaceStyle.SOLID_CARD,
    val cardAlpha: Float = 0.92f,
)

@Serializable
enum class ChatChromeStyle(val persistedValue: String) {
    FLAT_MINIMAL("flat_minimal"),
    LIQUID_GLASS("liquid_glass");

    companion object {
        fun fromPersistedValue(value: String?): ChatChromeStyle =
            entries.firstOrNull { it.persistedValue == value } ?: FLAT_MINIMAL
    }
}

@Serializable
enum class StartupConversationMode(val persistedValue: String) {
    LAST_CONVERSATION("last_conversation"),
    NEW_CONVERSATION("new_conversation");

    companion object {
        fun fromPersistedValue(value: String?): StartupConversationMode =
            entries.firstOrNull { it.persistedValue == value } ?: LAST_CONVERSATION
    }
}

@Serializable
enum class EmptyStateSuggestionMode(val persistedValue: String) {
    SMART("smart"),
    CUSTOM("custom"),
    HIDDEN("hidden");

    companion object {
        fun fromPersistedValue(value: String?): EmptyStateSuggestionMode =
            entries.firstOrNull { it.persistedValue == value } ?: SMART
    }
}

@Serializable
data class CustomQuickPrompt(
    val id: String,
    val title: String,
    val prompt: String,
    val sendImmediately: Boolean = false,
)

@Serializable
data class AppearanceSettings(
    val themeMode: AppearanceThemeMode = AppearanceThemeMode.SYSTEM,
    val monetEnabled: Boolean = false,
    val paletteStyle: AppearancePaletteStyle = AppearancePaletteStyle.TONAL_SPOT,
    val accentColor: AppearanceAccentColor = AppearanceAccentColor.SYSTEM,
    val pureBlackEnabled: Boolean = false,
    val progressiveBlurEnabled: Boolean = true,
    val swipeDismissEnabled: Boolean = true,
    val predictiveBackEnabled: Boolean = true,
    val showMessageTimestamp: Boolean = false,
    val enterToSendEnabled: Boolean = false,
    val interfaceScale: Float = DEFAULT_INTERFACE_SCALE,
    val chatChromeStyle: ChatChromeStyle = ChatChromeStyle.FLAT_MINIMAL,
    val chatBackground: ChatBackgroundSettings = ChatBackgroundSettings(),
    val startupConversationMode: StartupConversationMode = StartupConversationMode.LAST_CONVERSATION,
    val emptyStateSuggestionMode: EmptyStateSuggestionMode = EmptyStateSuggestionMode.SMART,
    val hideEmptyStateGreeting: Boolean = false,
    val customQuickPrompts: List<CustomQuickPrompt> = emptyList(),
    val appIconId: String = "default",
    val dailyTokenBudget: Long = 0L,
) {
    fun normalized(): AppearanceSettings = copy(
        interfaceScale = normalizeInterfaceScale(interfaceScale),
        customQuickPrompts = customQuickPrompts
            .filter { it.title.isNotBlank() && it.prompt.isNotBlank() }
            .take(6),
        appIconId = appIconId.ifBlank { "default" },
        dailyTokenBudget = dailyTokenBudget.coerceAtLeast(0L),
    )
}

@Serializable
enum class AppearanceThemeMode(val persistedValue: String) {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark");

    companion object {
        fun fromPersistedValue(value: String?): AppearanceThemeMode =
            entries.firstOrNull { it.persistedValue == value } ?: SYSTEM
    }
}

@Serializable
enum class AppearancePaletteStyle(val persistedValue: String) {
    TONAL_SPOT("tonal_spot"),
    NEUTRAL("neutral"),
    VIBRANT("vibrant"),
    EXPRESSIVE("expressive"),
    RAINBOW("rainbow"),
    FRUIT_SALAD("fruit_salad"),
    MONOCHROME("monochrome"),
    FIDELITY("fidelity"),
    CONTENT("content"),
    CMF("cmf");

    companion object {
        fun fromPersistedValue(value: String?): AppearancePaletteStyle =
            entries.firstOrNull { it.persistedValue == value } ?: TONAL_SPOT
    }
}

@Serializable
enum class AppearanceAccentColor(val persistedValue: String) {
    SYSTEM("system"),
    BLUE("blue"),
    PURPLE("purple"),
    PINK("pink"),
    RED("red"),
    ORANGE("orange"),
    YELLOW("yellow"),
    GREEN("green"),
    TEAL("teal");

    companion object {
        fun fromPersistedValue(value: String?): AppearanceAccentColor =
            entries.firstOrNull { it.persistedValue == value } ?: SYSTEM
    }
}

fun normalizeInterfaceScale(value: Float): Float =
    if (value.isFinite()) {
        val clamped = value.coerceIn(MIN_INTERFACE_SCALE, MAX_INTERFACE_SCALE)
        (clamped * 100f).roundToInt() / 100f
    } else {
        DEFAULT_INTERFACE_SCALE
    }
