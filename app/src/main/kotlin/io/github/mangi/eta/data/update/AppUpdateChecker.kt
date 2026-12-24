package io.github.mangi.eta.data.update

import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** 最新可用版本信息，[version] 已去掉 tag 的 v 前缀，附带双网盘高速下载信息。 */
internal data class AppLatestRelease(
    val version: String,
    val url: String,
    val changelog: String = "",
    val quarkUrl: String = EtaFlatLinks.DEFAULT_QUARK_URL,
    val quarkPasscode: String = EtaFlatLinks.DEFAULT_QUARK_PASSCODE,
    val baiduUrl: String = EtaFlatLinks.DEFAULT_BAIDU_URL,
    val baiduPasscode: String = EtaFlatLinks.DEFAULT_BAIDU_PASSCODE,
    val versionCode: Long = 0L,
)

/**
 * 应用更新检查：优先按序通过无缓存国内实时镜像读取仓内 `update.json`，
 * 全部失败后再回落至 GitHub Releases API / 302 探测。
 *
 * 支持从 `update.json` 或 Release body 提取双网盘链接与提取码，
 * 未填写时自动回落至 [EtaFlatLinks] 中的长期网盘分享链接。
 */
internal object AppUpdateChecker {

    fun fetchLatest(): AppLatestRelease {
        var manifestError: Throwable? = null
        val fromManifest = runCatching { fetchLatestFromManifestMirrors() }
            .onFailure { manifestError = it }
            .getOrNull()
        if (fromManifest != null) return fromManifest

        return runCatching { fetchLatestFromGitHubRelease() }
            .getOrElse { fallbackErr ->
                throw (manifestError ?: fallbackErr)
            }
    }

