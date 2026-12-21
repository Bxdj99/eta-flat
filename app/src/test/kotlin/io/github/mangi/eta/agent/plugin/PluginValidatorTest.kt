package io.github.mangi.eta.agent.plugin.runtime

import io.github.mangi.eta.agent.plugin.js.JsEvalResult
import io.github.mangi.eta.agent.plugin.js.JsSyntaxResult
import io.github.mangi.eta.agent.plugin.js.PluginJsEngine
import io.github.mangi.eta.agent.plugin.js.PluginJsSession
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PluginValidatorTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val fakeEngine = object : PluginJsEngine {
        override val isNativeAvailable: Boolean = true
        override fun runSession(memoryLimitBytes: Long, maxStackBytes: Long, block: (PluginJsSession) -> Unit) = Unit
        override fun checkSyntax(code: String, filename: String): JsSyntaxResult =
            if (code.contains("SYNTAX_ERROR")) JsSyntaxResult(false, "Unexpected token")
            else JsSyntaxResult(true)
    }

    @Test
    fun rejectsNodeRequireFetchAndUndeclaredPermissions() {
        val dir = tempFolder.newFolder("bad_plugin")
        File(dir, "manifest.json").writeText(
            """
            {
              "schema_version": 1,
              "id": "com.eta.test.bad",
              "name": "BadPlugin",
              "entry": "main.js",
              "permissions": []
            }
            """.trimIndent(),
        )
        File(dir, "main.js").writeText(
            """
            var fs = require('fs');
            Eta.storage.set('a', 1);
            fetch('https://example.com');
            """.trimIndent(),
        )

        val res = PluginValidator(fakeEngine).validateDirectory(dir)
        assertFalse(res.ok)
        assertTrue(res.errors.any { it.contains("require") })
        assertTrue(res.errors.any { it.contains("fetch") })
        assertTrue(res.errors.any { it.contains("storage") })
    }

    @Test
    fun passesValidPluginWithEtaIncludeAndLocalNetwork() {
        val dir = tempFolder.newFolder("good_plugin")
        File(dir, "lib").mkdirs()
        File(dir, "lib/helper.js").writeText("function helperValue() { return 42; }")
        File(dir, "manifest.json").writeText(
            """
            {
              "schema_version": 1,
              "id": "com.eta.test.good",
              "name": "GoodPlugin",
              "entry": "main.js",
              "permissions": ["storage", "network.local", "tools.register"]
            }
            """.trimIndent(),
        )
        File(dir, "main.js").writeText(
            """
            Eta.include("lib/helper.js");
            Eta.tools.register({
              name: "ping_local",
              description: "Ping local service"
            }, function() {
              var res = Eta.http.get("http://127.0.0.1:8080/health");
              Eta.storage.set("last", res.status);
              return { value: helperValue(), status: res.status };
            });
            """.trimIndent(),
        )

        val res = PluginValidator(fakeEngine).validateDirectory(dir)
        assertTrue("Expected ok=true but got errors: ${res.errors}", res.ok)
    }

    @Test
    fun rejectsAuthAndDownloadWithoutRequiredPermissions() {
        val dir = tempFolder.newFolder("missing_auth_fs")
        File(dir, "manifest.json").writeText(
            """
            {
              "schema_version": 1,
              "id": "com.eta.test.auth_missing",
              "name": "MissingAuthAndFs",
              "entry": "main.js",
              "permissions": ["network"],
              "auth": {
                "type": "web_login",
                "login_url": "https://example.com/login",
                "cookie_domains": ["example.com"]
              }
            }
            """.trimIndent(),
        )
        File(dir, "main.js").writeText(
            """
            if (Eta.auth.isConnected()) {
              Eta.http.download({ url: "https://example.com/a.png", useAuth: true });
            }
            """.trimIndent(),
        )

        val res = PluginValidator(fakeEngine).validateDirectory(dir)
        assertFalse(res.ok)
        assertTrue(res.errors.any { it.contains("auth") })
        assertTrue(res.errors.any { it.contains("fs") })
    }
}
