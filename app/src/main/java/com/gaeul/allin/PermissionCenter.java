package com.gaeul.allin;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;

import com.gaeul.allin.json.JSONObject;

import java.lang.reflect.Method;

/**
 * 权限与保活中心。
 *
 * 背景：网关是常驻 HTTP 服务，一旦被系统冻结（进程所有线程停在 do_freezer_trap），
 * 端口虽仍处于 LISTEN 状态，但任何请求都不会被处理，表现为"网关突然不响应"。
 * 要避免被冻结，需要同时满足：
 *   1. 前台服务声明了正确的 foregroundServiceType（Android 14+ 要求，否则拿不到 FGS 豁免）
 *   2. 通知没有被用户关闭（FGS 通知被抑制时，部分 ROM 会降级该服务的优先级）
 *   3. 应用在电池优化白名单内（ColorOS / MIUI 等还会额外做"应用冻结""后台限制"）
 *
 * 本类负责：查询上述状态，以及跳转到对应的系统设置页让用户自己开。
 * 注意：工程用的是精简版 android.jar，areNotificationsEnabled / isIgnoringBatteryOptimizations
 * 等新 API 在编译期不存在，因此全部走反射，缺失时按"未知"处理而不是崩溃。
 */
public class PermissionCenter {

    /** 系统设置页的 action 常量（精简 android.jar 里没有 Settings 类，直接用字符串） */
    private static final String ACTION_APP_NOTIFICATION_SETTINGS = "android.settings.APP_NOTIFICATION_SETTINGS";
    private static final String ACTION_CHANNEL_NOTIFICATION_SETTINGS = "android.settings.CHANNEL_NOTIFICATION_SETTINGS";
    private static final String ACTION_APPLICATION_DETAILS_SETTINGS = "android.settings.APPLICATION_DETAILS_SETTINGS";
    private static final String ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS = "android.settings.IGNORE_BATTERY_OPTIMIZATION_SETTINGS";
    private static final String ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS = "android.settings.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS";
    private static final String ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS = "android.settings.IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS";
    private static final String EXTRA_APP_PACKAGE = "android.provider.extra.APP_PACKAGE";
    private static final String EXTRA_CHANNEL_ID = "android.provider.extra.CHANNEL_ID";
    static final String PRIMARY_CHANNEL_ID = "magpie_pocket_channel_v2";
    static final String LEGACY_CHANNEL_ID = "magpie_pocket_channel";

    static String gatewayChannelId(Context context) {
        if (context != null && Build.VERSION.SDK_INT >= 26) {
            try {
                android.app.NotificationManager nm = context.getSystemService(android.app.NotificationManager.class);
                if (nm != null && nm.getNotificationChannel(PRIMARY_CHANNEL_ID) == null) {
                    android.app.NotificationChannel old = nm.getNotificationChannel(LEGACY_CHANNEL_ID);
                    if (old != null && old.getImportance() == android.app.NotificationManager.IMPORTANCE_NONE) return LEGACY_CHANNEL_ID;
                }
            } catch (RuntimeException ignored) { }
        }
        return PRIMARY_CHANNEL_ID;
    }

