package io.github.mangi.eta.agent.plugin.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginManifestParserTest {
    @Test
    fun parsesValidManifestWithPermissionsAndPanels() {
        val raw = """
            {
              "schema_version": 1,
              "id": "com.eta.plugin.weather",
              "name": "天气预报",
              "description": "查询天气",
              "version": "1.2.0",
              "author": "Eta",
              "entry": "main.js",
              "permissions": ["storage", "network", "network.local", "tools.register", "unknown_perm"],
              "contributes": {
                "panels": [
                  { "id": "main", "title": "天气面板", "icon": "cloud" }
                ],
                "composer_actions": [
                  { "id": "quick", "label": "查天气", "effect": { "type": "insert", "text": "查一下今天天气" } }
                ]
              }
            }
        """.trimIndent()

        val result = PluginManifestParser.parse(raw)
        assertTrue(result.isSuccess)
        val manifest = result.manifest!!
        assertEquals("com.eta.plugin.weather", manifest.id)
        assertEquals("main.js", manifest.entry)
        assertEquals(
            setOf(
                PluginPermission.STORAGE,
                PluginPermission.NETWORK,
                PluginPermission.NETWORK_LOCAL,
                PluginPermission.TOOLS_REGISTER,
            ),
            manifest.permissions,
        )
        assertEquals(1, manifest.contributes.panels.size)
        assertEquals(1, manifest.contributes.composerActions.size)
        assertEquals("insert", manifest.contributes.composerActions[0].effect?.type)
        assertTrue(result.warnings.any { it.contains("unknown_perm") })
    }

    @Test
    fun rejectsTraversalEntryAndInvalidId() {
        val raw = """
            {
              "schema_version": 1,
              "id": "../bad_id",
              "name": "Bad",
              "entry": "../escape.js"
            }
        """.trimIndent()

        val result = PluginManifestParser.parse(raw)
        assertFalse(result.isSuccess)
        assertTrue(result.errors.size >= 2)
    }

    @Test
    fun ignoresPromptFileWithWarningInsteadOfCrashing() {
        val raw = """
            {
              "schema_version": 1,
              "id": "com.eta.plugin.simple",
              "name": "Simple",
              "prompt_file": "prompt.md",
              "entry": "main.js"
            }
        """.trimIndent()

        val result = PluginManifestParser.parse(raw)
        assertTrue(result.isSuccess)
        assertNotNull(result.manifest)
        assertTrue(result.warnings.any { it.contains("prompt_file") })
    }

    @Test
    fun parsesConnectorAuthWebLoginAndTokenSpecs() {
        val webLoginRaw = """
            {
              "schema_version": 1,
              "id": "com.eta.connector.demo",
              "name": "Demo Site",
              "category": "connector",
              "builtin": true,
              "entry": "main.js",
              "permissions": ["network", "tools.register", "auth"],
              "auth": {
                "type": "web_login",
                "login_url": "https://example.com/login",
                "cookie_domains": [".example.com", "cdn.example.com"],
                "check_cookie": "sid",
                "desktop_mode": true,
                "hint": "请登录"
              }
            }
        """.trimIndent()

        val webRes = PluginManifestParser.parse(webLoginRaw)
        assertTrue("Unexpected errors: ${webRes.errors}", webRes.isSuccess)
        val webManifest = webRes.manifest!!
        assertEquals("connector", webManifest.category)
        assertTrue(webManifest.builtin)
        assertEquals(PluginAuthType.WEB_LOGIN, webManifest.auth?.type)
        assertEquals(listOf("example.com", "cdn.example.com"), webManifest.auth?.cookieDomains)
        assertEquals("sid", webManifest.auth?.checkCookie)
        assertTrue(webManifest.auth?.desktopMode == true)

        val tokenRaw = """
            {
              "schema_version": 1,
              "id": "com.eta.connector.token",
              "name": "Token Site",
              "category": "connector",
              "entry": "main.js",
              "permissions": ["network", "auth"],
              "auth": {
                "type": "token",
                "fields": [
                  { "key": "token", "label": "API Token", "placeholder": "pat_xxx", "secret": true, "required": true }
                ]
              }
            }
        """.trimIndent()
        val tokenRes = PluginManifestParser.parse(tokenRaw)
        assertTrue(tokenRes.isSuccess)
        assertEquals(PluginAuthType.TOKEN, tokenRes.manifest?.auth?.type)
        assertEquals(1, tokenRes.manifest?.auth?.fields?.size)

        val badAuth = PluginManifestParser.parse(
            """
            {
              "schema_version": 1,
              "id": "com.eta.connector.bad",
              "name": "Bad Auth",
              "auth": {
                "type": "web_login",
                "login_url": "javascript:alert(1)",
                "cookie_domains": ["https://bad/domain"]
              }
            }
            """.trimIndent(),
        )
        assertFalse(badAuth.isSuccess)
        assertTrue(badAuth.errors.size >= 2)
    }
}
