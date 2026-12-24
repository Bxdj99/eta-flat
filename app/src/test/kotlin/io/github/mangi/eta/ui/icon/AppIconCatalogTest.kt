package io.github.mangi.eta.ui.icon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppIconCatalogTest {
    @Test
    fun allEightPresetsHaveUniqueIdsAndAliases() {
        assertEquals(8, AppIconCatalog.presets.size)
        assertEquals(8, AppIconCatalog.presets.map { it.id }.toSet().size)
        assertEquals(8, AppIconCatalog.presets.map { it.aliasClassName }.toSet().size)
        assertTrue(AppIconCatalog.presets.all { it.aliasClassName.startsWith("io.github.mangi.eta.ui.LauncherIcon") })
        assertEquals("default", AppIconCatalog.findById("unknown").id)
        assertEquals("obsidian", AppIconCatalog.findById("obsidian").id)
    }
}
