package io.github.mangi.eta.agent.plugin.runtime

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.webkit.CookieManager
import io.github.mangi.eta.agent.plugin.model.PluginAuthType
import io.github.mangi.eta.agent.plugin.model.PluginManifest
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.KeyStore
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 抽象 WebView Cookie 读写接口，便于单测注入内存实现验证白名单与登出隔离。
 */
internal interface PluginCookieProvider {
    fun getCookie(url: String): String?
    fun setCookie(url: String, cookie: String)
    fun flush()
}

/**
 * 抽象加密 Token 存储接口。
 */
internal interface PluginTokenStorage {
    fun get(storageKey: String): String?
    fun put(storageKey: String, value: String)
    fun remove(storageKey: String)
    fun removeByPrefix(prefix: String)
}

internal object AndroidWebViewCookieProvider : PluginCookieProvider {
    override fun getCookie(url: String): String? =
        runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()

    override fun setCookie(url: String, cookie: String) {
        runCatching { CookieManager.getInstance().setCookie(url, cookie) }
    }

    override fun flush() {
        runCatching { CookieManager.getInstance().flush() }
    }
}

/**
 * 参照 McpSecretStore，使用 Android Keystore AES/GCM/NoPadding 密文持久化 Token 凭据。
 */
internal class KeystorePluginTokenStorage(context: Context) : PluginTokenStorage {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )

    @Synchronized
    override fun get(storageKey: String): String? {
        val encoded = preferences.getString(storageKey, null) ?: return null
        return runCatching {
            val payload = Base64.decode(encoded, Base64.NO_WRAP)
            require(payload.size > GCM_IV_BYTES)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                secretKey(),
                GCMParameterSpec(GCM_TAG_BITS, payload, 0, GCM_IV_BYTES),
            )
            cipher.doFinal(payload, GCM_IV_BYTES, payload.size - GCM_IV_BYTES)
                .toString(Charsets.UTF_8)
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    @Synchronized
    override fun put(storageKey: String, value: String) {
        val normalized = value.trim()
        if (normalized.isBlank()) {
            remove(storageKey)
            return
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(normalized.toByteArray(Charsets.UTF_8))
        val payload = cipher.iv + encrypted
        check(
            preferences.edit()
                .putString(storageKey, Base64.encodeToString(payload, Base64.NO_WRAP))
                .commit(),
        ) { "插件凭据保存失败" }
    }

    @Synchronized
    override fun remove(storageKey: String) {
        preferences.edit().remove(storageKey).commit()
    }

    @Synchronized
    override fun removeByPrefix(prefix: String) {
        val editor = preferences.edit()
        preferences.all.keys
            .filter { it.startsWith(prefix) }
            .forEach { editor.remove(it) }
        editor.commit()
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER).run {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
            generateKey()
        }
    }

    private companion object {
        const val PREFERENCES_NAME = "eta_plugin_secrets"
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "eta_plugin_credentials_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_BYTES = 12
        const val GCM_TAG_BITS = 128
    }
}

/**
 * 统一管理插件/连接器的托管登录态与加密凭据。
 * - `web_login`：复用应用内置浏览器 CookieManager，仅向 manifest 声明的 `cookieDomains` 白名单域名注入 Cookie，绝不向 JS 暴露 Cookie 原文。
 * - `token`：通过 Android Keystore AES/GCM 加密保存在本地，仅供对应插件沙箱内工具按字段读取。
 */
