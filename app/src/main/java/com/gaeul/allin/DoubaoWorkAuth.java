package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;

/** Doubao Work (豆包工作) HTTPS session, cookie verification, model catalog, quota/read-only checkin, and cooldown. */
public final class DoubaoWorkAuth {
    public static final String BASE = "https://www.doubao.com";
    public static final String LOGIN_URL = "https://www.doubao.com/chat/";
    public static final String FALLBACK_BOT = "7338286299411103781";
    public static final String CAMPAIGN_SCENE = "pc_incentive_task_mvp_v3";
    static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/147.0.0.0 Safari/537.36";
    static final long CHALLENGE_COOLDOWN_MS = 5 * 60 * 1000L;
    private static final long PROBE_INTERVAL_MS = 30 * 1000L;

    public interface ConnectionFactory {
        HttpURLConnection open(String url) throws IOException;
    }

    public static final ConnectionFactory DEFAULT_FACTORY = url -> NetworkPolicy.capture().openHttp(url);

    private static final ConcurrentHashMap<String, Long> CHALLENGE_UNTIL = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> LAST_PROBE_AT = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Object> ACCOUNT_LOCKS = new ConcurrentHashMap<>();

    private DoubaoWorkAuth() {}

    public static final class Failure extends IOException {
        public final int status;
        public final String code;
        public final boolean signInExpired;
        public final boolean captchaRequired;
        public final long upstreamCode;

        public Failure(int status, String code, String message) {
            this(status, code, message, status == 401, "captcha_required".equals(code), 0);
        }

        public Failure(int status, String code, String message, boolean signInExpired, boolean captchaRequired, long upstreamCode) {
            super(message);
            this.status = status;
            this.code = code == null ? "upstream_error" : code;
            this.signInExpired = signInExpired;
            this.captchaRequired = captchaRequired;
            this.upstreamCode = upstreamCode;
        }
    }

    static Object accountLock(String accountKey) {
        String k = (accountKey == null || accountKey.isEmpty()) ? "default" : accountKey;
        Object existing = ACCOUNT_LOCKS.get(k);
        if (existing != null) return existing;
        Object created = new Object();
        Object prev = ACCOUNT_LOCKS.putIfAbsent(k, created);
        return prev != null ? prev : created;
    }

    static long challengeLeft(String accountKey) {
        if (accountKey == null || accountKey.isEmpty()) return 0;
        Long until = CHALLENGE_UNTIL.get(accountKey);
        if (until == null) return 0;
        long left = until - System.currentTimeMillis();
        if (left <= 0) { CHALLENGE_UNTIL.remove(accountKey, until); return 0; }
        return left;
    }

    static void noteChallenge(String accountKey, long durationMs) {
        if (accountKey == null || accountKey.isEmpty()) return;
        long now = System.currentTimeMillis();
        long target = now + Math.max(30_000L, durationMs);
        CHALLENGE_UNTIL.merge(accountKey, target, Math::max);
        LAST_PROBE_AT.put(accountKey, now);
    }

    static void clearChallenge(String accountKey) {
        if (accountKey == null || accountKey.isEmpty()) return;
        CHALLENGE_UNTIL.remove(accountKey);
        LAST_PROBE_AT.remove(accountKey);
    }

