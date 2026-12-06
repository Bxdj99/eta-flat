package com.gaeul.allin;

import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Dual-lane bounded executor for WebView NativeBridge async requests.
 *
 * <p>Separates fast loopback control/ledger endpoints from slow outbound vendor endpoints so
 * network-bound calls (billing, model sync, endpoint probes, check-in, growth tasks) cannot
 * starve local dashboard endpoints like /api/status, /api/usage/*, or /api/guard.
 * Both lanes use corePoolSize > 0 with allowCoreThreadTimeOut(true) and bounded queues so bursts
 * queue safely without degenerating to a single worker or blocking the WebView JavaBridge thread.
 */
final class BridgeRequestExecutor {
    static final int FAST_CORE = 12;
    static final int FAST_MAX = 16;
    static final int FAST_QUEUE = 64;
    static final int SLOW_CORE = 8;
    static final int SLOW_MAX = 12;
    static final int SLOW_QUEUE = 32;

    private final ThreadPoolExecutor fastExecutor;
    private final ThreadPoolExecutor slowExecutor;

    BridgeRequestExecutor() {
        this(FAST_CORE, FAST_MAX, FAST_QUEUE, SLOW_CORE, SLOW_MAX, SLOW_QUEUE);
    }

    BridgeRequestExecutor(int fastCore, int fastMax, int fastQueue,
                          int slowCore, int slowMax, int slowQueue) {
        this.fastExecutor = createPool(fastCore, fastMax, fastQueue, "AllIn-BridgeFast");
        this.slowExecutor = createPool(slowCore, slowMax, slowQueue, "AllIn-BridgeSlow");
    }

    private static ThreadPoolExecutor createPool(int core, int max, int queueCapacity, final String threadName) {
        int safeCore = Math.max(1, core);
        int safeMax = Math.max(safeCore, max);
        int safeQueue = Math.max(1, queueCapacity);
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                safeCore, safeMax, 30L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(safeQueue),
                r -> {
                    Thread t = new Thread(r, threadName);
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    static boolean isSlowPath(String pathAndQuery) {
        if (pathAndQuery == null || pathAndQuery.isEmpty()) return false;
        int q = pathAndQuery.indexOf('?');
        String path = (q >= 0 ? pathAndQuery.substring(0, q) : pathAndQuery).toLowerCase(Locale.ROOT);
        if (path.startsWith("/api/providers/billing")) return true;
        if (path.startsWith("/api/auth/")) return true;
        if (path.startsWith("/api/checkin/")) return true;
        if (path.startsWith("/api/workbuddy-tasks")) return true;
        if (path.contains("endpoint-probe") || path.contains("/probe")) return true;
        if (path.contains("sync-models") || path.startsWith("/api/codex/usage")) return true;
        return false;
    }

    void execute(String pathAndQuery, Runnable task) {
        (isSlowPath(pathAndQuery) ? slowExecutor : fastExecutor).execute(task);
    }

    void shutdownNow() {
        fastExecutor.shutdownNow();
        slowExecutor.shutdownNow();
    }
}
