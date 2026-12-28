package io.github.mangi.eta.agent.inspect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppInspectDumpsysFallbackTest {
    @Test
    fun parsesForegroundPackagePerDisplay() {
        val dumpsys = """
            Display #0 (init=1080x2400):
              mCurrentFocus=Window{1a2b3c4 u0 com.android.launcher/com.android.launcher.Launcher}
            Display #3 (init=1080x2400):
              mCurrentFocus=Window{5d6e7f8 u0 com.coolapk.market/com.coolapk.market.view.main.MainActivity}
        """.trimIndent()

        assertEquals("com.android.launcher", AppInspectDumpsysFallback.parseForegroundPackage(dumpsys, 0))
        assertEquals("com.coolapk.market", AppInspectDumpsysFallback.parseForegroundPackage(dumpsys, 3))
    }

    @Test
    fun parsesTopViewHierarchyAndFiltersGoneAndQuery() {
        val dumpsysTop = """
            ACTIVITY com.coolapk.market/.view.main.MainActivity 9a8b7c6 pid=12345
              View Hierarchy:
                DecorView@123{a1b2c3d V.E...... R....... 0,0-1080,2400}
                  RecyclerView{1122334 VFED..... ........ 0,120-1080,2200 app:id/recycler_view}
                  TextView{5566778 V.ED..C.. ........ 40,200-500,280 app:id/title}
                  View{99aabb0 G.E...... ........ 0,0-0,0 app:id/hidden_stub}
            Looper (main, tid 2):
        """.trimIndent()

        val all = AppInspectDumpsysFallback.parseTopViewHierarchy(dumpsysTop, maxNodes = 50)
        assertTrue(all.getBoolean("ok"))
        assertEquals("dumpsys_fallback", all.getString("backend"))
        assertEquals("com.coolapk.market", all.getString("package_name"))
        assertEquals(3, all.getInt("node_count"))
        assertFalse(all.getBoolean("truncated"))

        val filtered = AppInspectDumpsysFallback.parseTopViewHierarchy(dumpsysTop, maxNodes = 1, query = "recycler")
        assertEquals(1, filtered.getInt("node_count"))
        assertEquals("app:id/recycler_view", filtered.getJSONArray("nodes").getJSONObject(0).getString("id"))
    }
}
