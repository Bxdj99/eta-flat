package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.IOException;
import java.net.URI;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Official CatPaw polling. The gateway monitor serializes cancellation and writes. */
final class CatPawRelogin {
    static final String PATH = "/api/auth/catpaw/relogin/";
    static final String STANDARD_PATH = "/api/auth/catpaw/login/";
    private static final long PREPARE_TIMEOUT = TimeUnit.SECONDS.toNanos(15);
    private static final long AUTH_TIMEOUT = TimeUnit.MINUTES.toNanos(3);
    private static final long RESULT_RETENTION = TimeUnit.MINUTES.toNanos(2);
    private static final String CHANGED = "账号已变更，请刷新账号列表后重试";

    interface Store {
        JSONObject config();
        long revision(String accountId);
        boolean available();
        void save(JSONObject config) throws IOException;
        JSONObject saveStandard(String name, String token, String uid, Set<String> verifiedCredentials) throws IOException;
        JSONObject refreshBalance(JSONObject account, long revision) throws Exception;
    }

    private static final class Flow {
        final String accountId, uid;
        final boolean standard, legacy;
        final JSONObject original;
        final long revision;
        long deadline = System.nanoTime() + PREPARE_TIMEOUT;
        String sid, url;
        boolean opening, polling, changed, saved;
        long committedRevision;
        JSONObject result;
        long resultDeadline;

        Flow(String accountId, String uid, JSONObject original, long revision, boolean standard, boolean legacy) {
            this.accountId = accountId;
            this.uid = uid;
            this.original = original == null ? null : new JSONObject(original.toString());
            this.standard = standard;
            this.legacy = legacy;
            this.revision = revision;
        }
    }

    private final Object lock;
    private final Store store;
    private final Map<String, Flow> flows = new HashMap<>();

    CatPawRelogin(Object lock, Store store) {
        this.lock = lock;
        this.store = store;
    }

    void observeConfig(JSONObject next) {
        synchronized (lock) {
            for (Flow flow : flows.values()) {
                if (!flow.standard && !flow.saved && flow.result == null && !flow.original.similar(account(next, flow.accountId))) {
                    flow.changed = true;
                }
            }
        }
    }

    JSONObject request(String action, JSONObject input, boolean standard) {
        return request(action, input, standard, false);
    }

    JSONObject legacyInit() {
        JSONObject opened = request("init", new JSONObject(), true, true);
        if (!opened.optBoolean("ok")) return opened;
        synchronized (lock) {
            Flow flow = flows.get(opened.optString("flowId"));
            if (flow == null || flow.sid == null) return unknown();
            return new JSONObject().put("ok", true).put("url", flow.url).put("sid", flow.sid).put("intervalMs", 1000);
        }
    }

    JSONObject legacyPoll(String sid) {
        if (sid.isEmpty()) return failed("缺少 sid");
        String id = "";
        synchronized (lock) {
            for (Map.Entry<String, Flow> entry : flows.entrySet()) {
                if (entry.getValue().legacy && sid.equals(entry.getValue().sid)) {
                    if (!id.isEmpty()) return unknown();
                    id = entry.getKey();
                }
            }
        }
        if (id.isEmpty()) return failed("登录流程已失效，请重新发起");
        return request("poll", new JSONObject().put("flowId", id), true, true);
    }

    private JSONObject request(String action, JSONObject input, boolean standard, boolean legacy) {
        if ("init".equals(action) || "prepare".equals(action)) {
            JSONObject prepared = prepare(input.optString("accountId", ""), standard, legacy);
            return "init".equals(action) && prepared.optBoolean("ok") ? open(prepared.getString("flowId"), standard, legacy) : prepared;
        }
        if ("open".equals(action)) return open(input.optString("flowId", ""), standard, legacy);
        if (!"poll".equals(action) && !"cancel".equals(action) && !"status".equals(action)) {
            return failed("未知的妙手重新登录操作");
        }
        String id = input.optString("flowId", "");
        Flow flow;
        synchronized (lock) {
            flow = flows.get(id);
            if (flow == null || flow.standard != standard || flow.legacy != legacy) return unknown();
            if (flow.result != null) {
                if (System.nanoTime() < flow.resultDeadline) {
                    if (!flow.standard && "ready".equals(flow.result.optString("status")) && !committedCurrent(flow)) {
                        flow.result = accountChanged();
                    }
                    return flow.result;
                }
                flows.remove(id);
                return unknown();
            }
            if (flow.saved) {
                if (!committedCurrent(flow)) return finish(flow, accountChanged());
                if ("poll".equals(action)) return pending();
                return new JSONObject().put("ok", true).put("status", "committed").put("accountId", flow.accountId);
            }
            if ("cancel".equals(action)) {
                return finish(flow, failed("已取消妙手重新登录").put("status", "cancelled"));
            }
            if (System.nanoTime() >= flow.deadline) return finish(flow, failed("妙手授权已超时，请重新登录"));
            if (!current(flow)) return finish(flow, failed(CHANGED));
            if ("status".equals(action) || flow.sid == null || flow.polling) return pending();
            flow.polling = true;
        }
        try { return poll(flow); }
        finally { synchronized (lock) { flow.polling = false; } }
    }

