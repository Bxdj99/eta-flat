package com.gaeul.allin;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import com.gaeul.allin.json.JSONObject;

/** Inexact one-shot requests: delivery depends on Android and vendor policy. */
public class KeepAliveScheduler {
    public static final long INTERVAL_MS = 15L * 60L * 1000L;
    private static final int REQ_CODE = 3425;
    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("magpie_keepalive", Context.MODE_PRIVATE); }
    private static PendingIntent pending(Context c) {
        Intent i = new Intent(c, KeepAliveReceiver.class).setAction(KeepAliveReceiver.ACTION_TICK)
                .putExtra(KeepAliveReceiver.EXTRA_ALARM, true);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(c, REQ_CODE, i, flags);
    }
    static boolean pendingRequestFresh(String mode,long scheduled,long target,long now,long wallAge) {
        return "inexactOneShot".equals(mode) && scheduled>0 && now>=scheduled && target>scheduled && wallAge>=0
                && Math.abs(wallAge-(now-scheduled))<60000L
                // Allow normal inexact/Doze delay, but never trust cancelled alarm metadata forever.
                && (now<=target || now-target<=2L*INTERVAL_MS);
    }
    /**
     * Eta 内置场景下不再排 15 分钟闹钟。
     *
     * 网关是跑在 Eta 主进程内的前台服务，生命周期与 Eta 一致：Eta 常驻即网关常驻，
     * Eta 被杀则网关随之消失（此时闹钟也救不回来，因为 Receiver 未注册）。
     * 因此这里直接取消已有闹钟并不再排新的，避免每 15 分钟一次纯重复唤醒。
     * 冻结/卡死兜底由 GatewayService 内部 10 分钟心跳保证。
     */
    public static synchronized boolean schedule(Context c) {
        if (c == null) return false;
        if (!GatewayService.isGatewayEnabled(c)) { cancel(c); return false; }
        cancel(c);
        return false;
    }
    static synchronized void rearmAfterDelivery(Context c) {
        // 与 schedule() 一致：Eta 内置场景不再续排闹钟。
        if (c != null) cancel(c);
    }
    private static boolean request(Context c, long now) {
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am == null) { recordOutcome(c, "scheduleFailed", "AlarmManagerUnavailable"); return false; }
            long target = now + INTERVAL_MS;
            boolean usedExact = false;
            if (Build.VERSION.SDK_INT >= 31) {
                try {
                    java.lang.reflect.Method canExact = AlarmManager.class.getMethod("canScheduleExactAlarms");
                    Object allowed = canExact.invoke(am);
                    if (Boolean.TRUE.equals(allowed)) {
                        am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, target, pending(c));
                        usedExact = true;
                    }
                } catch (Throwable ignored) { }
            }
            if (!usedExact) {
                if (Build.VERSION.SDK_INT >= 23) am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, target, pending(c));
                else am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, target, pending(c));
            }
            long wall = System.currentTimeMillis();
            prefs(c).edit().putLong("scheduledAt", wall).putLong("scheduledElapsed", now)
                    .putLong("nextElapsed", target).putLong("nextRequestedAt", wall + INTERVAL_MS)
                    .putString("mode", usedExact ? "exactAllowIdle" : "inexactOneShot").apply();
            return true;
        } catch (Throwable t) {
            recordOutcome(c, "scheduleFailed", t.getClass().getSimpleName());
            Log.w("Magpie", "Alarm request failed: " + t.getClass().getSimpleName());
            return false;
        }
    }
    public static synchronized void cancel(Context c) {
        if (c == null) return;
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am != null) am.cancel(pending(c));
        } catch (Throwable ignored) { }
        prefs(c).edit().remove("scheduledAt").remove("scheduledElapsed").remove("nextElapsed")
                .remove("nextRequestedAt").remove("mode").apply();
    }
    public static void tickNow(Context c) {
        if (c == null) return;
        c.sendBroadcast(new Intent(c, KeepAliveReceiver.class).setAction(KeepAliveReceiver.ACTION_TICK));
    }
    static void recordCheck(Context c, boolean alive, int code) {
        prefs(c).edit().putLong("lastCheckAt", System.currentTimeMillis()).putBoolean("lastAlive", alive)
                .putInt("lastCode", code).putLong("lastOutcomeAt", System.currentTimeMillis())
                .putString("lastOutcome", alive ? "healthy" : "unhealthy")
                .putString("lastErrorType", "").apply();
    }
    static void recordOutcome(Context c, String outcome, String error) {
        prefs(c).edit().putString("lastOutcome", outcome).putString("lastErrorType", error)
                .putLong("lastOutcomeAt", System.currentTimeMillis()).apply();
    }
    static void recordRevive(Context c) {
        SharedPreferences p = prefs(c);
        p.edit().putInt("reviveCount", p.getInt("reviveCount", 0) + 1).apply();
    }

    static synchronized void recordHeartbeatGap(Context c, long gapSeconds) {
        if (c == null || gapSeconds <= 0L) return;
        try {
            SharedPreferences p = prefs(c);
            long now = System.currentTimeMillis();
            long lastAt = p.getLong("freezeLastAt", 0L);
            if (lastAt > 0L && now >= lastAt && now - lastAt < 120_000L) return;
            int prevCount = p.getInt("freezeSuspectedCount", 0);
            if (lastAt > now || (lastAt > 0L && now - lastAt >= 7L * 24L * 3600_000L)) prevCount = 0;
            p.edit()
                    .putInt("freezeSuspectedCount", prevCount + 1)
                    .putLong("freezeLastAt", now)
                    .putLong("freezeLastGapSeconds", gapSeconds)
                    .apply();
        } catch (Throwable ignored) { }
    }

    static synchronized void recordStartRestricted(Context c) {
        if (c == null) return;
        try {
            SharedPreferences p = prefs(c);
            long now = System.currentTimeMillis();
            long lastAt = p.getLong("startRestrictedLastAt", 0L);
            if (lastAt > 0L && (now - lastAt) < 60_000L) return;
            p.edit()
                    .putInt("startRestrictedCount", p.getInt("startRestrictedCount", 0) + 1)
                    .putLong("startRestrictedLastAt", now)
                    .apply();
        } catch (Throwable ignored) { }
    }

    static synchronized boolean dismissUpgradePrompt(Context c, int incidentCount) {
        if (c == null) return false;
        try {
            return prefs(c).edit()
                    .putLong("promptDismissedAt", System.currentTimeMillis())
                    .putInt("promptDismissedEventCount", Math.max(0, incidentCount))
                    .commit();
        } catch (Throwable ignored) {
            return false;
        }
    }

    static JSONObject freezeStatus(Context c) {
        JSONObject out = new JSONObject();
        if (c == null) return out;
        try {
            SharedPreferences p = prefs(c);
            long now = System.currentTimeMillis();
            long lastFreezeAt = p.getLong("freezeLastAt", 0L);
            int count = p.getInt("freezeSuspectedCount", 0);
            if (lastFreezeAt > now || (lastFreezeAt > 0L && now - lastFreezeAt >= 7L * 24L * 3600_000L)) {
                count = 0;
                lastFreezeAt = 0L;
            }
            out.put("suspectedCount", count);
            out.put("lastFreezeAt", lastFreezeAt);
            out.put("lastFreezeGapSeconds", lastFreezeAt == 0L ? 0L : p.getLong("freezeLastGapSeconds", 0L));
            out.put("lastFreezeAgeSeconds", lastFreezeAt > 0L ? Math.max(0L, (now - lastFreezeAt) / 1000L) : -1L);
            out.put("startRestrictedCount", p.getInt("startRestrictedCount", 0));
            out.put("lastStartRestrictedAt", p.getLong("startRestrictedLastAt", 0L));
            out.put("dismissedAt", p.getLong("promptDismissedAt", 0L));
            out.put("dismissedEventCount", p.getInt("promptDismissedEventCount", 0));
        } catch (Throwable ignored) { }
        return out;
    }
    public static JSONObject status(Context c) {
        JSONObject o = new JSONObject();
        try {
            SharedPreferences p = prefs(c);
            long at = p.getLong("scheduledAt", 0), check = p.getLong("lastCheckAt", 0);
            o.put("scheduled", at > 0); // persisted request, not proof of delivery
            o.put("mode", p.getString("mode", "unknown"));
            o.put("scheduledAt", at);
            o.put("nextRequestedAt", p.getLong("nextRequestedAt", 0));
            o.put("intervalSeconds", INTERVAL_MS / 1000);
            o.put("lastCheckAt", check);
            o.put("lastCheckAgeSeconds", check > 0 ? (System.currentTimeMillis() - check) / 1000 : -1);
            o.put("lastAlive", p.getBoolean("lastAlive", false));
            o.put("lastCode", p.getInt("lastCode", 0));
            o.put("reviveCount", p.getInt("reviveCount", 0));
            o.put("lastOutcome", p.getString("lastOutcome", ""));
            o.put("lastOutcomeAt", p.getLong("lastOutcomeAt", 0));
            o.put("lastErrorType", p.getString("lastErrorType", ""));
            o.put("serviceRunning", GatewayService.isRunning());
        } catch (Throwable ignored) { }
        return o;
    }
}