internal class PluginAuthStore(
    private val cookieProvider: PluginCookieProvider,
    private val tokenStorage: PluginTokenStorage,
) {
    constructor(context: Context) : this(
        cookieProvider = AndroidWebViewCookieProvider,
        tokenStorage = KeystorePluginTokenStorage(context),
    )

    fun isDomainAllowed(cookieDomains: List<String>, url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        if (host.isEmpty()) return false
        return cookieDomains.any { rawDomain ->
            val domain = rawDomain.trim().lowercase(Locale.ROOT).trimStart('.').trimEnd('.')
            domain.isNotEmpty() && (host == domain || host.endsWith(".$domain"))
        }
    }

    fun isConnected(manifest: PluginManifest): Boolean {
        val spec = manifest.auth ?: return false
        return when (spec.type) {
            PluginAuthType.NONE -> false
            PluginAuthType.WEB_LOGIN -> {
                val cookies = parseCookiesForDomains(spec.cookieDomains, spec.loginUrl)
                if (cookies.isEmpty()) return false
                val requiredCookie = spec.checkCookie?.trim()
                if (!requiredCookie.isNullOrEmpty()) {
                    !cookies[requiredCookie].isNullOrBlank()
                } else {
                    true
                }
            }
            PluginAuthType.TOKEN -> {
                if (spec.fields.isEmpty()) return false
                val requiredFields = spec.fields.filter { it.required }
                if (requiredFields.isNotEmpty()) {
                    requiredFields.all { !getTokenField(manifest.id, it.key).isNullOrBlank() }
                } else {
                    spec.fields.any { !getTokenField(manifest.id, it.key).isNullOrBlank() }
                }
            }
        }
    }

    fun cookieHeaderForUrl(manifest: PluginManifest, url: String): String? {
        val spec = manifest.auth ?: return null
        if (spec.type != PluginAuthType.WEB_LOGIN) return null
        if (!isDomainAllowed(spec.cookieDomains, url)) return null
        val direct = cookieProvider.getCookie(url)?.trim()?.takeIf { it.isNotEmpty() }
        if (direct != null) return direct
        // 若传入完整子域名在 CookieManager 未直接命中，尝试匹配同白名单 URL
        return spec.cookieDomains
            .asSequence()
            .filter { domain -> isDomainAllowed(listOf(domain), url) }
            .mapNotNull { domain -> cookieProvider.getCookie("https://${domain.trimStart('.')}/")?.trim() }
            .firstOrNull { it.isNotEmpty() }
    }

    fun getTokenField(pluginId: String, key: String): String? {
        val cleanKey = key.trim()
        if (cleanKey.isEmpty()) return null
        return tokenStorage.get(tokenStorageKey(pluginId, cleanKey))
    }

    fun hasTokenField(pluginId: String, key: String): Boolean =
        !getTokenField(pluginId, key).isNullOrBlank()

    fun saveTokenFields(pluginId: String, values: Map<String, String>) {
        values.forEach { (key, value) ->
            val cleanKey = key.trim()
            if (cleanKey.isEmpty()) return@forEach
            val storageKey = tokenStorageKey(pluginId, cleanKey)
            val trimmed = value.trim()
            if (trimmed.isEmpty()) {
                tokenStorage.remove(storageKey)
            } else {
                tokenStorage.put(storageKey, trimmed)
            }
        }
    }

    fun clearTokens(pluginId: String) {
        tokenStorage.removeByPrefix(tokenPrefix(pluginId))
    }

    /**
     * 仅清除当前连接器白名单域名对应的 Cookie（`web_login`）或私有 Token（`token`），绝不影响其他站点登录态。
     */
    fun disconnect(manifest: PluginManifest) {
        val spec = manifest.auth ?: return
        when (spec.type) {
            PluginAuthType.NONE -> Unit
            PluginAuthType.TOKEN -> clearTokens(manifest.id)
            PluginAuthType.WEB_LOGIN -> {
                val candidateUrls = buildList {
                    spec.loginUrl?.takeIf { it.isNotBlank() }?.let(::add)
                    spec.cookieDomains.forEach { raw ->
                        val domain = raw.trim().lowercase(Locale.ROOT).trimStart('.')
                        if (domain.isNotEmpty()) {
                            add("https://$domain/")
                            if (!domain.startsWith("www.")) add("https://www.$domain/")
                        }
                    }
                }.distinct()

                candidateUrls.forEach { url ->
                    val rawCookie = cookieProvider.getCookie(url) ?: return@forEach
                    rawCookie.split(';')
                        .map { it.substringBefore('=').trim() }
                        .filter { it.isNotEmpty() }
                        .distinct()
                        .forEach { cookieName ->
                            cookieProvider.setCookie(url, "$cookieName=; Max-Age=0; Path=/")
                            spec.cookieDomains.forEach { rawDomain ->
                                val d = rawDomain.trim().lowercase(Locale.ROOT).trimStart('.')
                                if (d.isNotEmpty()) {
                                    cookieProvider.setCookie(url, "$cookieName=; Max-Age=0; Path=/; Domain=.$d")
                                    cookieProvider.setCookie(url, "$cookieName=; Max-Age=0; Path=/; Domain=$d")
                                }
                            }
                        }
                }
                cookieProvider.flush()
            }
        }
    }

    private fun parseCookiesForDomains(cookieDomains: List<String>, loginUrl: String?): Map<String, String> {
        val result = linkedMapOf<String, String>()
        val probeUrls = buildList {
            loginUrl?.takeIf { it.isNotBlank() }?.let(::add)
            cookieDomains.forEach { raw ->
                val d = raw.trim().lowercase(Locale.ROOT).trimStart('.')
                if (d.isNotEmpty()) {
                    add("https://$d/")
                    if (!d.startsWith("www.")) add("https://www.$d/")
                }
            }
        }.distinct()

        probeUrls.forEach { url ->
            val raw = cookieProvider.getCookie(url) ?: return@forEach
            raw.split(';').forEach { part ->
                val eqIdx = part.indexOf('=')
                if (eqIdx > 0) {
                    val name = part.substring(0, eqIdx).trim()
                    val value = part.substring(eqIdx + 1).trim()
                    if (name.isNotEmpty() && value.isNotEmpty()) {
                        result[name] = value
                    }
                }
            }
        }
        return result
    }

    private fun tokenPrefix(pluginId: String): String = "token_${pluginId}_"

    private fun tokenStorageKey(pluginId: String, key: String): String = "${tokenPrefix(pluginId)}$key"
}
