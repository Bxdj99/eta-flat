package io.github.mangi.eta.agent.web

import android.webkit.CookieManager
import java.net.URLEncoder
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.jsoup.Jsoup

internal data class ImageSearchItem(
    val title: String,
    val url: String,
    val fallbackUrl: String? = null,
    val sourceSite: String? = null,
    val sourceUrl: String? = null,
    val referer: String? = null,
    val author: String? = null,
    val meta: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val aspectRatio: Float? = null,
)

internal data class ImageSearchPage(
    val provider: String,
    val searchUrl: String,
    val results: List<ImageSearchItem>,
    val limited: Boolean,
)

/**
 * 公共网页图片检索与 Pixiv 登录后优先通道。
 *
 * 默认使用国内直连可用的 Bing 图片公开检索页解析结构化图片元信息；
 * 当用户明确搜索 Pixiv 且本地内置浏览器已登录 Pixiv 时，优先拉取作品与画师热度信息，
 * 失败或未登录时平滑回退到公开网页搜图。
 */
internal object PublicImageSearch {
    const val PROVIDER_BING = "bing_images"
    const val PROVIDER_PIXIV = "pixiv_web"
    private const val BING_ENDPOINT = "https://cn.bing.com/images/search"
    private const val MAX_QUERY_CHARS = 500
    private const val MAX_HTML_CHARS = 1_500_000

    fun search(
        transport: WebHttpTransport,
        query: String,
        maxResults: Int = 6,
        source: String = "web",
        ensureActive: () -> Unit = {},
        cookieProvider: (String) -> String? = ::defaultCookieProvider,
    ): ImageSearchPage {
        val cleanQuery = validateQuery(query)
        val limit = maxResults.coerceIn(1, 10)
        val normalizedSource = source.trim().lowercase(Locale.ROOT)

        if (normalizedSource == "pixiv") {
            val cookie = runCatching { cookieProvider("https://www.pixiv.net/") }.getOrNull().orEmpty()
            if (cookie.contains("PHPSESSID=", ignoreCase = true)) {
                runCatching {
                    searchPixivWithCookie(
                        transport = transport,
                        query = cleanQuery,
                        limit = limit,
                        cookie = cookie,
                        ensureActive = ensureActive,
                    )
                }.getOrNull()?.takeIf { it.results.isNotEmpty() }?.let { return it }
            }
        }

        val effectiveQuery = when {
            normalizedSource == "pixiv" -> "site:pixiv.net $cleanQuery"
            normalizedSource.startsWith("site:") && normalizedSource.length > 5 -> "$normalizedSource $cleanQuery"
            else -> cleanQuery
        }
        return searchBing(
            transport = transport,
            query = effectiveQuery,
            limit = limit,
            ensureActive = ensureActive,
        )
    }

    private fun searchBing(
        transport: WebHttpTransport,
        query: String,
        limit: Int,
        ensureActive: () -> Unit,
    ): ImageSearchPage {
        val url = bingSearchUrl(query)
        val response = transport.request(
            rawUrl = url,
            headers = mapOf(
                "User-Agent" to DESKTOP_UA,
                "Accept-Language" to "zh-CN,zh;q=0.9,en;q=0.8",
            ),
            maxBytes = MAX_HTML_CHARS,
        )
        if (response.status == 429) {
            throw WebRequestException("SEARCH_RATE_LIMITED", "图片搜索站点暂时限制请求，请稍后重试", 429)
        }
        if (response.status !in 200..299) {
            throw WebRequestException("WEB_HTTP_ERROR", "图片搜索请求失败（HTTP ${response.status}）", response.status)
        }
        val html = WebResponseDecoder.decode(response).text
        return parseBingImagesHtml(html, response.finalUrl, limit, ensureActive)
    }

    internal fun bingSearchUrl(query: String): String {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        return "$BING_ENDPOINT?q=$encoded&first=1&FORM=HDRSC2"
    }