    private JSONObject prepare(String accountId, boolean standard, boolean legacy) {
        String id = UUID.randomUUID().toString();
        synchronized (lock) {
            JSONObject original = standard ? null : account(store.config(), accountId);
            if (!store.available() || (!standard && original == null)) return failed(CHANGED);
            String uid = standard ? "" : CatPawAuth.stableUid(original.opt("uid"));
            if (!standard && (Boolean.FALSE.equals(original.opt("transferLoginVerified")) || uid.isEmpty())) {
                return failed("原账号缺少已核验的妙手 UID，请使用供应商页的常规网页登录")
                        .put("status", "standard_login_required");
            }
            long revision = standard ? 0 : store.revision(accountId);
            if (!standard && revision == 0) return failed(CHANGED);
            long now = System.nanoTime();
            flows.values().removeIf(f -> f.result != null ? now >= f.resultDeadline : !f.opening && !f.polling && now >= f.deadline);
            int count = 0;
            for (Flow flow : flows.values()) {
                if (flow.standard == standard && flow.legacy == legacy) count++;
            }
            if (count >= 32) return failed("妙手授权暂时繁忙，请稍后重试");
            flows.put(id, new Flow(accountId, uid, original, revision, standard, legacy));
            return new JSONObject().put("ok", true).put("flowId", id);
        }
    }

    private JSONObject open(String id, boolean standard, boolean legacy) {
        Flow flow;
        synchronized (lock) {
            flow = flows.get(id);
            if (flow == null || flow.standard != standard || flow.legacy != legacy) return unknown();
            if (flow.result != null) {
                return "cancelled".equals(flow.result.optString("status")) && System.nanoTime() < flow.resultDeadline
                        ? flow.result : unknown();
            }
            if (flow.saved) return unknown();
            if (!current(flow) || System.nanoTime() >= flow.deadline) {
                return finish(flow, failed(CHANGED));
            }
            if (flow.url != null) return opened(id, flow.url);
            if (flow.opening) return pending();
            flow.opening = true;
            flow.deadline = System.nanoTime() + AUTH_TIMEOUT;
        }
        CatPawAuth.Flow official = CatPawAuth.startLogin();
        synchronized (lock) {
            flow.opening = false;
            if (flow.result != null) return flow.result;
            if (!current(flow) || System.nanoTime() >= flow.deadline) {
                return finish(flow, failed(CHANGED));
            }
            if (official == null || !official.error.isEmpty() || official.sid.isEmpty() || !secureUrl(official.entryUrl)) {
                return finish(flow, failed("无法打开妙手官方授权，请检查网络后重试"));
            }
            flow.sid = official.sid;
            flow.url = official.entryUrl;
            return opened(id, flow.url);
        }
    }

    private static JSONObject opened(String id, String url) {
        return new JSONObject().put("ok", true).put("url", url).put("flowId", id);
    }

    private JSONObject poll(Flow flow) {
        String token;
        try { token = CatPawAuth.pollToken(flow.sid); }
        catch (Exception unavailable) { token = ""; }
        String[] user = flow.standard && token != null && !token.isEmpty() ? CatPawAuth.currentUser(token) : null;
        String uid = "";
        if (!flow.standard && token != null && !token.isEmpty()) {
            try { uid = CatPawAuth.stableUid(CatPawAuth.verifiedUid(token)); }
            catch (Exception unavailable) { /* Identity must be verified before writing. */ }
        }
        Set<String> verifiedCredentials = user == null || user[0].isEmpty()
                ? Collections.emptySet() : verifyImportedCredentials(flow, token, user[0]);
        JSONObject updated;
        synchronized (lock) {
            if (flow.result != null) return flow.result;
            if (System.nanoTime() >= flow.deadline) return finish(flow, failed("妙手授权已超时，请重新登录"));
            if (!current(flow)) return finish(flow, failed(CHANGED));
            if (token == null || token.isEmpty()) return pending();
            if (flow.standard) {
                try { return finish(flow, store.saveStandard(user[1], token, user[0], verifiedCredentials)); }
                catch (IOException failed) { return finish(flow, failed("妙手账号更新未保存，请重试")); }
            }
            if (uid.isEmpty()) return finish(flow, failed("无法核验本次授权的妙手 UID，请重新发起授权"));
            if (!flow.uid.equals(uid)) return finish(flow, failed("授权账号和原妙手账号不一致，请使用原账号登录"));
            JSONObject next = new JSONObject(store.config().toString());
            JSONObject provider = provider(next);
            JSONArray accounts = provider.optJSONArray("accounts");
            updated = account(next, flow.accountId);
            for (int i = 0; i < accounts.length(); i++) {
                JSONObject other = accounts.optJSONObject(i);
                if (other != null && other != updated && (token.equals(other.optString("token")) || token.equals(other.optString("access")))) {
                    return finish(flow, failed("本次授权已关联到池内其他账号，请检查账号列表"));
                }
            }
            JSONArray before = new JSONArray(accounts.toString());
            updated.put("token", token);
            if (updated.has("access")) updated.put("access", token);
            AccountPoolPolicy.synchronizeKeys(provider, before);
            try { store.save(next); }
            catch (IOException failed) { return finish(flow, failed("妙手账号更新未保存，请重试")); }
            flow.committedRevision = store.revision(flow.accountId);
            flow.saved = true;
        }
        JSONObject balance = null;
        try { balance = store.refreshBalance(updated, flow.committedRevision); }
        catch (Exception unavailable) { /* Login is already saved. Balance is a separate result. */ }
        synchronized (lock) {
            if (flow.result != null) return flow.result;
            if (!committedCurrent(flow)) return finish(flow, accountChanged());
            if (balance == null) balance = new JSONObject().put("accountId", flow.accountId).put("errorKind", "unavailable");
            return finish(flow, new JSONObject().put("ok", true).put("status", "ready")
                    .put("accountId", flow.accountId).put("balance", balance));
        }
    }

