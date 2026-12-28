package io.github.mangi.eta.agent.plugin.connector

import io.github.mangi.eta.agent.plugin.js.JsSyntaxResult
import io.github.mangi.eta.agent.plugin.js.PluginJsEngine
import io.github.mangi.eta.agent.plugin.js.PluginJsSession
import io.github.mangi.eta.agent.plugin.model.PluginAuthType
import io.github.mangi.eta.agent.plugin.model.PluginPermission
import io.github.mangi.eta.agent.plugin.runtime.PluginValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ConnectorTemplatesTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val staticJsEngine = object : PluginJsEngine {
        override val isNativeAvailable: Boolean = false
        override fun runSession(memoryLimitBytes: Long, maxStackBytes: Long, block: (PluginJsSession) -> Unit) = Unit
        override fun checkSyntax(code: String, filename: String): JsSyntaxResult = JsSyntaxResult(true)
    }

    @Test
    fun allBuiltinConnectorsPassValidatorAndDeclareAuth() {
        val validator = PluginValidator(staticJsEngine)
        assertEquals(4, BuiltinConnectors.all.size)

        BuiltinConnectors.all.forEach { template ->
            val dir = tempFolder.newFolder(template.id)
            template.files.forEach { (rel, content) ->
                val out = File(dir, rel)
                out.parentFile?.mkdirs()
                out.writeText(content, Charsets.UTF_8)
            }
            val result = validator.validateDirectory(dir)
            assertTrue("${template.id} validation errors: ${result.errors}", result.ok)
            val manifest = result.manifest!!
            assertEquals("connector", manifest.category)
            assertTrue(manifest.builtin)
            assertTrue(PluginPermission.AUTH in manifest.permissions)
            assertTrue(PluginPermission.TOOLS_REGISTER in manifest.permissions)
            assertEquals(template.authType, manifest.auth?.type)
            if (template.id == "com.eta.connector.xiaohongshu") {
                assertEquals("1.1.0", manifest.version)
                assertTrue(manifest.auth?.desktopMode == true)
            }
            if (template.id == "com.eta.connector.bilibili") {
                assertEquals("1.1.0", manifest.version)
                assertTrue(PluginPermission.STORAGE in manifest.permissions)
                assertTrue("bili_user_videos" in template.toolNames)
            }
        }
    }

    @Test
    fun customWebConnectorGeneratorExtractsDomainsAndPassesValidator() {
        val spec = CustomWebConnectorGenerator.generate(
            rawName = "微博社区",
            rawLoginUrl = "passport.weibo.com/signin/login",
            rawDescription = "读取关注微博动态",
            desktopMode = true,
        )
        assertEquals("com.eta.connector.site.passport.weibo.com", spec.pluginId)
        assertEquals("https://passport.weibo.com/signin/login", spec.loginUrl)
        assertEquals(listOf("weibo.com", "passport.weibo.com"), spec.cookieDomains)
        assertTrue(spec.desktopMode)

        val coJpSpec = CustomWebConnectorGenerator.generate(
            rawName = "JP Site",
            rawLoginUrl = "https://accounts.example.co.jp/login",
        )
        assertEquals(listOf("example.co.jp", "accounts.example.co.jp"), coJpSpec.cookieDomains)

        val dir = tempFolder.newFolder("custom_site")
        spec.files.forEach { (rel, content) ->
            File(dir, rel).writeText(content, Charsets.UTF_8)
        }
        val validator = PluginValidator(staticJsEngine)
        val result = validator.validateDirectory(dir)
        assertTrue("Custom connector validation errors: ${result.errors}", result.ok)
        assertEquals("connector", result.manifest?.category)
        assertEquals(PluginAuthType.WEB_LOGIN, result.manifest?.auth?.type)
        assertTrue(result.manifest?.auth?.desktopMode == true)
        assertTrue(PluginPermission.FS in result.manifest!!.permissions)
        assertTrue(PluginPermission.AUTH in result.manifest.permissions)
    }
}
