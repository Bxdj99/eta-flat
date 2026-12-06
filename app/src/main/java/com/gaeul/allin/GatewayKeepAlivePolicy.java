package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;

/**
 * Pure-JVM policy engine for local gateway keep-alive diagnostics, freeze detection,
 * and non-intrusive permission upgrade prompts.
 */
final class GatewayKeepAlivePolicy {
    // Eta 内置场景：网关随主进程常驻，无需 45 秒高频自检。
    // 拉长到 10 分钟，仅保留冻结/卡死兜底；冻结阈值按 max(180s, 间隔*3) 自动放大。
    static final long STEADY_PROBE_INTERVAL_MS = 10L * 60_000L;
    static final long LOCK_IDLE_GRACE_MS = 10_000L;
    static final long LOCK_SAFETY_TIMEOUT_MS = 10L * 60_000L;
    static final long FREEZE_GAP_THRESHOLD_MS = 180_000L;
    static final long MAX_PLAUSIBLE_GAP_MS = 24L * 3600_000L;
    static final long PROMPT_COOLDOWN_MS = 24L * 3600_000L;
    static final int PROMPT_WORSENING_DELTA = 2;

    private GatewayKeepAlivePolicy() {}

    static final class HeartbeatEvaluation {
        final boolean freezeDetected;
        final long gapSeconds;

        HeartbeatEvaluation(boolean freezeDetected, long gapSeconds) {
            this.freezeDetected = freezeDetected;
            this.gapSeconds = gapSeconds;
        }
    }

    /**
     * Detects whether a live service missed scheduling beyond expected periodic cadence.
     * The caller uses monotonic uptime so device deep sleep does not count as a missed heartbeat.
     */
    static HeartbeatEvaluation evaluateHeartbeatGap(
            boolean enabled, boolean foreground, long previousElapsedMs, long nowElapsedMs,
            long expectedIntervalMs) {
        if (!enabled || !foreground || previousElapsedMs <= 0L || nowElapsedMs <= previousElapsedMs) {
            return new HeartbeatEvaluation(false, 0L);
        }
        long deltaMs = nowElapsedMs - previousElapsedMs;
        long thresholdMs = Math.max(FREEZE_GAP_THRESHOLD_MS, expectedIntervalMs * 3L);
        if (deltaMs >= thresholdMs && deltaMs <= MAX_PLAUSIBLE_GAP_MS) {
            return new HeartbeatEvaluation(true, deltaMs / 1000L);
        }
        return new HeartbeatEvaluation(false, deltaMs / 1000L);
    }

    static final class Snapshot {
        boolean gatewayEnabled = true;
        boolean serviceRunning = true;
        boolean foregroundStarted = true;
        boolean notificationsKnown;
        boolean notificationsOk = true;
        boolean channelBlocked;
        boolean batteryKnown;
        boolean batteryIgnored = true;
        boolean backgroundRestrictedKnown;
        boolean backgroundRestricted;
        boolean dataSaverKnown;
        boolean dataSaverRestricted;
        boolean powerSaveActive;
        boolean audioEnabled;
        boolean audioPlaying;
        boolean accessibilityEnabled;
        boolean accessibilityRunning;
        boolean startRestricted;
        boolean foregroundStartFailed;
        int suspectedFreezeCount;
        int startRestrictedCount;
        int externalUnfreezeCount;
        long lastFreezeAt;
        long lastFreezeGapSeconds;
        long dismissedAt;
        int dismissedEventCount;
        long now;
    }

