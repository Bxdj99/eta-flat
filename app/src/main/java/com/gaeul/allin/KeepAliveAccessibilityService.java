package com.gaeul.allin;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.accessibility.AccessibilityEvent;

/**
 * Optional, user-enabled keep-alive binding for aggressive OEM App Freezer ROMs.
 * Reads zero window content and ignores all accessibility events; existence of this bound
 * system service elevates process scheduling exemption without drawing overlays.
 */
public class KeepAliveAccessibilityService extends AccessibilityService {
    private static volatile boolean connected;

    static boolean isConnected() {
        return connected;
    }

    static boolean isEnabledInSettings(Context ctx) {
        if (ctx == null) return false;
        try {
            int enabled = Settings.Secure.getInt(ctx.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 0);
            if (enabled != 1) return false;
            String flat = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (flat == null || flat.trim().isEmpty()) return false;
            ComponentName target = new ComponentName(ctx, KeepAliveAccessibilityService.class);
            String fullName = target.flattenToString();
            String shortName = target.flattenToShortString();
            TextUtils.SimpleStringSplitter splitter = new TextUtils.SimpleStringSplitter(':');
            splitter.setString(flat);
            while (splitter.hasNext()) {
                String entry = splitter.next();
                if (fullName.equalsIgnoreCase(entry) || shortName.equalsIgnoreCase(entry)) {
                    return true;
                }
            }
        } catch (Throwable ignored) { }
        return false;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        connected = true;
        Context app = getApplicationContext();
        if (GatewayService.isGatewayEnabled(app)) {
            GatewayService.requestHealthCheck(app, "accessibility");
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Deliberately no-op: never inspect other apps' events or content.
    }

    @Override
    public void onInterrupt() {
        // Nothing to interrupt.
    }

    @Override
    public boolean onUnbind(Intent intent) {
        connected = false;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        connected = false;
        super.onDestroy();
    }
}
