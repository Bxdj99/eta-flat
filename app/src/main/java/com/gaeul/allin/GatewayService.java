package com.gaeul.allin;

import android.app.*;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

public class GatewayService extends Service {
    private static final int NOTIFICATION_ID = 3425;

    public static final String EXTRA_MANUAL_START = "manual_start";
    private static final long STARTUP_GRACE_MS = 12_000L;
    private static volatile boolean TYPED_FOREGROUND_OK;
    private static volatile int FOREGROUND_TYPE_MASK;
    private static volatile GatewayService current;
    private static volatile Runnable stateListener;
    private static volatile long lastStartRequestedAt;
    private static volatile String startError = "";
    private static volatile String foregroundStartError = "";
    private static volatile String lastEngineError = "";
    private static volatile String lastEnginePhase = "stopped";
    private static volatile int lastEngineProbeCode;
    private static volatile String startupStep = "";
    private final Object lifecycle = new Object();
    private static final Object ENGINE_SERIAL = new Object();
    private static final java.util.concurrent.atomic.AtomicInteger PENDING_STOPS = new java.util.concurrent.atomic.AtomicInteger();
    private final RecoveryPolicy recoveryPolicy = new RecoveryPolicy();
    private volatile GatewayServer server;
    // A failed stop keeps the retired listener visible to lifecycle management.
    private volatile boolean backupStopUncertain;
    private volatile boolean disposed;
    private volatile boolean running;
    private volatile boolean foreground;
    private volatile long createdAt, lastProbeAt, lastProbeMs;
    private volatile int lastCode, failures, restartCount;
    private volatile String phase = "created", lastReason = "", errorType = "";
    private java.util.concurrent.ScheduledExecutorService worker;
    private final java.util.concurrent.atomic.AtomicBoolean checkQueued = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean manualFollowupQueued = new java.util.concurrent.atomic.AtomicBoolean();
    private final Object lockGuard = new Object();
    private java.util.concurrent.ScheduledFuture<?> idleLockReleaseFuture;
    private long idleReleaseGeneration;
    private final android.os.Handler networkHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable networkCheck = () -> enqueue("network");
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private BackgroundKeepAlive backgroundKeepAlive;
    private volatile long lastHeartbeatElapsedMs;
    private volatile Object networkCallbackRef;
    private volatile boolean networkAvailable = true;

    public static void refreshKeepAlive(Context context) {
        refreshKeepAlive(context, false);
    }