    static boolean probeChallengeIfDue(JSONObject account, String accountKey, ConnectionFactory factory,
                                       String baseUrlOverride, RequestContext req) {
        if (challengeLeft(accountKey) <= 0) return true;
        long now = System.currentTimeMillis();
        Long prev = LAST_PROBE_AT.get(accountKey);
        if (prev != null && now - prev < PROBE_INTERVAL_MS) return false;
        LAST_PROBE_AT.put(accountKey, now);
        try {
            apiJson(account, "/alice/user/launch", new JSONObject(), null, factory, baseUrlOverride, req);
            clearChallenge(accountKey);
            return true;
        } catch (Failure f) {
            if (f.captchaRequired || f.status == 403 || f.status == 429) {
                CHALLENGE_UNTIL.merge(accountKey, System.currentTimeMillis() + PROBE_INTERVAL_MS, Math::max);
            }
            return false;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** Parse "a=1; b=2" or "Cookie: a=1; b=2" into a sanitized Cookie header map. */
    public static Map<String, String> parseCookieHeader(String raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null) return out;
        String body = raw.trim().replaceFirst("(?i)^cookie\\s*:\\s*", "");
        for (String part : body.split(";")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            String name = part.substring(0, eq).trim();
            String val = part.substring(eq + 1).trim();
            if (name.isEmpty()) continue;
            if (name.indexOf('\r') >= 0 || name.indexOf('\n') >= 0 || val.indexOf('\r') >= 0 || val.indexOf('\n') >= 0) continue;
            out.put(name, val);
        }
        return out;
    }

    public static String normalizeCookieHeader(String raw) throws Failure {
        Map<String, String> map = parseCookieHeader(raw);
        if (!hasSessionCookie(map)) {
            throw new Failure(400, "invalid_cookie", "Cookie 中缺少 sessionid 或 sessionid_ss，请登录后复制完整 Cookie");
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    public static boolean hasSessionCookie(String raw) {
        return hasSessionCookie(parseCookieHeader(raw));
    }

    private static boolean hasSessionCookie(Map<String, String> map) {
        String s1 = map.get("sessionid");
        String s2 = map.get("sessionid_ss");
        return (s1 != null && !s1.isEmpty()) || (s2 != null && !s2.isEmpty());
    }

    static JSONObject clientInfoFromCookie(String cookieHeader) {
        Map<String, String> map = parseCookieHeader(cookieHeader);
        String deviceId = pickNumeric(map, "device_id", "deviceid", "s_v_web_id_number");
        String webId = pickNumeric(map, "web_id", "webid");
        if (webId.isEmpty()) webId = deviceId;
        if (deviceId.isEmpty()) deviceId = webId;
        String teaUuid = pickNumeric(map, "tea_uuid", "user_unique_id", "uuid");
        if (teaUuid.isEmpty()) teaUuid = deviceId;
        String fp = map.containsKey("s_v_web_id") ? map.get("s_v_web_id") : map.getOrDefault("fp", "");
        String ttwid = map.getOrDefault("ttwid", "");
        JSONObject info = new JSONObject();
        if (!deviceId.isEmpty()) info.put("deviceId", deviceId);
        if (!webId.isEmpty()) info.put("webId", webId);
        if (!teaUuid.isEmpty()) info.put("teaUuid", teaUuid);
        if (fp != null && !fp.isEmpty()) info.put("fingerprint", fp);
        if (ttwid != null && !ttwid.isEmpty()) info.put("ttwid", ttwid);
        return info;
    }

    private static String pickNumeric(Map<String, String> map, String... keys) {
        for (String k : keys) {
            String v = map.get(k);
            if (v != null && v.matches("[1-9][0-9]*")) return v;
        }
        return "";
    }

    static String buildUrl(JSONObject account, String path, Map<String, String> extraParams, String baseUrlOverride) throws Exception {
        String origin = (baseUrlOverride != null && !baseUrlOverride.isEmpty()) ? baseUrlOverride : BASE;
        while (origin.endsWith("/")) origin = origin.substring(0, origin.length() - 1);
        Map<String, String> q = new LinkedHashMap<>();
        q.put("aid", "497858");
        q.put("real_aid", "497858");
        q.put("device_platform", "web");
        q.put("doubao_device_platform", "web");
        q.put("version_code", "20800");
        q.put("language", "zh");
        q.put("samantha_web", "1");
        q.put("use-olympus-account", "1");
        q.put("pkg_type", "release_version");
        q.put("web_platform", "browser");

        if (account != null) {
            String webId = account.optString("webId", "");
            String deviceId = account.optString("deviceId", webId);
            String teaUuid = account.optString("teaUuid", webId);
            String fp = account.optString("fingerprint", "");
            String ttwid = account.optString("ttwid", "");
            String country = account.optString("country", "");
            if (!webId.isEmpty()) q.put("web_id", webId);
            if (!deviceId.isEmpty()) q.put("device_id", deviceId);
            if (!teaUuid.isEmpty()) q.put("tea_uuid", teaUuid);
            if (!fp.isEmpty()) q.put("fp", fp);
            if (!ttwid.isEmpty()) q.put("ttwid", ttwid);
            q.put("tz_name", TimeZone.getDefault().getID());
            if (!country.isEmpty()) { q.put("region", country); q.put("sys_region", country); }
        }
        if (extraParams != null) q.putAll(extraParams);

        StringBuilder sb = new StringBuilder(origin).append(path.startsWith("/") ? path : "/" + path).append('?');
        boolean first = true;
        for (Map.Entry<String, String> e : q.entrySet()) {
            if (!first) sb.append('&');
            first = false;
            sb.append(URLEncoder.encode(e.getKey(), "UTF-8")).append('=').append(URLEncoder.encode(e.getValue(), "UTF-8"));
        }
        return sb.toString();
    }

    static String accountCookie(JSONObject account) {
        if (account == null) return "";
        String c = account.optString("cookie", "");
        if (c.isEmpty()) c = account.optString("token", "");
        return c.trim();
    }

    static void applyStandardHeaders(HttpURLConnection conn, JSONObject account, String accept) {
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Agw-Js-Conv", "str");
        conn.setRequestProperty("Origin", BASE);
        conn.setRequestProperty("Referer", BASE + "/");
        conn.setRequestProperty("User-Agent", UA);
        conn.setRequestProperty("Accept", accept == null ? "application/json" : accept);
        conn.setRequestProperty("Accept-Encoding", "text/event-stream".equals(accept) ? "identity" : "gzip");
        conn.setRequestProperty("Connection", "close");
        String cookie = accountCookie(account);
        if (!cookie.isEmpty()) conn.setRequestProperty("Cookie", cookie);
    }

    static String readText(InputStream raw, int maxBytes) throws IOException {
        if (raw == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n, total = 0;
        try (InputStream in = raw) {
            while ((n = in.read(buf)) >= 0) {
                int take = Math.min(n, maxBytes - total);
                if (take > 0) { out.write(buf, 0, take); total += take; }
                if (total >= maxBytes) break;
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    static InputStream maybeGunzip(HttpURLConnection conn, InputStream in) throws IOException {
        if (in == null) return null;
        String enc = conn.getContentEncoding();
        if ("gzip".equalsIgnoreCase(enc)) return new GZIPInputStream(in);
        return in;
    }

    static JSONObject readDecision(JSONObject payload) {
        if (payload == null) return null;
        JSONObject extra = payload.optJSONObject("extra");
        Object raw = extra != null && extra.has("decision") ? extra.opt("decision") : payload.opt("decision");
        if (raw instanceof JSONObject) return (JSONObject) raw;
        if (raw instanceof String && !((String) raw).trim().isEmpty()) {
            try { return new JSONObject((String) raw); } catch (Exception ignored) {}
        }
        return null;
    }

    public static Failure mapUpstreamError(JSONObject payload, int fallbackHttpStatus) {
        long code = 0;
        String msg = "";
        if (payload != null) {
            JSONObject err = payload.optJSONObject("error");
            if (err != null) {
                code = err.optLong("code", 0);
                msg = err.optString("message", "");
            }
            if (code == 0) code = payload.optLong("error_code", payload.optLong("code", 0));
            if (msg.isEmpty()) {
                msg = payload.optString("error_msg", payload.optString("message", payload.optString("msg", "")));
            }
            JSONObject details = payload.optJSONObject("error_details");
            if (msg.isEmpty() && details != null) msg = details.optString("error_message", "");
        }
        if (msg.isEmpty()) msg = "豆包上游返回错误";

        int status = fallbackHttpStatus >= 400 ? fallbackHttpStatus : 502;
        String ourCode = "upstream_error";
        if (code == 710012000L) { status = 401; ourCode = "sign_in_required"; }
        else if (code == 710012001L) { status = 401; ourCode = "sign_in_expired"; }
        else if (code == 710010202L || code == 710020202L) { status = 400; ourCode = "invalid_param"; }
        else if (code == 710022004L) { status = 403; ourCode = "captcha_required"; }
        else if (code == 710012004L) { status = 429; ourCode = "rate_limited"; }
        else if (code == 710010702L) { status = 403; ourCode = "checkin_rejected"; }

        JSONObject decision = readDecision(payload);
        boolean challenge = (code == 710022004L) || (code == 710012004L && decision != null);
        if (challenge) ourCode = "captcha_required";

        String hint;
        if (challenge) {
            String subtype = decision == null ? "" : decision.optString("subtype", "");
            if (subtype.matches("(?i).*(device|session|fingerprint).*")) {
                hint = "请求缺少有效设备标识，请重新登录豆包工作账号";
            } else if (subtype.matches("(?i).*(rate|frequen|speed).*")) {
                hint = "请求频率过高触发风控，请暂停几分钟后再试";
            } else {
                hint = "豆包要求人工验证：请打开 https://www.doubao.com/chat/ 手动发一句话过掉验证后再试";
            }
        } else if ("sign_in_required".equals(ourCode) || "sign_in_expired".equals(ourCode)) {
            hint = "豆包工作登录态已失效，请重新登录";
        } else if ("invalid_param".equals(ourCode)) {
            hint = "豆包拒绝了请求参数（常见原因为单条内容超长），请精简上下文后重试";
        } else if ("rate_limited".equals(ourCode)) {
            hint = "豆包侧限流，请稍后再试";
        } else if ("checkin_rejected".equals(ourCode)) {
            hint = "签到只能在豆包电脑版完成，网页接口会被服务端拒绝，网关仅显示状态不代签";
        } else {
            hint = "";
        }
        String text = hint.isEmpty() ? msg : (msg + "（" + hint + "）");
        if (text.length() > 360) text = text.substring(0, 360);
        boolean expired = status == 401 || "sign_in_required".equals(ourCode) || "sign_in_expired".equals(ourCode);
        return new Failure(status, ourCode, text, expired, challenge, code);
    }

    static JSONObject apiJson(JSONObject account, String path, JSONObject body, Map<String, String> extraParams,
                              ConnectionFactory factory, String baseUrlOverride, RequestContext req) throws Exception {
        String url = buildUrl(account, path, extraParams, baseUrlOverride);
        HttpURLConnection conn = factory.open(url);
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod(body == null ? "GET" : "POST");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            applyStandardHeaders(conn, account, "application/json");
            if (body != null) {
                conn.setDoOutput(true);
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(bytes.length);
                if (req != null) { req.check(); req.attach(conn); }
                try (OutputStream os = conn.getOutputStream()) { os.write(bytes); }
            } else if (req != null) {
                req.check(); req.attach(conn);
            }
            int code = conn.getResponseCode();
            InputStream stream = maybeGunzip(conn, code >= 400 ? conn.getErrorStream() : conn.getInputStream());
            String text = readText(stream, 1024 * 1024);
            if (code < 200 || code >= 300) {
                JSONObject errObj = null;
                try { errObj = new JSONObject(text); } catch (Exception ignored) {}
                throw mapUpstreamError(errObj != null ? errObj : new JSONObject().put("message", "HTTP " + code), code);
            }
            JSONObject parsed;
            try { parsed = new JSONObject(text); }
            catch (Exception invalid) { throw new Failure(502, "invalid_response", "豆包返回的不是合法 JSON"); }
            if ((parsed.has("code") && parsed.optInt("code", 0) != 0) || "error".equals(parsed.optString("message", ""))) {
                JSONObject d = parsed.optJSONObject("data");
                JSONObject errPayload = (d != null && d.has("error_code")) ? d : parsed;
                throw mapUpstreamError(errPayload, 502);
            }
            JSONObject data = parsed.optJSONObject("data");
            if (data == null) throw new Failure(502, "invalid_response", "豆包响应缺少 data 字段");
            return data;
        } finally {
            if (req != null) req.detach(conn);
            conn.disconnect();
        }
    }

    static String apiHtml(JSONObject account, String path, ConnectionFactory factory,
                          String baseUrlOverride, RequestContext req) throws Exception {
        String url = buildUrl(account, path, null, baseUrlOverride);
        for (int hop = 0; hop < 3; hop++) {
            HttpURLConnection conn = factory.open(url);
            try {
                conn.setInstanceFollowRedirects(false);
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(30000);
                applyStandardHeaders(conn, account, "text/html");
                if (req != null) { req.check(); req.attach(conn); }
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    if (loc != null && !loc.trim().isEmpty()) {
                        java.net.URI next = new java.net.URI(url).resolve(loc.trim());
                        String host = next.getHost() == null ? "" : next.getHost().toLowerCase(Locale.ROOT);
                        if (host.equals("www.doubao.com") || host.equals("127.0.0.1")) {
                            url = next.toString();
                            continue;
                        }
                    }
                }
                InputStream stream = maybeGunzip(conn, code >= 400 ? conn.getErrorStream() : conn.getInputStream());
                if (code < 200 || code >= 300) {
                    throw new Failure(code >= 400 ? code : 502, "upstream_error", "获取豆包页面失败（HTTP " + code + "）");
                }
                return readText(stream, 4 * 1024 * 1024);
            } finally {
                if (req != null) req.detach(conn);
                conn.disconnect();
            }
        }
        throw new Failure(502, "upstream_error", "获取豆包页面重定向过多");
    }

    /** Verify Cookie against /passport/account/info/v2/ and /alice/user/launch; returns normalized account JSON. */
    public static JSONObject verifyAndBuildAccount(String rawCookie, String preferredName, String source,
                                                   ConnectionFactory factory, String baseUrlOverride,
                                                   RequestContext req) throws Exception {
        String cookie = normalizeCookieHeader(rawCookie);
        JSONObject info = clientInfoFromCookie(cookie);
        JSONObject probe = new JSONObject();
        probe.put("cookie", cookie);
        probe.put("token", cookie);
        for (String k : new String[]{"deviceId", "webId", "teaUuid", "fingerprint", "ttwid"}) {
            if (info.has(k)) probe.put(k, info.optString(k));
        }

        Map<String, String> infoParams = new LinkedHashMap<>();
        infoParams.put("account_sdk_source", "web");
        infoParams.put("sdk_version", "2.2.5");
        JSONObject identity = apiJson(probe, "/passport/account/info/v2/", null, infoParams, factory, baseUrlOverride, req);
        String uid = identity.optString("user_id_str", "");
        if (uid.isEmpty()) {
            long idNum = identity.optLong("user_id", 0);
            if (idNum > 0) uid = String.valueOf(idNum);
        }
        if (uid.isEmpty() || "0".equals(uid) || identity.optBoolean("is_visitor_account", false)) {
            throw new Failure(401, "session_expired", "豆包工作登录态无效或为游客账号，请重新登录");
        }

        JSONObject launch = apiJson(probe, "/alice/user/launch", new JSONObject(), null, factory, baseUrlOverride, req);
        String bot = launch.optString("assistant_bot_id", "").trim();
        if (!bot.matches("[1-9][0-9]*")) bot = FALLBACK_BOT;
        String country = launch.optString("country", "").trim();
        JSONObject lcfg = launch.optJSONObject("config");
        String launchWebId = lcfg != null ? lcfg.optString("web_id", "") : "";
        if (launchWebId.isEmpty()) launchWebId = launch.optString("web_id", "");
        String launchTtwid = lcfg != null ? lcfg.optString("ttwid", "") : "";
        if (launchTtwid.isEmpty()) launchTtwid = launch.optString("ttwid", "");
        JSONObject ug = launch.optJSONObject("ug_campaign_info");
        String campaignGroup = ug == null ? "" : ug.optString("campaign_group_code", "").trim();

        if (launchWebId.matches("[1-9][0-9]*")) {
            if (probe.optString("webId", "").isEmpty()) probe.put("webId", launchWebId);
            if (probe.optString("deviceId", "").isEmpty()) probe.put("deviceId", launchWebId);
            if (probe.optString("teaUuid", "").isEmpty()) probe.put("teaUuid", launchWebId);
        }
        if (!launchTtwid.isEmpty()) probe.put("ttwid", launchTtwid);

        String screenName = identity.optString("screen_name", identity.optString("name", "")).trim();
        String finalName = !screenName.isEmpty() ? screenName
                : (preferredName != null && !preferredName.trim().isEmpty() ? preferredName.trim() : ("豆包-" + uid.substring(Math.max(0, uid.length() - 4))));

        JSONObject account = new JSONObject();
        account.put("id", "doubao_" + uid);
        account.put("uid", uid);
        account.put("name", finalName);
        account.put("token", cookie);
        account.put("cookie", cookie);
        account.put("botId", bot);
        account.put("source", source == null || source.isEmpty() ? "webview" : source);
        account.put("enabled", true);
        if (!country.isEmpty()) account.put("country", country);
        if (!campaignGroup.isEmpty()) account.put("campaignGroup", campaignGroup);
        for (String k : new String[]{"deviceId", "webId", "teaUuid", "fingerprint", "ttwid"}) {
            if (!probe.optString(k, "").isEmpty()) account.put(k, probe.optString(k));
        }

        // Best-effort initial catalog sync (never fails login if SSR/brief_list hiccups)
        try {
            JSONObject cat = syncCatalog(account, factory, baseUrlOverride, req);
            account.put("models", cat.getJSONArray("models"));
            account.put("modelMeta", cat.getJSONObject("modelMeta"));
        } catch (Exception ignored) {
            JSONObject fb = DoubaoWorkModels.toCatalogPayload(DoubaoWorkModels.fallbackModels(), System.currentTimeMillis());
            account.put("models", fb.getJSONArray("models"));
            account.put("modelMeta", fb.getJSONObject("modelMeta"));
        }
        return account;
    }

    public static JSONObject syncCatalog(JSONObject account, ConnectionFactory factory,
                                         String baseUrlOverride, RequestContext req) throws Exception {
        Map<String, DoubaoWorkModels.Entry> ssr = null;
        try {
            String html = apiHtml(account, "/chat/", factory, baseUrlOverride, req);
            ssr = DoubaoWorkModels.parseSsrModels(html);
        } catch (Failure f) {
            if (f.signInExpired) throw f;
        } catch (Exception ignored) {}

        Map<String, DoubaoWorkModels.Entry> live = null;
        if (ssr == null || ssr.isEmpty()) {
            try {
                String bot = account.optString("botId", FALLBACK_BOT);
                JSONObject brief = apiJson(account, "/alice/slot/action_bar_v3/brief_list",
                        new JSONObject().put("language_code", "zh").put("bot_id", bot), null, factory, baseUrlOverride, req);
                live = DoubaoWorkModels.parseModels(brief);
            } catch (Failure f) {
                if (f.signInExpired) throw f;
            } catch (Exception ignored) {}
        }

        Map<String, DoubaoWorkModels.Entry> merged = DoubaoWorkModels.mergeCatalogs(ssr, live, DoubaoWorkModels.fallbackModels());
        return DoubaoWorkModels.toCatalogPayload(merged, System.currentTimeMillis());
    }

    /** Fetch real credits, marketing cards, and READ-ONLY checkin status (never writes checkin!). */
    public static JSONObject fetchAllowance(JSONObject account, ConnectionFactory factory,
                                            String baseUrlOverride, RequestContext req) throws Exception {
        JSONObject summary = settleJson(account, "/alice/commerce/sale/subscription/quota/summary/",
                new JSONObject().put("product_line", "membership"), factory, baseUrlOverride, req);
        if (summary == null) {
            throw new Failure(502, "quota_unavailable", "豆包工作额度汇总暂时不可用");
        }
        JSONObject overview = settleJson(account, "/alice/commerce/sale/subscription/overview/",
                new JSONObject().put("product_line", "membership"), factory, baseUrlOverride, req);
        JSONObject cards = settleJson(account, "/alice/commerce/marketing/card/list/",
                new JSONObject().put("status_in", new JSONArray().put(1).put(2).put(3).put(4)).put("with_limit_status", true),
                factory, baseUrlOverride, req);
        String group = account.optString("campaignGroup", "").trim();
        if (group.isEmpty()) group = CAMPAIGN_SCENE;
        JSONObject checkinDetail = settleJson(account, "/alice/ug/campaign/v3/detail/",
                new JSONObject().put("campaign_group_code", group), factory, baseUrlOverride, req);
        return normalizeAllowance(overview, summary, cards, checkinDetail, System.currentTimeMillis());
    }

    private static JSONObject settleJson(JSONObject account, String path, JSONObject body,
                                         ConnectionFactory factory, String baseUrlOverride, RequestContext req) throws Exception {
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return apiJson(account, path, body, null, factory, baseUrlOverride, req);
            } catch (Failure f) {
                if (f.signInExpired) throw f;
                if (attempt == 1) return null;
            } catch (Exception ignored) {
                if (attempt == 1) return null;
            }
        }
        return null;
    }

    static JSONObject normalizeAllowance(JSONObject overview, JSONObject summary, JSONObject cards,
                                         JSONObject checkinDetail, long now) throws Exception {
        JSONObject out = new JSONObject();
        out.put("kind", "allowance").put("scope", "account").put("unit", "credits").put("observedAt", now);
        JSONArray windows = new JSONArray();
        String[][] sections = {
            {"window_limit_section", "订阅额度"},
            {"incentive_quota_section", "活动赠送"},
            {"enterprise_window_limit_section", "企业额度"},
        };

        List<String[]> present = new ArrayList<>();
        for (String[] sec : sections) {
            JSONObject s = summary.optJSONObject(sec[0]);
            JSONArray groups = s == null ? null : s.optJSONArray("window_limit_groups");
            if (groups != null && groups.length() > 0) present.add(sec);
        }

        double totalRemaining = 0, totalCap = 0;
        boolean hasAnyCount = false;

        for (String[] sec : present) {
            JSONObject section = summary.optJSONObject(sec[0]);
            boolean thisExhausted = sectionExhausted(section);
            boolean hasAlternative = false;
            for (String[] other : present) {
                if (!other[0].equals(sec[0]) && !sectionExhausted(summary.optJSONObject(other[0]))) {
                    hasAlternative = true; break;
                }
            }
            JSONArray groups = section.optJSONArray("window_limit_groups");
            for (int g = 0; g < groups.length(); g++) {
                JSONObject group = groups.optJSONObject(g);
                if (group == null) continue;
                String groupName = group.optString("feature_group_name", "").trim();
                if (groupName.isEmpty()) groupName = sec[1];
                JSONArray limits = group.optJSONArray("window_limits");
                if (limits == null) continue;
                for (int i = 0; i < limits.length(); i++) {
                    JSONObject w = limits.optJSONObject(i);
                    if (w == null) continue;
                    Double usedAmount = num(w.opt("used_amount"));
                    Double limitAmount = num(w.opt("total_amount"));
                    Double usedPercent = num(w.opt("used_percent"));
                    Long endMs = epochMillis(w.opt("end_time"));
                    JSONObject item = new JSONObject();
                    String prefix = "incentive_quota_section".equals(sec[0]) ? "bonus" : "subscription";
                    String wType = w.optString("window_type", String.valueOf(i + 1)).replaceAll("[^A-Za-z0-9_-]", "");
                    String wName = prefix + "_" + (wType.isEmpty() ? String.valueOf(i + 1) : wType);
                    if (wName.length() > 31) wName = wName.substring(0, 31);
                    item.put("name", wName).put("unit", "credits");
                    if (usedAmount != null && limitAmount != null && limitAmount > 0) {
                        double rem = Math.max(0, limitAmount - usedAmount);
                        item.put("remaining", rem).put("total", limitAmount).put("amount", usedAmount).put("limit", limitAmount);
                        item.put("remainingPercent", Math.max(0, Math.min(100, 100.0 * rem / limitAmount)));
                        totalRemaining += rem;
                        totalCap += limitAmount;
                        hasAnyCount = true;
                    } else if (usedPercent != null) {
                        item.put("remainingPercent", Math.max(0, Math.min(100, 100.0 - usedPercent)));
                    }
                    if (endMs != null) {
                        if ("incentive_quota_section".equals(sec[0])) {
                            item.put("runsOutAt", endMs);
                            if (usedAmount != null && limitAmount != null) item.put("runsOut", Math.max(0, limitAmount - usedAmount));
                        } else {
                            item.put("resetAt", endMs);
                        }
                    }
                    if (thisExhausted && hasAlternative) item.put("aside", true);
                    windows.put(item);
                }
            }
        }

        // Marketing gift cards
        if (cards != null) {
            JSONArray list = cards.optJSONArray("cards");
            if (list == null && cards.optJSONObject("data") != null) list = cards.optJSONObject("data").optJSONArray("cards");
            if (list != null) {
                for (int i = 0; i < list.length(); i++) {
                    JSONObject card = list.optJSONObject(i);
                    if (card == null) continue;
                    JSONObject track = card.optJSONObject("track_params");
                    Double remain = track == null ? null : num(track.opt("card_balance"));
                    if (remain == null) continue;
                    JSONObject cw = new JSONObject();
                    cw.put("name", "gift_card_" + (i + 1)).put("unit", "credits").put("remaining", remain);
                    totalRemaining += remain;
                    hasAnyCount = true;
                    if (Boolean.FALSE.equals(card.opt("usable_on_current_device"))) cw.put("aside", true);
                    windows.put(cw);
                }
            }
        }

        // Read-only checkin status note (NEVER writes checkin!)
        if (checkinDetail != null) {
            JSONObject ck = parseCheckin(checkinDetail);
            if (ck != null && ck.optBoolean("found", false)) {
                boolean claimed = ck.optBoolean("claimed", false);
                int pts = ck.optInt("points", 0);
                JSONObject ckWin = new JSONObject()
                        .put("name", claimed ? "daily_checkin_done" : "daily_checkin_ready")
                        .put("remaining", claimed ? 0 : Math.max(0, pts))
                        .put("aside", true)
                        .put("unit", "credits");
                windows.put(ckWin);
            }
        }

        if (!hasAnyCount) {
            Double directRem = num(summary.opt("quota_remaining_amount"));
            if (directRem == null && overview != null && overview.optJSONObject("quota_balance_overview") != null) {
                directRem = num(overview.optJSONObject("quota_balance_overview").opt("total_remaining_amount"));
            }
            if (directRem != null) {
                totalRemaining = directRem;
                hasAnyCount = true;
            }
        }
        if (hasAnyCount) out.put("remaining", totalRemaining);
        if (totalCap > 0) out.put("total", totalCap);
        JSONObject sub = overview != null && overview.optJSONObject("current_subscription") != null
                ? overview.optJSONObject("current_subscription") : summary.optJSONObject("current_subscription");
        if (sub != null) {
            JSONObject disp = sub.optJSONObject("display");
            String plan = disp != null ? disp.optString("short_name", disp.optString("product_name", "豆包工作")) : "豆包工作";
            if (overview != null && overview.optBoolean("is_membership_gift", false) && !plan.contains("赠送")) {
                plan += "（赠送）";
            }
            out.put("plan", plan);
        }
        out.put("windows", windows);
        return out;
    }

    static JSONObject parseCheckin(JSONObject detail) {
        if (detail == null) return null;
        JSONObject data = detail.optJSONObject("data");
        if (data == null) data = detail;
        JSONArray tasks = data.optJSONArray("tasks");
        if (tasks == null && data.optJSONObject("campaign_group") != null) {
            tasks = data.optJSONObject("campaign_group").optJSONArray("tasks");
        }
        if (tasks == null) return null;
        JSONObject chosen = null;
        for (int i = 0; i < tasks.length(); i++) {
            JSONObject t = tasks.optJSONObject(i);
            if (t == null || t.optString("campaign_code").isEmpty() || t.optJSONObject("daily_checkin") == null) continue;
            if ("daily_signin".equals(t.optString("campaign_code"))) { chosen = t; break; }
            if (chosen == null) chosen = t;
        }
        if (chosen == null) return new JSONObject().put("found", false);
        JSONObject daily = chosen.getJSONObject("daily_checkin");
        JSONObject reward = daily.optJSONObject("reward");
        return new JSONObject()
                .put("found", true)
                .put("claimed", daily.optBoolean("checked_in_today", false))
                .put("streak", daily.optInt("continuous_days", 0))
                .put("points", reward == null ? 0 : reward.optInt("reward_amount", 0))
                .put("claimable", chosen.optInt("task_status", 0) == 2);
    }

    private static boolean sectionExhausted(JSONObject section) {
        if (section == null) return false;
        if (section.optBoolean("usage_exhausted", false)) return true;
        JSONArray groups = section.optJSONArray("window_limit_groups");
        if (groups == null) return false;
        for (int g = 0; g < groups.length(); g++) {
            JSONObject group = groups.optJSONObject(g);
            JSONArray limits = group == null ? null : group.optJSONArray("window_limits");
            if (limits == null) continue;
            for (int i = 0; i < limits.length(); i++) {
                JSONObject w = limits.optJSONObject(i);
                if (w == null) continue;
                Double used = num(w.opt("used_amount")), lim = num(w.opt("total_amount"));
                if (used != null && lim != null && lim > 0 && used >= lim) return true;
                Double pct = num(w.opt("used_percent"));
                if (pct != null && pct >= 100.0) return true;
            }
        }
        return false;
    }

    private static Double num(Object v) {
        if (v == null || v == JSONObject.NULL) return null;
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            return Double.isFinite(d) && d >= 0 ? d : null;
        }
        if (v instanceof String) {
            String s = ((String) v).replace(",", "").trim();
            if (s.isEmpty()) return null;
            try { double d = Double.parseDouble(s); return Double.isFinite(d) && d >= 0 ? d : null; }
            catch (NumberFormatException ignored) {}
        }
        return null;
    }

    private static Long epochMillis(Object v) {
        Double n = num(v);
        if (n == null || n <= 0) return null;
        long val = n.longValue();
        return val < 1_000_000_000_000L ? val * 1000L : val;
    }

    /** Enqueue cleanup for the legacy gateway callback. */
    public static void deleteConversationBestEffort(JSONObject account, String conversationId,
                                                    ConnectionFactory factory, String baseUrlOverride) {
        DoubaoWorkContext.enqueueCleanup(() -> deleteConversationOnWorker(account, conversationId, factory, baseUrlOverride));
    }

    /** Use from the context's cleanup worker with an account snapshot and an owned ID. */
    static void deleteConversationOnWorker(JSONObject account, String conversationId,
                                           ConnectionFactory factory, String baseUrlOverride) {
        if (account == null || conversationId == null || !conversationId.matches("[1-9][0-9]{0,39}")) return;
        try {
            JSONObject uplink = new JSONObject()
                    .put("cmd", 4171)
                    .put("sequence_id", UUID.randomUUID().toString())
                    .put("channel", 2)
                    .put("version", "1")
                    .put("uplink_body", new JSONObject().put("batch_delete_user_conversation_uplink_body",
                            new JSONObject()
                                    .put("conversation_id", new JSONArray().put(conversationId))
                                    .put("delete_all", false)
                                    .put("conversation_type", 3)));
            String url = buildUrl(account, "/im/conversation/batch_del_user_conv", null, baseUrlOverride);
            HttpURLConnection conn = factory.open(url);
            try {
                conn.setInstanceFollowRedirects(false);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(15000);
                applyStandardHeaders(conn, account, "application/json");
                conn.setRequestProperty("Content-Type", "application/json; encoding=utf-8");
                byte[] bytes = uplink.toString().getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream os = conn.getOutputStream()) { os.write(bytes); }
                conn.getResponseCode();
            } finally {
                conn.disconnect();
            }
        } catch (Exception ignored) {}
    }
}
