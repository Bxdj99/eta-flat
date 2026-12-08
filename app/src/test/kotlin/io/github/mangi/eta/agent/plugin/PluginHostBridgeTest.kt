package io.github.mangi.eta.agent.plugin.runtime

import com.sun.net.httpserver.HttpServer
import io.github.mangi.eta.agent.plugin.model.PluginAuthField
import io.github.mangi.eta.agent.plugin.model.PluginAuthSpec
import io.github.mangi.eta.agent.plugin.model.PluginAuthType
import io.github.mangi.eta.agent.plugin.model.PluginManifest
import io.github.mangi.eta.agent.plugin.model.PluginPermission
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference

class PluginHostBridgeTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun manifest(perms: Set<PluginPermission>) = PluginManifest(
        schemaVersion = 1,
        id = "com.eta.test.bridge",
        name = "BridgeTest",
        description = "",
        version = "1.0.0",
        author = "Test",
        entry = "main.js",
        permissions = perms,
    )

    @Test
    fun enforcesStorageAndFsPermissionsAndSandboxing() {
        val dir = tempFolder.newFolder("plugin_dir")
        val storage = File(tempFolder.root, "storage.json")

        val noPermBridge = PluginHostBridge(manifest(emptySet()), dir, storage, httpClient = OkHttpClient())
        val denied = JSONObject(noPermBridge.call("storage.set", JSONArray(listOf("k", "v")).toString()))
        assertFalse(denied.getBoolean("ok"))

        val bridge = PluginHostBridge(
            manifest(setOf(PluginPermission.STORAGE, PluginPermission.FS, PluginPermission.TOOLS_REGISTER)),
            dir,
            storage,
            httpClient = OkHttpClient(),
        )
        val setOk = JSONObject(bridge.call("storage.set", JSONArray(listOf("count", 3)).toString()))
        assertTrue(setOk.getBoolean("ok"))
        val getOk = JSONObject(bridge.call("storage.get", JSONArray(listOf("count")).toString()))
        assertEquals(3, getOk.getInt("value"))

        val writeOk = JSONObject(bridge.call("fs.write", JSONArray(listOf("notes/a.txt", "hello")).toString()))
        assertTrue(writeOk.getBoolean("ok"))
        val readOk = JSONObject(bridge.call("fs.read", JSONArray(listOf("notes/a.txt")).toString()))
        assertEquals("hello", readOk.getString("value"))

        val escape = JSONObject(bridge.call("fs.read", JSONArray(listOf("../escape.txt")).toString()))
        assertFalse(escape.getBoolean("ok"))

        val regTool = JSONObject(
            bridge.call(
                "tools.register",
                JSONArray().put(JSONObject().put("name", "my_tool").put("description", "desc")).toString(),
            ),
        )
        assertTrue(regTool.getBoolean("ok"))
        assertEquals(1, bridge.registeredTools().size)
    }

    @Test
    fun separatesPublicAndLocalNetworkPermissions() {
        assertTrue(PluginHostBridge.isLocalOrPrivateHost("127.0.0.1"))
        assertTrue(PluginHostBridge.isLocalOrPrivateHost("localhost"))
        assertTrue(PluginHostBridge.isLocalOrPrivateHost("192.168.1.10"))
        assertTrue(PluginHostBridge.isLocalOrPrivateHost("10.0.0.5"))
        assertFalse(PluginHostBridge.isLocalOrPrivateHost("8.8.8.8"))

        val dir = tempFolder.newFolder("net_dir")
        val storage = File(tempFolder.root, "net_storage.json")
        val publicOnlyBridge = PluginHostBridge(
            manifest(setOf(PluginPermission.NETWORK)),
            dir,
            storage,
            httpClient = OkHttpClient(),
        )
        val localBlocked = JSONObject(
            publicOnlyBridge.call(
                "http.request",
                JSONArray().put(JSONObject().put("url", "http://127.0.0.1:9999/test")).toString(),
            ),
        )
        assertFalse(localBlocked.getBoolean("ok"))
        assertTrue(localBlocked.getString("error").contains("network.local"))
    }

    @Test
    fun authStoreIsolatesCookiesByDomainAndSupportsTokenStorageAndDownload() {
        val cookies = mutableMapOf("https://127.0.0.1/" to "PHPSESSID=secret_cookie_value; foo=bar")
        val tokens = mutableMapOf<String, String>()
        val authStore = PluginAuthStore(
            cookieProvider = object : PluginCookieProvider {
                override fun getCookie(url: String): String? =
                    if (url.contains("127.0.0.1")) cookies["https://127.0.0.1/"] else null

                override fun setCookie(url: String, cookie: String) {
                    if (cookie.contains("Max-Age=0")) {
                        cookies.remove("https://127.0.0.1/")
                    }
                }

                override fun flush() = Unit
            },
            tokenStorage = object : PluginTokenStorage {
                override fun get(storageKey: String): String? = tokens[storageKey]
                override fun put(storageKey: String, value: String) {
                    tokens[storageKey] = value
                }

                override fun remove(storageKey: String) {
                    tokens.remove(storageKey)
                }

                override fun removeByPrefix(prefix: String) {
                    tokens.keys.filter { it.startsWith(prefix) }.toList().forEach(tokens::remove)
                }
            },
        )

        val whitelistedManifest = PluginManifest(
            schemaVersion = 1,
            id = "com.eta.test.auth_web",
            name = "WebAuth",
            description = "",
            version = "1.0.0",
            author = "Test",
            entry = "main.js",
            permissions = setOf(PluginPermission.NETWORK_LOCAL, PluginPermission.FS, PluginPermission.AUTH),
            auth = PluginAuthSpec(
                type = PluginAuthType.WEB_LOGIN,
                loginUrl = "https://127.0.0.1/login",
                cookieDomains = listOf("127.0.0.1"),
                checkCookie = "PHPSESSID",
            ),
        )

        assertTrue(authStore.isConnected(whitelistedManifest))
        assertNull(authStore.cookieHeaderForUrl(whitelistedManifest, "https://evil.example.com/steal"))
        assertEquals("PHPSESSID=secret_cookie_value; foo=bar", authStore.cookieHeaderForUrl(whitelistedManifest, "http://127.0.0.1:8080/api"))

        val observedCookie = AtomicReference<String?>(null)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/check") { exchange ->
            observedCookie.set(exchange.requestHeaders.getFirst("Cookie"))
            val body = """{"hello":"world"}""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/img.png") { exchange ->
            val bytes = ByteArray(128) { 0x5A }
            exchange.responseHeaders.add("Content-Type", "image/png")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val port = server.address.port
            val dir = tempFolder.newFolder("auth_dir")
            val storage = File(tempFolder.root, "auth_storage.json")
            val bridge = PluginHostBridge(
                manifest = whitelistedManifest,
                pluginDir = dir,
                storageFile = storage,
                httpClient = OkHttpClient(),
                authStore = authStore,
            )

            // JS 不得直接读取 web_login 的 Cookie
            val getFieldRes = JSONObject(bridge.call("auth.getField", JSONArray(listOf("PHPSESSID")).toString()))
            assertTrue(getFieldRes.getBoolean("ok"))
            assertTrue(getFieldRes.isNull("value"))

            val reqRes = JSONObject(
                bridge.call(
                    "http.request",
                    JSONArray().put(
                        JSONObject()
                            .put("url", "http://127.0.0.1:$port/check")
                            .put("useAuth", true),
                    ).toString(),
                ),
            )
            assertTrue(reqRes.getBoolean("ok"))
            assertEquals("PHPSESSID=secret_cookie_value; foo=bar", observedCookie.get())

            val dlRes = JSONObject(
                bridge.call(
                    "http.download",
                    JSONArray().put(
                        JSONObject()
                            .put("url", "http://127.0.0.1:$port/img.png")
                            .put("path", "sample.png")
                            .put("useAuth", true),
                    ).toString(),
                ),
            )
            assertTrue(dlRes.getBoolean("ok"))
            val dlVal = dlRes.getJSONObject("value")
            assertTrue(dlVal.getBoolean("ok"))
            assertEquals("downloads/sample.png", dlVal.getString("path"))
            assertEquals(128L, dlVal.getLong("bytes"))
            assertTrue(File(dir, "downloads/sample.png").isFile)

            authStore.disconnect(whitelistedManifest)
            assertFalse(authStore.isConnected(whitelistedManifest))

            // Token 模式读写与清理验证
            val tokenManifest = whitelistedManifest.copy(
                id = "com.eta.test.auth_token",
                auth = PluginAuthSpec(
                    type = PluginAuthType.TOKEN,
                    fields = listOf(PluginAuthField(key = "token", label = "PAT")),
                ),
            )
            assertFalse(authStore.isConnected(tokenManifest))
            authStore.saveTokenFields(tokenManifest.id, mapOf("token" to "ghp_test_123"))
            assertTrue(authStore.isConnected(tokenManifest))
            val tokenBridge = PluginHostBridge(tokenManifest, dir, storage, httpClient = OkHttpClient(), authStore = authStore)
            val tokenFieldRes = JSONObject(tokenBridge.call("auth.getField", JSONArray(listOf("token")).toString()))
            assertEquals("ghp_test_123", tokenFieldRes.getString("value"))
            authStore.disconnect(tokenManifest)
            assertFalse(authStore.isConnected(tokenManifest))
        } finally {
            server.stop(0)
        }
    }
}