    private Set<String> verifyImportedCredentials(Flow flow, String token, String uid) {
        Set<String> candidates = new LinkedHashSet<>();
        Set<String> verified = new LinkedHashSet<>();
        synchronized (lock) {
            if (flow.result != null || !current(flow)) return verified;
            JSONObject catpaw = provider(store.config());
            JSONArray accounts = catpaw == null ? null : catpaw.optJSONArray("accounts");
            for (int i = 0; accounts != null && i < accounts.length(); i++) {
                JSONObject account = accounts.optJSONObject(i);
                if (account == null) continue;
                String owner = CatPawAuth.stableUid(account.opt("uid"));
                String credential = savedCredential(account);
                boolean trusted = !owner.isEmpty() && !Boolean.FALSE.equals(account.opt("transferLoginVerified"));
                if ((trusted && uid.equals(owner)) || token.equals(credential)) return verified;
                if (!trusted && !credential.isEmpty() && (owner.isEmpty() || uid.equals(owner))) candidates.add(credential);
            }
        }
        // Each identity request can take ten seconds. Keep the poll inside its bridge timeout.
        int remaining = 3;
        for (String credential : candidates) {
            synchronized (lock) {
                if (flow.result != null || !current(flow) || System.nanoTime() >= flow.deadline) break;
            }
            if (remaining-- == 0) break;
            try { if (uid.equals(CatPawAuth.verifiedUid(credential))) verified.add(credential); }
            catch (Exception unavailable) { /* Expired imported credentials cannot prove ownership. */ }
        }
        return verified;
    }

    static String savedCredential(JSONObject account) {
        String access = account.optString("access").trim();
        return access.isEmpty() ? account.optString("token").trim() : access;
    }

    private boolean committedCurrent(Flow flow) {
        return store.available() && flow.committedRevision != 0
                && flow.committedRevision == store.revision(flow.accountId)
                && account(store.config(), flow.accountId) != null;
    }

    private static JSONObject accountChanged() { return failed(CHANGED).put("status", "account_changed"); }

    private boolean current(Flow flow) {
        return store.available() && (flow.standard || (!flow.changed && flow.revision == store.revision(flow.accountId)
                && flow.original.similar(account(store.config(), flow.accountId))));
    }

    private static JSONObject provider(JSONObject config) {
        return unique(config == null ? null : config.optJSONArray("providers"), CatPawAuth.ID);
    }

    private static JSONObject account(JSONObject config, String id) {
        JSONObject provider = provider(config);
        return AccountGenerations.enabled(provider) ? unique(provider.optJSONArray("accounts"), id) : null;
    }

    private static JSONObject unique(JSONArray rows, String id) {
        if (id.isEmpty()) return null;
        JSONObject found = null;
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null && id.equals(row.optString("id"))) {
                if (found != null || !AccountGenerations.enabled(row)) return null;
                found = row;
            }
        }
        return found;
    }

    private static boolean secureUrl(String url) {
        try {
            URI uri = new URI(url);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null;
        } catch (Exception invalid) { return false; }
    }

    private static JSONObject finish(Flow flow, JSONObject result) {
        flow.result = result;
        flow.resultDeadline = System.nanoTime() + RESULT_RETENTION;
        return result;
    }

    private static JSONObject pending() { return new JSONObject().put("ok", true).put("status", "pending"); }
    private static JSONObject failed(String error) { return new JSONObject().put("ok", false).put("status", "failed").put("error", error); }
    private static JSONObject unknown() {
        return failed("无法确认本次重新登录结果，请返回账号列表检查后重试").put("status", "unknown");
    }
}