    private fun fetchLatestFromManifestMirrors(): AppLatestRelease {
        var lastError: Throwable? = null
        for (manifestUrl in EtaFlatLinks.UPDATE_MANIFEST_URLS) {
            val request = Request.Builder()
                .url(manifestUrl)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-cache")
                .header("User-Agent", USER_AGENT)
                .build()
            val result = runCatching {
                manifestClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("Update manifest request failed (HTTP ${response.code})")
                    }
                    parseUpdateManifestJson(response.body.string())
                }
            }
            val parsed = result.getOrNull()
            if (parsed != null) return parsed
            lastError = result.exceptionOrNull()
        }
        throw (lastError ?: IOException("All update manifest mirrors failed"))
    }

    private fun fetchLatestFromGitHubRelease(): AppLatestRelease {
        val request = Request.Builder()
            .url(EtaFlatLinks.LATEST_RELEASE_API_URL)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", USER_AGENT)
            .build()
        val apiResult = runCatching {
            client.newCall(request).execute().use { response ->
                when {
                    response.isSuccessful -> parseReleaseJson(response.body.string())
                    response.code == 404 -> noPublishedRelease()
                    response.code == 403 || response.code == 429 || response.code >= 500 -> null
                    else -> throw IOException(
                        AppStrings.get(
                            R.string.update_err_github_release_http,
                            "GitHub Release 请求失败（HTTP %1\$d）",
                            response.code,
                        ),
                    )
                }
            }
        }
        val direct = apiResult.getOrNull()
        if (direct != null) return direct
        val apiError = apiResult.exceptionOrNull()
        // 非限流/5xx 的明确客户端错误（排除网络异常）不再兜底，直接抛出；其余走无速率限制的 302 探测。
        if (apiError != null && apiError !is IOException) {
            throw apiError
        }
        return runCatching { fetchLatestFromWebRedirect() }
            .getOrElse { fallbackErr ->
                throw (apiError ?: fallbackErr)
            }
    }

    private fun fetchLatestFromWebRedirect(): AppLatestRelease {
        val request = Request.Builder()
            .url(EtaFlatLinks.LATEST_RELEASE_WEB_URL)
            .head()
            .header("User-Agent", USER_AGENT)
            .build()
        noRedirectClient.newCall(request).execute().use { response ->
            if (response.code == 404) return noPublishedRelease()
            if (response.code in 300..399) {
                parseRedirectLocation(response.header("Location"))?.let { return it }
            }
            throw IOException(
                AppStrings.get(
                    R.string.update_err_github_release_http,
                    "GitHub Release 请求失败（HTTP %1\$d）",
                    response.code,
                ),
            )
        }
    }

    internal fun parseRedirectLocation(location: String?): AppLatestRelease? {
        val raw = location?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val tagMatch = RELEASE_TAG_PATH_REGEX.find(raw)
        if (tagMatch != null) {
            val tag = tagMatch.groupValues[1].trim()
            if (tag.isEmpty()) return null
            val releaseUrl = if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
                raw
            } else {
                "https://github.com${if (raw.startsWith("/")) raw else "/$raw"}"
            }
            return AppLatestRelease(
                version = tag.removePrefix("v"),
                url = releaseUrl,
            )
        }
        val normalizedPath = raw.substringBefore('?').substringBefore('#').trimEnd('/')
        if (normalizedPath.endsWith("/releases")) {
            return noPublishedRelease()
        }
        return null
    }

    private fun noPublishedRelease(): AppLatestRelease = AppLatestRelease(
        version = "0.0.0",
        url = "${EtaFlatLinks.REPO_URL}/releases",
    )

    internal fun parseUpdateManifestJson(rawJson: String): AppLatestRelease {
        val json = runCatching { JSONObject(rawJson) }
            .getOrElse {
                throw IOException("Update manifest is not valid JSON", it)
            }
        val version = json.optString("version").trim().removePrefix("v")
        val versionCode = json.optLong("versionCode", 0L)
        if (version.isEmpty() && versionCode <= 0L) {
            throw IOException("Update manifest missing version and versionCode")
        }
        val rawChangelog = json.optString("changelog").trim()
        val changelog = if (rawChangelog.length > MAX_CHANGELOG_CHARS) {
            rawChangelog.take(MAX_CHANGELOG_CHARS).trimEnd() + "…"
        } else {
            rawChangelog
        }
        val rawQuarkUrl = json.optString("quarkUrl").trim()
        val quarkUrl = rawQuarkUrl.ifEmpty { EtaFlatLinks.DEFAULT_QUARK_URL }
        val rawQuarkCode = json.optString("quarkPasscode").trim()
        val quarkPasscode = when {
            rawQuarkCode.isNotEmpty() -> rawQuarkCode
            rawQuarkUrl.isNotEmpty() -> PASSCODE_QUERY_REGEX.find(quarkUrl)?.groupValues?.getOrNull(1).orEmpty()
            else -> EtaFlatLinks.DEFAULT_QUARK_PASSCODE
        }
        val rawBaiduUrl = json.optString("baiduUrl").trim()
        val baiduUrl = rawBaiduUrl.ifEmpty { EtaFlatLinks.DEFAULT_BAIDU_URL }
        val rawBaiduCode = json.optString("baiduPasscode").trim()
        val baiduPasscode = rawBaiduCode.ifEmpty {
            PASSCODE_QUERY_REGEX.find(baiduUrl)?.groupValues?.getOrNull(1)
                ?.takeIf { it.isNotEmpty() }
                ?: if (rawBaiduUrl.isEmpty()) EtaFlatLinks.DEFAULT_BAIDU_PASSCODE else ""
        }
        val homepage = json.optString("homepage").trim().ifEmpty { EtaFlatLinks.CHANGELOG_WEB_URL }
        return AppLatestRelease(
            version = version,
            url = homepage,
            changelog = changelog,
            quarkUrl = quarkUrl,
            quarkPasscode = quarkPasscode,
            baiduUrl = baiduUrl,
            baiduPasscode = baiduPasscode,
            versionCode = versionCode,
        )
    }

    internal fun parseReleaseJson(rawJson: String): AppLatestRelease {
        val json = runCatching { JSONObject(rawJson) }
            .getOrElse {
                throw IOException(
                    AppStrings.get(
                        R.string.update_err_github_release_invalid_json,
                        "GitHub Release 响应不是有效 JSON",
                    ),
                    it,
                )
            }
        val tag = json.optString("tag_name").trim()
        val url = json.optString("html_url").trim()
        if (tag.isEmpty() || url.isEmpty()) {
            throw IOException(
                AppStrings.get(
                    R.string.update_err_github_release_missing_fields,
                    "GitHub Release 响应缺少 tag_name/html_url",
                ),
            )
        }
        val body = json.optString("body").orEmpty()
        val parsedQuark = extractPanLink(body, QUARK_URL_REGEX)
        val parsedBaidu = extractPanLink(body, BAIDU_URL_REGEX)
        val changelog = extractChangelogSummary(body)
        return AppLatestRelease(
            version = tag.removePrefix("v"),
            url = url,
            changelog = changelog,
            quarkUrl = parsedQuark?.first ?: EtaFlatLinks.DEFAULT_QUARK_URL,
            quarkPasscode = parsedQuark?.second ?: EtaFlatLinks.DEFAULT_QUARK_PASSCODE,
            baiduUrl = parsedBaidu?.first ?: EtaFlatLinks.DEFAULT_BAIDU_URL,
            baiduPasscode = parsedBaidu?.second ?: EtaFlatLinks.DEFAULT_BAIDU_PASSCODE,
        )
    }

    private fun extractPanLink(body: String, urlRegex: Regex): Pair<String, String>? {
        for (rawLine in body.lineSequence()) {
            val line = rawLine.trim()
            val match = urlRegex.find(line) ?: continue
            val url = match.value.trimEnd(')', ']', '>', ',', ';', '。', '，')
            val codeFromQuery = PASSCODE_QUERY_REGEX.find(url)?.groupValues?.getOrNull(1).orEmpty()
            val codeFromLine = PASSCODE_LINE_REGEX.find(line)?.groupValues?.getOrNull(1).orEmpty()
            return url to codeFromLine.ifBlank { codeFromQuery }
        }
        return null
    }

    private fun extractChangelogSummary(body: String): String {
        val cleaned = body.lineSequence()
            .map { it.trimEnd() }
            .filterNot { line ->
                val lower = line.trim().lowercase()
                lower.startsWith("quark:") ||
                    lower.startsWith("baidu:") ||
                    lower.startsWith("夸克网盘") ||
                    lower.startsWith("百度网盘")
            }
            .joinToString("\n")
            .trim()
        return if (cleaned.length > MAX_CHANGELOG_CHARS) {
            cleaned.take(MAX_CHANGELOG_CHARS).trimEnd() + "…"
        } else {
            cleaned
        }
    }

    fun isNewer(
        release: AppLatestRelease,
        currentVersionName: String,
        currentVersionCode: Long,
    ): Boolean {
        if (release.versionCode > 0L && currentVersionCode > 0L) {
            return release.versionCode > currentVersionCode
        }
        return isNewer(release.version, currentVersionName)
    }

    fun isNewer(latest: String, current: String): Boolean {
        val latestParts = latest.removePrefix("v").split('.')
        val currentParts =
            current.removePrefix("v").substringBefore('+').substringBefore('-').split('.')
        for (index in 0 until maxOf(latestParts.size, currentParts.size)) {
            val latestPart = latestParts.getOrNull(index) ?: "0"
            val currentPart = currentParts.getOrNull(index) ?: "0"
            val latestNumber = latestPart.toIntOrNull()
            val currentNumber = currentPart.toIntOrNull()
            if (latestNumber != null && currentNumber != null) {
                if (latestNumber != currentNumber) return latestNumber > currentNumber
            } else {
                val compared = latestPart.compareTo(currentPart)
                if (compared != 0) return compared > 0
            }
        }
        return false
    }

    private val manifestClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    private val noRedirectClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val RELEASE_TAG_PATH_REGEX = Regex("""/releases/tag/([^/?#]+)""")

    private val QUARK_URL_REGEX = Regex("""https?://pan\.quark\.cn/s/[A-Za-z0-9?=&_-]+""", RegexOption.IGNORE_CASE)
    private val BAIDU_URL_REGEX = Regex("""https?://pan\.baidu\.com/s/[A-Za-z0-9?=&_-]+""", RegexOption.IGNORE_CASE)
    private val PASSCODE_QUERY_REGEX = Regex("""[?&]pwd=([A-Za-z0-9]{4,8})""", RegexOption.IGNORE_CASE)
    private val PASSCODE_LINE_REGEX = Regex("""(?:提取码|密码|pwd)\s*[:：=]?\s*([A-Za-z0-9]{4,8})""", RegexOption.IGNORE_CASE)
    private const val MAX_CHANGELOG_CHARS = 500
    private const val USER_AGENT = "Eta-Flat-Update-Checker"
}