    static Snapshot snapshotFrom(
            JSONObject permissions, JSONObject health, JSONObject watchdog,
            JSONObject freezeStats, long now) {
        Snapshot s = new Snapshot();
        s.now = now;
        JSONObject p = permissions == null ? new JSONObject() : permissions;
        JSONObject noti = p.optJSONObject("notifications");
        if (noti != null) {
            s.notificationsKnown = noti.optBoolean("known", false);
            s.notificationsOk = !s.notificationsKnown || noti.optBoolean("ok", false);
            s.channelBlocked = noti.optBoolean("channelBlocked", false);
            if (s.channelBlocked) s.notificationsOk = false;
        }
        JSONObject batt = p.optJSONObject("battery");
        if (batt != null) {
            s.batteryKnown = batt.optBoolean("known", false);
            s.batteryIgnored = !s.batteryKnown || batt.optBoolean("ignored", false);
        }
        JSONObject bg = p.optJSONObject("backgroundRestricted");
        if (bg != null) {
            s.backgroundRestrictedKnown = bg.optBoolean("known", false);
            s.backgroundRestricted = s.backgroundRestrictedKnown && bg.optBoolean("restricted", false);
        }
        JSONObject ds = p.optJSONObject("dataSaver");
        if (ds != null) {
            s.dataSaverKnown = ds.optBoolean("known", false);
            s.dataSaverRestricted = s.dataSaverKnown && ds.optBoolean("restricted", false);
        }
        JSONObject ps = p.optJSONObject("powerSave");
        if (ps != null) {
            s.powerSaveActive = ps.optBoolean("active", false);
        }
        JSONObject ka = p.optJSONObject("backgroundKeepAlive");
        if (ka != null) {
            s.audioEnabled = ka.optBoolean("audioEnabled", false);
            s.audioPlaying = ka.optBoolean("audioPlaying", false);
        }
        JSONObject acc = p.optJSONObject("accessibility");
        if (acc != null) {
            s.accessibilityEnabled = acc.optBoolean("enabled", false);
            s.accessibilityRunning = acc.optBoolean("running", false);
        }
        if (health != null) {
            s.gatewayEnabled = health.optBoolean("enabled", true);
            s.foregroundStarted = health.optBoolean("foreground", true);
            String ph = health.optString("phase", "");
            String err = health.optString("errorType", "");
            s.foregroundStartFailed = "foregroundStartFailed".equals(ph) || err.contains("ForegroundService");
            s.startRestricted = "startRestricted".equals(ph) || !health.optString("foregroundStartError", "").isEmpty();
            s.serviceRunning = health.optBoolean("listenerAlive", true) || "healthy".equals(ph);
        }
        if (watchdog != null && watchdog.optBoolean("reportedTargetMatches", false)) {
            s.externalUnfreezeCount = Math.max(0, watchdog.optInt("unfreezeCount", 0));
        }
        if (freezeStats != null) {
            s.suspectedFreezeCount = Math.max(0, freezeStats.optInt("suspectedCount", 0));
            s.startRestrictedCount = Math.max(0, freezeStats.optInt("startRestrictedCount", 0));
            s.lastFreezeAt = Math.max(0L, freezeStats.optLong("lastFreezeAt", 0L));
            s.lastFreezeGapSeconds = Math.max(0L, freezeStats.optLong("lastFreezeGapSeconds", 0L));
            s.dismissedAt = Math.max(0L, freezeStats.optLong("dismissedAt", 0L));
            s.dismissedEventCount = Math.max(0, freezeStats.optInt("dismissedEventCount", 0));
        }
        return s;
    }