    /**
     * 采集当前权限状态。
     * 返回值字段：
     *   notifications.granted  —— 通知是否可用（false 时 FGS 通知会被吞掉）
     *   notifications.runtime  —— POST_NOTIFICATIONS 运行时权限是否授予（Android 13+）
     *   battery.ignored        —— 是否已在电池优化白名单
     *   foregroundService.type —— 服务实际使用的 foregroundServiceType 位掩码
     *   foregroundService.ok   —— 是否满足"有类型"这一前提
     *   frozen                 —— 进程当前是否被冻结（由调用方补充，这里留空）
     */
    public static JSONObject status(Context ctx) {
        JSONObject out = new JSONObject();
        if (ctx == null) return out;
        String pkg = ctx.getPackageName();

        // ---------- 通知（含具体网关通知渠道检查） ----------
        JSONObject noti = new JSONObject();
        boolean granted = false;
        boolean notificationKnown = false;
        boolean runtime = true;
        int importance = -1;
        int channelImportance = -1;
        boolean channelBlocked = false;
        String activeChannelId = gatewayChannelId(ctx);
        try {
            Object nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                try {
                    Method m = nm.getClass().getMethod("areNotificationsEnabled");
                    Object r = m.invoke(nm);
                    if (r instanceof Boolean) { granted = ((Boolean) r).booleanValue(); notificationKnown = true; }
                } catch (Throwable ignored) {
                }
                try {
                    Method m = nm.getClass().getMethod("getImportance");
                    Object r = m.invoke(nm);
                    if (r instanceof Integer) importance = ((Integer) r).intValue();
                } catch (Throwable ignored) {
                }
                if (Build.VERSION.SDK_INT >= 26) {
                    try {
                        Method getChannel = nm.getClass().getMethod("getNotificationChannel", String.class);
                        Object ch = getChannel.invoke(nm, activeChannelId);
                        if (ch == null) {
                            ch = getChannel.invoke(nm, LEGACY_CHANNEL_ID);
                            if (ch != null) activeChannelId = LEGACY_CHANNEL_ID;
                        }
                        if (ch != null) {
                            Object imp = ch.getClass().getMethod("getImportance").invoke(ch);
                            if (imp instanceof Integer) {
                                channelImportance = ((Integer) imp).intValue();
                                if (channelImportance == 0) channelBlocked = true;
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            // Android 13+ 的运行时权限，未授予时通知一律被丢弃
            if (Build.VERSION.SDK_INT >= 33) {
                runtime = ctx.checkCallingOrSelfPermission("android.permission.POST_NOTIFICATIONS")
                        == android.content.pm.PackageManager.PERMISSION_GRANTED;
                if (!runtime) { granted = false; notificationKnown = true; }
            }
        } catch (Throwable ignored) {
        }
        if (channelBlocked) { granted = false; notificationKnown = true; }
        put(noti, "known", notificationKnown);
        put(noti, "granted", granted);
        put(noti, "runtime", runtime);
        put(noti, "importance", importance);
        put(noti, "channelImportance", channelImportance);
        put(noti, "channelBlocked", channelBlocked);
        put(noti, "channelId", activeChannelId);
        put(noti, "ok", notificationKnown && granted && !channelBlocked);
        put(out, "notifications", noti);

        // ---------- 电池优化白名单 ----------
        JSONObject battery = new JSONObject();
        boolean ignored = false;
        boolean known = false;
        try {
            Object pm = ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                Method m = pm.getClass().getMethod("isIgnoringBatteryOptimizations", String.class);
                Object r = m.invoke(pm, new Object[]{pkg});
                if (r instanceof Boolean) {
                    ignored = ((Boolean) r).booleanValue();
                    known = true;
                }
            }
        } catch (Throwable ignored2) {
        }
        put(battery, "ignored", ignored);
        put(battery, "known", known);
        put(battery, "ok", known && ignored);
        put(out, "battery", battery);

        // ---------- 系统后台运行限制 (API 28+ isBackgroundRestricted) ----------
        JSONObject bgRestricted = new JSONObject();
        boolean bgKnown = false;
        boolean restricted = false;
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                Object am = ctx.getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    Method m = am.getClass().getMethod("isBackgroundRestricted");
                    Object r = m.invoke(am);
                    if (r instanceof Boolean) {
                        restricted = ((Boolean) r).booleanValue();
                        bgKnown = true;
                    }
                }
            } catch (Throwable ignored3) {
            }
        }
        put(bgRestricted, "known", bgKnown);
        put(bgRestricted, "restricted", restricted);
        put(bgRestricted, "ok", bgKnown && !restricted);
        put(out, "backgroundRestricted", bgRestricted);

        // ---------- 流量节省程序 / 后台流量限制 (API 24+) ----------
        JSONObject dataSaver = new JSONObject();
        boolean dsKnown = false;
        int dsStatus = -1;
        boolean dsRestricted = false;
        if (Build.VERSION.SDK_INT >= 24) {
            try {
                Object cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    Method m = cm.getClass().getMethod("getRestrictBackgroundStatus");
                    Object r = m.invoke(cm);
                    if (r instanceof Integer) {
                        dsStatus = ((Integer) r).intValue();
                        dsKnown = true;
                        dsRestricted = (dsStatus == 3); // ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
                    }
                }
            } catch (Throwable ignored4) {
            }
        }
        put(dataSaver, "known", dsKnown);
        put(dataSaver, "status", dsStatus);
        put(dataSaver, "restricted", dsRestricted);
        put(dataSaver, "ok", dsKnown && !dsRestricted);
        put(out, "dataSaver", dataSaver);

