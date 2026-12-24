package io.github.mangi.eta.agent.overlay.ui

import androidx.compose.ui.graphics.Color
import io.github.mangi.eta.agent.voice.ui.resolveEtaVoicePanelColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayChromeStyleTest {
    @Test
    fun voicePanelFlatMinimalPreservesOpaqueSheetAndHighOpacityChips() {
        val accent = Color(0xFF3B82F6)
        val destructive = Color(0xFFEF4444)

        for (dark in listOf(false, true)) {
            val colors = resolveEtaVoicePanelColors(
                dark = dark,
                accent = accent,
                destructive = destructive,
                liquidGlass = false,
            )
            assertFalse(colors.liquidGlass)
            assertEquals("FlatMinimal 回复面板底色必须保持完全不透明", 1f, colors.content.alpha, 0.001f)
            assertTrue("FlatMinimal 建议胶囊应保持高不透明度", colors.chipBackground.alpha >= 0.90f)
        }
    }

    @Test
    fun voicePanelLiquidGlassUsesTranslucentMaterialAndBrighterSpecularRim() {
        val accent = Color(0xFF3B82F6)
        val destructive = Color(0xFFEF4444)

        val flatDark = resolveEtaVoicePanelColors(dark = true, accent = accent, destructive = destructive, liquidGlass = false)
        val glassDark = resolveEtaVoicePanelColors(dark = true, accent = accent, destructive = destructive, liquidGlass = true)
        assertTrue(glassDark.liquidGlass)
        assertTrue(glassDark.content.alpha in 0.78f..0.88f)
        assertTrue(glassDark.chipBackground.alpha < flatDark.chipBackground.alpha)
        assertTrue(glassDark.panelSpecular.alpha > flatDark.panelSpecular.alpha)

        val flatLight = resolveEtaVoicePanelColors(dark = false, accent = accent, destructive = destructive, liquidGlass = false)
        val glassLight = resolveEtaVoicePanelColors(dark = false, accent = accent, destructive = destructive, liquidGlass = true)
        assertTrue(glassLight.liquidGlass)
        assertTrue(glassLight.content.alpha in 0.80f..0.90f)
        assertTrue(glassLight.chipBackground.alpha < flatLight.chipBackground.alpha)
        assertTrue(glassLight.chipStroke.alpha > flatLight.chipStroke.alpha)
    }

    @Test
    fun overlaySurfaceStyleSwitchesGlassSheenAndNeutralShadowsCleanly() {
        for (dark in listOf(false, true)) {
            val flat = resolveAgentOverlaySurfaceStyle(isDark = dark, isLiquidGlass = false)
            val glass = resolveAgentOverlaySurfaceStyle(isDark = dark, isLiquidGlass = true)

            assertFalse(flat.isLiquidGlass)
            assertNull(flat.capsuleSheenBrush)
            assertTrue(flat.capsuleFill.alpha >= 0.92f)
            assertTrue(flat.resultCardFill.alpha >= 0.95f)

            assertTrue(glass.isLiquidGlass)
            assertNotNull(glass.capsuleSheenBrush)
            assertTrue(glass.capsuleFill.alpha in 0.70f..0.86f)
            assertTrue(glass.resultCardFill.alpha in 0.80f..0.90f)

            // 阴影保持中性纯黑，避免原版强调色外溢发脏
            for (style in listOf(flat, glass)) {
                assertEquals(0f, style.capsuleShadowColor.red, 0.001f)
                assertEquals(0f, style.capsuleShadowColor.green, 0.001f)
                assertEquals(0f, style.capsuleShadowColor.blue, 0.001f)
            }
        }
    }
}
