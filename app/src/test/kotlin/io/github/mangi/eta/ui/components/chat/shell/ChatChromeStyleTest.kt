package io.github.mangi.eta.ui.components.chat.shell

import io.github.mangi.eta.data.model.ChatBackgroundSettings
import io.github.mangi.eta.data.model.ChatBackgroundType
import io.github.mangi.eta.data.model.ChatChromeStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatChromeStyleTest {

    @Test
    fun persistedValueFallbacksToFlatMinimal() {
        assertEquals(ChatChromeStyle.FLAT_MINIMAL, ChatChromeStyle.fromPersistedValue(null))
        assertEquals(ChatChromeStyle.FLAT_MINIMAL, ChatChromeStyle.fromPersistedValue("unknown"))
        assertEquals(ChatChromeStyle.FLAT_MINIMAL, ChatChromeStyle.fromPersistedValue("flat_minimal"))
        assertEquals(ChatChromeStyle.LIQUID_GLASS, ChatChromeStyle.fromPersistedValue("liquid_glass"))
    }

    @Test
    fun withoutBackgroundFillAlphaStaysOpaque() {
        val noneBg = ChatBackgroundSettings(type = ChatBackgroundType.NONE, cardAlpha = 0.60f)
        assertEquals(1f, resolveFlatChromeFillAlpha(noneBg, isDark = false), 0.0001f)
        assertEquals(1f, resolveFlatChromeFillAlpha(noneBg, isDark = true), 0.0001f)
        assertEquals(1f, resolveFlatInputFillAlpha(noneBg, isDark = false), 0.0001f)
        assertEquals(1f, resolveFlatInputFillAlpha(noneBg, isDark = true), 0.0001f)
    }

    @Test
    fun customBackgroundAdaptsFillAlphaWithinBounds() {
        val veryTransparent = ChatBackgroundSettings(
            type = ChatBackgroundType.CUSTOM_IMAGE,
            cardAlpha = 0.20f,
        )
        assertEquals(0.46f, resolveFlatChromeFillAlpha(veryTransparent, isDark = false), 0.0001f)
        assertEquals(0.46f, resolveFlatChromeFillAlpha(veryTransparent, isDark = true), 0.0001f)
        assertEquals(0.62f, resolveFlatInputFillAlpha(veryTransparent, isDark = false), 0.0001f)

        val midBg = ChatBackgroundSettings(
            type = ChatBackgroundType.CUSTOM_IMAGE,
            cardAlpha = 0.82f,
        )
        val lightChromeAlpha = resolveFlatChromeFillAlpha(midBg, isDark = false)
        val lightInputAlpha = resolveFlatInputFillAlpha(midBg, isDark = false)
        assertTrue(lightChromeAlpha in 0.60f..0.70f)
        assertTrue(lightInputAlpha in 0.70f..0.80f)

        val veryOpaque = ChatBackgroundSettings(
            type = ChatBackgroundType.PRESET_GRADIENT,
            cardAlpha = 1.0f,
        )
        assertEquals(0.76f, resolveFlatChromeFillAlpha(veryOpaque, isDark = false), 0.0001f)
        assertEquals(0.72f, resolveFlatChromeFillAlpha(veryOpaque, isDark = true), 0.0001f)
        assertEquals(0.86f, resolveFlatInputFillAlpha(veryOpaque, isDark = false), 0.0001f)
        assertEquals(0.84f, resolveFlatInputFillAlpha(veryOpaque, isDark = true), 0.0001f)
    }
}
