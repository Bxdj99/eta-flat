package io.github.mangi.eta.ui.components.chat

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.webkit.CookieManager
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import io.github.mangi.eta.agent.web.PublicImageSearch
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 聊天图片网络加载器：基于 OkHttp + ImageDecoder 提供防盗链 Referer 映射、
 * 内置浏览器登录态 Cookie 复用、缩略图 fallback 自动降级与磁盘缓存（64 MiB 上限）。
 */
internal object ChatNetworkImageLoader {
    private const val MAX_IMAGE_BYTES = 12L * 1024L * 1024L
    private const val MAX_DISK_CACHE_BYTES = 64L * 1024L * 1024L
    private const val CACHE_DIR_NAME = "chat_net_images"
    private const val BROWSER_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private const val ACCEPT_HEADER = "image/avif,image/webp,image/apng,image/*,*/*;q=0.8"
    private const val ACCEPT_LANGUAGE_HEADER = "zh-CN,zh;q=0.9,en;q=0.8"

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val diskMutex = Mutex()

    fun isHttpUrl(source: String): Boolean =
        source.startsWith("http://", ignoreCase = true) ||
            source.startsWith("https://", ignoreCase = true)

    suspend fun ensureCachedFile(
        context: Context,
        url: String,
        forceRefresh: Boolean = false,
        referer: String? = null,
        fallbackUrl: String? = null,
    ): File? = withContext(Dispatchers.IO) {
        if (!isHttpUrl(url)) return@withContext null
        val cacheDir = File(context.applicationContext.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
        val cacheFile = File(cacheDir, sha256Hex(url))

        if (forceRefresh) {
            cacheFile.delete()
        } else if (cacheFile.isFile && cacheFile.length() > 0L && isDecodableImage(cacheFile)) {
            cacheFile.setLastModified(System.currentTimeMillis())
            return@withContext cacheFile
        } else if (cacheFile.exists()) {
            cacheFile.delete()
        }

        val primary = downloadToFile(url, cacheFile, cacheDir, forceRefresh, referer)
        if (primary != null) return@withContext primary

        val cleanFallback = fallbackUrl?.trim()?.takeIf { it.isNotEmpty() && it != url && isHttpUrl(it) }
            ?: return@withContext null
        val fallbackFile = File(cacheDir, sha256Hex(cleanFallback))
        if (!forceRefresh && fallbackFile.isFile && fallbackFile.length() > 0L && isDecodableImage(fallbackFile)) {
            fallbackFile.setLastModified(System.currentTimeMillis())
            return@withContext fallbackFile
        }
        downloadToFile(cleanFallback, fallbackFile, cacheDir, forceRefresh, referer)
    }

    suspend fun loadBitmap(
        context: Context,
        url: String,
        maxDimensionPx: Int = 1600,
        forceRefresh: Boolean = false,
        referer: String? = null,
        fallbackUrl: String? = null,
    ): ImageBitmap? = withContext(Dispatchers.IO) {
        val file = ensureCachedFile(
            context = context,
            url = url,
            forceRefresh = forceRefresh,
            referer = referer,
            fallbackUrl = fallbackUrl,
        ) ?: return@withContext null
        decodeSampledFile(file, maxDimensionPx)
    }

    private suspend fun downloadToFile(
        url: String,
        targetFile: File,
        cacheDir: File,
        forceRefresh: Boolean,
        explicitReferer: String?,
    ): File? = diskMutex.withLock {
        if (!forceRefresh && targetFile.isFile && targetFile.length() > 0L) {
            return@withLock targetFile
        }
        val tempFile = File(cacheDir, "${targetFile.name}.tmp")
        val inferredReferer = PublicImageSearch.inferReferer(url, explicitReferer)
        val originReferer = url.toHttpUrlOrNull()?.let { httpUrl -> "${httpUrl.scheme}://${httpUrl.host}/" }
        val refererCandidates = buildList {
            explicitReferer?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            inferredReferer?.let(::add)
            add(null)
            originReferer?.let(::add)
        }.distinct()

        var valid = false
        for (candidateReferer in refererCandidates) {
            tempFile.delete()
            val status = executeDownload(
                url = url,
                referer = candidateReferer,
                cookieHeader = resolveCookieHeader(url, candidateReferer),
                tempFile = tempFile,
            )
            if (status in 200..299 && tempFile.isFile && isDecodableImage(tempFile)) {
                valid = true
                break
            }
            if (status !in setOf(401, 403, 406, -1)) {
                break
            }
        }

        if (!valid) {
            tempFile.delete()
            return@withLock null
        }

        if (targetFile.exists()) targetFile.delete()
        if (!tempFile.renameTo(targetFile)) {
            tempFile.delete()
            return@withLock null
        }
        trimDiskCacheLocked(cacheDir)
        targetFile
    }

    private fun resolveCookieHeader(imageUrl: String, referer: String?): String? = runCatching {
        val cm = CookieManager.getInstance()
        val imageCookie = cm.getCookie(imageUrl)?.trim().orEmpty()
        if (imageCookie.isNotEmpty()) return@runCatching imageCookie
        val refCookie = referer?.let { cm.getCookie(it)?.trim() }.orEmpty()
        refCookie.takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun executeDownload(
        url: String,
        referer: String?,
        cookieHeader: String?,
        tempFile: File,
    ): Int = runCatching {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", BROWSER_USER_AGENT)
            .header("Accept", ACCEPT_HEADER)
            .header("Accept-Language", ACCEPT_LANGUAGE_HEADER)
        if (!referer.isNullOrBlank()) {
            builder.header("Referer", referer)
        }
        if (!cookieHeader.isNullOrBlank()) {
            builder.header("Cookie", cookieHeader)
        }
        client.newCall(builder.build()).execute().use { response ->
            val code = response.code
            if (!response.isSuccessful) return@use code
            val body = response.body
            val contentLength = body.contentLength()
            if (contentLength > MAX_IMAGE_BYTES) return@use -1

            var totalBytes = 0L
            val buffer = ByteArray(8192)
            body.byteStream().use { input ->
                FileOutputStream(tempFile).use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        totalBytes += read
                        if (totalBytes > MAX_IMAGE_BYTES) return@use -1
                        output.write(buffer, 0, read)
                    }
                }
            }
            if (totalBytes > 0L) code else -1
        }
    }.getOrDefault(-1)