    internal fun parseBingImagesHtml(
        html: String,
        finalUrl: String,
        maxResults: Int = 6,
        ensureActive: () -> Unit = {},
    ): ImageSearchPage {
        ensureActive()
        val doc = Jsoup.parse(html.take(MAX_HTML_CHARS), finalUrl)
        val items = mutableListOf<ImageSearchItem>()
        val seenUrls = hashSetOf<String>()

        val anchors = doc.select("a.iusc[m], a[m]")
        for (anchor in anchors) {
            ensureActive()
            if (items.size >= maxResults) break
            val mRaw = anchor.attr("m").ifBlank { anchor.attr("data-m") }.trim()
            if (mRaw.isEmpty()) continue
            val mJson = runCatching { JSONObject(mRaw) }.getOrNull() ?: continue
            val murl = sanitizeHttpUrl(mJson.optString("murl"))
            val turl = sanitizeHttpUrl(mJson.optString("turl"))
            val primaryUrl = murl ?: turl ?: continue
            if (!seenUrls.add(primaryUrl)) continue

            val fallbackUrl = if (murl != null && turl != null && turl != murl) turl else null
            val purl = sanitizeHttpUrl(mJson.optString("purl"))
            val rawTitle = mJson.optString("t").trim().ifBlank {
                anchor.selectFirst("img")?.attr("alt")?.trim().orEmpty()
            }.ifBlank { "Web Image" }.take(180)

            val madJson = anchor.attr("mad").takeIf { it.isNotBlank() }
                ?.let { runCatching { JSONObject(it) }.getOrNull() }
            val width = madJson?.optInt("w", 0)?.takeIf { it > 0 }
                ?: anchor.selectFirst("img")?.attr("width")?.toIntOrNull()?.takeIf { it > 0 }
            val height = madJson?.optInt("h", 0)?.takeIf { it > 0 }
                ?: anchor.selectFirst("img")?.attr("height")?.toIntOrNull()?.takeIf { it > 0 }
            val ratio = if (width != null && height != null) {
                (width.toFloat() / height.toFloat()).coerceIn(0.35f, 3.0f)
            } else {
                null
            }
            val sourceHost = (purl ?: primaryUrl).toHttpUrlOrNull()?.host?.removePrefix("www.")
            val referer = inferReferer(primaryUrl, purl)

            items += ImageSearchItem(
                title = rawTitle,
                url = primaryUrl,
                fallbackUrl = fallbackUrl,
                sourceSite = sourceHost,
                sourceUrl = purl,
                referer = referer,
                meta = sourceHost,
                width = width,
                height = height,
                aspectRatio = ratio,
            )
        }

        // 兜底：部分精简页面只输出带 src 的缩略图 img.mimg
        if (items.isEmpty()) {
            for (img in doc.select("img.mimg[src], img.mimg[data-src]")) {
                ensureActive()
                if (items.size >= maxResults) break
                val src = sanitizeHttpUrl(img.attr("data-src").ifBlank { img.attr("src") }) ?: continue
                if (!seenUrls.add(src)) continue
                val alt = img.attr("alt").trim().ifBlank { "Web Image" }.take(180)
                val host = src.toHttpUrlOrNull()?.host?.removePrefix("www.")
                items += ImageSearchItem(
                    title = alt,
                    url = src,
                    sourceSite = host,
                    referer = inferReferer(src, null),
                    meta = host,
                )
            }
        }

        return ImageSearchPage(
            provider = PROVIDER_BING,
            searchUrl = finalUrl,
            results = items,
            limited = anchors.size > maxResults,
        )
    }

    private fun searchPixivWithCookie(
        transport: WebHttpTransport,
        query: String,
        limit: Int,
        cookie: String,
        ensureActive: () -> Unit,
    ): ImageSearchPage {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val headers = mapOf(
            "User-Agent" to DESKTOP_UA,
            "Referer" to "https://www.pixiv.net/",
            "Cookie" to cookie,
            "Accept" to "application/json",
        )
        val popularUrl = "https://www.pixiv.net/ajax/search/artworks/$encoded?word=$encoded&order=popular_d&mode=all&p=1&s_mode=s_tag&type=all"
        var resp = transport.request(rawUrl = popularUrl, headers = headers, maxBytes = MAX_HTML_CHARS)
        if (resp.status == 403 || resp.status == 400) {
            val defaultUrl = "https://www.pixiv.net/ajax/search/artworks/$encoded?word=$encoded&order=date_d&mode=all&p=1&s_mode=s_tag&type=all"
            resp = transport.request(rawUrl = defaultUrl, headers = headers, maxBytes = MAX_HTML_CHARS)
        }
        if (resp.status !in 200..299) {
            throw WebRequestException("PIXIV_HTTP_ERROR", "Pixiv 搜索请求失败（HTTP ${resp.status}）", resp.status)
        }
        val text = WebResponseDecoder.decode(resp).text
        return parsePixivSearchJson(text, resp.finalUrl, limit, ensureActive)
    }