        // ---------- 全局省电模式 ----------
        JSONObject powerSave = new JSONObject();
        boolean psKnown = false;
        boolean psActive = false;
        try {
            Object pm = ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                Method m = pm.getClass().getMethod("isPowerSaveMode");
                Object r = m.invoke(pm);
                if (r instanceof Boolean) {
                    psActive = ((Boolean) r).booleanValue();
                    psKnown = true;
                }
            }
        } catch (Throwable ignored5) {
        }
        put(powerSave, "known", psKnown);
        put(powerSave, "active", psActive);
        put(out, "powerSave", powerSave);

        // ---------- 可选无障碍防冻结通道 ----------
        JSONObject acc = new JSONObject();
        boolean accEnabled = KeepAliveAccessibilityService.isEnabledInSettings(ctx);
        boolean accRunning = KeepAliveAccessibilityService.isConnected();
        put(acc, "enabled", accEnabled);
        put(acc, "running", accRunning);
        put(acc, "ok", accEnabled);
        put(out, "accessibility", acc);

        // ---------- 前台服务类型 ----------
        // 说明：该 ROM 的 ServiceInfo 只暴露 FOREGROUND_SERVICE_TYPE_* 常量，
        // 没有 foregroundServiceType 实例字段，反射读不到。
        // 于是改为采信服务启动时「带类型调用 startForeground 是否成功」这一真实结果，
        // 这比读 manifest 元数据更贴近实际运行状态。
        JSONObject fgs = new JSONObject();
        int typeMask = GatewayService.foregroundTypeMask();
        boolean typed = GatewayService.isTypedForeground();
        put(fgs, "type", typeMask);
        put(fgs, "name", GatewayService.foregroundTypeName());
        put(fgs, "expectedName", ForegroundServicePolicy.name(ForegroundServicePolicy.typeForSdk(
                Build.VERSION.SDK_INT, BackgroundKeepAlive.audioEnabled(ctx))));
        put(fgs, "typed", typed);
        put(fgs, "ok", Build.VERSION.SDK_INT < 29 ? GatewayService.isForegroundStarted() : typed);
        put(fgs, "source", "runtime");
        if (Build.VERSION.SDK_INT >= 29 && !typed && GatewayService.isRunning()) {
            put(fgs, "error", "typed-start-foreground-failed");
        }
        put(out, "foregroundService", fgs);

        // ---------- 自启动 / 省电策略 ----------
        // 这两项在 MIUI/HyperOS 上没有任何公开 API 可读：自启动开关存在
        // com.miui.securitycenter 的私有数据库里，应用级省电策略存在
        // com.miui.powerkeeper 里，普通应用身份都读不到。
        //
        // 无公开接口时只记录用户确认，不能推断系统设置：
        //   acked   —— 用户点过「我已设置」
        //   ok      —— 未经系统验证时为 false
        JSONObject auto = new JSONObject();
        boolean autoAck = isAcked(ctx, "autostart");
        put(auto, "detectable", false);
        put(auto, "acked", autoAck);
        put(auto, "ackedAt", ackedAt(ctx, "autostart"));
        put(auto, "verified", false);
        put(auto, "status", autoAck ? "user_confirmed" : "unknown");
        put(auto, "ok", false);
        put(out, "autostart", auto);

        JSONObject powersave = new JSONObject();
        boolean psAck = isAcked(ctx, "powersave");
        put(powersave, "detectable", false);
        put(powersave, "acked", psAck);
        put(powersave, "ackedAt", ackedAt(ctx, "powersave"));
        put(powersave, "verified", false);
        put(powersave, "status", psAck ? "user_confirmed" : "unknown");
        put(powersave, "ok", false);
        put(out, "powersave", powersave);

        put(out, "backgroundKeepAlive", BackgroundKeepAlive.status(ctx));
        put(out, "manufacturer", Build.MANUFACTURER);
        put(out, "brand", Build.BRAND);
        put(out, "sdk", Build.VERSION.SDK_INT);
        put(out, "packageName", pkg);
        put(out, "rom", brandFamily(Build.MANUFACTURER, Build.BRAND));
        return out;
    }

    // ===== 用户确认状态 =====
    // 自启动 / 省电策略都读不到，只能由用户自己确认过一次并记下来。

    private static final String PREFS = "magpie_perms";

    public static boolean isAcked(Context ctx, String target) {
        if (ctx == null || target == null) return false;
        try {
            return ctx.getSharedPreferences(PREFS, 0).getBoolean("ack_" + target, false);
        } catch (Throwable e) {
            return false;
        }
    }

    public static long ackedAt(Context ctx, String target) {
        if (ctx == null || target == null) return 0L;
        try {
            return ctx.getSharedPreferences(PREFS, 0).getLong("ackAt_" + target, 0L);
        } catch (Throwable e) {
            return 0L;
        }
    }

    public static boolean setAck(Context ctx, String target, boolean on) {
        if (ctx == null || target == null) return false;
        try {
            ctx.getSharedPreferences(PREFS, 0).edit()
                    .putBoolean("ack_" + target, on)
                    .putLong("ackAt_" + target, on ? System.currentTimeMillis() : 0L)
                    .commit();
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    public static String brandFamily(String manufacturer, String brand) {
        String[] values = {brand, manufacturer};
        for (String value : values) {
            String v = value == null ? "" : value.trim().toLowerCase(java.util.Locale.ROOT);
            if (v.equals("xiaomi") || v.equals("redmi") || v.equals("poco")) return "miui";
            if (v.equals("oppo") || v.equals("oneplus") || v.equals("realme")) return "coloros";
            if (v.equals("vivo") || v.equals("iqoo")) return "vivo";
            if (v.equals("huawei")) return "huawei";
            if (v.equals("honor")) return "honor";
            if (v.equals("samsung")) return "samsung";
        }
        return "other";
    }

    public static boolean isMiui() {
        return "miui".equals(brandFamily(Build.MANUFACTURER, Build.BRAND));
    }

    private static void put(JSONObject o, String k, Object v) {
        try {
            o.put(k, v);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 跳转到与 target 对应的系统设置页。
     * @param target notifications / battery / app / autostart
     * @return 是否成功唤起了某个页面
     */
    public static boolean openSettings(Context ctx, String target) {
        if (ctx == null) return false;
        String pkg = ctx.getPackageName();
        String t = (target == null) ? "" : target.trim().toLowerCase();

        if ("channel".equals(t)) {
            if (Build.VERSION.SDK_INT >= 26) {
                try {
                    Intent i = new Intent(ACTION_CHANNEL_NOTIFICATION_SETTINGS);
                    i.putExtra(EXTRA_APP_PACKAGE, pkg);
                    i.putExtra(EXTRA_CHANNEL_ID, gatewayChannelId(ctx));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(i);
                    return true;
                } catch (Throwable ignored) {
                }
            }
            t = "notifications";
        }

        if ("notifications".equals(t) || "notification".equals(t)) {
            // 先尝试直接跳到本应用的"通知"子页，失败再退到应用详情
            try {
                Intent i = new Intent(ACTION_APP_NOTIFICATION_SETTINGS);
                i.putExtra(EXTRA_APP_PACKAGE, pkg);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                return true;
            } catch (Throwable ignored) {
            }
            return openAppDetails(ctx);
        }

        if ("datasaver".equals(t)) {
            if (Build.VERSION.SDK_INT >= 24) {
                try {
                    Intent i = new Intent(ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS);
                    i.setData(Uri.parse("package:" + pkg));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(i);
                    return true;
                } catch (Throwable ignored) {
                }
            }
            return openAppDetails(ctx);
        }

        if ("accessibility".equals(t)) {
            try {
                Intent i = new Intent("android.settings.ACCESSIBILITY_SETTINGS");
                String component = pkg + "/" + KeepAliveAccessibilityService.class.getName();
                i.putExtra(":settings:fragment_args_key", component);
                android.os.Bundle bundle = new android.os.Bundle();
                bundle.putString(":settings:fragment_args_key", component);
                i.putExtra(":settings:show_fragment_args", bundle);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                return true;
            } catch (Throwable ignored) {
            }
            try {
                Intent i = new Intent("android.settings.ACCESSIBILITY_SETTINGS");
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                return true;
            } catch (Throwable ignored) {
            }
            return openAppDetails(ctx);
        }

        if ("battery".equals(t)) {
            // 优先弹系统的"忽略电池优化"授权框（需要 REQUEST_IGNORE_BATTERY_OPTIMIZATIONS 权限）
            try {
                Intent i = new Intent(ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                i.setData(Uri.parse("package:" + pkg));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                return true;
            } catch (Throwable ignored) {
            }
            // 退而求其次：电池优化列表页
            try {
                Intent i = new Intent(ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                return true;
            } catch (Throwable ignored) {
            }
            return openAppDetails(ctx);
        }

        if ("overlay".equals(t)) {
            try {
                Intent i = new Intent("android.settings.action.MANAGE_OVERLAY_PERMISSION");
                i.setData(Uri.parse("package:" + pkg));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                return true;
            } catch (Throwable ignored) { return openAppDetails(ctx); }
        }

        if ("autostart".equals(t) || "powersave".equals(t)) {
            String rom = brandFamily(Build.MANUFACTURER, Build.BRAND);
            boolean auto = "autostart".equals(t);
            String[][] candidates = new String[0][];
            if ("miui".equals(rom)) candidates = auto ? new String[][] {
                    {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"}
            } : new String[][] {
                    {"com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"},
                    {"com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsContainerManagementActivity"}
            };
            else if ("coloros".equals(rom)) candidates = auto ? new String[][] {
                    {"com.oplus.battery", "com.oplus.powermanager.fuelgaue.StartupAppListActivity"},
                    {"com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"},
                    {"com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"},
                    {"com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"}
            } : new String[][] {
                    {"com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerControlActivity"},
                    {"com.coloros.oppoguardelf", "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity"},
                    {"com.coloros.athena", "com.coloros.athena.powermanager.PowerUsageModelActivity"},
                    {"com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"}
            };
            else if ("vivo".equals(rom)) candidates = auto ? new String[][] {
                    {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"},
                    {"com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"}
            } : new String[][] {
                    {"com.vivo.abe", "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity"},
                    {"com.iqoo.powersaving", "com.iqoo.powersaving.PowerSavingManagerActivity"}
            };
            else if ("huawei".equals(rom) || "honor".equals(rom)) candidates = auto ? new String[][] {
                    {"com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
                    {"com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
                    {"com.hihonor.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"}
            } : new String[][] {
                    {"com.huawei.systemmanager", "com.huawei.systemmanager.power.ui.HwPowerManagerActivity"},
                    {"com.huawei.systemmanager", "com.huawei.systemmanager.power.ui.PowerSettingsActivity"},
                    {"com.hihonor.systemmanager", "com.hihonor.systemmanager.power.ui.HwPowerManagerActivity"},
                    {"com.hihonor.systemmanager", "com.huawei.systemmanager.power.ui.PowerSettingsActivity"}
            };
            else if ("samsung".equals(rom)) candidates = new String[][] {
                    {"com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"},
                    {"com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"}
            };
            for (String[] c : candidates) {
                try {
                    Intent i = new Intent();
                    i.setClassName(c[0], c[1]);
                    i.putExtra("package_label", "All In");
                    i.putExtra("package_name", pkg);
                    i.putExtra("packageName", pkg);
                    i.putExtra("extra_pkgname", pkg);
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(i);
                    return true;
                } catch (Throwable ignored) { }
            }
            return openAppDetails(ctx);
        }

        return openAppDetails(ctx);
    }

    /** 应用详情页：所有 ROM 都有，作为兜底入口 */
    private static boolean openAppDetails(Context ctx) {
        try {
            Intent i = new Intent(ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + ctx.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
