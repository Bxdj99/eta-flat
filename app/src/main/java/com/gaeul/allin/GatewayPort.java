package com.gaeul.allin;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * Single source of truth for the local gateway listen port.
 *
 * <p>Persisted in device-local SharedPreferences (decoupled from config.json backups so importing
 * another device's backup never silently disconnects local clients). Default is always 3425;
 * users only change it explicitly (for example when coexisting with another app on 3425).
 */
final class GatewayPort {
    static final int DEFAULT_PORT = 3425;
    static final int MIN_PORT = 1024;
    static final int MAX_PORT = 65535;
    private static final String PREFS_NAME = "magpie_prefs";
    private static final String PREF_KEY = "gateway_port";
    private static final int PROBE_TIMEOUT_MS = 220;

    private static volatile int activePort = DEFAULT_PORT;

    private GatewayPort() {}

    static boolean isValid(int port) {
        return port >= MIN_PORT && port <= MAX_PORT;
    }

    static int parseOrDefault(int value) {
        return isValid(value) ? value : DEFAULT_PORT;
    }

    /** Current in-process active port (defaults to 3425 before Context init). */
    static int current() {
        return activePort;
    }

    /** Loads persisted port from SharedPreferences (if Context available) and synchronizes activePort. */
    static synchronized int current(Context context) {
        if (context == null) return activePort;
        try {
            SharedPreferences sp = context.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            int saved = parseOrDefault(sp.getInt(PREF_KEY, DEFAULT_PORT));
            activePort = saved;
            return saved;
        } catch (Throwable ignored) {
            return activePort;
        }
    }

    static int init(Context context) {
        return current(context);
    }

    /** Synchronously persists a validated port to SharedPreferences and updates in-process activePort. */
    static synchronized int save(Context context, int port) {
        if (!isValid(port)) {
            throw new IllegalArgumentException("端口必须在 " + MIN_PORT + "–" + MAX_PORT + " 之间");
        }
        if (context != null) {
            SharedPreferences sp = context.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            if (!sp.edit().putInt(PREF_KEY, port).commit()) {
                throw new IllegalStateException("无法持久化端口设置");
            }
        }
        activePort = port;
        return port;
    }

    static int resetToDefault(Context context) {
        return save(context, DEFAULT_PORT);
    }

    /** Test seam for pure-JVM offline tests without Android Context. */
    static void setForTests(int port) {
        activePort = parseOrDefault(port);
    }

    /**
     * Checks whether a candidate TCP port is genuinely free on both 127.0.0.1 and 0.0.0.0.
     *
     * <p>The loopback connect check catches Android/Linux SO_REUSEADDR hijacking where another
     * process bound 127.0.0.1:port while a wildcard bind on 0.0.0.0:port might otherwise appear
     * to succeed.
     */
    static boolean isPortAvailable(int port) {
        if (!isValid(port)) return false;
        // 1) If anything already accepts TCP on 127.0.0.1:port, the port is occupied.
        try (Socket probe = new Socket(Proxy.NO_PROXY)) {
            probe.connect(new InetSocketAddress("127.0.0.1", port), PROBE_TIMEOUT_MS);
            return false;
        } catch (IOException unavailable) {
            // Anything accepting on loopback has already been ruled out.
        }
        // Match NanoHTTPD so recently closed connections do not block a switch back.
        try (ServerSocket ss = new ServerSocket()) {
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress("0.0.0.0", port));
            return true;
        } catch (IOException occupied) {
            return false;
        }
    }

    /** Finds the first genuinely available port starting from preferredStart (scanning up to 32 ports). */
    static int suggestAvailablePort(int preferredStart) {
        int start = isValid(preferredStart) ? preferredStart : DEFAULT_PORT + 1;
        for (int i = 0; i < 32; i++) {
            int candidate = start + i;
            if (candidate > MAX_PORT) candidate = MIN_PORT + (candidate - MAX_PORT - 1);
            if (isPortAvailable(candidate)) return candidate;
        }
        return start;
    }
}