    static JSONObject evaluateUpgradePrompt(Snapshot s) {
        JSONObject out = new JSONObject();
        if (s == null || !s.gatewayEnabled) {
            out.put("shouldPrompt", false);
            out.put("severity", "none");
            out.put("missingItems", new JSONArray());
            out.put("reasons", new JSONArray());
            return out;
        }

        JSONArray missing = new JSONArray();
        boolean hasHardBlock = false;
        boolean hasBatteryGap = false;

        if (!s.notificationsOk || s.channelBlocked) {
            hasHardBlock = true;
            missing.put(new JSONObject()
                    .put("id", s.channelBlocked ? "channel" : "notifications")
                    .put("title", s.channelBlocked ? "常驻通知渠道被屏蔽" : "开启应用通知权限")
                    .put("desc", s.channelBlocked
                            ? "All In 网关通知渠道已被关闭，Android 与国产系统会把无通知前台服务降级或冻结。"
                            : "Android 13+ 关闭通知会导致常驻网关通知不可见，ROM 会优先冻结该后台服务。")
                    .put("actionType", "settings")
                    .put("target", s.channelBlocked ? "channel" : "notifications")
                    .put("priority", "required"));
        }
        if (s.backgroundRestrictedKnown && s.backgroundRestricted) {
            hasHardBlock = true;
            missing.put(new JSONObject()
                    .put("id", "powersave")
                    .put("title", "解除「禁止后台运行」限制")
                    .put("desc", "系统当前明确将 All In 标记为后台受限，退到后台即会被冻结线程与网络。请在电池策略改为「无限制 / 允许完全后台行为」。")
                    .put("actionType", "settings")
                    .put("target", "powersave")
                    .put("priority", "required"));
        }
        if (s.batteryKnown && !s.batteryIgnored) {
            hasBatteryGap = true;
            missing.put(new JSONObject()
                    .put("id", "battery")
                    .put("title", "加入电池优化白名单")
                    .put("desc", "未加入 Doze 白名单时，息屏或退后台后系统会限制定时唤醒并拒绝后台重启前台服务。")
                    .put("actionType", "settings")
                    .put("target", "battery")
                    .put("priority", "required"));
        }
        if (s.dataSaverKnown && s.dataSaverRestricted) {
            hasHardBlock = true;
            missing.put(new JSONObject()
                    .put("id", "datasaver")
                    .put("title", "允许不受限制使用后台流量")
                    .put("desc", "系统省流量模式已拦截本应用后台出站联网，退后台后所有模型请求将直接失败。")
                    .put("actionType", "settings")
                    .put("target", "datasaver")
                    .put("priority", "required"));
        }

        boolean hasActiveEnhancedKeepAlive = s.audioEnabled || s.accessibilityEnabled;
        if (!s.audioEnabled) {
            missing.put(new JSONObject()
                    .put("id", "audio")
                    .put("title", "开启 MediaSession 音频保活（推荐）")
                    .put("desc", "以标准媒体会话+极微幅音频维持后台优先级，不显示任何屏幕浮窗（对通话会自动暂停退让）。")
                    .put("actionType", "toggle_audio")
                    .put("target", "audio")
                    .put("priority", "recommended"));
        }
        if (!s.accessibilityEnabled) {
            missing.put(new JSONObject()
                    .put("id", "accessibility")
                    .put("title", "开启无障碍防冻结通道（可选）")
                    .put("desc", "仅作为系统高信任度绑定服务防止国产 ROM 墓碑冻结，不读取任何屏幕或输入内容。")
                    .put("actionType", "settings")
                    .put("target", "accessibility")
                    .put("priority", "optional"));
        }

        int totalIncidents = s.suspectedFreezeCount + s.startRestrictedCount + s.externalUnfreezeCount
                + (s.startRestricted || s.foregroundStartFailed ? 1 : 0);
        boolean frequentOrLongFreeze = s.suspectedFreezeCount >= 2
                || s.lastFreezeGapSeconds >= FREEZE_GAP_THRESHOLD_MS / 1000L
                || s.externalUnfreezeCount >= 1
                || s.startRestrictedCount >= 1
                || s.startRestricted
                || s.foregroundStartFailed
                || (hasBatteryGap && (s.suspectedFreezeCount >= 1 || s.externalUnfreezeCount >= 1));

        JSONArray reasons = new JSONArray();
        if (s.suspectedFreezeCount > 0 || s.lastFreezeGapSeconds >= FREEZE_GAP_THRESHOLD_MS / 1000L) {
            reasons.put("检测到后台线程曾发生连续停滞/冻结 " + Math.max(1, s.suspectedFreezeCount)
                    + " 次" + (s.lastFreezeGapSeconds > 0 ? "（最近一次中断约 " + formatDuration(s.lastFreezeGapSeconds) + "）" : ""));
        }
        if (s.externalUnfreezeCount > 0) {
            reasons.put("守护记录发现过 " + s.externalUnfreezeCount + " 次系统冻结与解冻");
        }
        if (s.startRestricted || s.foregroundStartFailed || s.startRestrictedCount > 0) {
            reasons.put("系统曾拦截前台服务启动或后台拉活");
        }
        if (s.backgroundRestrictedKnown && s.backgroundRestricted) {
            reasons.put("系统「禁止后台运行」限制当前处于生效状态");
        }
        if (s.dataSaverKnown && s.dataSaverRestricted) {
            reasons.put("系统正在拦截后台联网（流量节省程序）");
        }
        if (!s.notificationsOk || s.channelBlocked) {
            reasons.put(s.channelBlocked ? "网关通知渠道被屏蔽" : "通知权限未开启");
        }
        if (hasBatteryGap && reasons.length() > 0) {
            reasons.put("电池优化白名单尚未授予");
        }

        boolean urgentCause = hasHardBlock || frequentOrLongFreeze;
        boolean canEscalateHigher = !hasActiveEnhancedKeepAlive || (frequentOrLongFreeze && !s.accessibilityEnabled);
        boolean hasSomethingToElevate = missing.length() > 0 && (hasHardBlock || hasBatteryGap || canEscalateHigher);
        boolean rawShouldPrompt = urgentCause && hasSomethingToElevate;

        boolean suppressedByCooldown = false;
        if (rawShouldPrompt && s.dismissedAt > 0L && s.now >= s.dismissedAt
                && (s.now - s.dismissedAt) < PROMPT_COOLDOWN_MS) {
            int newIncidents = totalIncidents - s.dismissedEventCount;
            if (newIncidents < PROMPT_WORSENING_DELTA) {
                suppressedByCooldown = true;
            }
        }

        boolean shouldPrompt = rawShouldPrompt && !suppressedByCooldown;
        String severity = hasHardBlock || s.suspectedFreezeCount >= 2 || s.startRestricted || s.foregroundStartFailed
                ? "critical" : (shouldPrompt ? "warn" : "none");

        String headline = s.suspectedFreezeCount > 0 || s.externalUnfreezeCount > 0
                ? "检测到网关在后台多次被系统冻结"
                : hasHardBlock
                ? "检测到系统后台限制，网关可能随时断联"
                : "建议提升后台防冻结权限";
        String detail = reasons.length() > 0
                ? "系统当前限制了网关在后台持续运行；如果不提升以下权限，息屏或切到其他客户端后网关会无响应。"
                : "建议完善以下权限配置以稳定后台服务。";

        out.put("shouldPrompt", shouldPrompt);
        out.put("suppressedByCooldown", suppressedByCooldown);
        out.put("rawEligible", rawShouldPrompt);
        out.put("severity", severity);
        out.put("headline", headline);
        out.put("detail", detail);
        out.put("totalIncidents", totalIncidents);
        out.put("reasons", reasons);
        out.put("missingItems", missing);
        return out;
    }

    private static String formatDuration(long sec) {
        if (sec < 60L) return sec + " 秒";
        if (sec < 3600L) return Math.max(1L, sec / 60L) + " 分钟";
        return (sec / 3600L) + " 小时";
    }
}
