package io.github.mangi.eta.agent.plugin.connector

import io.github.mangi.eta.agent.plugin.runtime.PluginHostBridge
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal data class GeneratedConnectorSpec(
    val pluginId: String,
    val name: String,
    val loginUrl: String,
    val cookieDomains: List<String>,
    val desktopMode: Boolean,
    val files: Map<String, String>,
)

/**
 * 零代码自定义网站连接器生成器：
 * 用户输入站点名称、登录页链接与可选说明后，自动生成带 `web_login` 托管鉴权的标准插件包。
 */
internal object CustomWebConnectorGenerator {
    private val SECOND_LEVEL_PUBLIC_SUFFIXES = setOf(
        "com.cn", "net.cn", "org.cn", "gov.cn", "edu.cn",
        "co.jp", "ne.jp", "or.jp",
        "co.uk", "org.uk", "ac.uk",
        "com.hk", "com.tw", "com.sg", "co.kr", "com.au", "com.br",
    )

    fun generate(
        rawName: String,
        rawLoginUrl: String,
        rawDescription: String = "",
        desktopMode: Boolean = false,
    ): GeneratedConnectorSpec {
        val cleanName = rawName.trim().take(48)
        require(cleanName.isNotEmpty()) { "请输入站点名称" }

        val normalizedUrl = normalizeHttpUrl(rawLoginUrl)
            ?: throw IllegalArgumentException("请输入合法的 http:// 或 https:// 登录网址")
        val parsed = normalizedUrl.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("无法解析网站地址，请检查格式")
        val host = parsed.host.lowercase(Locale.ROOT).trimEnd('.')
        require(host.contains('.') && !host.contains("..")) { "网址域名格式不合法" }

        val rootDomain = extractCookieRootDomain(host)
        val cookieDomains = buildList {
            add(rootDomain)
            if (host != rootDomain) add(host)
        }

        val pluginId = buildPluginId(host, cleanName)
        val isLocal = PluginHostBridge.isLocalOrPrivateHost(host)
        val permissions = buildList {
            add(if (isLocal) "network.local" else "network")
            add("fs")
            add("tools.register")
            add("auth")
        }
        val cleanDesc = rawDescription.trim().take(200).ifEmpty {
            "自定义网页连接器（$host），支持在内置浏览器登录后复用会话抓取正文与图片"
        }

        val manifestJson = JSONObject()
            .put("schema_version", 1)
            .put("id", pluginId)
            .put("name", cleanName)
            .put("description", cleanDesc)
            .put("version", "1.0.0")
            .put("author", "自定义站点")
            .put("category", "connector")
            .put("builtin", false)
            .put("entry", "main.js")
            .put("permissions", JSONArray(permissions))
            .put(
                "auth",
                JSONObject()
                    .put("type", "web_login")
                    .put("login_url", normalizedUrl)
                    .put("cookie_domains", JSONArray(cookieDomains))
                    .put("desktop_mode", desktopMode)
                    .put("hint", "请点击下方按钮打开内置浏览器登录 $host，返回后即可在对话中带登录态调用该网站工具。"),
            )
            .toString(2)

        val originUrl = "${parsed.scheme}://$host"
        val quotedOrigin = JSONObject.quote(originUrl)
        val quotedName = JSONObject.quote(cleanName)
        val slugPrefix = host.replace(Regex("[^a-z0-9]"), "_").trim('_').take(16).ifEmpty { "site" }

        val mainJs = """
            var SITE_ORIGIN = $quotedOrigin;
            var SITE_NAME = $quotedName;

            function decodeHtmlEntities(str) {
              return String(str || "")
                .replace(/&amp;/g, "&")
                .replace(/&lt;/g, "<")
                .replace(/&gt;/g, ">")
                .replace(/&quot;/g, "\"")
                .replace(/&#39;/g, "'")
                .replace(/&nbsp;/g, " ");
            }

            function resolveAssetUrl(raw, baseUrl) {
              var u = String(raw || "").trim();
              if (!u || /^data:/i.test(u) || /^javascript:/i.test(u)) return "";
              if (/^https?:\/\//i.test(u)) return u;
              if (u.indexOf("//") === 0) return "https:" + u;
              if (u.charAt(0) === "/") return SITE_ORIGIN + u;
              var base = String(baseUrl || SITE_ORIGIN).replace(/[#?].*$/, "").replace(/\/[^\/]*$/, "/");
              return base + u;
            }

            Eta.tools.register({
              name: "site_fetch_page",
              description: "携带 " + SITE_NAME + " 登录态抓取指定页面标题与纯文本正文。",
              parameters: {
                type: "object",
                properties: {
                  url: { type: "string", description: "要访问的完整页面 URL（留空则访问默认首页）" },
                  max_chars: { type: "integer", description: "最多返回正文字符数，默认 8000" }
                }
              }
            }, function (args) {
              var targetUrl = String((args && args.url) || SITE_ORIGIN).trim();
              var maxChars = Math.max(500, Math.min(20000, Number((args && args.max_chars) || 8000) || 8000));
              var resp = Eta.http.request({
                method: "GET",
                url: targetUrl,
                useAuth: true,
                headers: {
                  "Referer": SITE_ORIGIN + "/",
                  "Accept": "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8"
                }
              });
              if (!resp || !resp.ok) {
                return {
                  ok: false,
                  connected: Eta.auth.isConnected(),
                  status: resp ? resp.status : 0,
                  url: targetUrl,
                  error: "页面请求失败，若需登录请先打开内置浏览器登录"
                };
              }
              var rawBody = String(resp.body || "");
              var titleMatch = /<title[^>]*>([\s\S]*?)<\/title>/i.exec(rawBody);
              var title = titleMatch ? decodeHtmlEntities(titleMatch[1]).replace(/\s+/g, " ").trim() : SITE_NAME;
              var cleanText = decodeHtmlEntities(
                rawBody
                  .replace(/<script[\s\S]*?<\/script>/gi, " ")
                  .replace(/<style[\s\S]*?<\/style>/gi, " ")
                  .replace(/<noscript[\s\S]*?<\/noscript>/gi, " ")
                  .replace(/<[^>]+>/g, " ")
              ).replace(/\s+/g, " ").trim();
              return {
                ok: true,
                connected: Eta.auth.isConnected(),
                status: resp.status,
                title: title,
                url: targetUrl,
                text: cleanText.slice(0, maxChars)
              };
            });

            Eta.tools.register({
              name: "site_extract_images",
              description: "携带 " + SITE_NAME + " 登录态抓取页面内的图片链接（支持可选下载首张图片到私有目录）。",
              parameters: {
                type: "object",
                properties: {
                  url: { type: "string", description: "目标网页 URL" },
                  limit: { type: "integer", description: "最多返回图片数量 1..12，默认 8" },
                  download_first: { type: "boolean", description: "是否把首张图片下载到插件私有目录" }
                },
                required: ["url"]
              }
            }, function (args) {
              var targetUrl = String((args && args.url) || SITE_ORIGIN).trim();
              var limit = Math.max(1, Math.min(12, Number((args && args.limit) || 8) || 8));
              var resp = Eta.http.request({
                method: "GET",
                url: targetUrl,
                useAuth: true,
                headers: { "Referer": SITE_ORIGIN + "/" }
              });
              if (!resp || !resp.ok) {
                return { ok: false, connected: Eta.auth.isConnected(), status: resp ? resp.status : 0, error: "抓取网页失败" };
              }
              var html = String(resp.body || "");
              var seen = Object.create(null);
              var images = [];
              var attrRe = /<(?:img|meta)[^>]+(?:data-src|data-original|src|content)=["']([^"']+)["'][^>]*>/gi;
              var m;
              while ((m = attrRe.exec(html)) !== null && images.length < limit) {
                var resolved = resolveAssetUrl(m[1], targetUrl);
                if (!resolved) continue;
                var isImage = /\.(png|jpe?g|webp|gif|bmp)(?:[?#]|$)/i.test(resolved) || /og:image|twitter:image/i.test(m[0]);
                if (!isImage || seen[resolved]) continue;
                seen[resolved] = true;
                images.push({
                  url: resolved,
                  referer: targetUrl
                });
              }
              var downloaded = null;
              if (args && args.download_first === true && images.length > 0) {
                downloaded = Eta.http.download({
                  url: images[0].url,
                  path: "downloads/${slugPrefix}_" + Date.now() + ".jpg",
                  useAuth: true,
                  headers: { "Referer": targetUrl }
                });
              }
              return {
                ok: true,
                connected: Eta.auth.isConnected(),
                count: images.length,
                images: images,
                downloaded: downloaded
              };
            });
        """.trimIndent()

        return GeneratedConnectorSpec(
            pluginId = pluginId,
            name = cleanName,
            loginUrl = normalizedUrl,
            cookieDomains = cookieDomains,
            desktopMode = desktopMode,
            files = mapOf(
                "manifest.json" to manifestJson,
                "main.js" to mainJs,
            ),
        )
    }

    internal fun normalizeHttpUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val withScheme = if ("://" !in trimmed) "https://$trimmed" else trimmed
        return withScheme.takeIf {
            it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true)
        }
    }

    internal fun extractCookieRootDomain(host: String): String {
        val lower = host.lowercase(Locale.ROOT).trimStart('.').trimEnd('.')
        val labels = lower.split('.').filter { it.isNotEmpty() }
        if (labels.size <= 2) return lower
        val lastTwo = "${labels[labels.size - 2]}.${labels[labels.size - 1]}"
        return if (lastTwo in SECOND_LEVEL_PUBLIC_SUFFIXES && labels.size >= 3) {
            labels.takeLast(3).joinToString(".")
        } else {
            labels.takeLast(2).joinToString(".")
        }
    }

    private fun buildPluginId(host: String, cleanName: String): String {
        val hostSlug = host.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), ".")
            .trim('.')
            .take(36)
        val suffix = hostSlug.ifEmpty {
            Integer.toHexString((host + cleanName).hashCode()).lowercase(Locale.ROOT)
        }
        return "com.eta.connector.site.$suffix".take(64).trimEnd('.')
    }
}
