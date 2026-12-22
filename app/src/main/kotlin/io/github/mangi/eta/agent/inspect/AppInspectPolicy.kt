package io.github.mangi.eta.agent.inspect

import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

internal object AppInspectPolicy {
    val STANDARD_ACTIONS: Set<String> = setOf("view_tree", "extract_list", "content_snapshot", "content_find", "page_state", "content_collect", "form_snapshot", "form_fill", "webview_dom", "ocr_snapshot", "adapter_data", "live_snapshot")
    val ADVANCED_ACTIONS: Set<String> = setOf("inspect_object", "find_instances", "roots", "compose_walk", "strsearch", "whorefs")
    val ALL_ACTIONS: Set<String> = STANDARD_ACTIONS + ADVANCED_ACTIONS

    val DEFAULT_SENSITIVE_PACKAGES: Set<String> = setOf(
        "com.eg.android.AlipayGphone",
        "com.icbc",
        "com.chinamworld.main",
        "com.android.bankabc",
        "com.chinamworld.bocmbci",
        "cmb.pb",
        "com.bankcomm.Bankcomm",
        "com.unionpay",
        "com.pingan.paces.ccms",
        "com.cib.cibmb",
        "com.spdb.mobilebank.per",
        "com.x8bit.bitwarden",
        "com.bitwarden.authenticator",
        "com.agilebits.onepassword",
        "com.onepassword.android",
        "keepass2android.keepass2android",
        "com.kunzisoft.keepass.free",
        "com.kunzisoft.keepass.libre",
        "com.google.android.apps.authenticator2",
        "com.authy.authy",
        "com.azure.authenticator",
        "com.duosecurity.duomobile",
        "com.android.keychain",
        "com.android.settings.password",
        "com.android.systemui.keyguard",
    )

    private val SENSITIVE_PACKAGE_PREFIXES = listOf(
        "com.icbc.",
        "com.cmb.",
        "com.unionpay.",
        "com.paypal.",
        "com.binance.",
        "com.okinc.",
    )

    private val PASSWORD_FIELD_KEYS = setOf(
        "password",
        "passwd",
        "pwd",
        "pin_code",
        "pincode",
        "passcode",
        "passphrase",
    )

    private val SENSITIVE_FIELD_FRAGMENTS = listOf(
        "password",
        "passwd",
        "pwd",
        "token",
        "access_token",
        "refresh_token",
        "cookie",
        "secret",
        "authorization",
        "auth_header",
        "session_id",
        "sessionid",
        "private_key",
        "credential",
        "access_key",
        "secret_key",
        "api_key",
        "apikey",
        "id_card",
        "bank_card",
        "cvv",
        "pin_code",
    )

    sealed interface Decision {
        data object Allow : Decision
        data class Reject(val code: String, val message: String) : Decision
    }

    fun isPackageBlocked(packageName: String?, config: AppInspectConfig): Boolean {
        val normalized = packageName?.trim().orEmpty()
        if (normalized.isEmpty()) return false
        if (normalized in config.customBlockedPackages) return true
        val inDefault = normalized in DEFAULT_SENSITIVE_PACKAGES ||
            SENSITIVE_PACKAGE_PREFIXES.any { normalized.startsWith(it, ignoreCase = true) }
        if (!inDefault) return false
        if (config.effectiveTier == AppInspectTier.ADVANCED && normalized in config.customAllowedPackages) {
            return false
        }
        return true
    }

    fun evaluateAction(
        config: AppInspectConfig,
        rootAvailable: Boolean,
        action: String,
        targetPackage: String?,
    ): Decision {
        if (!config.enabled) {
            return Decision.Reject(
                code = "APP_INSPECT_DISABLED",
                message = "应用运行时透视未开启，请先在设置页启用该功能",
            )
        }
        if (!rootAvailable) {
            return Decision.Reject(
                code = "ROOT_REQUIRED",
                message = "应用运行时透视需要 Root 权限（process_vm_readv / 只读内存访问）",
            )
        }
        if (action !in ALL_ACTIONS) {
            return Decision.Reject(
                code = "INVALID_ARGUMENT",
                message = "不支持的透视动作：$action",
            )
        }
        if (action in ADVANCED_ACTIONS && config.effectiveTier != AppInspectTier.ADVANCED) {
            return Decision.Reject(
                code = "ADVANCED_TIER_REQUIRED",
                message = "动作 $action 属于高级透视档；需在设置页确认风险并切换至高级档后方可使用",
            )
        }
        if (isPackageBlocked(targetPackage, config)) {
            return Decision.Reject(
                code = "SENSITIVE_PACKAGE_BLOCKED",
                message = "目标应用（$targetPackage）属于受保护的敏感或黑名单应用，已拒绝透视",
            )
        }
        return Decision.Allow
    }

    fun redactJson(root: JSONObject, redactSensitiveFields: Boolean): JSONObject {
        val copy = JSONObject(root.toString())
        redactObjectInPlace(copy, redactSensitiveFields)
        return copy
    }

    private fun redactObjectInPlace(obj: JSONObject, redactSensitiveFields: Boolean) {
        val keys = obj.keys().asSequence().toList()
        for (key in keys) {
            val lower = key.lowercase(Locale.ROOT)
            val value = obj.opt(key)
            if (isAlwaysPasswordKey(lower)) {
                if (value != null && value != JSONObject.NULL) {
                    obj.put(key, "[REDACTED_PASSWORD]")
                }
                continue
            }
            if (redactSensitiveFields && isSensitiveKey(lower)) {
                if (value != null && value != JSONObject.NULL) {
                    obj.put(key, "[REDACTED]")
                }
                continue
            }
            when (value) {
                is JSONObject -> redactObjectInPlace(value, redactSensitiveFields)
                is JSONArray -> redactArrayInPlace(value, redactSensitiveFields)
            }
        }
    }

    private fun redactArrayInPlace(arr: JSONArray, redactSensitiveFields: Boolean) {
        for (i in 0 until arr.length()) {
            when (val elem = arr.opt(i)) {
                is JSONObject -> redactObjectInPlace(elem, redactSensitiveFields)
                is JSONArray -> redactArrayInPlace(elem, redactSensitiveFields)
            }
        }
    }

    private fun isAlwaysPasswordKey(lowerKey: String): Boolean =
        lowerKey in PASSWORD_FIELD_KEYS || lowerKey.endsWith("_password")

    private fun isSensitiveKey(lowerKey: String): Boolean {
        if (lowerKey in setOf("url", "image_url", "cover", "cover_url", "avatar", "pic", "pic_url")) {
            return false
        }
        return SENSITIVE_FIELD_FRAGMENTS.any { lowerKey.contains(it) }
    }
}
