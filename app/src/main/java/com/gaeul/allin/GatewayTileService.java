package com.gaeul.allin;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Quick Settings tile (API 24+): lets users wake, repair, or toggle the gateway directly
 * from the shade using user-interaction FGS exemption without opening a floating window.
 */
public class GatewayTileService extends TileService {
    private static final String PREFS_NAME = "magpie_prefs";
    private static final String PREF_GATEWAY_ENABLED = "gateway_enabled";

    @Override
    public void onStartListening() {
        super.onStartListening();
        updateTileState();
    }

    @Override
    public void onClick() {
        super.onClick();
        Context app = getApplicationContext();
        boolean enabled = GatewayService.isGatewayEnabled(app);
        boolean running = GatewayService.isRunning();
        if (enabled && !running) {
            // Enabled but frozen/stopped: tap repairs and restarts it under tile interaction exemption.
            GatewayService.clearStartErrors();
            GatewayService.markStartRequested();
            GatewayService.requestHealthCheck(app, "manual");
        } else {
            boolean next = !enabled;
            SharedPreferences sp = app.getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
            sp.edit().putBoolean(PREF_GATEWAY_ENABLED, next).apply();
            if (next) {
                GatewayService.clearStartErrors();
                GatewayService.markStartRequested();
                Intent serviceIntent = new Intent(app, GatewayService.class);
                serviceIntent.putExtra(GatewayService.EXTRA_MANUAL_START, true);
                try {
                    if (Build.VERSION.SDK_INT >= 26) startForegroundService(serviceIntent);
                    else startService(serviceIntent);
                } catch (Throwable failure) {
                    GatewayService.recordStartFailure(failure);
                    KeepAliveScheduler.recordStartRestricted(app);
                }
                KeepAliveScheduler.schedule(app);
            } else {
                KeepAliveScheduler.cancel(app);
                try { stopService(new Intent(app, GatewayService.class)); } catch (Throwable ignored) { }
            }
        }
        updateTileState();
    }

    private void updateTileState() {
        Tile tile = getQsTile();
        if (tile == null) return;
        Context app = getApplicationContext();
        boolean enabled = GatewayService.isGatewayEnabled(app);
        boolean running = GatewayService.isRunning();
        int port = GatewayPort.current(app);
        tile.setLabel("All In 网关");
        try {
            tile.setIcon(Icon.createWithResource(this, io.github.mangi.eta.R.drawable.allin_ic_tile_gateway));
        } catch (Throwable ignored) { }
        if (!enabled) {
            tile.setState(Tile.STATE_INACTIVE);
            if (Build.VERSION.SDK_INT >= 29) tile.setSubtitle("已关闭");
        } else if (running) {
            tile.setState(Tile.STATE_ACTIVE);
            if (Build.VERSION.SDK_INT >= 29) tile.setSubtitle(":" + port + " 运行中");
        } else {
            tile.setState(Tile.STATE_ACTIVE);
            if (Build.VERSION.SDK_INT >= 29) tile.setSubtitle(":" + port + " 待恢复");
        }
        tile.updateTile();
    }

    static void sync(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < 24) return;
        try {
            TileService.requestListeningState(ctx.getApplicationContext(),
                    new android.content.ComponentName(ctx, GatewayTileService.class));
        } catch (Throwable ignored) { }
    }
}
