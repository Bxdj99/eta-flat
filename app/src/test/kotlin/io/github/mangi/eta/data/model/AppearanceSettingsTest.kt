package io.github.mangi.eta.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppearanceSettingsTest {
    @Test
    fun defaultsPreserveExistingAppearanceBehavior() {
        val settings = AppearanceSettings()

        assertEquals(AppearanceThemeMode.SYSTEM, settings.themeMode)
        assertFalse(settings.monetEnabled)
        assertTrue(settings.progressiveBlurEnabled)
        assertTrue(settings.swipeDismissEnabled)
        assertTrue(settings.predictiveBackEnabled)
    }

    @Test
    fun invalidPersistedEnumsFallBackToStableDefaults() {
        assertEquals(AppearanceThemeMode.SYSTEM, AppearanceThemeMode.fromPersistedValue("unknown"))
        assertEquals(AppearancePaletteStyle.TONAL_SPOT, AppearancePaletteStyle.fromPersistedValue(null))
        assertEquals(AppearancePaletteStyle.CMF, AppearancePaletteStyle.fromPersistedValue("cmf"))
        assertEquals(AppearanceAccentColor.SYSTEM, AppearanceAccentColor.fromPersistedValue(""))
        assertEquals(
            StartupConversationMode.LAST_CONVERSATION,
            StartupConversationMode.fromPersistedValue("unknown"),
        )
        assertEquals(
            StartupConversationMode.NEW_CONVERSATION,
            StartupConversationMode.fromPersistedValue("new_conversation"),
        )
        assertEquals(
            EmptyStateSuggestionMode.SMART,
            EmptyStateSuggestionMode.fromPersistedValue("invalid"),
        )
        assertEquals(
            EmptyStateSuggestionMode.HIDDEN,
            EmptyStateSuggestionMode.fromPersistedValue("hidden"),
        )
    }

    @Test
    fun customQuickPromptsNormalizeToMaxSixValidEntries() {
        val raw = (1..8).map { idx ->
            CustomQuickPrompt(id = "$idx", title = "T$idx", prompt = "P$idx", sendImmediately = idx % 2 == 0)
        } + CustomQuickPrompt(id = "blank", title = " ", prompt = "x")
        val normalized = AppearanceSettings(
            customQuickPrompts = raw,
            appIconId = "",
            dailyTokenBudget = -10L,
        ).normalized()
        assertEquals(6, normalized.customQuickPrompts.size)
        assertEquals("default", normalized.appIconId)
        assertEquals(0L, normalized.dailyTokenBudget)
    }
}