    static void refreshKeepAlive(Context context, final boolean fromRetry) {
        new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
            public void run() { GatewayService s = current; if (s != null && !s.disposed && s.foreground) s.refreshBackgroundExperiment(fromRetry); }
        });
    }

    private void refreshBackgroundExperiment() {
        refreshBackgroundExperiment(false);
    }

    private void refreshBackgroundExperiment(boolean fromRetry) {
        if (backgroundKeepAlive == null) backgroundKeepAlive = new BackgroundKeepAlive(this);

        final boolean wantsAudio = BackgroundKeepAlive.audioEnabled(this);
        int target = ForegroundServicePolicy.typeForSdk(Build.VERSION.SDK_INT, wantsAudio);
        if (foreground && FOREGROUND_TYPE_MASK != target) {
            int previousType = FOREGROUND_TYPE_MASK;
            if (!startForegroundNotification()) {
                // A rejected type update does not cancel an already established foreground service.
                foreground = true; TYPED_FOREGROUND_OK = Build.VERSION.SDK_INT >= 29;
                FOREGROUND_TYPE_MASK = previousType;
                backgroundKeepAlive.refresh(false, fromRetry); return;
            }
        }
        boolean allowed = foreground && (Build.VERSION.SDK_INT < 29 || (FOREGROUND_TYPE_MASK & ForegroundServicePolicy.MEDIA_PLAYBACK) != 0);
        backgroundKeepAlive.refresh(allowed, fromRetry);
        updateMediaNotification();
    }

    static boolean forceRecover(Context context) {
        if (context == null || !isGatewayEnabled(context)) return false;
        clearStartErrors();
        markStartRequested();
        GatewayService s = current;
        boolean accepted;
        if (s != null && !s.disposed) {
            synchronized (s.lifecycle) { s.recoveryPolicy.resetStartBackoff(); }
            s.boostLocks(GatewayKeepAlivePolicy.LOCK_IDLE_GRACE_MS);
            accepted = s.scheduleManualFollowup();
        } else {
            accepted = requestHealthCheck(context, "manual");
        }
        GatewayTileService.sync(context);
        return accepted;
    }

    public static void setStateListener(Runnable listener) { stateListener = listener; }
    public static void clearStateListener(Runnable listener) { if (stateListener == listener) stateListener = null; }
    static void clearStartErrors() { startError = ""; foregroundStartError = ""; lastEngineError = ""; lastEngineProbeCode = 0; }
    static void noteStartupStep(String step) { startupStep = step == null ? "" : step; }
    static void markStartRequested() { lastStartRequestedAt = android.os.SystemClock.elapsedRealtime(); }
    static void recordStartFailure(Throwable t) {
        startError = classifyError(t);
        lastEnginePhase = "startRestricted";
        notifyStateChanged();
    }
    static String classifyError(Throwable t) {
        if (t == null) return "StartFailed";
        Throwable cur = t;
        for (int i = 0; i < 8 && cur != null; i++) {
            if (cur instanceof java.net.BindException) return "BindException";
            String msg = cur.getMessage();
            if (msg != null && (msg.contains("EADDRINUSE") || msg.contains("Address already in use"))) {
                return "BindException";
            }
            if (cur.getCause() == null || cur.getCause() == cur) break;
            cur = cur.getCause();
        }
        return cur == null ? "StartFailed" : cur.getClass().getSimpleName();
    }
    public static String lastStartError() {
        if (!foregroundStartError.isEmpty()) return foregroundStartError;
        if (!startError.isEmpty()) return startError;
        return lastEngineError;
    }
    public static com.gaeul.allin.json.JSONObject startupDiagnostic(Context context) {
        GatewayService s = current;
        boolean alive = s != null && !s.disposed;
        boolean enabled = context != null && isGatewayEnabled(context);
        boolean fg = isForegroundStarted();
        int port = effectivePort(context);
        boolean run = bridgeEndpoint() != null;
        String ph = alive ? s.phase : lastEnginePhase;
        String step = startupStep;
        if ("starting".equals(ph) && step != null && !step.isEmpty()) {
            ph = "starting:" + step;
        }
        int probeCode = alive ? s.lastCode : lastEngineProbeCode;
        String err = !foregroundStartError.isEmpty() ? foregroundStartError
                : !startError.isEmpty() ? startError
                : (alive && s.errorType != null && !s.errorType.isEmpty() ? s.errorType : lastEngineError);
        return buildDiagnostic(run, enabled, fg, ph, err, probeCode, port);
    }
    static com.gaeul.allin.json.JSONObject buildDiagnostic(boolean running, boolean enabled, boolean foreground,
                                                           String phase, String error, int probeCode) {
        return buildDiagnostic(running, enabled, foreground, phase, error, probeCode, GATEWAY_PORT);
    }
    static com.gaeul.allin.json.JSONObject buildDiagnostic(boolean running, boolean enabled, boolean foreground,
                                                           String phase, String error, int probeCode, int port) {
        int activePort = GatewayPort.parseOrDefault(port);
        String ph = phase == null ? "stopped" : phase;
        String err = error == null ? "" : error;
        boolean portConflict = "BindException".equals(err)
                || "IdentityMismatch".equals(err)
                || ("HttpStatus".equals(err) && (probeCode == 401 || probeCode == 403 || probeCode == 404));
        boolean fgRestricted = "foregroundStartFailed".equals(ph)
                || "startRestricted".equals(ph)
                || err.contains("ForegroundService")
                || "SecurityException".equals(err);
        String message = "";
        if (!running) {
            if (portConflict) {
                message = "⚠️ 端口 " + activePort + " 已被其他应用（如 Magpie 或旧版网关）占用，可关闭占用程序或切换备用端口（"
                        + err + (probeCode > 0 ? " / HTTP " + probeCode : "") + "）";
            } else if (fgRestricted) {
                message = "⚠️ 系统拦截了前台服务启动（" + (err.isEmpty() ? ph : err)
                        + "），请检查通知权限、后台自启动和无限制电池策略";
            } else if (!err.isEmpty()) {
                message = "⚠️ 网关启动失败（" + ph + " / " + err + "）";
            } else if (!enabled) {
                message = "";
            } else {
                message = "⚠️ 网关未就绪（phase=" + ph + "，fg=" + foreground + "）";
            }
        }
        com.gaeul.allin.json.JSONObject out = new com.gaeul.allin.json.JSONObject();
        try {
            out.put("running", running);
            out.put("enabled", enabled);
            out.put("foreground", foreground);
            out.put("port", activePort);
            out.put("defaultPort", GATEWAY_PORT);
            out.put("phase", ph);
            out.put("error", err);
            out.put("probeCode", probeCode);
            out.put("portConflict", portConflict);
            out.put("fgRestricted", fgRestricted);
            out.put("message", message);
        } catch (Throwable ignored) { }
        return out;
    }
    private static void notifyStateChanged() {
        GatewayService owner = current;
        if (owner != null) GatewayTileService.sync(owner);
        final Runnable listener = stateListener;
        if (listener == null) return;
        try {
            new android.os.Handler(android.os.Looper.getMainLooper()).post(listener);
        } catch (Throwable ignored) { }
    }
    /** True while an enabled gateway is actively booting/probing and has not errored out. */
    public static boolean isStartupInProgress(Context context) {
        if (context == null || !isGatewayEnabled(context)) return false;
        if (!foregroundStartError.isEmpty() || !startError.isEmpty()) return false;
        GatewayService owner = current;
        if (owner != null && !owner.disposed) {
            if (owner.running) return false;
            String p = owner.phase;
            return "created".equals(p) || "starting".equals(p) || (p != null && p.startsWith("starting:"))
                    || "awaitingProbe".equals(p) || "waitingForStop".equals(p) || "probing".equals(p) || "restarting".equals(p);
        }
        long reqAt = lastStartRequestedAt;
        return reqAt > 0L && (android.os.SystemClock.elapsedRealtime() - reqAt) < STARTUP_GRACE_MS;
    }
    public static boolean isTypedForeground() { return TYPED_FOREGROUND_OK; }
    public static int foregroundTypeMask() { return FOREGROUND_TYPE_MASK; }
    public static String foregroundTypeName() {
        GatewayService s = current;
        return s != null && s.foreground ? ForegroundServicePolicy.name(FOREGROUND_TYPE_MASK) : "unknown";
    }
    public static boolean isForegroundStarted() { GatewayService s = current; return s != null && s.foreground; }
    public static boolean isRunning() {
        GatewayService owner = current;
        return owner != null && !owner.disposed && owner.running;
    }
    static LocalBridge.Endpoint bridgeEndpoint() {
        GatewayService owner = current;
        if (owner == null || owner.disposed || !owner.running) return null;
        GatewayServer listener = owner.server;
        LocalBridge.Endpoint endpoint = listener == null ? null : listener.bridgeEndpoint();
        return endpoint != null && endpoint.port == GatewayPort.current() ? endpoint : null;
    }

    public static boolean isGatewayEnabled(Context context) {
        try { return context.getSharedPreferences("magpie_prefs", MODE_PRIVATE)
                .getBoolean("gateway_enabled", true); }
        catch (Throwable t) { return false; }
    }

    static void signalTokenMaintenanceOnResume() {
        GatewayService service = current;
        if (service == null || service.disposed) return;
        GatewayServer gateway = service.server;
        if (gateway != null) gateway.signalTokenMaintenance();
    }

    public static boolean requestHealthCheck(Context context, String reason) {
        if (context == null || !isGatewayEnabled(context)) return false;
        GatewayService instance = current;
        if (instance != null && !instance.disposed) {
            if (!instance.foreground && !foregroundStartError.isEmpty()) {
                KeepAliveScheduler.recordOutcome(context, "foregroundStartFailed", foregroundStartError);
                return false;
            }
            return instance.enqueue(reason);
        }
        try {
            Intent intent = new Intent(context, GatewayService.class);
            // Record the request before dispatch: a synchronous promotion failure
            // must remain the newer outcome rather than being overwritten here.
            KeepAliveScheduler.recordOutcome(context, "restartRequested", "");
            if (Build.VERSION.SDK_INT >= 26) {
                Context.class.getMethod("startForegroundService", Intent.class).invoke(context, intent);
            } else context.startService(intent);
            startError = "";
            return true;
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            startError = cause.getClass().getSimpleName();
            KeepAliveScheduler.recordOutcome(context, "startRestricted", startError);
            KeepAliveScheduler.recordStartRestricted(context);
            Log.w("Magpie", "Foreground service start failed: " + startError);
            return false;
        }
    }

    public static com.gaeul.allin.json.JSONObject healthStatus(Context context) {
        com.gaeul.allin.json.JSONObject o = new com.gaeul.allin.json.JSONObject();
        GatewayService s = current;
        try {
            o.put("enabled", context != null && isGatewayEnabled(context));
            o.put("serviceCreatedAt", s == null ? 0 : s.createdAt);
            o.put("pid", android.os.Process.myPid());
            GatewayServer server = s == null ? null : s.server;
            o.put("listenerAlive", server != null && server.isAlive());
            GatewayServer.ListenPlan plan = server == null ? null : server.listenPlan();
            o.put("listenAddress", plan == null ? "" : plan.host);
            o.put("listenAction", plan == null ? "" : plan.action);
            o.put("listenNote", plan == null ? "" : plan.note);
            o.put("foreground", s != null && s.foreground);
            o.put("typedForeground", TYPED_FOREGROUND_OK);
            o.put("foregroundTypeMask", FOREGROUND_TYPE_MASK);
            o.put("foregroundTypeName", foregroundTypeName());
            o.put("expectedForegroundTypeMask", ForegroundServicePolicy.typeForSdk(Build.VERSION.SDK_INT, BackgroundKeepAlive.audioEnabled(context)));
            o.put("expectedForegroundTypeName", ForegroundServicePolicy.name(ForegroundServicePolicy.typeForSdk(Build.VERSION.SDK_INT, BackgroundKeepAlive.audioEnabled(context))));
            o.put("foregroundStartError", foregroundStartError);
            o.put("wakeLockHeld", isWakeLockHeld());
            o.put("wifiLockHeld", isWifiLockHeld());
            o.put("wakeLockMode", "on_demand");
            o.put("networkAvailable", s == null || s.networkAvailable);
            o.put("freeze", KeepAliveScheduler.freezeStatus(context));
            o.put("backgroundKeepAlive", BackgroundKeepAlive.status(context));
            o.put("phase", s == null ? "stopped" : s.phase);
            o.put("healthState", s == null ? "stopped" : s.phase);
            o.put("activeRequests", server == null ? 0 : server.activeForwardRequests());
            o.put("lastProbeAgeSeconds", s == null || s.lastProbeAt == 0 ? -1 : Math.max(0, (System.currentTimeMillis() - s.lastProbeAt) / 1000));
            o.put("lastProbeAt", s == null ? 0 : s.lastProbeAt);
            o.put("lastProbeCode", s == null ? 0 : s.lastCode);
            o.put("lastProbeMs", s == null ? 0 : s.lastProbeMs);
            o.put("consecutiveFailures", s == null ? 0 : s.failures);
            o.put("restartCount", s == null ? 0 : s.restartCount);
            o.put("lastReason", s == null ? "" : s.lastReason);
            o.put("errorType", s == null ? startError : s.errorType);
        } catch (Throwable ignored) { }
        return o;
    }

    @Override public void onCreate() {
        super.onCreate();
        createdAt = System.currentTimeMillis();
        current = this;
        createNotificationChannel();
        if (!startForegroundNotification()) {
            phase = "foregroundStartFailed";
            lastEnginePhase = "foregroundStartFailed";
            lastEngineError = foregroundStartError;
            running = false;
            KeepAliveScheduler.cancel(this);
            KeepAliveScheduler.recordOutcome(this, "foregroundStartFailed", foregroundStartError);
            notifyStateChanged();
            stopSelf();
            return;
        }
        if (!isGatewayEnabled(this)) {
            phase = "disabled";
            KeepAliveScheduler.cancel(this);
            stopSelf();
            return;
        }
        java.util.concurrent.ScheduledThreadPoolExecutor executor = new java.util.concurrent.ScheduledThreadPoolExecutor(1);
        executor.setRemoveOnCancelPolicy(true);
        worker = executor;
        registerNetworkCallback();
        boostLocks(GatewayKeepAlivePolicy.LOCK_IDLE_GRACE_MS);
        backgroundKeepAlive = new BackgroundKeepAlive(this);
        refreshBackgroundExperiment();
        long intervalSec = Math.max(15L, GatewayKeepAlivePolicy.STEADY_PROBE_INTERVAL_MS / 1000L);
        worker.scheduleWithFixedDelay(new Runnable() {
            public void run() {
                try { check("periodic"); } catch (Throwable t) { running = false; errorType = t.getClass().getSimpleName(); phase = "checkError"; }
            }
        }, 2L, intervalSec, java.util.concurrent.TimeUnit.SECONDS);
    }

    private boolean enqueue(final String reason) {
        java.util.concurrent.ScheduledExecutorService w = worker;
        if (w == null || disposed || w.isShutdown()) return false;
        if (!checkQueued.compareAndSet(false, true)) return true;
        try {
            w.execute(() -> {
                try { check(reason); } catch (Throwable t) { running = false; errorType = t.getClass().getSimpleName(); phase = "checkError"; }
                finally { checkQueued.set(false); }
            });
            return true;
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            checkQueued.set(false);
            return false;
        }
    }

    private void check(String reason) {
        if (disposed || !isGatewayEnabled(this)) return;
        lastReason = safeReason(reason);
        long checkElapsed = android.os.SystemClock.uptimeMillis();
        GatewayKeepAlivePolicy.HeartbeatEvaluation hb = GatewayKeepAlivePolicy.evaluateHeartbeatGap(
                true, foreground, lastHeartbeatElapsedMs, checkElapsed,
                GatewayKeepAlivePolicy.STEADY_PROBE_INTERVAL_MS);
        lastHeartbeatElapsedMs = checkElapsed;
        if (hb.freezeDetected) {
            KeepAliveScheduler.recordHeartbeatGap(this, hb.gapSeconds);
        }
        if (GatewayServer.selfFreezeFlag(this) == 1) {
            KeepAliveScheduler.recordHeartbeatGap(this, 60L);
        }
        GatewayServer active = server;
        if (active != null && active.activeForwardRequests() > 0) onGatewayRequestActivity(1);
        if ("manual".equals(reason) || "accessibility".equals(reason)) {
            synchronized (lifecycle) {
                recoveryPolicy.resetStartBackoff();
            }
        }
        GatewayServer own = server;
        if (backupStopUncertain) {
            synchronized (ENGINE_SERIAL) {
                synchronized (lifecycle) { if (disposed || server != own) return; }
                try {
                    if (own != null) own.stop();
                    synchronized (lifecycle) { if (server == own) server = null; backupStopUncertain = false; }
                } catch (Throwable stopFailure) {
                    running = false; phase = "restoreStopFailed"; errorType = stopFailure.getClass().getSimpleName();
                    scheduleFollowup(2000L); return;
                }
            }
            startEngine(); return;
        }
        if (own == null || !own.isAlive()) {
            running = false;
            startEngine();
            return;
        }
        int desiredPort = effectivePort(this);
        if (own.getListeningPort() > 0 && own.getListeningPort() != desiredPort) {
            // Explicit port switch: stop old listener cleanly under ENGINE_SERIAL and rebind immediately.
            synchronized (ENGINE_SERIAL) {
                synchronized (lifecycle) {
                    if (disposed || !isGatewayEnabled(this) || server != own) return;
                    running = false;
                    phase = "restarting";
                    server = null;
                    recoveryPolicy.resetStartBackoff();
                    errorType = "";
                }
                try { own.stop(); } catch (Throwable t) { errorType = t.getClass().getSimpleName(); }
            }
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                if (!disposed && foreground) startForegroundNotification();
            });
            startEngine();
            return;
        }
        phase = "probing";
        long begin = android.os.SystemClock.elapsedRealtime();
        HealthProbe.Result result = HealthProbe.probe(desiredPort, own.healthInstanceId());
        lastProbeMs = android.os.SystemClock.elapsedRealtime() - begin;
        lastProbeAt = System.currentTimeMillis();
        lastCode = result.code;
        errorType = result.error;
        lastEngineProbeCode = result.code;
        lastEngineError = result.error == null ? "" : result.error;
        if (disposed || !isGatewayEnabled(this)) return;
        KeepAliveScheduler.recordCheck(this, result.ok, result.code);
        if (result.ok) {
            boolean becameRunning = false;
            synchronized (lifecycle) {
                if (disposed || !isGatewayEnabled(this) || server != own) return;
                recoveryPolicy.probeSucceeded();
                failures = 0;
                phase = "healthy";
                lastEnginePhase = "healthy";
                lastEngineError = "";
                lastEngineProbeCode = result.code;
                boolean aliveNow = own.isAlive();
                becameRunning = !running && aliveNow;
                running = aliveNow;
            }
            startHealthyTokenMaintenance(own);
            if (becameRunning) notifyStateChanged();
            return;
        }
        boolean lostHealth = false;
        int currentFailures;
        synchronized (lifecycle) {
            if (disposed || !isGatewayEnabled(this) || server != own) return;
            recoveryPolicy.probeFailed();
            failures = recoveryPolicy.failures();
            currentFailures = failures;
            if (!own.isAlive() || currentFailures >= 2) {
                if (running) lostHealth = true;
                running = false;
                phase = "unhealthy";
            } else {
                phase = "probeDegraded";
            }
        }
        if (lostHealth) notifyStateChanged();
        if (currentFailures == 1 && own.isAlive()) {
            scheduleFollowup(1500L);
            return;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (!recoveryPolicy.mayRecover(now)) return;
        synchronized (ENGINE_SERIAL) {
            synchronized (lifecycle) {
                if (disposed || !isGatewayEnabled(this) || server != own) return;
                if (!own.beginIdleRecovery()) { phase = "waitingForRequests"; return; }
                recoveryPolicy.recoveryStarted(now);
                phase = "restarting";
                server = null;
                restartCount++;
            }
            try { own.stop(); } catch (Throwable t) { errorType = t.getClass().getSimpleName(); }
        }
        startEngine();
    }

    /** 网关固定端口：server.port 不参与 bind（换端口会让已按 3425 配好的客户端全部失联）。 */
    static final int GATEWAY_PORT = 3425;

    static int effectivePort(Context context) {
        return context == null ? GatewayPort.current() : GatewayPort.current(context);
    }

    /**
     * 按磁盘配置折算出的监听计划创建网关。
     *
     * 只有配置显式 server.loopbackOnly=true 才 bind 127.0.0.1；旧配置里的 127.0.0.1 与损坏配置各有
     * 明确处理：前者保留历史通配监听（不因升级静默切断既有局域网），后者 fail-closed 到回环。两者都
     * 在日志与 /api/status 的 listenAction 里留下可操作提示。
     */
    static GatewayServer createGatewayServer(Context context) {
        int port = effectivePort(context);
        GatewayServer.ListenPlan plan = GatewayServer.planListen(
                context == null ? null : new java.io.File(context.getFilesDir(), "config.json"), port);
        if (plan.loopback() && !plan.actionRequired() && plan.loopbackOnlyRequested)
            Log.i("Magpie", "网关仅监听 127.0.0.1（配置 server.loopbackOnly 生效）");
        if (plan.actionRequired())
            Log.w("Magpie", "监听端点需要处理[" + plan.action + "]：" + plan.note
                    + "；实际监听 " + plan.host + ":" + plan.port);
        return new GatewayServer(context, plan);
    }

    private void startEngine() {
        boolean shouldNotify = false;
        synchronized (ENGINE_SERIAL) {
            if (disposed || !isGatewayEnabled(this)) return;
            if (backupStopUncertain) { phase = "restoreStopFailed"; scheduleFollowup(2000L); return; }
            if (PENDING_STOPS.get() > 0) { phase = "waitingForStop"; scheduleFollowup(500L); return; }
            long now = android.os.SystemClock.elapsedRealtime();
            if (!recoveryPolicy.mayStart(now)) { phase = "startBackoff"; return; }
            GatewayServer old;
            synchronized (lifecycle) {
                if (disposed || !isGatewayEnabled(this)) return;
                old = server;
                if (old != null) {
                    if (old.isAlive()) return;
                    if (!old.beginIdleRecovery()) { phase = "waitingForRequests"; return; }
                    server = null;
                }
            }
            if (old != null) try { old.stop(); } catch (Throwable t) { errorType = t.getClass().getSimpleName(); }
            if (disposed || !isGatewayEnabled(this)) return;
            phase = "starting";
            noteStartupStep("plan");
            boostLocks(GatewayKeepAlivePolicy.LOCK_IDLE_GRACE_MS);
            GatewayServer candidate = null;
            boolean published = false;
            try {
                candidate = createGatewayServer(this);
                candidate.setRequestActivityListener(this::onGatewayRequestActivity);
                if (disposed || !isGatewayEnabled(this)) return;
                noteStartupStep("bind");
                candidate.start();
                if (!candidate.isAlive()) throw new IllegalStateException("listener not alive");
                synchronized (lifecycle) {
                    if (disposed || !isGatewayEnabled(this)) return;
                    server = candidate;
                    published = true;
                    running = false; // Verified immediately below by identity probe.
                    phase = "awaitingProbe";
                    noteStartupStep("");
                    errorType = "";
                }
                onGatewayRequestActivity(candidate.activeForwardRequests());
                recoveryPolicy.startSucceeded();
                if (!disposed && isGatewayEnabled(this)) {
                    KeepAliveScheduler.schedule(this);
                    // Run immediate identity probe so UI never sees a 2-second false "stopped" gap.
                    long begin = android.os.SystemClock.elapsedRealtime();
                    int listenPort = candidate.getListeningPort() > 0 ? candidate.getListeningPort() : effectivePort(this);
                    HealthProbe.Result immediate = HealthProbe.probe(listenPort, candidate.healthInstanceId());
                    lastProbeMs = android.os.SystemClock.elapsedRealtime() - begin;
                    lastProbeAt = System.currentTimeMillis();
                    lastCode = immediate.code;
                    errorType = immediate.error;
                    lastEngineProbeCode = immediate.code;
                    lastEngineError = immediate.error == null ? "" : immediate.error;
                    if (immediate.ok && !disposed && isGatewayEnabled(this)) {
                        KeepAliveScheduler.recordCheck(this, true, immediate.code);
                        synchronized (lifecycle) {
                            if (!disposed && isGatewayEnabled(this) && server == candidate) {
                                recoveryPolicy.probeSucceeded();
                                failures = 0;
                                phase = "healthy";
                                lastEnginePhase = "healthy";
                                lastEngineError = "";
                                running = candidate.isAlive();
                                shouldNotify = true;
                            }
                        }
                        startHealthyTokenMaintenance(candidate);
                    } else if (!disposed && isGatewayEnabled(this)) {
                        boolean conflict = "IdentityMismatch".equals(immediate.error)
                                || ("HttpStatus".equals(immediate.error) && (immediate.code == 401 || immediate.code == 403 || immediate.code == 404));
                        if (conflict) {
                            phase = "portConflict";
                            lastEnginePhase = "portConflict";
                            shouldNotify = true;
                        }
                        scheduleFollowup(conflict ? 2000L : 300L);
                    }
                }
            } catch (Throwable t) {
                if (!disposed) {
                    running = false;
                    phase = "startFailed";
                    lastEnginePhase = "startFailed";
                    noteStartupStep("");
                    errorType = classifyError(t);
                    lastEngineError = errorType;
                    shouldNotify = true;
                    long delay = recoveryPolicy.startFailed(android.os.SystemClock.elapsedRealtime());
                    Log.w("Magpie", "Gateway start failed: " + errorType + "; retry in " + delay + "ms");
                    scheduleFollowup(delay);
                }
            } finally {
                if (!published && candidate != null) {
                    try { candidate.stop(); } catch (Throwable t) { Log.w("Magpie", "Candidate stop: " + t.getClass().getSimpleName()); }
                }
            }
        }
        if (shouldNotify) notifyStateChanged();
    }

    private boolean scheduleManualFollowup() {
        java.util.concurrent.ScheduledExecutorService w = worker;
        if (disposed || w == null || w.isShutdown()) return false;
        if (!manualFollowupQueued.compareAndSet(false, true)) return true;
        try {
            w.execute(() -> {
                manualFollowupQueued.set(false);
                enqueue("manual");
            });
            return true;
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            manualFollowupQueued.set(false);
            return false;
        }
    }

    private void scheduleFollowup(long delay) {
        java.util.concurrent.ScheduledExecutorService w = worker;
        if (disposed || w == null) return;
        try { w.schedule(new Runnable() { public void run() { enqueue("periodic"); } },
                delay, java.util.concurrent.TimeUnit.MILLISECONDS); }
        catch (java.util.concurrent.RejectedExecutionException ignored) { }
    }

    private static String safeReason(String reason) {
        if (reason == null) return "unknown";
        if ("periodic".equals(reason) || "start".equals(reason) || "alarm".equals(reason)
                || "boot".equals(reason) || "manual".equals(reason)
                || "network".equals(reason) || "accessibility".equals(reason)) return reason;
        return "external";
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                Class<?> channelClass = Class.forName("android.app.NotificationChannel");
                Constructor<?> constructor = channelClass.getConstructor(String.class, CharSequence.class, int.class);
                // IMPORTANCE_DEFAULT(3) + 静音无震动：避开 IMPORTANCE_LOW(2) 在国产 ROM 中被静默折叠或降级冻结
                Object channel = constructor.newInstance(PermissionCenter.PRIMARY_CHANNEL_ID, "All In 网关服务", 3);

                Method setDesc = channelClass.getMethod("setDescription", String.class);
                setDesc.invoke(channel, "保持 All In 掌上网关常驻运行与网络畅通");
                try {
                    Class<?> aaClass = Class.forName("android.media.AudioAttributes");
                    Method setSound = channelClass.getMethod("setSound", android.net.Uri.class, aaClass);
                    setSound.invoke(channel, null, null);
                } catch (Throwable ignored) {}
                try {
                    channelClass.getMethod("enableVibration", boolean.class).invoke(channel, Boolean.FALSE);
                } catch (Throwable ignored) {}
                try {
                    channelClass.getMethod("setShowBadge", boolean.class).invoke(channel, Boolean.FALSE);
                } catch (Throwable ignored) {}

                NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (manager != null) {
                    if (PermissionCenter.LEGACY_CHANNEL_ID.equals(PermissionCenter.gatewayChannelId(this))) return;
                    Method createChannel = NotificationManager.class.getMethod("createNotificationChannel", channelClass);
                    createChannel.invoke(manager, channel);
                }
            } catch (Throwable ignored) {}
        }
    }

    private boolean startForegroundNotification() {
        createNotificationChannel();
        try {
            Intent notificationIntent = new Intent().setClassName(getPackageName(), "io.github.mangi.eta.ui.MainActivity");
            int flags = (Build.VERSION.SDK_INT >= 23) ? PendingIntent.FLAG_IMMUTABLE : 0;
            PendingIntent pendingIntent = PendingIntent.getActivity(
                this,
                0,
                notificationIntent,
                flags
            );
            Intent repairIntent = new Intent(this, KeepAliveReceiver.class)
                    .setAction(KeepAliveReceiver.ACTION_TICK)
                    .putExtra(KeepAliveReceiver.EXTRA_REPAIR, true);
            PendingIntent repairPending = PendingIntent.getBroadcast(
                    this,
                    3426,
                    repairIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | flags
            );

            String ip = GatewayServer.getLocalIpAddress();

            Notification.Builder builder = null;
            if (Build.VERSION.SDK_INT >= 26) {
                try {
                    Constructor<Notification.Builder> c = Notification.Builder.class.getConstructor(Context.class, String.class);
                    builder = c.newInstance(this, PermissionCenter.gatewayChannelId(this));
                } catch (Throwable e) {
                    builder = new Notification.Builder(this);
                }
            } else {
                builder = new Notification.Builder(this);
            }

            // 常驻通知：避免被用户滑掉后 ROM 认为该前台服务无意义而降级/冻结
            try {
                Method setOngoing = builder.getClass().getMethod("setOngoing", boolean.class);
                setOngoing.invoke(builder, Boolean.TRUE);
            } catch (Throwable ignored) {}
            try {
                Method setShowWhen = builder.getClass().getMethod("setShowWhen", boolean.class);
                setShowWhen.invoke(builder, Boolean.FALSE);
            } catch (Throwable ignored) {}

            builder.setContentTitle("⚡ All In 网关运行中")
                    .setContentText("监听: " + ip + ":" + effectivePort(this) + " | 隐私脱敏已就绪")
                    .setSmallIcon(io.github.mangi.eta.R.drawable.ic_notification)
                    .setContentIntent(pendingIntent);

            try {
                Notification.Action repairAction = new Notification.Action.Builder(
                        io.github.mangi.eta.R.drawable.ic_notification, "自检 / 恢复", repairPending).build();
                builder.addAction(repairAction);
            } catch (Throwable ignored) {}

            android.media.session.MediaSession.Token mediaToken = BackgroundKeepAlive.activeMediaToken();
            if (mediaToken != null) {
                try {
                    Notification.MediaStyle style = new Notification.MediaStyle()
                            .setMediaSession(mediaToken)
                            .setShowActionsInCompactView(0);
                    builder.setStyle(style);
                } catch (Throwable ignored) {}
            }

            Notification notification = builder.build();

            startForegroundWithType(notification);
            foregroundStartError = "";
            return true;
        } catch (Throwable t) {
            Throwable cause = t;
            while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
            foregroundStartError = cause.getClass().getSimpleName();
            errorType = foregroundStartError;
            foreground = false;
            TYPED_FOREGROUND_OK = false;
            FOREGROUND_TYPE_MASK = 0;
            KeepAliveScheduler.recordStartRestricted(this);
            Log.w("Magpie", "Foreground promotion failed: " + foregroundStartError);
            return false;
        }
    }

    /** API 34+ uses specialUse; 29-33 retains dataSync; older releases use legacy FGS. */
    private void startForegroundWithType(final Notification notification) throws Exception {
        ForegroundServicePolicy.Promoter promoter = new ForegroundServicePolicy.Promoter() {
            @Override public void typed(int type) throws Exception {
                Method method = Service.class.getMethod("startForeground", int.class, Notification.class, int.class);
                method.invoke(GatewayService.this, Integer.valueOf(NOTIFICATION_ID), notification, Integer.valueOf(type));
            }
            @Override public void legacy() { startForeground(NOTIFICATION_ID, notification); }
        };
        int type;
        try { type = ForegroundServicePolicy.promote(Build.VERSION.SDK_INT, BackgroundKeepAlive.audioEnabled(this), promoter); }
        catch (Exception experimentalFailure) {
            if (!BackgroundKeepAlive.audioEnabled(this)) throw experimentalFailure;
            // Keep the base gateway running even when an OEM rejects the optional media type.
            type = ForegroundServicePolicy.promote(Build.VERSION.SDK_INT, false, promoter);
        }
        foreground = true;
        TYPED_FOREGROUND_OK = Build.VERSION.SDK_INT >= 29;
        FOREGROUND_TYPE_MASK = type;
        Log.i("Magpie", "startForeground type=" + ForegroundServicePolicy.name(type));
    }

    private android.media.session.MediaSession.Token notificationMediaToken;

    static void mediaSessionChanged(Context owner) {
        GatewayService service = current;
        if (service == owner) service.updateMediaNotification();
    }

    private void updateMediaNotification() {
        if (!foreground || disposed) return;
        android.media.session.MediaSession.Token token = BackgroundKeepAlive.activeMediaToken();
        if (!java.util.Objects.equals(notificationMediaToken, token) && startForegroundNotification()) {
            notificationMediaToken = token;
        }
    }

    private static boolean isWakeLockHeld() {
        GatewayService s = current;
        if (s == null) return false;
        synchronized (s.lockGuard) {
            return s.wakeLock != null && s.wakeLock.isHeld();
        }
    }

    private static boolean isWifiLockHeld() {
        GatewayService s = current;
        if (s == null) return false;
        synchronized (s.lockGuard) {
            return s.wifiLock != null && s.wifiLock.isHeld();
        }
    }

    private void onGatewayRequestActivity(int observedCount) {
        synchronized (lockGuard) {
            if (disposed) return;
            GatewayServer active = server;
            if ((active == null ? observedCount : active.activeForwardRequests()) > 0) {
                cancelIdleLockRelease();
                acquireLocksNow();
            } else {
                scheduleIdleLockRelease(GatewayKeepAlivePolicy.LOCK_IDLE_GRACE_MS);
            }
        }
    }

    private void boostLocks(long idleGraceMs) {
        synchronized (lockGuard) {
            if (disposed) return;
            acquireLocksNow();
            GatewayServer srv = server;
            if (srv == null || srv.activeForwardRequests() == 0) scheduleIdleLockRelease(idleGraceMs);
            else cancelIdleLockRelease();
        }
    }

    private void acquireLocksNow() {
        synchronized (lockGuard) {
            if (disposed) return;
            try {
                if (wakeLock == null) {
                    PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                    if (pm != null) {
                        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MagpiePocket::WakeLock");
                        wakeLock.setReferenceCounted(false);
                    }
                }
                if (wakeLock != null) {
                    wakeLock.acquire(GatewayKeepAlivePolicy.LOCK_SAFETY_TIMEOUT_MS);
                }
            } catch (Throwable t) { Log.w("Magpie", "Wake lock: " + t.getClass().getSimpleName()); }
            try {
                if (wifiLock == null) {
                    WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                    if (wm != null) {
                        wifiLock = wm.createWifiLock(Build.VERSION.SDK_INT >= 29
                                ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                                "MagpiePocket::WifiLock");
                        wifiLock.setReferenceCounted(false);
                    }
                }
                if (wifiLock != null && !wifiLock.isHeld()) {
                    wifiLock.acquire();
                }
            } catch (Throwable t) { Log.w("Magpie", "Wifi lock: " + t.getClass().getSimpleName()); }
        }
    }

    private void cancelIdleLockRelease() {
        synchronized (lockGuard) {
            idleReleaseGeneration++;
            if (idleLockReleaseFuture != null) {
                idleLockReleaseFuture.cancel(false);
                idleLockReleaseFuture = null;
            }
        }
    }

    private void scheduleIdleLockRelease(long delayMs) {
        java.util.concurrent.ScheduledExecutorService w = worker;
        if (disposed || w == null || w.isShutdown()) return;
        synchronized (lockGuard) {
            if (idleLockReleaseFuture != null) {
                idleLockReleaseFuture.cancel(false);
            }
            long generation = ++idleReleaseGeneration;
            try {
                idleLockReleaseFuture = w.schedule(() -> releaseLocksIfIdle(generation), Math.max(500L, delayMs),
                        java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.RejectedExecutionException ignored) { }
        }
    }

    private void releaseLocksIfIdle(long generation) {
        synchronized (lockGuard) {
            if (generation != idleReleaseGeneration || disposed) return;
            GatewayServer srv = server;
            if (srv == null || srv.activeForwardRequests() == 0) releaseLocksNow();
        }
    }

    private void releaseLocksNow() {
        synchronized (lockGuard) {
            idleReleaseGeneration++;
            if (idleLockReleaseFuture != null) {
                idleLockReleaseFuture.cancel(false);
                idleLockReleaseFuture = null;
            }
            try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Throwable ignored) { }
            try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Throwable ignored) { }
        }
    }

    private void startHealthyTokenMaintenance(GatewayServer gateway) {
        if (!disposed && running && server == gateway) {
            gateway.startTokenMaintenance(() -> tokenMaintenanceNetworkReady(gateway));
        }
    }

    private boolean tokenMaintenanceNetworkReady(GatewayServer gateway) {
        if (disposed || !running || server != gateway || !isGatewayEnabled(this)) return false;
        try {
            ConnectivityManager connectivity = getSystemService(ConnectivityManager.class);
            return connectivity != null && validatedInternet(connectivity.getNetworkCapabilities(connectivity.getActiveNetwork()));
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private static boolean validatedInternet(NetworkCapabilities capabilities) {
        return capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    }

    private void registerNetworkCallback() {
        if (Build.VERSION.SDK_INT < 24) return;
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            android.net.ConnectivityManager.NetworkCallback cb = new android.net.ConnectivityManager.NetworkCallback() {
                private android.net.Network latest;
                private boolean validated;
                @Override
                public synchronized void onAvailable(android.net.Network network) {
                    if (disposed) return;
                    latest = network;
                    validated = false;
                    networkAvailable = true;
                    networkHandler.removeCallbacks(networkCheck);
                    networkHandler.postDelayed(networkCheck, 750L);
                }

                @Override
                public synchronized void onCapabilitiesChanged(android.net.Network network, NetworkCapabilities capabilities) {
                    if (disposed || !network.equals(latest)) return;
                    boolean available = validatedInternet(capabilities);
                    boolean recovered = !validated && available;
                    validated = available;
                    GatewayServer gateway = server;
                    if (recovered && gateway != null) gateway.signalTokenMaintenance();
                }

                @Override
                public synchronized void onLost(android.net.Network network) {
                    if (disposed || !network.equals(latest)) return;
                    latest = null;
                    validated = false;
                    networkAvailable = false;
                    networkHandler.removeCallbacks(networkCheck);
                }
            };
            cm.registerDefaultNetworkCallback(cb);
            networkCallbackRef = cb;
        } catch (Throwable t) {
            Log.w("Magpie", "NetworkCallback: " + t.getClass().getSimpleName());
        }
    }

    private void unregisterNetworkCallback() {
        Object ref = networkCallbackRef;
        networkCallbackRef = null;
        if (ref == null || Build.VERSION.SDK_INT < 24) return;
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null && ref instanceof android.net.ConnectivityManager.NetworkCallback) {
                cm.unregisterNetworkCallback((android.net.ConnectivityManager.NetworkCallback) ref);
            }
        } catch (Throwable ignored) { }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (!foreground) { notifyStateChanged(); stopSelf(); return START_NOT_STICKY; }
        if (!isGatewayEnabled(this)) {
            KeepAliveScheduler.cancel(this);
            stopSelf();
            return START_NOT_STICKY;
        }
        KeepAliveScheduler.schedule(this);
        boolean manual = intent != null && intent.getBooleanExtra(EXTRA_MANUAL_START, false);
        if (manual && checkQueued.get()) scheduleManualFollowup();
        else enqueue(manual ? "manual" : "start");
        return START_STICKY;
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        if (isGatewayEnabled(this)) KeepAliveScheduler.schedule(this);
        else KeepAliveScheduler.cancel(this);
        super.onTaskRemoved(rootIntent);
    }

    /** Native account-only transfer shares the engine and mutation locks with refresh/backup. */
    static AccountTransferPlan.Backend accountTransferBackend(final Context context) {
        final Context app=context.getApplicationContext();
        return new AccountTransferPlan.Backend() {
            public byte[] readConfig() throws Exception {
                synchronized(ENGINE_SERIAL) {
                    GatewayService owner=current;
                    if(PENDING_STOPS.get()!=0)throw new java.io.IOException("网关正在停止，请稍后再试");
                    GatewayServer own=owner==null?null:owner.server;
                    if(own!=null)return own.accountTransferSnapshot();
                    if(isGatewayEnabled(app))throw new java.io.IOException("网关尚未就绪，请稍后再试");
                    return BackupFiles.readFile(new java.io.File(app.getFilesDir(),"config.json"),AccountTransferCodec.MAX_BYTES);
                }
            }
            public byte[] export(byte[] expectedHash,java.util.Set<Integer> selected,long now) throws Exception {
                synchronized(ENGINE_SERIAL) {
                    GatewayService owner=current;
                    if(PENDING_STOPS.get()!=0)throw AccountTransferCodec.invalid("网关正在停止，请稍后重新导出");
                    GatewayServer own=owner==null?null:owner.server;
                    if(own!=null)return own.exportAccountTransfer(expectedHash,selected,now);
                    if(isGatewayEnabled(app))throw AccountTransferCodec.invalid("网关尚未就绪，请稍后重新导出");
                    byte[] bytes=readConfig();
                    try {
                        if(!java.security.MessageDigest.isEqual(expectedHash,AccountTransferCodec.digest(bytes)))throw AccountTransferCodec.invalid("账号已变化，请重新选择导出");
                        com.gaeul.allin.json.JSONObject config=new com.gaeul.allin.json.JSONObject(new String(bytes,java.nio.charset.StandardCharsets.UTF_8));
                        java.util.Map<String,String> fences;
                        try {
                            fences=AccountTransferProtection.readAllFromDirectory(app.getFilesDir());
                        } catch(java.io.IOException damaged) {
                            throw AccountTransferCodec.invalid("刷新保护文件无法完整读取，暂不能安全导出账号");
                        }
                        com.gaeul.allin.json.JSONObject decorated=AccountTransferProtection.decorate(config,fences);
                        return AccountTransferCodec.export(AccountTransferProtection.decorateMiniMax(decorated,selected,new MiniMaxRefreshJournal(app.getFilesDir())),selected,now);
                    } finally {java.util.Arrays.fill(bytes,(byte)0);}
                }
            }
            public com.gaeul.allin.json.JSONObject commit(byte[] expectedHash,AccountTransferCodec.Document document,
                    java.util.Set<Integer> selected,boolean updates,long now) throws Exception {
                synchronized(ENGINE_SERIAL) {
                    GatewayService owner=current;
                    if(PENDING_STOPS.get()!=0)throw new java.io.IOException("网关正在停止，请稍后重新预览");
                    GatewayServer own=owner==null?null:owner.server;
                    if(own!=null)return own.commitAccountTransfer(expectedHash,document,selected,updates,now);
                    if(isGatewayEnabled(app))throw new java.io.IOException("网关尚未就绪，请稍后重新预览");
                    java.io.File file=new java.io.File(app.getFilesDir(),"config.json");
                    byte[] before=BackupFiles.readFile(file,AccountTransferCodec.MAX_BYTES);
                    if(!java.security.MessageDigest.isEqual(expectedHash,AccountTransferCodec.digest(before)))
                        throw new java.io.IOException("预览后配置已变化，未导入，请重新选择文件");
                    AccountTransferPlan.Result result=AccountTransferPlan.merge(new com.gaeul.allin.json.JSONObject(
                            new String(before,java.nio.charset.StandardCharsets.UTF_8)),document,selected,updates,now);
                    if(result.changed)AtomicConfigFile.write(file,result.config.toString(2));
                    return result.summary;
                }
            }
        };
    }

    /** Native backup uses the same engine lock as watchdog start/stop. */
    static BackupCoordinator.Backend backupBackend(final Context context) {
        final Context app = context.getApplicationContext();
        return new BackupCoordinator.Backend() {
            /**
             * Reports an absent durable configuration instead of inventing one: the running
             * server throws "config missing" and the file reader throws when the file is gone, so
             * a restore over a configuration that does not exist is refused during the preview,
             * before the gateway is stopped (see BackupCoordinator's class comment).
             */
            public byte[] readConfig() throws Exception {
                synchronized (ENGINE_SERIAL) {
                    GatewayService s = current;
                    if (PENDING_STOPS.get() != 0) throw new IllegalStateException("gateway stopping");
                    GatewayServer own = s == null ? null : s.server;
                    return own != null ? own.backupDurableConfig() : BackupFiles.readFile(
                            new java.io.File(app.getFilesDir(), "config.json"), EncryptedConfigBackup.MAX_CONFIG_BYTES);
                }
            }
            /**
             * Preserve an unparseable config.json before a restore replaces it. The durable bytes
             * are re-read and matched against the CAS anchor, then written to a content-addressed
             * rescue copy (the same name the recovery state already uses) and verified by reading
             * it back. Any failure aborts the restore before the gateway is stopped.
             */
            public String preserveDamagedConfig(byte[] hash, byte[] damaged) throws Exception {
                synchronized (ENGINE_SERIAL) {
                    if (PENDING_STOPS.get() != 0) throw new IllegalStateException("gateway stopping");
                    return BackupRestoreTransaction.preserveDamaged(
                            new java.io.File(app.getFilesDir(), "config.json"), hash, damaged);
                }
            }
            public byte[] readProtectionForBackup(byte[] config) throws Exception {
                synchronized (ENGINE_SERIAL) {
                    GatewayService s = current;
                    if (PENDING_STOPS.get() != 0) throw new IllegalStateException("gateway stopping");
                    GatewayServer own = s == null ? null : s.server;
                    return own != null
                            ? own.captureBackupProtection(config)
                            : BackupProtectionState.capture(app.getFilesDir(), config);
                }
            }
            public String classifyRestoreMode(byte[] protection) {
                return BackupProtectionState.classifyRestoreMode(app.getFilesDir(), protection);
            }
            public void restoreIfUnchanged(byte[] hash, byte[] replacement, byte[] rollback) throws Exception {
                restoreIfUnchanged(hash, replacement, null, rollback);
            }
            public void restoreIfUnchanged(byte[] hash, byte[] replacement, final byte[] protection, byte[] rollback) throws Exception {
                synchronized (ENGINE_SERIAL) {
                    final GatewayService owner = current;
                    if (PENDING_STOPS.get() != 0) throw new IllegalStateException("gateway stopping");
                    com.gaeul.allin.json.JSONObject restoreConfig = EncryptedConfigBackup.validateConfig(replacement);
                    if (protection != null) BackupProtectionState.validate(protection);
                    Object restoreNetwork = restoreConfig.opt("network");
                    if (restoreConfig.has("network") && !(restoreNetwork instanceof com.gaeul.allin.json.JSONObject))
                        throw new IllegalArgumentException("network config");
                    NetworkPolicy.parse((com.gaeul.allin.json.JSONObject) restoreNetwork);
                    final boolean enabled = isGatewayEnabled(app);
                    if (enabled && (owner == null || owner.disposed)) throw new IllegalStateException("gateway unavailable");
                    final java.io.File config = new java.io.File(app.getFilesDir(), "config.json");
                    BackupRestoreTransaction.Engine engine = new BackupRestoreTransaction.Engine() {
                        public byte[] readCurrent() throws Exception {
                            GatewayServer own = owner == null ? null : owner.server;
                            return own != null ? own.backupDurableConfig() : BackupFiles.readFile(config, EncryptedConfigBackup.MAX_CONFIG_BYTES);
                        }
                        public void retireAndStop() throws Exception {
                            if (owner == null) return;
                            GatewayServer own;
                            synchronized (owner.lifecycle) { own = owner.server; if (own != null) own.retireForRestore(); owner.running = false; owner.phase = "restoring"; }
                            if (own != null) {
                                try { own.stop(); }
                                catch (Throwable failure) { owner.backupStopUncertain = true; throw new IllegalStateException("gateway stop failed", failure); }
                                synchronized (owner.lifecycle) { if (owner.server == own) owner.server = null; owner.backupStopUncertain = false; }
                            }
                        }
                        public void restart() throws Exception {
                            // An in-flight restore can commit after this service instance is stopped.
                            // The next instance reads the newly durable config after ENGINE_SERIAL is released.
                            if (!enabled || owner.disposed || current != owner || !isGatewayEnabled(app)) return;
                            GatewayServer candidate = createGatewayServer(owner);
                            candidate.setRequestActivityListener(owner::onGatewayRequestActivity);
                            boolean published = false;
                            synchronized (owner.lifecycle) { owner.server = candidate; }
                            try {
                                if (owner.disposed) return;
                                candidate.start();
                                if (!candidate.isAlive()) throw new IllegalStateException("gateway failed to start");
                                synchronized (owner.lifecycle) {
                                    if (owner.disposed) return;
                                    owner.running = false;
                                    owner.phase = "awaitingProbe";
                                    published = true;
                                }
                                owner.scheduleFollowup(2000L);
                            } finally {
                                if (!published) {
                                    candidate.retireForRestore();
                                    try { candidate.stop(); synchronized (owner.lifecycle) { if (owner.server == candidate) owner.server = null; } }
                                    catch (Throwable stopFailure) { owner.backupStopUncertain = true; throw new IllegalStateException("candidate stop failed", stopFailure); }
                                }
                            }
                        }
                    };
                    try {
                        final byte[] incomingConfig = replacement;
                        new BackupRestoreTransaction(config, new java.io.File(app.getFilesDir(), "config-rollback.aibk"),
                                engine, stage -> { }).apply(hash, replacement, rollback,
                                protection != null
                                        ? () -> BackupProtectionState.mergeMonotonically(app.getFilesDir(), incomingConfig, protection)
                                        : () -> BackupProtectionState.fenceLegacyBackupOneUseTokens(app.getFilesDir(), incomingConfig));
                    } catch (Exception failure) {
                        if (owner != null) {
                            synchronized (owner.lifecycle) {
                                owner.running = false;
                                owner.phase = "restoreFailed";
                                owner.errorType = failure.getClass().getSimpleName();
                            }
                            if (!owner.disposed && isGatewayEnabled(app)) owner.scheduleFollowup(2000L);
                        }
                        throw failure;
                    } finally { GatewayAuthKeyHolder.invalidate(); }
                }
            }
        };
    }

    @Override public void onDestroy() {
        // Publish the stop before detaching current. A new service or disk transaction
        // must wait for any engine work already holding the monitor to finish.
        PENDING_STOPS.incrementAndGet();
        disposed = true;
        if (current == this) current = null;
        new Thread(this::stopEngineAfterDestroy, "gateway-stop").start();
        unregisterNetworkCallback();
        networkHandler.removeCallbacks(networkCheck);
        if (backgroundKeepAlive != null) backgroundKeepAlive.close();
        TYPED_FOREGROUND_OK = false;
        FOREGROUND_TYPE_MASK = 0;
        foreground = false;
        try { stopForeground(true); } catch (Throwable ignored) { }
        releaseLocksNow();
        if (!isGatewayEnabled(this)) KeepAliveScheduler.cancel(this);
        notifyStateChanged();
        super.onDestroy();
    }

    private void stopEngineAfterDestroy() {
        boolean wakeNext = false;
        synchronized (ENGINE_SERIAL) {
            try {
                if (worker != null) worker.shutdownNow();
                GatewayServer toStop;
                synchronized (lifecycle) {
                    toStop = server;
                    server = null;
                    running = false;
                }
                if (toStop != null) toStop.stop();
            } catch (Throwable failure) {
                Log.w("Magpie", "Gateway stop: " + failure.getClass().getSimpleName());
            } finally {
                wakeNext = PENDING_STOPS.decrementAndGet() == 0;
            }
        }
        if (wakeNext) {
            GatewayService next = current;
            if (next != null && !next.disposed && isGatewayEnabled(next)) next.enqueue("manual");
        }
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
