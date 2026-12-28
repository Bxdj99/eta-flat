package io.github.mangi.eta.agent.inspect

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppInspectPolicyTest {
    @Test
    fun disabledAndRootlessRequestsAreRejected() {
        val disabled = AppInspectPolicy.evaluateAction(
            config = AppInspectConfig(enabled = false),
            rootAvailable = true,
            action = "view_tree",
            targetPackage = "com.coolapk.market",
        )
        assertTrue(disabled is AppInspectPolicy.Decision.Reject)
        assertEquals("APP_INSPECT_DISABLED", (disabled as AppInspectPolicy.Decision.Reject).code)

        val rootless = AppInspectPolicy.evaluateAction(
            config = AppInspectConfig(enabled = true),
            rootAvailable = false,
            action = "view_tree",
            targetPackage = "com.coolapk.market",
        )
        assertTrue(rootless is AppInspectPolicy.Decision.Reject)
        assertEquals("ROOT_REQUIRED", (rootless as AppInspectPolicy.Decision.Reject).code)
    }

    @Test
    fun advancedActionsRequireAcceptedRiskAndAdvancedTier() {
        val unaccepted = AppInspectConfig(
            enabled = true,
            tier = AppInspectTier.ADVANCED,
            advancedRiskAccepted = false,
        )
        assertEquals(AppInspectTier.STANDARD, unaccepted.effectiveTier)
        assertFalse(unaccepted.effectiveAllowSecureWindow)
        assertTrue(unaccepted.effectiveRedactSensitiveFields)

        val rejected = AppInspectPolicy.evaluateAction(
            config = unaccepted,
            rootAvailable = true,
            action = "inspect_object",
            targetPackage = "com.coolapk.market",
        )
        assertEquals("ADVANCED_TIER_REQUIRED", (rejected as AppInspectPolicy.Decision.Reject).code)

        val accepted = unaccepted.copy(advancedRiskAccepted = true)
        assertEquals(AppInspectTier.ADVANCED, accepted.effectiveTier)
        assertEquals(
            AppInspectPolicy.Decision.Allow,
            AppInspectPolicy.evaluateAction(
                config = accepted,
                rootAvailable = true,
                action = "find_instances",
                targetPackage = "com.coolapk.market",
            ),
        )
    }

    @Test
    fun sensitivePackagesAreBlockedByDefaultAndExemptedOnlyInAdvancedAllowList() {
        val standard = AppInspectConfig(enabled = true, tier = AppInspectTier.STANDARD)
        val blocked = AppInspectPolicy.evaluateAction(
            config = standard,
            rootAvailable = true,
            action = "view_tree",
            targetPackage = "com.eg.android.AlipayGphone",
        )
        assertEquals("SENSITIVE_PACKAGE_BLOCKED", (blocked as AppInspectPolicy.Decision.Reject).code)

        val standardWithFakeAllow = standard.copy(customAllowedPackages = setOf("com.eg.android.AlipayGphone"))
        assertTrue(AppInspectPolicy.isPackageBlocked("com.eg.android.AlipayGphone", standardWithFakeAllow))

        val advancedWithAllow = AppInspectConfig(
            enabled = true,
            tier = AppInspectTier.ADVANCED,
            advancedRiskAccepted = true,
            customAllowedPackages = setOf("com.eg.android.AlipayGphone"),
        )
        assertFalse(AppInspectPolicy.isPackageBlocked("com.eg.android.AlipayGphone", advancedWithAllow))
        assertTrue(
            AppInspectPolicy.isPackageBlocked(
                "com.coolapk.market",
                advancedWithAllow.copy(customBlockedPackages = setOf("com.coolapk.market")),
            ),
        )
    }

    @Test
    fun redactionMasksSecretsAndPasswordsWhilePreservingPublicUrls() {
        val raw = JSONObject()
            .put("ok", true)
            .put("items", JSONArray().put(
                JSONObject()
                    .put("title", "酷安热帖")
                    .put("pic_url", "https://image.coolapk.com/feed/123.jpg")
                    .put("access_token", "secret-token-value")
                    .put("password", "123456"),
            ))
        val redacted = AppInspectPolicy.redactJson(raw, redactSensitiveFields = true)
        val item = redacted.getJSONArray("items").getJSONObject(0)
        assertEquals("酷安热帖", item.getString("title"))
        assertEquals("https://image.coolapk.com/feed/123.jpg", item.getString("pic_url"))
        assertEquals("[REDACTED]", item.getString("access_token"))
        assertEquals("[REDACTED_PASSWORD]", item.getString("password"))

        val unredactedTokens = AppInspectPolicy.redactJson(raw, redactSensitiveFields = false)
            .getJSONArray("items").getJSONObject(0)
        assertEquals("secret-token-value", unredactedTokens.getString("access_token"))
        assertEquals("[REDACTED_PASSWORD]", unredactedTokens.getString("password"))
    }
}
