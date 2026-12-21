package io.github.mangi.eta.data.model

import org.junit.Assert.assertEquals
import org.junit.Test

class InterfaceScaleTest {
    @Test
    fun normalizeInterfaceScaleClampsBoundsAndHandlesNonFiniteValues() {
        assertEquals(MIN_INTERFACE_SCALE, normalizeInterfaceScale(0.50f), 0.001f)
        assertEquals(MIN_INTERFACE_SCALE, normalizeInterfaceScale(0.75f), 0.001f)
        assertEquals(1.0f, normalizeInterfaceScale(1.0f), 0.001f)
        assertEquals(MAX_INTERFACE_SCALE, normalizeInterfaceScale(1.20f), 0.001f)
        assertEquals(MAX_INTERFACE_SCALE, normalizeInterfaceScale(1.50f), 0.001f)
        assertEquals(DEFAULT_INTERFACE_SCALE, normalizeInterfaceScale(Float.NaN), 0.001f)
        assertEquals(DEFAULT_INTERFACE_SCALE, normalizeInterfaceScale(Float.POSITIVE_INFINITY), 0.001f)
    }

    @Test
    fun normalizeInterfaceScaleRoundsToNearestPercentAndNormalizesSettings() {
        assertEquals(0.86f, normalizeInterfaceScale(0.864f), 0.001f)
        assertEquals(0.87f, normalizeInterfaceScale(0.866f), 0.001f)

        val settings = AppearanceSettings(interfaceScale = 1.38f).normalized()
        assertEquals(MAX_INTERFACE_SCALE, settings.interfaceScale, 0.001f)
    }
}
