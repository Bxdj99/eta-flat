package io.github.mangi.eta.agent.plugin.runtime

import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.agent.plugin.js.QuickJsNativeBridge
import io.github.mangi.eta.agent.plugin.model.PluginAuthType
import io.github.mangi.eta.agent.plugin.model.PluginManifest
import io.github.mangi.eta.agent.plugin.model.PluginManifestParser
import io.github.mangi.eta.agent.plugin.model.PluginPermission
import io.github.mangi.eta.agent.plugin.model.PluginToolDeclaration
import io.github.mangi.eta.core.AgentLogger
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * QuickJS 沙箱宿主桥接实现：负责权限门控、存储上限、私有目录隔离与同步网络请求。
 */
internal class PluginHostBridge(
    private val manifest: PluginManifest,
    private val pluginDir: File,
    private val storageFile: File,
    private val logger: AgentLogger? = null,
    private val httpClient: OkHttpClient = AgentHttpClient.client,
    private val onUiRender: (JSONObject) -> Unit = {},
    private val onIncludeEval: ((code: String, filename: String) -> Unit)? = null,
    private val authStore: PluginAuthStore? = null,
) : QuickJsNativeBridge.HostBridge {

    companion object {
        const val MAX_STORAGE_BYTES = 256 * 1024
        const val MAX_FS_FILE_BYTES = 512 * 1024
        const val MAX_HTTP_RESPONSE_BYTES = 2 * 1024 * 1024
        const val MAX_HTTP_DOWNLOAD_BYTES = 15 * 1024 * 1024
        const val MAX_INCLUDE_DEPTH = 8
        const val MAX_REGISTERED_TOOLS = 16
        private val TOOL_NAME_REGEX = Regex("^[a-z][a-z0-9_]{1,47}$")
        private const val DEFAULT_BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val DEFAULT_DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        fun isLocalOrPrivateHost(host: String): Boolean {
            val lower = host.trim().lowercase().trim('[', ']')
            if (lower == "localhost" || lower.endsWith(".localhost") || lower.endsWith(".local")) {
                return true
            }
            if (lower == "0.0.0.0" || lower == "::1" || lower == "127.0.0.1") {
                return true
            }
            val parsedLiteral = parseIpv4Literal(lower)
            if (parsedLiteral != null) {
                return isPrivateIpv4Bytes(parsedLiteral)
            }
            val resolved = runCatching { InetAddress.getAllByName(lower) }.getOrNull().orEmpty()
            return resolved.any { addr ->
                addr.isAnyLocalAddress ||
                    addr.isLoopbackAddress ||
                    addr.isLinkLocalAddress ||
                    addr.isSiteLocalAddress
            }
        }

        private fun parseIpv4Literal(host: String): ByteArray? {
            val parts = host.split('.')
            if (parts.size != 4) return null
            val bytes = ByteArray(4)
            for (i in 0..3) {
                val n = parts[i].toIntOrNull() ?: return null
                if (n !in 0..255) return null
                bytes[i] = n.toByte()
            }
            return bytes
        }

        private fun isPrivateIpv4Bytes(b: ByteArray): Boolean {
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            return b0 == 127 ||
                b0 == 10 ||
                b0 == 0 ||
                (b0 == 172 && b1 in 16..31) ||
                (b0 == 192 && b1 == 168) ||
                (b0 == 169 && b1 == 254)
        }
    }

    private val registeredTools = linkedMapOf<String, PluginToolDeclaration>()
    private val includeStack = mutableListOf<String>()
    private val includeSeen = mutableSetOf<String>()
    private val storageLock = Any()

    fun registeredTools(): List<PluginToolDeclaration> = registeredTools.values.toList()

    override fun call(method: String, argsJson: String): String {
        return try {
            val args = runCatching { JSONArray(argsJson) }.getOrElse { JSONArray() }
            val result: Any? = when (method) {
                "log" -> {
                    val msg = args.optString(0, "").take(200)
                    logger?.info("Plugin[${manifest.id}] log len=${msg.length}")
                    null
                }
                "permission.has" -> {
                    val perm = PluginPermission.fromKey(args.optString(0, ""))
                    perm != null && perm in manifest.permissions
                }
                "include" -> handleInclude(args.optString(0, ""))
                "storage.get" -> {
                    requirePermission(PluginPermission.STORAGE)
                    handleStorageGet(args.optString(0, ""))
                }
                "storage.set" -> {
                    requirePermission(PluginPermission.STORAGE)
                    handleStorageSet(args.optString(0, ""), args.opt(1))
                    true
                }
                "storage.remove" -> {
                    requirePermission(PluginPermission.STORAGE)
                    handleStorageRemove(args.optString(0, ""))
                    true
                }
                "fs.read" -> {
                    requirePermission(PluginPermission.FS)
                    handleFsRead(args.optString(0, ""))
                }
                "fs.write" -> {
                    requirePermission(PluginPermission.FS)
                    handleFsWrite(args.optString(0, ""), args.optString(1, ""))
                }
                "fs.exists" -> {
                    requirePermission(PluginPermission.FS)
                    resolveSafePluginFile(args.optString(0, "")).exists()
                }
                "fs.list" -> {
                    requirePermission(PluginPermission.FS)
                    handleFsList(args.optString(0, ""))
                }
                "fs.remove" -> {
                    requirePermission(PluginPermission.FS)
                    handleFsRemove(args.optString(0, ""))
                }
                "fs.mkdir" -> {
                    requirePermission(PluginPermission.FS)
                    handleFsMkdir(args.optString(0, ""))
                }
                "http.request" -> handleHttpRequest(args.optJSONObject(0) ?: JSONObject())
                "http.download" -> handleHttpDownload(args.optJSONObject(0) ?: JSONObject())
                "auth.isConnected" -> {
                    requirePermission(PluginPermission.AUTH)
                    authStore?.isConnected(manifest) == true
                }
                "auth.getField" -> handleAuthGetField(args.optString(0, ""))
                "tools.register" -> {
                    requirePermission(PluginPermission.TOOLS_REGISTER)
                    handleToolRegister(args.optJSONObject(0) ?: JSONObject())
                }
                "ui.render" -> {
                    val tree = args.optJSONObject(0)
                        ?: throw IllegalArgumentException("Eta.ui.render 参数必须是对象")
                    onUiRender(tree)
                    true
                }
                else -> throw IllegalArgumentException("不支持的宿主接口: $method")
            }
            JSONObject().put("ok", true).put("value", result ?: JSONObject.NULL).toString()
        } catch (t: Throwable) {
            JSONObject()
                .put("ok", false)
                .put("error", t.message ?: t::class.java.simpleName)
                .toString()
        }
    }

    private fun requirePermission(permission: PluginPermission) {
        if (permission !in manifest.permissions) {
            throw SecurityException("插件未在 manifest 的 permissions 中声明 ${permission.key}")
        }
    }

    private fun handleInclude(relPath: String): Boolean {
        val clean = relPath.trim()
        if (!PluginManifestParser.isSafeRelativePath(clean) || !clean.endsWith(".js", ignoreCase = true)) {
            throw IllegalArgumentException("include 仅允许插件目录内相对 .js 路径: $clean")
        }
        val target = resolveSafePluginFile(clean)
        if (!target.isFile) {
            throw IllegalArgumentException("include 文件不存在: $clean")
        }
        val canonical = target.canonicalPath
        if (canonical in includeStack) {
            throw IllegalStateException("检测到循环 include: $clean")
        }
        if (includeStack.size >= MAX_INCLUDE_DEPTH) {
            throw IllegalStateException("include 嵌套深度超过上限 $MAX_INCLUDE_DEPTH")
        }
        if (!includeSeen.add(canonical)) {
            return false
        }
        val bytes = target.readBytes()
        if (bytes.size > MAX_FS_FILE_BYTES) {
            throw IllegalArgumentException("include 文件超过 512 KiB 限制")
        }
        val code = bytes.toString(Charsets.UTF_8)
        includeStack += canonical
        try {
            onIncludeEval?.invoke(code, clean)
                ?: throw IllegalStateException("当前执行上下文不支持 include")
        } finally {
            includeStack.removeAt(includeStack.lastIndex)
        }
        return true
    }

    private fun readStorageMap(): JSONObject {
        if (!storageFile.isFile) return JSONObject()
        val text = runCatching { storageFile.readText(Charsets.UTF_8) }.getOrDefault("")
        return runCatching { JSONObject(text) }.getOrElse { JSONObject() }
    }

    private fun writeStorageMap(obj: JSONObject) {
        val raw = obj.toString()
        val bytes = raw.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_STORAGE_BYTES) {
            throw IllegalStateException("插件存储超过 256 KB 上限")
        }
        storageFile.parentFile?.mkdirs()
        val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(storageFile)) {
            storageFile.writeBytes(bytes)
            tmp.delete()
        }
    }

    private fun handleStorageGet(key: String): Any? {
        if (key.isEmpty()) return null
        return synchronized(storageLock) {
            val map = readStorageMap()
            if (!map.has(key)) null else map.opt(key)
        }
    }

    private fun handleStorageSet(key: String, value: Any?) {
        if (key.isEmpty() || key.length > 128) {
            throw IllegalArgumentException("storage key 长度须在 1..128 之间")
        }
        synchronized(storageLock) {
            val map = readStorageMap()
            map.put(key, value ?: JSONObject.NULL)
            writeStorageMap(map)
        }
    }

    private fun handleStorageRemove(key: String) {
        if (key.isEmpty()) return
        synchronized(storageLock) {
            val map = readStorageMap()
            if (map.has(key)) {
                map.remove(key)
                writeStorageMap(map)
            }
        }
    }

    private fun resolveSafePluginFile(relPath: String, allowRoot: Boolean = false): File {
        val trimmed = relPath.trim()
        if (trimmed.isEmpty() && allowRoot) {
            return pluginDir.canonicalFile
        }
        if (!PluginManifestParser.isSafeRelativePath(trimmed)) {
            throw SecurityException("非法路径（禁止绝对路径与 ..）：$relPath")
        }
        val rootCanonical = pluginDir.canonicalFile
        val target = File(rootCanonical, trimmed).canonicalFile
        val rootPrefix = rootCanonical.path.let { if (it.endsWith(File.separator)) it else it + File.separator }
        if (target.path != rootCanonical.path && !target.path.startsWith(rootPrefix)) {
            throw SecurityException("路径越出插件目录：$relPath")
        }
        return target
    }

    private fun handleFsRead(relPath: String): String? {
        val file = resolveSafePluginFile(relPath)
        if (!file.isFile) return null
        if (file.length() > MAX_FS_FILE_BYTES) {
            throw IllegalStateException("文件超过 512 KiB 读取上限")
        }
        return file.readText(Charsets.UTF_8)
    }

    private fun handleFsWrite(relPath: String, text: String): Boolean {
        val file = resolveSafePluginFile(relPath)
        val name = file.name
        if (name == "manifest.json" && file.parentFile?.canonicalFile == pluginDir.canonicalFile) {
            throw SecurityException("禁止插件运行时篡改自身 manifest.json")
        }
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_FS_FILE_BYTES) {
            throw IllegalStateException("写入内容超过 512 KiB 上限")
        }
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
        return true
    }

    private fun handleFsList(relPath: String): JSONArray {
        val dir = resolveSafePluginFile(relPath, allowRoot = true)
        if (!dir.isDirectory) return JSONArray()
        val arr = JSONArray()
        dir.listFiles()?.sortedBy { it.name }?.take(200)?.forEach { entry ->
            arr.put(if (entry.isDirectory) "${entry.name}/" else entry.name)
        }
        return arr
    }

    private fun handleFsRemove(relPath: String): Boolean {
        val file = resolveSafePluginFile(relPath)
        if (file.canonicalFile == pluginDir.canonicalFile) {
            throw SecurityException("禁止删除插件根目录")
        }
        if (file.name == "manifest.json" && file.parentFile?.canonicalFile == pluginDir.canonicalFile) {
            throw SecurityException("禁止删除 manifest.json")
        }
        return if (file.isDirectory) file.deleteRecursively() else file.delete()
    }

    private fun handleFsMkdir(relPath: String): Boolean {
        val dir = resolveSafePluginFile(relPath)
        return dir.exists() && dir.isDirectory || dir.mkdirs()
    }

    private fun handleAuthGetField(key: String): String? {
        requirePermission(PluginPermission.AUTH)
        if (manifest.auth?.type != PluginAuthType.TOKEN) {
            return null
        }
        return authStore?.getTokenField(manifest.id, key)
    }

    private fun prepareHttpCall(
        options: JSONObject,
        methodOverride: String? = null,
    ): Pair<Request.Builder, Long> {
        val rawUrl = options.optString("url", "").trim()
        val url = rawUrl.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("无效的 HTTP(S) URL")
        validateUrlPermission(url)

        val method = (methodOverride ?: options.optString("method", "GET")).trim().uppercase()
        if (method !in setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD")) {
            throw IllegalArgumentException("不支持的 HTTP 方法: $method")
        }

        val useAuth = options.optBoolean("useAuth", false)
        if (useAuth) {
            requirePermission(PluginPermission.AUTH)
        }

        val timeoutMs = options.optLong("timeoutMs", 10_000L).coerceIn(1_000L, 15_000L)
        val headersObj = options.optJSONObject("headers")
        var contentType = "application/json; charset=utf-8"
        var hasUserAgent = false
        val builder = Request.Builder().url(url)
        if (headersObj != null) {
            val keys = headersObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = headersObj.optString(k, "")
                if (k.equals("Content-Type", ignoreCase = true) && v.isNotBlank()) {
                    contentType = v
                }
                if (k.equals("User-Agent", ignoreCase = true) && v.isNotBlank()) {
                    hasUserAgent = true
                }
                if (!k.contains('\r') && !k.contains('\n') && !v.contains('\r') && !v.contains('\n')) {
                    builder.header(k, v)
                }
            }
        }

        if (useAuth && manifest.auth?.type == PluginAuthType.WEB_LOGIN) {
            val cookieHeader = authStore?.cookieHeaderForUrl(manifest, url.toString())
            if (!cookieHeader.isNullOrBlank()) {
                builder.header("Cookie", cookieHeader)
            }
            if (!hasUserAgent) {
                val ua = if (manifest.auth.desktopMode) DEFAULT_DESKTOP_USER_AGENT else DEFAULT_BROWSER_USER_AGENT
                builder.header("User-Agent", ua)
            }
        }

        val rawBody = options.opt("body")
        val bodyBytes = when (rawBody) {
            null, JSONObject.NULL -> null
            is JSONObject, is JSONArray -> rawBody.toString()
            else -> rawBody.toString()
        }
        val requestBody = when {
            method == "GET" || method == "HEAD" -> null
            bodyBytes != null -> bodyBytes.toRequestBody(contentType.toMediaTypeOrNull())
            else -> ByteArray(0).toRequestBody(null)
        }
        builder.method(method, requestBody)
        return builder to timeoutMs
    }

    private fun validateUrlPermission(url: HttpUrl) {
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw SecurityException("URL 禁止携带内嵌账号凭据")
        }
        if (isLocalOrPrivateHost(url.host)) {
            requirePermission(PluginPermission.NETWORK_LOCAL)
        } else {
            requirePermission(PluginPermission.NETWORK)
        }
    }

    private fun buildScopedClient(timeoutMs: Long): OkHttpClient =
        httpClient.newBuilder()
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .connectTimeout(minOf(timeoutMs, 10_000L), TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

    private fun handleHttpRequest(options: JSONObject): JSONObject {
        val (builder, timeoutMs) = prepareHttpCall(options)
        val scopedClient = buildScopedClient(timeoutMs)

        scopedClient.newCall(builder.build()).execute().use { resp ->
            val source = resp.body.source()
            source.request((MAX_HTTP_RESPONSE_BYTES + 1).toLong())
            val buf = source.buffer
            if (buf.size > MAX_HTTP_RESPONSE_BYTES) {
                throw IllegalStateException("HTTP 响应超过 2 MiB 上限")
            }
            val bodyText = buf.readUtf8()
            val respHeaders = JSONObject()
            for (i in 0 until resp.headers.size) {
                respHeaders.put(resp.headers.name(i).lowercase(), resp.headers.value(i))
            }
            return JSONObject()
                .put("ok", resp.isSuccessful)
                .put("status", resp.code)
                .put("headers", respHeaders)
                .put("body", bodyText)
        }
    }

    private fun handleHttpDownload(options: JSONObject): JSONObject {
        requirePermission(PluginPermission.FS)
        val (builder, timeoutMs) = prepareHttpCall(options, methodOverride = "GET")
        val useAuth = options.optBoolean("useAuth", false)
        val rawPath = options.optString("path", "").trim()
        val relPath = normalizeDownloadRelPath(rawPath, options.optString("url", ""))
        val targetFile = resolveSafePluginFile(relPath)
        val tmpFile = File(targetFile.parentFile ?: pluginDir, ".${targetFile.name}.${System.nanoTime()}.part")
        val scopedClient = buildScopedClient(maxOf(timeoutMs, 15_000L))

        var currentRequest = builder.build()
        var redirectsLeft = 3
        while (true) {
            scopedClient.newCall(currentRequest).execute().use { resp ->
                if (resp.code in 300..399) {
                    val location = resp.header("Location")?.trim()
                    val nextUrl = if (!location.isNullOrEmpty()) currentRequest.url.resolve(location) else null
                    if (nextUrl != null && redirectsLeft > 0) {
                        redirectsLeft -= 1
                        validateUrlPermission(nextUrl)
                        val nextBuilder = currentRequest.newBuilder().url(nextUrl).removeHeader("Cookie")
                        if (useAuth && manifest.auth?.type == PluginAuthType.WEB_LOGIN) {
                            authStore?.cookieHeaderForUrl(manifest, nextUrl.toString())?.let { ck ->
                                nextBuilder.header("Cookie", ck)
                            }
                        }
                        currentRequest = nextBuilder.build()
                        return@use
                    }
                }

                val contentType = resp.header("Content-Type").orEmpty()
                if (!resp.isSuccessful) {
                    return JSONObject()
                        .put("ok", false)
                        .put("status", resp.code)
                        .put("path", JSONObject.NULL)
                        .put("absolutePath", JSONObject.NULL)
                        .put("bytes", 0L)
                        .put("contentType", contentType)
                }

                val contentLength = resp.body.contentLength()
                if (contentLength > MAX_HTTP_DOWNLOAD_BYTES) {
                    throw IllegalStateException("下载文件超过 15 MiB 上限")
                }

                targetFile.parentFile?.mkdirs()
                var totalBytes = 0L
                try {
                    resp.body.byteStream().use { input ->
                        tmpFile.outputStream().use { output ->
                            val buffer = ByteArray(8192)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                totalBytes += read
                                if (totalBytes > MAX_HTTP_DOWNLOAD_BYTES) {
                                    throw IllegalStateException("下载文件超过 15 MiB 上限")
                                }
                                output.write(buffer, 0, read)
                            }
                        }
                    }
                    if (targetFile.exists()) targetFile.delete()
                    if (!tmpFile.renameTo(targetFile)) {
                        tmpFile.copyTo(targetFile, overwrite = true)
                        tmpFile.delete()
                    }
                } catch (t: Throwable) {
                    tmpFile.delete()
                    throw t
                }

                return JSONObject()
                    .put("ok", true)
                    .put("status", resp.code)
                    .put("path", relPath)
                    .put("absolutePath", targetFile.absolutePath)
                    .put("bytes", totalBytes)
                    .put("contentType", contentType)
            }
        }
    }

    private fun normalizeDownloadRelPath(rawPath: String, rawUrl: String): String {
        val candidate = if (rawPath.isNotEmpty()) {
            val clean = rawPath.replace('\\', '/').trimStart('/')
            if (clean == "downloads" || clean.endsWith("/")) {
                val baseName = rawUrl.toHttpUrlOrNull()?.pathSegments?.lastOrNull()?.takeIf { it.isNotBlank() }
                    ?: "file_${System.currentTimeMillis()}"
                val safeBase = baseName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(64)
                "${clean.trimEnd('/')}/$safeBase"
            } else if (clean.startsWith("downloads/")) {
                clean
            } else {
                "downloads/$clean"
            }
        } else {
            val ext = rawUrl.toHttpUrlOrNull()?.pathSegments?.lastOrNull()
                ?.substringAfterLast('.', "")
                ?.lowercase()
                ?.takeIf { it.length in 2..5 && it.all(Char::isLetterOrDigit) }
                ?: "bin"
            "downloads/dl_${System.currentTimeMillis()}.$ext"
        }
        return candidate
    }

    private fun handleToolRegister(spec: JSONObject): Boolean {
        val toolName = spec.optString("name", "").trim()
        if (!TOOL_NAME_REGEX.matches(toolName)) {
            throw IllegalArgumentException("插件工具名非法（须为 2..48 位小写字母数字下划线）: $toolName")
        }
        if (registeredTools.size >= MAX_REGISTERED_TOOLS && !registeredTools.containsKey(toolName)) {
            throw IllegalStateException("单插件注册工具数量超过上限 $MAX_REGISTERED_TOOLS")
        }
        val desc = spec.optString("description", "").trim().take(400)
            .ifEmpty { "插件 ${manifest.name} 提供的工具 $toolName" }
        val params = spec.optJSONObject("parameters")
            ?: JSONObject().put("type", "object").put("properties", JSONObject())
        registeredTools[toolName] = PluginToolDeclaration(
            name = toolName,
            description = desc,
            parametersJson = params.toString(),
        )
        return true
    }
}
