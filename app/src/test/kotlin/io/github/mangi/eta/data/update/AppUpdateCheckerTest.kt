package io.github.mangi.eta.data.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateCheckerTest {

    @Test
    fun newerPatchVersionIsNewer() {
        assertTrue(AppUpdateChecker.isNewer("3.0.7", "3.0.6"))
    }

    @Test
    fun sameVersionIsNotNewer() {
        assertFalse(AppUpdateChecker.isNewer("3.0.6", "3.0.6"))
    }

    @Test
    fun olderVersionIsNotNewer() {
        assertFalse(AppUpdateChecker.isNewer("3.0.5", "3.0.6"))
    }

    @Test
    fun missingSegmentsCountAsZero() {
        assertTrue(AppUpdateChecker.isNewer("3.1", "3.0.9"))
        assertFalse(AppUpdateChecker.isNewer("3.0", "3.0.1"))
    }

    @Test
    fun vPrefixIsIgnored() {
        assertTrue(AppUpdateChecker.isNewer("v3.1.0", "3.0.6"))
        assertFalse(AppUpdateChecker.isNewer("v3.0.6", "3.0.6"))
    }

    @Test
    fun debugSuffixIsIgnored() {
        assertFalse(AppUpdateChecker.isNewer("3.0.6", "3.0.6-debug"))
        assertTrue(AppUpdateChecker.isNewer("3.0.10", "3.0.9-debug"))
    }

    @Test
    fun buildMetadataIsIgnored() {
        assertFalse(AppUpdateChecker.isNewer("3.0.6", "3.0.6+a1b2c3d"))
        assertFalse(AppUpdateChecker.isNewer("3.0.6", "3.0.6-debug+a1b2c3d"))
        assertTrue(AppUpdateChecker.isNewer("3.0.7", "3.0.6+a1b2c3d"))
    }

    @Test
    fun parseReleaseFallsBackToDefaultCloudLinks() {
        val json = """
            {
              "tag_name": "v4.2.0",
              "html_url": "https://github.com/ZhengNan-dev/eta-flat/releases/tag/v4.2.0",
              "body": "新增搜图卡片与连接器中心\n修复若干问题"
            }
        """.trimIndent()
        val parsed = AppUpdateChecker.parseReleaseJson(json)
        assertEquals("4.2.0", parsed.version)
        assertEquals(EtaFlatLinks.DEFAULT_QUARK_URL, parsed.quarkUrl)
        assertEquals(EtaFlatLinks.DEFAULT_BAIDU_URL, parsed.baiduUrl)
        assertEquals(EtaFlatLinks.DEFAULT_BAIDU_PASSCODE, parsed.baiduPasscode)
        assertTrue(parsed.changelog.contains("新增搜图卡片"))
    }

    @Test
    fun parseReleaseExtractsCustomCloudLinksAndPasscodes() {
        val json = """
            {
              "tag_name": "v4.3.0",
              "html_url": "https://github.com/ZhengNan-dev/eta-flat/releases/tag/v4.3.0",
              "body": "更新说明：\n1. 新特性\n夸克网盘：https://pan.quark.cn/s/newquark123 提取码：qk99\n百度网盘：https://pan.baidu.com/s/newbaidu456?pwd=bd88"
            }
        """.trimIndent()
        val parsed = AppUpdateChecker.parseReleaseJson(json)
        assertEquals("https://pan.quark.cn/s/newquark123", parsed.quarkUrl)
        assertEquals("qk99", parsed.quarkPasscode)
        assertEquals("https://pan.baidu.com/s/newbaidu456?pwd=bd88", parsed.baiduUrl)
        assertEquals("bd88", parsed.baiduPasscode)
        assertFalse(parsed.changelog.contains("pan.quark.cn"))
    }

    @Test
    fun parseRedirectLocationExtractsTagAndHandlesUnpublishedRepo() {
        val tagged = AppUpdateChecker.parseRedirectLocation(
            "https://github.com/ZhengNan-dev/eta-flat/releases/tag/v4.3.0",
        )
        assertEquals("4.3.0", tagged?.version)
        assertEquals(EtaFlatLinks.DEFAULT_QUARK_URL, tagged?.quarkUrl)
        assertEquals(EtaFlatLinks.DEFAULT_BAIDU_URL, tagged?.baiduUrl)

        val unpublished = AppUpdateChecker.parseRedirectLocation(
            "https://github.com/ZhengNan-dev/eta-flat/releases",
        )
        assertEquals("0.0.0", unpublished?.version)
        assertFalse(AppUpdateChecker.isNewer(unpublished!!.version, "4.2.0"))

        assertEquals(null, AppUpdateChecker.parseRedirectLocation(null))
        assertEquals(null, AppUpdateChecker.parseRedirectLocation("https://github.com/ZhengNan-dev/eta-flat"))
    }

    @Test
    fun parseUpdateManifestJsonParsesAllFields() {
        val json = """
            {
              "version": "v4.3.0",
              "versionCode": 2026120901,
              "changelog": "1. 新增功能 A\n2. 优化功能 B",
              "quarkUrl": "https://pan.quark.cn/s/customquark",
              "quarkPasscode": "qk12",
              "baiduUrl": "https://pan.baidu.com/s/custombaidu?pwd=bd34",
              "baiduPasscode": "bd34",
              "homepage": "https://github.com/ZhengNan-dev/eta-flat/blob/feat/chat-flat-rich-ui/CHANGELOG.md"
            }
        """.trimIndent()
        val parsed = AppUpdateChecker.parseUpdateManifestJson(json)
        assertEquals("4.3.0", parsed.version)
        assertEquals(2026120901L, parsed.versionCode)
        assertEquals("1. 新增功能 A\n2. 优化功能 B", parsed.changelog)
        assertEquals("https://pan.quark.cn/s/customquark", parsed.quarkUrl)
        assertEquals("qk12", parsed.quarkPasscode)
        assertEquals("https://pan.baidu.com/s/custombaidu?pwd=bd34", parsed.baiduUrl)
        assertEquals("bd34", parsed.baiduPasscode)
        assertEquals(EtaFlatLinks.CHANGELOG_WEB_URL, parsed.url)
    }

    @Test
    fun parseUpdateManifestJsonFallsBackToDefaultsAndExtractsQueryPasscode() {
        val json = """
            {
              "version": "4.2.1",
              "versionCode": 2026120801,
              "baiduUrl": "https://pan.baidu.com/s/customonly?pwd=xy78"
            }
        """.trimIndent()
        val parsed = AppUpdateChecker.parseUpdateManifestJson(json)
        assertEquals("4.2.1", parsed.version)
        assertEquals(2026120801L, parsed.versionCode)
        assertEquals(EtaFlatLinks.DEFAULT_QUARK_URL, parsed.quarkUrl)
        assertEquals(EtaFlatLinks.DEFAULT_QUARK_PASSCODE, parsed.quarkPasscode)
        assertEquals("https://pan.baidu.com/s/customonly?pwd=xy78", parsed.baiduUrl)
        assertEquals("xy78", parsed.baiduPasscode)
        assertEquals(EtaFlatLinks.CHANGELOG_WEB_URL, parsed.url)
    }

    @Test
    fun parseUpdateManifestJsonRejectsInvalidOrEmptyManifest() {
        val invalidResult = runCatching { AppUpdateChecker.parseUpdateManifestJson("not-json") }
        assertTrue(invalidResult.exceptionOrNull() is java.io.IOException)

        val emptyResult = runCatching { AppUpdateChecker.parseUpdateManifestJson("""{"changelog":"only"}""") }
        assertTrue(emptyResult.exceptionOrNull() is java.io.IOException)
    }

    @Test
    fun isNewerReleasePrefersVersionCodeAndFallsBackToVersionName() {
        val sameNameHigherCode = AppLatestRelease(
            version = "4.2.0",
            url = EtaFlatLinks.CHANGELOG_WEB_URL,
            versionCode = 2026120702L,
        )
        assertTrue(AppUpdateChecker.isNewer(sameNameHigherCode, "4.2.0-coexist", 2026120701L))

        val sameCode = AppLatestRelease(
            version = "4.2.1",
            url = EtaFlatLinks.CHANGELOG_WEB_URL,
            versionCode = 2026120701L,
        )
        assertFalse(AppUpdateChecker.isNewer(sameCode, "4.2.0-coexist", 2026120701L))

        val lowerCode = AppLatestRelease(
            version = "4.3.0",
            url = EtaFlatLinks.CHANGELOG_WEB_URL,
            versionCode = 2026120601L,
        )
        assertFalse(AppUpdateChecker.isNewer(lowerCode, "4.2.0-coexist", 2026120701L))

        val noCode = AppLatestRelease(
            version = "4.2.1",
            url = EtaFlatLinks.CHANGELOG_WEB_URL,
            versionCode = 0L,
        )
        assertTrue(AppUpdateChecker.isNewer(noCode, "4.2.0-coexist", 2026120701L))
    }
}