    internal fun isDecodableImage(file: File): Boolean = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth > 0 && bounds.outHeight > 0) return@runCatching true
        val src = ImageDecoder.createSource(file)
        var ok = false
        ImageDecoder.decodeDrawable(src) { _, info, _ ->
            ok = info.size.width > 0 && info.size.height > 0
        }
        ok
    }.getOrDefault(false)

    private fun trimDiskCacheLocked(cacheDir: File) {
        val files = cacheDir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_DISK_CACHE_BYTES) return
        val sortedByOldest = files.sortedBy { it.lastModified() }
        for (file in sortedByOldest) {
            if (total <= MAX_DISK_CACHE_BYTES * 3 / 4) break
            val size = file.length()
            if (file.delete()) {
                total -= size
            }
        }
    }

    internal fun decodeSampledFile(file: File, maxDimensionPx: Int): ImageBitmap? {
        val limit = maxDimensionPx.coerceAtLeast(256)
        runCatching {
            val source = ImageDecoder.createSource(file)
            return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val w = info.size.width
                val h = info.size.height
                if (w > limit || h > limit) {
                    val scale = minOf(limit.toFloat() / w.coerceAtLeast(1), limit.toFloat() / h.coerceAtLeast(1))
                    decoder.setTargetSize(
                        (w * scale).toInt().coerceAtLeast(1),
                        (h * scale).toInt().coerceAtLeast(1),
                    )
                }
            }.asImageBitmap()
        }
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return null
            var sample = 1
            while ((w / sample) > limit || (h / sample) > limit) {
                sample *= 2
            }
            BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply { inSampleSize = sample },
            )?.asImageBitmap()
        }.getOrNull()
    }

    internal fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) {
            for (byte in digest) {
                val hex = (byte.toInt() and 0xFF).toString(16)
                if (hex.length == 1) append('0')
                append(hex)
            }
        }
    }
}
