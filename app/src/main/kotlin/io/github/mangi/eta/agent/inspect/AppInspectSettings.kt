package io.github.mangi.eta.agent.inspect

import android.content.SharedPreferences
import io.github.mangi.eta.config.Prefs
import org.json.JSONArray

internal enum class AppInspectTier(val wireValue: String) {
    STANDARD("standard"),
    ADVANCED("advanced"),
    ;

    companion object {
        fun fromWireValue(raw: String?): AppInspectTier =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) } ?: STANDARD
    }
}

internal data class AppInspectConfig(
    val enabled: Boolean = false,
    val tier: AppInspectTier = AppInspectTier.STANDARD,
    val advancedRiskAccepted: Boolean = false,
    val allowSecureWindow: Boolean = false,
    val redactSensitiveFields: Boolean = true,
    val customBlockedPackages: Set<String> = emptySet(),
    val customAllowedPackages: Set<String> = emptySet(),
) {
    /** 仅当用户在得知风险并明确确认后，高级档才真正生效；否则自动降回标准档。 */
    val effectiveTier: AppInspectTier
        get() = if (tier == AppInspectTier.ADVANCED && advancedRiskAccepted) {
            AppInspectTier.ADVANCED
        } else {
            AppInspectTier.STANDARD
        }

    val effectiveAllowSecureWindow: Boolean
        get() = effectiveTier == AppInspectTier.ADVANCED && allowSecureWindow

    val effectiveRedactSensitiveFields: Boolean
        get() = if (effectiveTier == AppInspectTier.STANDARD) true else redactSensitiveFields

    companion object {
        fun fromPreferences(preferences: SharedPreferences?): AppInspectConfig {
            if (preferences == null) return AppInspectConfig()
            val enabled = runCatching {
                preferences.getBoolean(
                    Prefs.Keys.AGENT_APP_INSPECT_ENABLED,
                    Prefs.Keys.BOOLEAN_DEFAULTS.getValue(Prefs.Keys.AGENT_APP_INSPECT_ENABLED),
                )
            }.getOrDefault(false)
            val tier = AppInspectTier.fromWireValue(
                Prefs.getLocalString(Prefs.Keys.AGENT_APP_INSPECT_TIER, "standard", preferences),
            )
            val riskAccepted = runCatching {
                preferences.getBoolean(Prefs.Keys.AGENT_APP_INSPECT_ADVANCED_RISK_ACCEPTED, false)
            }.getOrDefault(false)
            val allowSecure = runCatching {
                preferences.getBoolean(Prefs.Keys.AGENT_APP_INSPECT_ALLOW_SECURE_WINDOW, false)
            }.getOrDefault(false)
            val redactSensitive = runCatching {
                preferences.getBoolean(Prefs.Keys.AGENT_APP_INSPECT_REDACT_SENSITIVE_FIELDS, true)
            }.getOrDefault(true)
            val blocked = decodePackageSet(
                Prefs.getLocalString(Prefs.Keys.AGENT_APP_INSPECT_BLOCKED_PACKAGES_JSON, "[]", preferences),
            )
            val allowed = decodePackageSet(
                Prefs.getLocalString(Prefs.Keys.AGENT_APP_INSPECT_ALLOWED_PACKAGES_JSON, "[]", preferences),
            )
            return AppInspectConfig(
                enabled = enabled,
                tier = tier,
                advancedRiskAccepted = riskAccepted,
                allowSecureWindow = allowSecure,
                redactSensitiveFields = redactSensitive,
                customBlockedPackages = blocked,
                customAllowedPackages = allowed,
            )
        }

        fun saveToPreferences(preferences: SharedPreferences, config: AppInspectConfig): Boolean =
            runCatching {
                preferences.edit()
                    .putBoolean(Prefs.Keys.AGENT_APP_INSPECT_ENABLED, config.enabled)
                    .putString(Prefs.Keys.AGENT_APP_INSPECT_TIER, config.tier.wireValue)
                    .putBoolean(Prefs.Keys.AGENT_APP_INSPECT_ADVANCED_RISK_ACCEPTED, config.advancedRiskAccepted)
                    .putBoolean(Prefs.Keys.AGENT_APP_INSPECT_ALLOW_SECURE_WINDOW, config.allowSecureWindow)
                    .putBoolean(Prefs.Keys.AGENT_APP_INSPECT_REDACT_SENSITIVE_FIELDS, config.redactSensitiveFields)
                    .putString(
                        Prefs.Keys.AGENT_APP_INSPECT_BLOCKED_PACKAGES_JSON,
                        encodePackageSet(config.customBlockedPackages),
                    )
                    .putString(
                        Prefs.Keys.AGENT_APP_INSPECT_ALLOWED_PACKAGES_JSON,
                        encodePackageSet(config.customAllowedPackages),
                    )
                    .commit()
            }.getOrDefault(false)

        fun decodePackageSet(rawJson: String?): Set<String> {
            if (rawJson.isNullOrBlank()) return emptySet()
            return runCatching {
                val arr = JSONArray(rawJson)
                buildSet(arr.length()) {
                    for (i in 0 until arr.length()) {
                        val pkg = arr.optString(i).trim()
                        if (pkg.isNotEmpty()) add(pkg)
                    }
                }
            }.getOrDefault(emptySet())
        }

        fun encodePackageSet(packages: Set<String>): String =
            JSONArray(packages.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()).toString()

        fun parsePackageInput(rawText: String): Set<String> =
            rawText.split(',', '\n', '\r', ';', ' ')
                .map { it.trim() }
                .filter { it.isNotEmpty() && '.' in it }
                .toSet()
    }
}
