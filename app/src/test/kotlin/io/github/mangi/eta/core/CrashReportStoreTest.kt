package io.github.mangi.eta.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashReportStoreTest {

    @Test
    fun sanitizeRedactsTokensCookiesAndKeys() {
        val raw = "Failed request Authorization: Bearer abcdef.123456 key=sk-secret123456789 Cookie: PHPSESSID=xyz123"
        val clean = CrashReportStore.sanitizeSensitiveText(raw)
        assertFalse(clean.contains("abcdef.123456"))
        assertFalse(clean.contains("sk-secret123456789"))
        assertFalse(clean.contains("PHPSESSID=xyz123"))
        assertTrue(clean.contains("[REDACTED"))
    }

    @Test
    fun breadcrumbsRespectRingBufferCapacity() {
        repeat(160) { index ->
            CrashReportStore.recordBreadcrumb("W", "event-$index")
        }
        val snapshot = CrashReportStore.snapshotBreadcrumbs()
        assertEquals(150, snapshot.size)
        assertTrue(snapshot.last().contains("event-159"))
        assertFalse(snapshot.first().contains("event-0]"))
    }

    @Test
    fun diagnosticBundlePlacesCrashReportBeforeBreadcrumbs() {
        val bundle = CrashReportStore.formatDiagnosticBundle(
            envHeader = "App: Eta Flat 4.2.0-coexist\n",
            breadcrumbs = listOf("2026-12-08 12:00:00.000 [NAV] route=home"),
            latestCrash = "Exception: java.lang.IllegalStateException: boom",
            latestCrashPath = "/storage/emulated/0/Android/data/io.github.mangi.eta.coexist/files/crash_reports/crash_1.txt",
        )
        val crashIndex = bundle.indexOf("=== Latest Crash Report ===")
        val breadcrumbsIndex = bundle.indexOf("--- Breadcrumbs (1) ---")
        assertTrue(crashIndex in 0 until breadcrumbsIndex)
        assertTrue(bundle.contains("LogPath: /storage/emulated/0/Android/data/"))
    }
}
