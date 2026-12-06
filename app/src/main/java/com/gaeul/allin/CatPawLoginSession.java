package com.gaeul.allin;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import com.gaeul.allin.json.JSONObject;

/** Retained only across configuration changes; never holds a detached Activity. */
final class CatPawLoginSession {
    interface Listener { void changed(CatPawLoginSession session); }
    private static final long AUTH_WINDOW_MS = 180_000L;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final NetworkPolicy.Snapshot network;
    private final String path;
    final String accountId;
    String flowId = "", url = "", error = "";
    JSONObject result;
    private boolean started;
    private long authDeadline;
    volatile boolean closing;
    private volatile boolean abandoned;
    private Listener listener;
    private Thread pollThread;
    private LocalBridge.Call pollCall;

    CatPawLoginSession(String accountId, NetworkPolicy.Snapshot network) {
        this.accountId = accountId;
        this.network = network;
        path = accountId.isEmpty() ? CatPawRelogin.STANDARD_PATH : CatPawRelogin.PATH;
    }

    void attach(Listener listener) { this.listener = listener; notifyListener(); }
    void detach() { listener = null; }
    private void notifyListener() { if (listener != null) listener.changed(this); }

    private JSONObject request(String action, JSONObject input, int timeout, LocalBridge.Call call) {
        try (NetworkPolicy.Scope ignored = NetworkPolicy.use(network)) {
            LocalBridge.Result response = LocalBridge.requestResult("POST", path + action,
                    input.toString(), call == null ? new LocalBridge.Call(timeout) : call);
            if (response.transportError.isEmpty() && response.status >= 200 && response.status < 300) {
                return new JSONObject(response.body);
            }
        } catch (Exception ignored) { }
        return null;
    }

    void start() {
        if (started || closing) return;
        started = true;
        new Thread(() -> {
            JSONObject reply = request("init", new JSONObject().put("accountId", accountId), 25000, null);
            main.post(() -> {
                if (reply == null || !reply.optBoolean("ok") || reply.optString("flowId").isEmpty()) {
                    if (!closing && !abandoned) {
                        error = reply == null ? "无法连接网关，请返回后重试" : reply.optString("error", "无法打开妙手官方授权");
                        notifyListener();
                    }
                    return;
                }
                flowId = reply.optString("flowId");
                url = reply.optString("url");
                if (closing || abandoned) cancel();
                else { notifyListener(); poll(); }
            });
        }, "catpaw-login-init").start();
    }

    void restore(String id, String savedUrl, boolean wasClosing) {
        started = true;
        authDeadline = SystemClock.elapsedRealtime() + AUTH_WINDOW_MS;
        flowId = id;
        url = savedUrl;
        notifyListener();
        if (id.isEmpty()) {
            result = new JSONObject().put("status", "unknown");
            notifyListener();
        } else if (wasClosing) close(false);
        else poll();
    }

    private void poll() {
        final String id = flowId;
        final long deadline = authDeadline = SystemClock.elapsedRealtime() + AUTH_WINDOW_MS;
        pollThread = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted() && SystemClock.elapsedRealtime() < deadline) {
                try { Thread.sleep(1200); } catch (InterruptedException stopped) { return; }
                LocalBridge.Call call = new LocalBridge.Call(55000);
                synchronized (this) {
                    if (closing || abandoned) return;
                    pollCall = call;
                }
                JSONObject reply = request("poll", new JSONObject().put("flowId", id), 55000, call);
                synchronized (this) { if (pollCall == call) pollCall = null; }
                if (Thread.currentThread().isInterrupted()) return;
                if (!terminal(reply)) continue;
                main.post(() -> { if (!closing && !abandoned) { result = reply; notifyListener(); } });
                return;
            }
            if (Thread.currentThread().isInterrupted()) return;
            JSONObject status = request("status", new JSONObject().put("flowId", id), 1000, null);
            main.post(() -> {
                if (closing || abandoned) return;
                result = terminal(status) ? status : new JSONObject().put("status", "unknown");
                notifyListener();
            });
        }, "catpaw-login-poll");
        pollThread.start();
    }

    void close(boolean abandon) {
        if (closing) { if (abandon) { abandoned = true; detach(); } return; }
        closing = true;
        abandoned = abandon;
        if (abandon) detach();
        if (pollThread != null) pollThread.interrupt();
        synchronized (this) { if (pollCall != null) pollCall.cancel(); }
        notifyListener();
        if (!flowId.isEmpty()) cancel();
        else {
            // No poll could have run yet. Finish the Activity while init owns late cleanup.
            result = new JSONObject().put("status", "cancelled");
            notifyListener();
        }
    }

    private void cancel() {
        final String id = flowId;
        final long deadline = authDeadline;
        new Thread(() -> {
            JSONObject input = new JSONObject().put("flowId", id);
            JSONObject reply;
            do {
                reply = request("cancel", input, 1500, null);
                if (!terminal(reply)) reply = request("status", input, 1000, null);
                if (terminal(reply) || SystemClock.elapsedRealtime() >= deadline) break;
                try { Thread.sleep(500); } catch (InterruptedException stopped) { return; }
            } while (true);
            JSONObject confirmed = terminal(reply) ? reply : new JSONObject().put("status", "unknown");
            main.post(() -> { result = confirmed; notifyListener(); });
        }, "catpaw-login-cancel").start();
    }

    private static boolean terminal(JSONObject reply) {
        if (reply == null) return false;
        String status = reply.optString("status");
        return !status.isEmpty() && !"pending".equals(status);
    }
}