    internal fun parsePixivSearchJson(
        rawJson: String,
        searchUrl: String,
        maxResults: Int = 6,
        ensureActive: () -> Unit = {},
    ): ImageSearchPage {
        ensureActive()
        val root = JSONObject(rawJson)
        if (root.optBoolean("error", false)) {
            throw WebSearchException("PIXIV_API_ERROR", root.optString("message").ifBlank { "Pixiv 返回错误" })
        }
        val body = root.optJSONObject("body") ?: return ImageSearchPage(PROVIDER_PIXIV, searchUrl, emptyList(), false)
        val container = body.optJSONObject("illustManga") ?: body.optJSONObject("illust")
        val data = container?.optJSONArray("data") ?: return ImageSearchPage(PROVIDER_PIXIV, searchUrl, emptyList(), false)

        val items = mutableListOf<ImageSearchItem>()
        for (i in 0 until data.length()) {
            ensureActive()
            if (items.size >= maxResults) break
            val obj = data.optJSONObject(i) ?: continue
            val id = obj.optString("id").trim()
            val thumbUrl = sanitizeHttpUrl(obj.optString("url")) ?: continue
            val urlsObj = obj.optJSONObject("urls")
            val regularUrl = sanitizeHttpUrl(urlsObj?.optString("regular"))
            val masterUrl = regularUrl ?: upgradePixivThumbToMaster(thumbUrl)
            val fallbackUrl = if (masterUrl != thumbUrl) thumbUrl else null
            val title = obj.optString("title").trim().ifBlank { "Pixiv #$id" }.take(180)
            val author = obj.optString("userName").trim().takeIf { it.isNotEmpty() }
            val bookmarks = obj.optInt("bookmarkCount", -1)
            val meta = if (bookmarks > 0) "♥ ${formatCompactCount(bookmarks)}" else "Pixiv"
            val w = obj.optInt("width", 0).takeIf { it > 0 }
            val h = obj.optInt("height", 0).takeIf { it > 0 }
            val ratio = if (w != null && h != null) (w.toFloat() / h.toFloat()).coerceIn(0.35f, 3.0f) else null

            items += ImageSearchItem(
                title = title,
                url = masterUrl,
                fallbackUrl = fallbackUrl,
                sourceSite = "pixiv.net",
                sourceUrl = if (id.isNotEmpty()) "https://www.pixiv.net/artworks/$id" else null,
                referer = "https://www.pixiv.net/",
                author = author,
                meta = meta,
                width = w,
                height = h,
                aspectRatio = ratio,
            )
        }
        return ImageSearchPage(
            provider = PROVIDER_PIXIV,
            searchUrl = searchUrl,
            results = items,
            limited = data.length() > maxResults,
        )
    }

    private fun upgradePixivThumbToMaster(thumbUrl: String): String {
        val replaced = thumbUrl
            .replace(Regex("""/c/\d+x\d+[^/]*/img-master/"""), "/img-master/")
            .replace(Regex("""_square1200(\.\w+)$"""), "_master1200$1")
            .replace(Regex("""_custom1200(\.\w+)$"""), "_master1200$1")
        return replaced
    }

    private fun formatCompactCount(count: Int): String = when {
        count >= 10_000 -> String.format(Locale.US, "%.1fw", count / 10_000f)
        count >= 1_000 -> String.format(Locale.US, "%.1fk", count / 1_000f)
        else -> count.toString()
    }

    internal fun inferReferer(imageUrl: String, pageUrl: String?): String? {
        val host = imageUrl.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT).orEmpty()
        return when {
            host.endsWith("pximg.net") || host.endsWith("pixiv.net") -> "https://www.pixiv.net/"
            host.endsWith("xhscdn.com") || host.endsWith("xiaohongshu.com") -> "https://www.xiaohongshu.com/"
            host.endsWith("hdslb.com") || host.endsWith("bilibili.com") -> "https://www.bilibili.com/"
            host.endsWith("sinaimg.cn") || host.endsWith("weibo.com") -> "https://weibo.com/"
            host.endsWith("zhimg.com") || host.endsWith("zhihu.com") -> "https://www.zhihu.com/"
            host.endsWith("bdimg.com") || host.endsWith("baidu.com") -> "https://image.baidu.com/"
            else -> pageUrl?.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}/" }
        }
    }

    private fun sanitizeHttpUrl(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "http" && parsed.scheme != "https") return null
        return parsed.toString()
    }

    private fun validateQuery(query: String): String {
        val trimmed = query.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_QUERY_CHARS || '\u0000' in trimmed) {
            throw WebSearchException("INVALID_ARGUMENT", "query 必须为 1 到 $MAX_QUERY_CHARS 个字符的有效文本")
        }
        return trimmed
    }

    private fun defaultCookieProvider(url: String): String? =
        runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()

    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
}
