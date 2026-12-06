package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * MiniMax Code（mcode）认证与调用支撑。
 *
 * 移植自 upstream @magpie-community/opencode-minimax-auth（packages/minimax）。
 *
 * 登录：MiniMax Code 自己的 OAuth 设备流（PKCE S256，client `mcode-public`）
 *   1. POST {account}/oauth2/device/code  （form）
 *      {client_id: mcode-public, scope: agent.default, audience: agent-backend,
 *       code_challenge: <S256(verifier)>, code_challenge_method: S256}
 *      → user_code / device_code / verification_uri / expires_in / interval
 *   2. 用户在浏览器确认 user_code
 *   3. POST {account}/oauth2/token（form）
 *      {grant_type: urn:ietf:params:oauth:grant-type:device_code, device_code,
 *       client_id: mcode-public, code_verifier}
 *      → access_token / refresh_token / expires_in；pending 时 status=pending
 *
 * ⚠️ 刷新 token 是一次性的：同一个 refresh_token 只能用一次，第二次会
 * invalid_grant 把账号登出。所以刷新后必须立刻落盘（saveConfig），
 * 并且同一账号的刷新要串行（本类用静态锁）。
 *
 * 聊天：Anthropic Messages，端点 {llm}/mavis/api/v1/llm/v1/messages
 *   {llm} 国内 = https://agent.minimax.cn，国际 = https://agent.minimax.io
 *   必需头：Authorization Bearer <access>、x-api-key: sk-xxx（占位）、
 *          User-Agent: MiniMaxAgent、X-Mavis-Agent-Id: main、
 *          X-Mavis-Timezone-Offset、X-Mavis-Session-Id
 *
 * 模型目录：GET {llm}/mavis/api/v1/models?region=cn&buildEnv=prod
 *   返回 {providers:[{providerId:"minimax", config:{models:{<id>:{...}}, model_order:[...]}}]}
 */
public class MiniMaxAuth {

    /** Read-only CN M Plan quota; endpoint and headers follow the MiniMax plugin. */
    interface AllowanceConnectionFactory { HttpURLConnection open(String url) throws Exception; }
    static JSONObject fetchAllowance(String access, String group) throws Exception {
        return fetchAllowance(access,group, url -> NetworkPolicy.openHttp(url));
    }
    static JSONObject fetchAllowance(String access, String group, AllowanceConnectionFactory factory) throws Exception {
        if (access == null || access.isEmpty()) throw new java.io.IOException("MiniMax access unavailable");
        String[] paths={"/backend/account/token_plan/remains_percent", "/v1/api/openplatform/coding_plan/remains"};
        for(int i=0;i<paths.length;i++) {
            if(Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("interrupted");
            HttpURLConnection conn=null;
            try {
                conn=factory.open("https://www.minimaxi.com"+paths[i]);
                conn.setRequestMethod("GET"); conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(i==0?3000:5000); conn.setReadTimeout(i==0?3000:5000);
                conn.setRequestProperty("Accept","application/json");
                conn.setRequestProperty("Authorization","Bearer "+access);
                if(group!=null && !group.isEmpty()) conn.setRequestProperty("X-Group-Id",group);
                if(conn.getResponseCode()!=200) continue;
                try(InputStream in=conn.getInputStream(); java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream()) {
                    byte[] buf=new byte[4096]; int n,total=0;
                    while((n=in.read(buf))!=-1) { if(Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("interrupted");
                        total+=n; if(total>1024*1024) throw new java.io.IOException("quota response too large"); out.write(buf,0,n); }
                    JSONObject body=new JSONObject(out.toString("UTF-8"));
                    JSONObject status=body.optJSONObject("base_resp");
                    if((status==null || status.optInt("status_code",0)==0) && body.optJSONArray("model_remains")!=null && body.optJSONArray("model_remains").length()>0) return body;
                }
            } catch(java.io.InterruptedIOException interrupted) { if(Thread.currentThread().isInterrupted()) throw interrupted; }
              catch(Exception ignored) { }
            finally { if(conn!=null) conn.disconnect(); }
        }
        throw new java.io.IOException("MiniMax quota unavailable");
    }

    public static final String PROVIDER = "minimax-code";
    public static final String SITE = "cn";
    public static final String LANG = "zh";
    public static final String ACCOUNT = "https://account.minimax.cn";
    public static final String LLM = "https://agent.minimax.cn";
    public static final String API = LLM + "/mavis/api/v1/llm/v1";
    public static final String CLIENT_ID = "mcode-public";
    public static final String SCOPE = "agent.default";
    public static final String AUDIENCE = "agent-backend";
    public static final String GRANT_DEVICE = "urn:ietf:params:oauth:grant-type:device_code";
    public static final String PLACEHOLDER_KEY = "sk-xxx";

    /** 提前多久刷新（插件 LEAD_MS = 10 分钟） */
    public static final long LEAD_MS = 10L * 60L * 1000L;

    public static final String[] DEFAULT_MODELS = new String[]{
            "MiniMax-M3.1-Flash-Preview",
            "MiniMax-M3.1-Flash",
            "MiniMax-M3",
            "MiniMax-M2.7",
            "MiniMax-M2.7-highspeed"
    };

    private static final Object REFRESH_LOCK = new Object();

    public static class Flow {
        public String flowId;        // device_code；byUser 变体下等于 user_code
        public String userCode;
        public String verifier;
        public String verificationUri;
        public String verificationUriComplete;
        public boolean pollByUser;
        public long deadline;
        public long intervalMs;
        public long createdAt;
    }

    public static class SignIn {
        public String access = "";
        public String refresh = "";
        public long expires = 0L;
        public String userId = "";
        public String displayName = "";
    }

    /** 账号身份信息（来自 /v1/api/user/info），用于区分真实 realUserID 与可读展示名。 */
    public static final class Identity {
        public String realUserID = "";
        public String email = "";
        public String name = "";

        public String displayName() {
            if (email != null && !email.isEmpty()) return email;
            if (name != null && !name.isEmpty()) return name;
            return realUserID == null ? "" : realUserID;
        }
    }

    public static class PollResult {
        public String status;  // pending / slow_down / ready / failed
        public String error;
        public SignIn signIn;
    }

    // ===== 小工具：base64url / sha256 / 表单 POST =====

    private static final char[] B64 =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".toCharArray();

    public static String b64url(byte[] data) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i + 2 < data.length) {
            int n = ((data[i] & 0xff) << 16) | ((data[i + 1] & 0xff) << 8) | (data[i + 2] & 0xff);
            sb.append(B64[(n >> 18) & 63]).append(B64[(n >> 12) & 63])
              .append(B64[(n >> 6) & 63]).append(B64[n & 63]);
            i += 3;
        }
        int rest = data.length - i;
        if (rest == 1) {
            int n = (data[i] & 0xff) << 16;
            sb.append(B64[(n >> 18) & 63]).append(B64[(n >> 12) & 63]);
        } else if (rest == 2) {
            int n = ((data[i] & 0xff) << 16) | ((data[i + 1] & 0xff) << 8);
            sb.append(B64[(n >> 18) & 63]).append(B64[(n >> 12) & 63]).append(B64[(n >> 6) & 63]);
        }
        return sb.toString();
    }

    private static byte[] b64urlDecode(String s) {
        if (s == null) return new byte[0];
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '=') end--;
        byte[] out = new byte[end * 3 / 4 + 3];
        int buf = 0, bits = 0, pos = 0;
        for (int i = 0; i < end; i++) {
            char c = s.charAt(i);
            int v;
            if (c >= 'A' && c <= 'Z') v = c - 'A';
            else if (c >= 'a' && c <= 'z') v = c - 'a' + 26;
            else if (c >= '0' && c <= '9') v = c - '0' + 52;
            else if (c == '-' || c == '+') v = 62;
            else if (c == '_' || c == '/') v = 63;
            else continue;
            buf = (buf << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out[pos++] = (byte) ((buf >> bits) & 0xff);
            }
        }
        byte[] trim = new byte[pos];
        System.arraycopy(out, 0, trim, 0, pos);
        return trim;
    }

    private static String sha256b64url(String text) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return b64url(md.digest(text.getBytes("US-ASCII")));
    }

    private static HttpURLConnection open(String urlStr) throws Exception {
        HttpURLConnection conn = NetworkPolicy.openHttp(urlStr);
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);
        return conn;
    }

    private static String read(InputStream is) throws Exception {
        if (is == null) return "";
        BufferedReader br = new BufferedReader(new InputStreamReader(is, "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) sb.append(line).append('\n');
        br.close();
        return sb.toString();
    }

    /** 表单 POST；返回 {code, body(JSONObject|null), raw, error} */
    private static JSONObject postForm(String url, String form, int[] codeOut, String[] rawOut) throws Exception {
        return postForm(url,form,codeOut,rawOut,false);
    }
    private static JSONObject postForm(String url, String form, int[] codeOut, String[] rawOut, boolean oneShot) throws Exception {
        HttpURLConnection conn = open(url);
        if(oneShot) { conn.setInstanceFollowRedirects(false); conn.setFixedLengthStreamingMode(form.getBytes("UTF-8").length); }
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        conn.setRequestProperty("Accept", "application/json");
        OutputStream os = conn.getOutputStream();
        os.write(form.getBytes("UTF-8"));
        os.flush();
        os.close();
        int code = conn.getResponseCode();
        InputStream is = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
        String raw = read(is);
        if (codeOut != null && codeOut.length > 0) codeOut[0] = code;
        if (rawOut != null && rawOut.length > 0) rawOut[0] = raw;
        try {
            return new JSONObject(raw);
        } catch (Exception e) {
            return null;
        }
    }

    private static String form(String... kv) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            if (sb.length() > 0) sb.append('&');
            sb.append(URLEncoder.encode(kv[i], "UTF-8")).append('=')
              .append(URLEncoder.encode(kv[i + 1], "UTF-8"));
        }
        return sb.toString();
    }

    // ===== 设备流 =====

    public static Flow initDeviceFlow() throws Exception {
        byte[] seed = new byte[32];
        new SecureRandom().nextBytes(seed);
        String verifier = b64url(seed);
        String challenge = sha256b64url(verifier);

        int[] code = new int[]{0};
        String[] raw = new String[]{""};
        JSONObject j = postForm(ACCOUNT + "/oauth2/device/code",
                form("client_id", CLIENT_ID, "scope", SCOPE, "audience", AUDIENCE,
                        "code_challenge", challenge, "code_challenge_method", "S256"),
                code, raw);
        if (j == null) {
            throw new Exception("MiniMax 设备码返回非 JSON (HTTP " + code[0] + "): " + raw[0].trim());
        }
        String err = j.optString("error", "");
        if (code[0] < 200 || code[0] >= 400 || !err.isEmpty()) {
            throw new Exception("MiniMax 设备码申请失败 (HTTP " + code[0] + "): "
                    + (err.isEmpty() ? raw[0].trim() : err));
        }

        String userCode = j.optString("user_code", "");
        String deviceCode = j.optString("device_code", "");
        String uri = j.optString("verification_uri", "");
        if (uri.isEmpty()) uri = j.optString("verification_url", "");
        long expiredIn = j.optLong("expired_in", 0L);
        long expiresIn = j.optLong("expires_in", 0L);
        long rawInterval = j.optLong("interval", 0L);

        // MiniMax 自己的变体：没有 device_code，只有 user_code（轮询时用 user_code）
        boolean byUser = deviceCode.isEmpty() && !userCode.isEmpty() && expiredIn > 0;
        if (userCode.isEmpty() || uri.isEmpty() || (deviceCode.isEmpty() && !byUser)) {
            throw new Exception("MiniMax 设备码返回不完整: " + raw[0].trim());
        }

        Flow f = new Flow();
        f.userCode = userCode;
        f.verifier = verifier;
        f.pollByUser = byUser;
        f.flowId = byUser ? userCode : deviceCode;
        f.verificationUri = uri;
        String complete = j.optString("verification_uri_complete", "");
        f.verificationUriComplete = complete.isEmpty() ? uri : complete;
        long now = System.currentTimeMillis();
        long secs = deviceDeadlineSeconds(expiresIn, expiredIn, now);
        f.deadline = now + secs * 1000L;
        f.intervalMs = devicePollIntervalMs(byUser, rawInterval);
        f.createdAt = now;
        return f;
    }

    /** MiniMax 访问令牌有效期契约（秒）：对齐上游 opencode-minimax-auth@0.2.12，仅接受有限正整数秒并设防溢出上下界。 */
    static final long MIN_ACCESS_TTL_SECONDS = 60L;
    static final long MAX_ACCESS_TTL_SECONDS = 365L * 24L * 3600L;
    static final long MAX_DEVICE_DEADLINE_SECONDS = 3600L;

    static final long MAX_DEVICE_POLL_INTERVAL_MS = 60_000L;

    /**
     * 唯一的 MiniMax 访问令牌到期时间解析契约：仅认秒级有限正整数 {@code expires_in}，
     * 缺失、非正、小数、NaN/Infinity、超界（如误传毫秒或可能导致 long 溢出）一律返回 -1L，由调用方按不可确认/失败处理。
     */
    static long parseAccessExpiresAtMs(JSONObject j, long nowMs) {
        if (j == null || !j.has("expires_in") || nowMs <= 0L) return -1L;
        Object raw = j.opt("expires_in");
        if (!(raw instanceof Number)) return -1L;
        long secs;
        if (raw instanceof Integer || raw instanceof Long || raw instanceof Short || raw instanceof Byte) {
            secs = ((Number) raw).longValue();
        } else if (raw instanceof java.math.BigDecimal) {
            java.math.BigDecimal bd = ((java.math.BigDecimal) raw).stripTrailingZeros();
            if (bd.scale() > 0) return -1L;
            try { secs = bd.longValueExact(); } catch (ArithmeticException overflow) { return -1L; }
        } else if (raw instanceof java.math.BigInteger) {
            try { secs = ((java.math.BigInteger) raw).longValueExact(); } catch (ArithmeticException overflow) { return -1L; }
        } else {
            double d = ((Number) raw).doubleValue();
            if (!Double.isFinite(d) || d != Math.floor(d) || d < MIN_ACCESS_TTL_SECONDS || d > MAX_ACCESS_TTL_SECONDS) {
                return -1L;
            }
            secs = (long) d;
        }
        if (secs < MIN_ACCESS_TTL_SECONDS || secs > MAX_ACCESS_TTL_SECONDS) return -1L;
        long deltaMs = secs * 1000L;
        if (nowMs > Long.MAX_VALUE - deltaMs) return -1L;
        return nowMs + deltaMs;
    }

    /** 对齐上游 opencode-minimax-auth@0.2.12：byUser 携带毫秒 interval 时按毫秒取，缺失则两种变体统一回退 5000ms；防溢出并设 60s 上限。 */
    static long devicePollIntervalMs(boolean byUser, long rawInterval) {
        if (rawInterval <= 0L) return 5000L;
        if (byUser) return Math.min(MAX_DEVICE_POLL_INTERVAL_MS, Math.max(1000L, rawInterval));
        if (rawInterval >= MAX_DEVICE_POLL_INTERVAL_MS / 1000L) return MAX_DEVICE_POLL_INTERVAL_MS;
        return Math.max(1000L, rawInterval * 1000L);
    }

    /** 兼容 expires_in 与 MiniMax 变体 expired_in（秒或毫秒时间戳），加合理上限夹紧防溢出，缺省回退 600 秒。 */
    static long deviceDeadlineSeconds(long expiresIn, long expiredIn, long nowMs) {
        if (expiresIn > 0L) return Math.min(expiresIn, MAX_DEVICE_DEADLINE_SECONDS);
        if (expiredIn > 0L) {
            long secs;
            if (expiredIn < 1_000_000_000_000L) {
                secs = expiredIn;
            } else if (expiredIn > nowMs) {
                long diff = expiredIn - nowMs;
                secs = diff / 1000L + (diff % 1000L > 0L ? 1L : 0L);
            } else {
                secs = 0L;
            }
            if (secs > 0L) return Math.min(secs, MAX_DEVICE_DEADLINE_SECONDS);
        }
        return 600L;
    }

    public static PollResult pollDeviceFlow(Flow f) {
        PollResult pr = new PollResult();
        pr.status = "pending";
        if (f == null) {
            pr.status = "failed";
            pr.error = "登录流程已失效，请重新发起";
            return pr;
        }
        if (System.currentTimeMillis() > f.deadline) {
            pr.status = "failed";
            pr.error = "登录超时，请重新发起";
            return pr;
        }
        try {
            String formBody = f.pollByUser
                    ? form("grant_type", GRANT_DEVICE, "user_code", f.userCode,
                           "client_id", CLIENT_ID, "code_verifier", f.verifier)
                    : form("grant_type", GRANT_DEVICE, "device_code", f.flowId,
                           "client_id", CLIENT_ID, "code_verifier", f.verifier);
            int[] code = new int[]{0};
            String[] raw = new String[]{""};
            JSONObject j = postForm(ACCOUNT + "/oauth2/token", formBody, code, raw);
            if (j == null) {
                if (code[0] >= 400 && code[0] != 408 && code[0] != 429 && code[0] < 500)
                    return pollOutcome(f, code[0], null);
                pr.status = "pending";
                pr.error = "MiniMax 轮询返回非 JSON (HTTP " + code[0] + ")";
                return pr;
            }
            String err = j.optString("error", "");
            String status = j.optString("status", "");
            String access = j.optString("access_token", "");

            if (!access.isEmpty() && err.isEmpty()) {
                long expiresAt = parseAccessExpiresAtMs(j, System.currentTimeMillis());
                if (expiresAt <= 0L) {
                    pr.status = "failed";
                    pr.error = "MiniMax 返回的令牌有效期无效，请重新登录";
                    return pr;
                }
                SignIn si = new SignIn();
                si.access = access;
                si.refresh = j.optString("refresh_token", "");
                si.expires = expiresAt;
                // 登录阶段尽力查询真实 realUserID（短超时、失败不阻塞登录）；
                // 若查不到则将 userId 留空，交由首次签到安全回填，避免把 JWT sub/email 误存为 uid。
                Identity who = fetchIdentity(access);
                if (who != null && !who.realUserID.isEmpty()) {
                    si.userId = who.realUserID;
                    si.displayName = who.displayName();
                } else {
                    si.userId = "";
                    String label = jwtClaim(access, "email");
                    if (label.isEmpty()) label = jwtClaim(access, "name");
                    if (label.isEmpty()) label = jwtClaim(access, "account_id");
                    if (label.isEmpty()) label = jwtClaim(access, "sub");
                    si.displayName = label;
                }
                pr.status = "ready";
                pr.signIn = si;
                return pr;
            }

            return pollOutcome(f, code[0], j);
        } catch (Exception e) {
            pr.status = "pending";   // 单次网络抖动不算失败
            pr.error = "MiniMax 轮询暂时失败";
            return pr;
        }
    }

    /** 取 JWT 里的某个 claim（失败返回空串），仅用于给账号起名 */
    public static String jwtClaim(String token, String key) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length < 2) return "";
            String json = new String(b64urlDecode(parts[1]), "UTF-8");
            JSONObject j = new JSONObject(json);
            String v = j.optString(key, "");
            return v == null ? "" : v;
        } catch (Exception e) {
            return "";
        }
    }

    /** Classifies non-token device-poll replies; never exposes upstream text. */
    static PollResult pollOutcome(Flow flow, int httpStatus, JSONObject body) {
        PollResult result = new PollResult();
        String error = body == null ? "" : body.optString("error", "");
        String status = body == null ? "" : body.optString("status", "");
        if ("authorization_pending".equals(error) || "pending".equals(status)
                || "authorization_pending".equals(status)) result.status = "pending";
        else if ("slow_down".equals(error) || "slow_down".equals(status)) {
            if (flow != null) flow.intervalMs += 5000L;
            result.status = "slow_down";
        } else if ("access_denied".equals(error) || "access_denied".equals(status) || "denied".equals(status)) {
            result.status = "failed"; result.error = "MiniMax 授权被拒绝";
        } else if ("expired_token".equals(error) || "expired_token".equals(status) || "expired".equals(status)) {
            result.status = "failed"; result.error = "登录码已过期，请重新发起";
        } else if (!error.isEmpty()) {
            result.status = "failed"; result.error = "MiniMax 授权失败";
        } else if (httpStatus == 408 || httpStatus == 429 || httpStatus >= 500) {
            result.status = "pending"; result.error = "MiniMax 轮询暂时失败";
        } else if (httpStatus >= 400) {
            result.status = "failed"; result.error = "MiniMax 授权失败 (HTTP " + httpStatus + ")";
        } else {
            result.status = "failed"; result.error = "MiniMax 授权响应不完整";
        }
        return result;
    }

    /** Typed MiniMax OAuth refresh failure distinguishing provably unsent, explicit reject, and unknown outcome. */
    static final class RefreshFailure extends java.io.IOException {
        enum Kind { NOT_SENT, EXPLICIT_REJECT, OUTCOME_UNKNOWN }
        final Kind kind;
        final int httpStatus;
        final String oauthError;
        final boolean signedOut;

        RefreshFailure(Kind kind, int httpStatus, String oauthError, String message, Throwable cause) {
            super(message, cause);
            this.kind = kind == null ? Kind.OUTCOME_UNKNOWN : kind;
            this.httpStatus = httpStatus;
            this.oauthError = oauthError == null ? "" : oauthError;
            // Aligned with npm MiniMax 0.2.9: invalid_grant with HTTP 400 signs the account out.
            this.signedOut = this.kind == Kind.EXPLICIT_REJECT
                    && httpStatus == 400 && "invalid_grant".equalsIgnoreCase(this.oauthError);
        }

        boolean definitelyNotSent() { return kind == Kind.NOT_SENT; }

        static RefreshFailure notSent(String message, Throwable cause) {
            return new RefreshFailure(Kind.NOT_SENT, 0, "", message, cause);
        }

        static RefreshFailure explicitReject(int status, String oauthError, String message) {
            return new RefreshFailure(Kind.EXPLICIT_REJECT, status, oauthError, message, null);
        }

        static RefreshFailure outcomeUnknown(int status, String message, Throwable cause) {
            return new RefreshFailure(Kind.OUTCOME_UNKNOWN, status, "", message, cause);
        }
    }

    /**
     * One-shot refresh with strict send-boundary tracking:
     * - Failures before writing the first request byte throw RefreshFailure(NOT_SENT).
     * - Explicit OAuth error replies (e.g. HTTP 400 invalid_grant) throw RefreshFailure(EXPLICIT_REJECT).
     * - Any transport/parse error after writing request bytes throws RefreshFailure(OUTCOME_UNKNOWN).
     */
    static SignIn refreshChecked(String refreshToken) throws RefreshFailure {
        return refreshChecked(refreshToken, MiniMaxAuth::open);
    }

    static SignIn refreshChecked(String refreshToken, AllowanceConnectionFactory factory) throws RefreshFailure {
        if (refreshToken == null || refreshToken.isEmpty()) {
            throw RefreshFailure.notSent("MiniMax refresh token missing", null);
        }
        byte[] payload;
        try {
            payload = form("grant_type", "refresh_token", "refresh_token", refreshToken,
                    "client_id", CLIENT_ID, "scope", SCOPE, "audience", AUDIENCE).getBytes("UTF-8");
        } catch (Exception e) {
            throw RefreshFailure.notSent("MiniMax refresh form encoding failed", e);
        }
        HttpURLConnection conn = null;
        boolean sent = false;
        try {
            conn = factory.open(ACCOUNT + "/oauth2/token");
            conn.setInstanceFollowRedirects(false);
            conn.setFixedLengthStreamingMode(payload.length);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            conn.setRequestProperty("Accept", "application/json");
            OutputStream os = conn.getOutputStream();
            // Connection + TLS handshake succeeded; mark sent right before writing the credential body.
            sent = true;
            os.write(payload);
            os.flush();
            os.close();

            int status = conn.getResponseCode();
            InputStream is = (status >= 200 && status < 400) ? conn.getInputStream() : conn.getErrorStream();
            String raw = read(is);
            JSONObject j = null;
            try { j = new JSONObject(raw); } catch (Exception ignored) { }

            if (status < 200 || status >= 300) {
                String err = j == null ? "" : j.optString("error", "").trim();
                if (!err.isEmpty() && status >= 400 && status < 500) {
                    throw RefreshFailure.explicitReject(status, err, "MiniMax refresh rejected (" + status + " " + err + ")");
                }
                throw RefreshFailure.outcomeUnknown(status, "MiniMax refresh failed (HTTP " + status + ")", null);
            }
            if (j == null) {
                throw RefreshFailure.outcomeUnknown(status, "MiniMax refresh returned non-JSON", null);
            }
            String err = j.optString("error", "").trim();
            if (!err.isEmpty()) {
                throw RefreshFailure.explicitReject(status, err, "MiniMax refresh rejected (" + err + ")");
            }
            String access = j.optString("access_token", "");
            if (access.isEmpty()) {
                throw RefreshFailure.outcomeUnknown(status, "MiniMax refresh missing access_token", null);
            }
            long expiresAt = parseAccessExpiresAtMs(j, System.currentTimeMillis());
            if (expiresAt <= 0L) {
                throw RefreshFailure.outcomeUnknown(status, "MiniMax refresh returned invalid expires_in", null);
            }
            String nr = j.optString("refresh_token", "").trim();
            if (nr.isEmpty() || nr.equals(refreshToken)) {
                throw RefreshFailure.outcomeUnknown(status, "MiniMax refresh did not rotate refresh_token", null);
            }
            SignIn si = new SignIn();
            si.access = access;
            si.refresh = nr;
            si.expires = expiresAt;
            return si;
        } catch (RefreshFailure rf) {
            throw rf;
        } catch (Exception e) {
            if (!sent) {
                throw RefreshFailure.notSent("MiniMax refresh failed before send", e);
            }
            throw RefreshFailure.outcomeUnknown(0, "MiniMax refresh outcome uncertain after send", e);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 用 refresh_token 换新 access；返回 null 表示被登出（invalid_grant/400）或失败 */
    public static SignIn refresh(String refreshToken) {
        try {
            return refreshChecked(refreshToken);
        } catch (RefreshFailure e) {
            return null;
        }
    }

    // ===== MiniMax Code 的「签名账号 API」：每日签到、user/info =====
    // 这组接口不是 Bearer 就够：网关校验 yy 与 x-signature 两个 MD5 签名，
    // 还要把 mcode 客户端的一整套 query（device_platform/biz_id/app_id/...）带上。

    /** MiniMax Code 的签名密钥（来自客户端二进制，见插件 SIGN_SECRET） */
    public static final String SIGN_SECRET = "I*7Cf%WZ#S&%1RlZJ&C2";
    /** 签名账号 API 的主 host（国内站 agent.minimaxi.com，不是聊天用的 agent.minimax.cn） */
    public static final String AGENT = "https://agent.minimaxi.com";
    /** 签名账号 API 的备用 host（与 agent.minimaxi.com 同套接口与凭据，用于建连/TLS 握手失败时回退） */
    public static final String AGENT_FALLBACK = "https://agent.minimax.cn";
    /** 签到请求要按桌面端 0.6.12 的形态带上这几个 query */
    public static final String CHECKIN_QUERY = "device_platform=web&is_desktop=1&desktop_version=0.6.12";

    private static String md5hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) {
                String h = Integer.toHexString(b & 0xff);
                if (h.length() == 1) sb.append('0');
                sb.append(h);
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** 与 JS encodeURIComponent 完全一致（unreserved = A-Za-z0-9 - _ . ! ~ * ' ( )） */
    public static String encodeURIComponent(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '!' || c == '~'
                    || c == '*' || c == '\'' || c == '(' || c == ')') {
                sb.append(c);
            } else if (c < 0x80) {
                sb.append('%').append(String.format("%02X", (int) c));
            } else {
                try {
                    for (byte b : String.valueOf(c).getBytes("UTF-8")) {
                        sb.append('%').append(String.format("%02X", b & 0xff));
                    }
                } catch (Exception ignored) {
                }
            }
        }
        return sb.toString();
    }

    /** 拼出签到/账号接口的完整 URL（含 mcode 的固定参数与签名时间戳） */
    private static String signedUrl(String path, String userID, long now) {
        return signedUrl(AGENT, path, userID, now);
    }

    private static String signedUrl(String origin, String path, String userID, long now) {
        int tzSec = java.util.TimeZone.getDefault().getOffset(now) / 1000;
        StringBuilder q = new StringBuilder();
        q.append("device_platform=web").append("&biz_id=3").append("&app_id=3001")
         .append("&version_code=22201").append("&is_desktop=1").append("&desktop_version=0.6.12")
         .append("&unix=").append(now)
         .append("&timezone_offset=").append(tzSec)
         .append("&sys_language=").append(LANG)
         .append("&lang=").append(LANG)
         .append("&device_id=0")
         .append("&os_name=android")
         .append("&browser_name=mcode")
         .append("&user_id=").append(userID == null || userID.trim().isEmpty() ? "0" : userID.trim())
         .append("&client=mcode");
        int queryAt = path.indexOf('?');
        String basePath = queryAt < 0 ? path : path.substring(0, queryAt);
        String extra = queryAt < 0 ? "" : path.substring(queryAt + 1);
        return origin + basePath + "?" + q + (extra.isEmpty() ? "" : "&" + extra);
    }

    /**
     * 仅判定「发包前建连/DNS/TLS 握手即失败」的错误：
     * 超时（SocketTimeoutException）、线程中断与已收到 HTTP 响应的错误一律不回退，
     * 避免弱网下超时翻倍或对写请求造成重放。
     */
    static boolean isUnreachedBeforeResponse(Throwable error) {
        if (Thread.currentThread().isInterrupted()) return false;
        boolean connectionFailure = false;
        int depth = 0;
        for (Throwable e = error; e != null && depth++ < 8; e = e.getCause()) {
            if (e instanceof java.io.InterruptedIOException || e instanceof InterruptedException) return false;
            if (e instanceof javax.net.ssl.SSLHandshakeException
                    || e instanceof javax.net.ssl.SSLPeerUnverifiedException
                    || e instanceof java.net.ConnectException
                    || e instanceof java.net.UnknownHostException) {
                connectionFailure = true;
            }
        }
        return connectionFailure;
    }

    private static String unreachedReason(Throwable error) {
        if (error == null) return "unreachable";
        return error.getClass().getSimpleName();
    }

    private static void applySignedHeaders(HttpURLConnection conn, String pathWithQuery, String access,
                                           String userID, String jsonBody, long now) {
        long ts = now / 1000;
        String at = pathWithQuery;
        String bodyForSign = jsonBody == null ? "{}" : jsonBody;
        String yy = md5hex(encodeURIComponent(at) + "_" + bodyForSign + md5hex(String.valueOf(now)) + "ooui");
        String sig = jsonBody == null
                ? md5hex(ts + SIGN_SECRET)
                : md5hex(ts + SIGN_SECRET + jsonBody);
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("User-Agent", "MiniMaxCode");
        conn.setRequestProperty("Authorization", "Bearer " + access);
        conn.setRequestProperty("yy", yy);
        conn.setRequestProperty("x-timestamp", String.valueOf(ts));
        conn.setRequestProperty("x-signature", sig);
    }

    /** 签名 GET：返回 {code, body}；主 host 发包前建连/TLS 失败时回退至 AGENT_FALLBACK 一次 */
    private static JSONObject signedGet(String path, String access, String userID) throws Exception {
        return signedGet(path,access,userID,System.currentTimeMillis(),MiniMaxAuth::open);
    }
    static JSONObject signedGet(String path,String access,String userID,long now,AllowanceConnectionFactory factory) throws Exception {
        return withAgentFallback((origin, sent) -> signedGetOnce(origin, path, access, userID, now, factory, sent));
    }
    private static JSONObject signedGetOnce(String origin, String path, String access, String userID, long now,
                                            AllowanceConnectionFactory factory, boolean[] sent) throws Exception {
        String url = signedUrl(origin, path, userID, now);
        String pathWithQuery = url.substring(origin.length());
        HttpURLConnection conn = null;
        try {
            conn = factory.open(url);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            applySignedHeaders(conn, pathWithQuery, access, userID, null, now);
            connectForAccountRequest(conn, sent);
            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
            String raw = read(is);
            JSONObject out = new JSONObject();
            out.put("_status", code);
            try {
                out.put("_body", new JSONObject(raw));
            } catch (Exception e) {
                out.put("_raw", raw);
            }
            return out;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** Bounded read-only account query. No refresh, redirect, sign-in or claim; pre-response TLS/connect falls back once. */
    static JSONObject signedAllowanceGet(String path, String access, String userID, long now,
                                          AllowanceConnectionFactory factory) throws Exception {
        return withAgentFallback((origin, sent) -> signedAllowanceGetOnce(origin, path, access, userID, now, factory, sent));
    }
    private static JSONObject signedAllowanceGetOnce(String origin, String path, String access, String userID, long now,
                                                     AllowanceConnectionFactory factory, boolean[] sent) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("interrupted");
        String url = signedUrl(origin, path, userID, now);
        HttpURLConnection conn = factory.open(url);
        try {
            conn.setRequestMethod("GET"); conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(3000); conn.setReadTimeout(5000);
            applySignedHeaders(conn, url.substring(origin.length()), access, userID, null, now);
            connectForAccountRequest(conn, sent);
            int status = conn.getResponseCode();
            if (status != 200) throw new java.io.IOException("MiniMax account HTTP " + status);
            try (InputStream in = conn.getInputStream(); java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096]; int n, total = 0;
                while ((n = in.read(buffer)) != -1) {
                    if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("interrupted");
                    total += n; if (total > 1024 * 1024) throw new java.io.IOException("MiniMax response too large");
                    out.write(buffer, 0, n);
                }
                return new JSONObject().put("_status", status).put("_body", new JSONObject(out.toString("UTF-8")));
            }
        } finally { conn.disconnect(); }
    }

    /** 签名 POST（body 参与签名）；仅在写入首字节前建连/TLS 失败时回退一次，已发字节绝不重放 */
    private static JSONObject signedPost(String path, String access, String userID, String jsonBody) throws Exception {
        return signedPost(path,access,userID,jsonBody,System.currentTimeMillis(),MiniMaxAuth::open);
    }
    static JSONObject signedPost(String path,String access,String userID,String jsonBody,long now,AllowanceConnectionFactory factory) throws Exception {
        // Sign and send one normalized string; never re-serialize after signing.
        String body = jsonBody == null ? "{}" : jsonBody;
        return withAgentFallback((origin, sent) -> signedPostOnce(origin, path, access, userID, body, now, factory, sent));
    }

    private interface AgentRequest {
        JSONObject execute(String origin, boolean[] sent) throws Exception;
    }

    private static JSONObject withAgentFallback(AgentRequest request) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("interrupted");
        boolean[] sent = {false};
        try {
            return request.execute(AGENT, sent);
        } catch (Exception primaryError) {
            if (sent[0] || !isUnreachedBeforeResponse(primaryError)) throw primaryError;
            boolean[] fallbackSent = new boolean[]{false};
            try {
                return request.execute(AGENT_FALLBACK, fallbackSent);
            } catch (Exception fallbackError) {
                if (fallbackSent[0] || !isUnreachedBeforeResponse(fallbackError)) throw fallbackError;
                throw new java.io.IOException("MiniMax account API unreachable on agent.minimaxi.com ("
                        + unreachedReason(primaryError) + ") and agent.minimax.cn ("
                        + unreachedReason(fallbackError) + ")", fallbackError);
            }
        }
    }
    private static void connectForAccountRequest(HttpURLConnection conn, boolean[] sent) throws java.io.IOException {
        conn.connect();
        if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("interrupted");
        // Opening a request stream or waiting for response headers may dispatch the request.
        sent[0] = true;
    }

    private static JSONObject signedPostOnce(String origin, String path, String access, String userID, String jsonBody,
                                             long now, AllowanceConnectionFactory factory, boolean[] sent) throws Exception {
        String url = signedUrl(origin, path, userID, now);
        String pathWithQuery = url.substring(origin.length());
        byte[] payload = jsonBody.getBytes("UTF-8");
        HttpURLConnection conn = null;
        try {
            conn = factory.open(url);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            applySignedHeaders(conn, pathWithQuery, access, userID, jsonBody, now);
            conn.setFixedLengthStreamingMode(payload.length);
            connectForAccountRequest(conn, sent);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
                os.flush();
            }
            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
            String raw = read(is);
            JSONObject out = new JSONObject();
            out.put("_status", code);
            try {
                out.put("_body", new JSONObject(raw));
            } catch (Exception e) {
                out.put("_raw", raw);
            }
            return out;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static JSONObject extractUserInfo(JSONObject body) {
        if (body == null) return null;
        JSONObject data = body.optJSONObject("data");
        JSONObject u = data == null ? null : data.optJSONObject("userInfo");
        if (u == null && data != null) u = data.optJSONObject("user_info");
        if (u == null) u = body.optJSONObject("userInfo");
        if (u == null) u = body.optJSONObject("user_info");
        return u;
    }

    private static String firstTrimmed(JSONObject obj, String... keys) {
        if (obj == null) return "";
        for (String key : keys) {
            String v = obj.optString(key, "").trim();
            if (!v.isEmpty()) return v;
        }
        return "";
    }

    /** 短超时尽力查询账号身份（realUserID、邮箱、昵称），登录时调用，失败返回 null */
    public static Identity fetchIdentity(String access) {
        return fetchIdentity(access, System.currentTimeMillis(), MiniMaxAuth::open);
    }
    static Identity fetchIdentity(String access, long now, AllowanceConnectionFactory factory) {
        if (access == null || access.isEmpty()) return null;
        try {
            JSONObject r = signedAllowanceGet("/v1/api/user/info", access, "", now, factory);
            JSONObject body = r.optJSONObject("_body");
            if (body == null || !checkinBusinessOk(body)) return null;
            JSONObject u = extractUserInfo(body);
            if (u == null) return null;
            String id = firstTrimmed(u, "realUserID", "real_user_id");
            if (id.isEmpty()) return null;
            Identity out = new Identity();
            out.realUserID = id;
            out.email = firstTrimmed(u, "userEmail", "email", "userMail", "user_email");
            out.name = firstTrimmed(u, "name", "userName", "user_name");
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    /** 读账号真实 user id（签到必须以它作 user_id） */
    public static String realUserID(String access) {
        try {
            JSONObject r = signedGet("/v1/api/user/info", access, "");
            JSONObject body = r.optJSONObject("_body");
            if (body == null || !checkinBusinessOk(body)) return "";
            JSONObject u = extractUserInfo(body);
            return firstTrimmed(u, "realUserID", "real_user_id");
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 每日签到：读一周面板（status 1 未开始 / 2 可领 / 3 已领 / 4 不可领），今天可领就领一次。
     * 返回 {ok, outcome(claimed|done|inactive|ineligible|auth_required|unknown|failed), credit, streak, error, status}
     */
    static Integer checkinInteger(Object value) {
        if(value instanceof Number){double n=((Number)value).doubleValue();return Double.isFinite(n)&&n==Math.rint(n)&&n>=0&&n<=Integer.MAX_VALUE?(int)n:null;}
        if(value instanceof String&&((String)value).matches("[0-9]{1,9}"))return Integer.parseInt((String)value);
        return null;
    }
    private static boolean isAuthRefusedResponse(int httpStatus, JSONObject body) {
        if (httpStatus == 401) return true;
        if (body != null) {
            JSONObject si = body.optJSONObject("statusInfo");
            if (si != null && si.has("code")) {
                Integer c = checkinInteger(si.opt("code"));
                if (c != null && c.intValue() == 1000048) return true;
            }
        }
        return false;
    }
    private static boolean checkinBusinessOk(JSONObject body) {
        if(body.has("code")){Integer code=checkinInteger(body.opt("code"));if(code==null||code!=0)return false;}
        JSONObject base=body.optJSONObject("base_resp");if(base!=null&&base.has("status_code")){Integer code=checkinInteger(base.opt("status_code"));if(code==null||code!=0)return false;}
        JSONObject statusInfo=body.optJSONObject("statusInfo");if(statusInfo!=null&&statusInfo.has("code")){Integer code=checkinInteger(statusInfo.opt("code"));if(code==null||code!=0)return false;}
        return true;
    }
    private static int checkinStreak(java.util.List<JSONObject> sorted, int fromIndex) {
        int streak = 0;
        for (int j = fromIndex; j >= 0; j--) {
            Integer s = checkinInteger(sorted.get(j).opt("status"));
            if (s != null && s.intValue() == 3) streak++;
            else break;
        }
        return streak;
    }
    private static void checkinCredit(JSONObject out,Object value) { Integer n=checkinInteger(value);if(n!=null)out.put("credit",n); }
    public static JSONObject checkin(String access,String userID){return checkin(access,userID,true);}
    static JSONObject checkin(String access, String userID,boolean claimAllowed) {
        return checkin(access, userID, claimAllowed, System.currentTimeMillis(), MiniMaxAuth::open);
    }
    static JSONObject checkin(String access, String userID, boolean claimAllowed, long now, AllowanceConnectionFactory factory) {
        CheckinEvidence.query();
        JSONObject out = new JSONObject();
        try {
            String uid = userID == null ? "" : userID.trim();
            if (uid.isEmpty()) {
                JSONObject infoResp = signedGet("/v1/api/user/info", access, "", now, factory);
                int infoStatus = infoResp.optInt("_status", 0);
                JSONObject infoBody = infoResp.optJSONObject("_body");
                if (isAuthRefusedResponse(infoStatus, infoBody)) {
                    out.put("ok", false).put("status", infoStatus).put("outcome", "auth_required")
                            .put("_authRefusedBeforeClaim", true)
                            .put("error", "MiniMax 登录态被账号接口拒绝");
                    return out;
                }
                if (infoStatus >= 200 && infoStatus < 300 && infoBody != null && checkinBusinessOk(infoBody)) {
                    uid = firstTrimmed(extractUserInfo(infoBody), "realUserID", "real_user_id");
                }
            }
            if (uid.isEmpty()) {
                out.put("ok", false);
                out.put("error", "读不到 MiniMax 账号的 realUserID，无法签到");
                return out;
            }
            JSONObject st = signedGet("/minimax-cloud/api/v1/signin/status", access, uid, now, factory);
            JSONObject body = st.optJSONObject("_body");
            int stStatus = st.optInt("_status", 0);
            out.put("status", stStatus);
            if (isAuthRefusedResponse(stStatus, body)) {
                out.put("ok", false).put("outcome", "auth_required")
                        .put("_authRefusedBeforeClaim", true)
                        .put("error", "MiniMax 登录态被签到接口拒绝");
                return out;
            }
            if (body == null) {
                out.put("ok", false);
                out.put("error", "签到面板返回非 JSON");
                return out;
            }
            if(stStatus<200||stStatus>=300||!checkinBusinessOk(body))return out.put("ok",false).put("outcome","failed").put("verified",false).put("claimPossible",false).put("safeToRetry",true).put("message","官方签到状态未成功返回，未发送领取请求");
            JSONObject data = body.optJSONObject("data");
            JSONArray days = data == null ? null : data.optJSONArray("days");
            if (days == null || days.length() != 7) {
                return out.put("ok", false).put("outcome", "failed").put("verified", false)
                        .put("claimPossible", false).put("safeToRetry", true)
                        .put("message", "官方签到面板须包含完整七天，未发送领取请求");
            }
            java.util.List<JSONObject> sorted = new java.util.ArrayList<JSONObject>(days.length());
            for (int i = 0; i < days.length(); i++) {
                JSONObject d = days.optJSONObject(i);
                if (d == null || checkinInteger(d.opt("day_no")) == null) {
                    return out.put("ok", false).put("outcome", "failed").put("verified", false)
                            .put("claimPossible", false).put("safeToRetry", true)
                            .put("message", "官方签到面板条目不完整，未发送领取请求");
                }
                sorted.add(d);
            }
            java.util.Collections.sort(sorted, (a, b) -> Integer.compare(
                    checkinInteger(a.opt("day_no")), checkinInteger(b.opt("day_no"))));
            for (int i = 0; i < sorted.size(); i++) {
                if (checkinInteger(sorted.get(i).opt("day_no")) != i + 1) {
                    return out.put("ok", false).put("outcome", "failed").put("verified", false)
                            .put("claimPossible", false).put("safeToRetry", true)
                            .put("message", "官方签到面板序号异常，未发送领取请求");
                }
            }
            JSONObject today = null;
            int todayIndex = -1;
            int todayCount = 0;
            int claimableCount = 0;
            for (int i = 0; i < sorted.size(); i++) {
                JSONObject d = sorted.get(i);
                if (Boolean.TRUE.equals(d.opt("is_today"))) {
                    todayCount++;
                    if (today == null) { today = d; todayIndex = i; }
                }
                Integer stVal = checkinInteger(d.opt("status"));
                if (stVal != null && stVal.intValue() == 2) claimableCount++;
            }
            if (todayCount > 1 || claimableCount > 1) {
                return out.put("ok", false).put("outcome", "failed").put("verified", false)
                        .put("claimPossible", false).put("safeToRetry", true)
                        .put("message", "官方签到面板状态重复异常，未发送领取请求");
            }
            if (today == null) {
                out.put("ok", true);
                out.put("outcome", "inactive");
                return out;
            }
            Integer dayValue=checkinInteger(today.opt("status"));
            if(dayValue==null||dayValue<1||dayValue>4)return out.put("ok",false).put("outcome","failed").put("verified",false).put("claimPossible",false).put("safeToRetry",true).put("message","官方今日状态不完整，未发送领取请求");
            int dstatus=dayValue;
            out.put("dayStatus", dstatus);
            if (dstatus == 3) {
                out.put("ok", true);
                out.put("outcome", "done").put("verified",true).put("message","今日已签到，无需重复签到");
                checkinCredit(out,today.opt("points"));
                int streak = checkinStreak(sorted, todayIndex);
                if (streak > 0) out.put("streak", streak);
                out.put("uid", uid);
                return out;
            }
            if (dstatus == 4) {
                out.put("ok", true);
                out.put("outcome", "ineligible");
                out.put("uid", uid);
                return out;
            }
            if (dstatus != 2) {
                out.put("ok", true);
                out.put("outcome", "inactive");
                out.put("uid", uid);
                return out;
            }
            if(!claimAllowed)return out.put("ok",true).put("outcome","not_checked").put("verified",true).put("message","今日尚未签到");
            CheckinEvidence.claim();
            JSONObject claim = signedPost("/minimax-cloud/api/v1/signin/claim", access, uid, "{}", now, factory);
            JSONObject cb = claim.optJSONObject("_body");
            out.put("claimStatus", claim.optInt("_status", 0));
            if (cb == null) {
                out.put("ok", false);
                out.put("error", "领取返回非 JSON");
                return out;
            }
            JSONObject cd = cb.optJSONObject("data");
            Integer resultValue=cd==null?null:checkinInteger(cd.opt("claim_result"));int responseStatus=claim.optInt("_status",0);
            boolean success=resultValue!=null&&(resultValue==1||resultValue==2)&&responseStatus>=200&&responseStatus<300&&checkinBusinessOk(cb);
            int r=resultValue==null?0:resultValue;
            out.put("ok",success);
            if(success&&cd!=null)checkinCredit(out,cd.opt("points"));
            if(success) {
                int streak = checkinStreak(sorted, todayIndex - 1) + 1;
                if (streak > 0) out.put("streak", streak);
            }
            out.put("outcome",success?(r==1?"claimed":"done"):"unknown");
            out.put("verified",success).put("evidenceType","official_claim");
            if (r != 1 && r != 2) out.put("error", "领取结果无法确认");
            out.put("uid", uid);
            return out;
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", "MiniMax 签到请求失败（" + e.getClass().getSimpleName() + "）");
            } catch (Exception ignored) {
            }
            return out;
        }
    }

    /** Fetch the official catalog; callers may also collect its model metadata. */
    public static java.util.List<String> models(String access) throws Exception {
        return models(access, null);
    }

    public static java.util.List<String> models(String access, JSONObject metaOut) throws Exception {
        String url = LLM + "/mavis/api/v1/models?region=" + SITE + "&buildEnv=prod";
        boolean authenticated = access != null && !access.isEmpty();
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection conn = null;
            try {
                conn = open(url);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("Accept", "application/json");
                if (attempt == 0 && authenticated) conn.setRequestProperty("Authorization", "Bearer " + access);
                int code = conn.getResponseCode();
                if (attempt == 0 && authenticated && (code == 401 || code == 403)) continue;
                if (code < 200 || code >= 300) throw new java.io.IOException("MiniMax 模型目录 HTTP " + code);
                try (InputStream in = conn.getInputStream(); java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream()) {
                    byte[] buf = new byte[8192]; int n, total = 0;
                    while ((n = in.read(buf)) != -1) {
                        total += n;
                        if (total > 2 * 1024 * 1024) throw new java.io.IOException("MiniMax model catalog too large");
                        bytes.write(buf, 0, n);
                    }
                    return parseModelCatalog(new JSONObject(bytes.toString("UTF-8")), metaOut);
                }
            } finally { if (conn != null) conn.disconnect(); }
        }
        throw new java.io.IOException("MiniMax model catalog unavailable");
    }

    /** Parse completely before publishing metadata so malformed catalogs cannot partially update it. */
    static java.util.List<String> parseModelCatalog(JSONObject catalog, JSONObject metaOut) throws Exception {
        if (catalog == null || !(catalog.opt("providers") instanceof JSONArray)) throw new java.io.IOException("Invalid MiniMax catalog");
        JSONArray providers = catalog.getJSONArray("providers");
        java.util.List<String> ids = new java.util.ArrayList<String>();
        JSONObject staged = new JSONObject();
        boolean found = false;
        for (int i = 0; i < providers.length(); i++) {
            JSONObject provider = providers.optJSONObject(i);
            if (provider == null) throw new java.io.IOException("Invalid MiniMax provider");
            if (!"minimax".equals(provider.optString("providerId", ""))) continue;
            found = true;
            JSONObject cfg = provider.optJSONObject("config");
            JSONObject entries = cfg == null ? null : cfg.optJSONObject("models");
            if (entries == null || (cfg.has("model_order") && !(cfg.opt("model_order") instanceof JSONArray))) throw new java.io.IOException("Invalid MiniMax models");
            java.util.Iterator<String> keys = entries.keys();
            while (keys.hasNext()) {
                String id = keys.next();
                JSONObject entry = entries.optJSONObject(id);
                if (id.trim().isEmpty() || entry == null) throw new java.io.IOException("Invalid MiniMax model");
                JSONObject meta = new JSONObject();
                // 0.2.9 declares the live model's input kinds separately from
                // attachment. Keep the declaration without pretending our Chat
                // bridge can encode video/audio; native callers retain these kinds.
                JSONArray inputKinds = new JSONArray().put("text");
                JSONObject modalities = entry.optJSONObject("modalities");
                JSONArray input = modalities == null ? null : modalities.optJSONArray("input");
                for (int k=0; input!=null && k<input.length(); k++) {
                    Object raw=input.opt(k);
                    if (!(raw instanceof String)) throw new java.io.IOException("Invalid MiniMax input modality");
                    String kind=((String)raw).toLowerCase(java.util.Locale.ROOT);
                    if (java.util.Arrays.asList("text","image","audio","video","pdf").contains(kind)
                            && !containsIgnoreCase(inputKinds,kind)) inputKinds.put(kind);
                }
                if (Boolean.TRUE.equals(entry.opt("attachment")) && !containsIgnoreCase(inputKinds,"image")) inputKinds.put("image");
                boolean attachment=entry.opt("attachment") instanceof Boolean ? entry.optBoolean("attachment") : inputKinds.length()>1;
                meta.put("attachment",attachment).put("image",containsIgnoreCase(inputKinds,"image"));
                meta.put("modalities",new JSONObject().put("input",inputKinds).put("output",new JSONArray().put("text")));
                if (entry.has("name") && !entry.isNull("name")) {
                    if (!(entry.opt("name") instanceof String)) throw new java.io.IOException("Invalid MiniMax model name");
                    meta.put("name", entry.getString("name"));
                }
                if (entry.has("limit") && !entry.isNull("limit")) {
                    JSONObject limit = entry.optJSONObject("limit");
                    if (limit == null) throw new java.io.IOException("Invalid MiniMax model limit");
                    JSONObject copiedLimit = new JSONObject();
                    for (String field : new String[]{"context", "output"}) {
                        if (!limit.has(field) || limit.isNull(field)) continue;
                        Object value = limit.opt(field);
                        if (!(value instanceof Number)) throw new java.io.IOException("Invalid MiniMax model limit");
                        double n = ((Number)value).doubleValue();
                        if (Double.isNaN(n) || Double.isInfinite(n) || n < 0 || n != Math.rint(n) || n > Integer.MAX_VALUE) throw new java.io.IOException("Invalid MiniMax model limit");
                        long limitValue=((Number)value).longValue();
                        if ("output".equals(field) && verifiedModelOutputLimit(id)>0)
                            limitValue=verifiedModelOutputLimit(id);
                        if ("context".equals(field) && verifiedModelContextLimit(id)>0)
                            limitValue=verifiedModelContextLimit(id);
                        copiedLimit.put(field, limitValue);
                        meta.put("context".equals(field) ? "contextWindow" : "maxOutput", limitValue);
                    }
                    if (copiedLimit.length() > 0) meta.put("limit", copiedLimit);
                }
                int verifiedOutput=verifiedModelOutputLimit(id), verifiedContext=verifiedModelContextLimit(id);
                if(verifiedOutput>0 || verifiedContext>0) {
                    JSONObject limits=meta.optJSONObject("limit");
                    if(limits==null) limits=new JSONObject();
                    if(verifiedOutput>0) { meta.put("maxOutput",verifiedOutput); limits.put("output",verifiedOutput); }
                    if(verifiedContext>0) { meta.put("contextWindow",verifiedContext); limits.put("context",verifiedContext); }
                    meta.put("limit",limits);
                }
                JSONObject thinkingConfig = entry.optJSONObject("thinking_config");
                Object rawThinkingConfig = entry.opt("thinking_config");
                if (rawThinkingConfig != null && rawThinkingConfig != JSONObject.NULL && thinkingConfig == null)
                    throw new java.io.IOException("Invalid MiniMax thinking configuration");
                String mode = thinkingConfig == null ? "" : thinkingConfig.optString("mode", "").trim().toLowerCase(java.util.Locale.ROOT);
                if ("switchable".equals(mode) || "forced_on".equals(mode) || "forced_off".equals(mode)) meta.put("thinkingMode", mode);
                else if (!mode.isEmpty()) throw new java.io.IOException("Invalid MiniMax thinking mode");
                else if (entry.opt("reasoning") instanceof Boolean)
                    meta.put("thinkingMode", entry.optBoolean("reasoning") ? "on" : "off");
                Object rawEfforts = null;
                JSONObject thinking = entry.optJSONObject("thinking");
                if (thinking != null && thinking.has("effortOptions")) rawEfforts = thinking.opt("effortOptions");
                else if (thinking != null && thinking.has("effort_options")) rawEfforts = thinking.opt("effort_options");
                else if (entry.has("effort_options")) rawEfforts = entry.opt("effort_options");
                if (rawEfforts != null && rawEfforts != JSONObject.NULL) {
                    if (!(rawEfforts instanceof JSONArray)) throw new java.io.IOException("Invalid MiniMax effort options");
                    JSONArray effortValues = (JSONArray) rawEfforts, copiedEfforts = new JSONArray();
                    for (int effortIndex = 0; effortIndex < effortValues.length(); effortIndex++) {
                        Object effort = effortValues.opt(effortIndex);
                        if (!(effort instanceof String)) throw new java.io.IOException("Invalid MiniMax effort option");
                        String name = ((String) effort).trim();
                        if (!name.isEmpty() && !"none".equalsIgnoreCase(name) && !"default".equalsIgnoreCase(name)
                                && !containsIgnoreCase(copiedEfforts, name)) copiedEfforts.put(name);
                    }
                    meta.put("efforts", copiedEfforts);
                }
                if (!staged.has(id)) staged.put(id, meta);
            }
            JSONArray order = cfg.optJSONArray("model_order");
            for (int k = 0; order != null && k < order.length(); k++) {
                Object value = order.opt(k);
                if (!(value instanceof String)) throw new java.io.IOException("Invalid MiniMax model order");
                String id = (String)value;
                if (!id.isEmpty() && entries.has(id) && !ids.contains(id)) ids.add(id);
            }
            keys = entries.keys();
            while (keys.hasNext()) { String id = keys.next(); if (!ids.contains(id)) ids.add(id); }
        }
        if (!found) throw new java.io.IOException("MiniMax provider missing");
        if (metaOut != null) for (String id : ids) metaOut.put(id, new JSONObject(staged.getJSONObject(id).toString()));
        return ids;
    }

    private static boolean containsIgnoreCase(JSONArray values, String value) {
        for (int i = 0; values != null && i < values.length(); i++)
            if (value.equalsIgnoreCase(values.optString(i, ""))) return true;
        return false;
    }

    /** Verified MiniMax Code model output limits override its conservative catalog. */
    static int verifiedModelOutputLimit(String model) {
        return isVerifiedM3Model(model) ? 524288 : 0;
    }

    static int verifiedModelContextLimit(String model) {
        return isVerifiedM3Model(model) ? 1048576 : 0;
    }

    private static boolean isVerifiedM3Model(String model) {
        if (model == null) return false;
        String id=model.trim();
        return "MiniMax-M3".equalsIgnoreCase(id) || "MiniMax-M3.1-Flash".equalsIgnoreCase(id)
                || "MiniMax-M3.1-Flash-Preview".equalsIgnoreCase(id);
    }

    static int timezoneOffsetSeconds(java.util.TimeZone timezone, long timestampMillis) {
        return timezone.getOffset(timestampMillis) / 1000;
    }

    /** 聊天必需头（Authorization 由调用方加） */
    public static java.util.Map<String, String> chatHeaders(String sessionId) {
        java.util.Map<String, String> h = new java.util.LinkedHashMap<String, String>();
        h.put("Accept", "text/event-stream, application/json");
        // Pinned npm 0.2.9: MiniMax may flush one gzip member only at turn end.
        h.put("Accept-Encoding", "identity");
        h.put("x-api-key", PLACEHOLDER_KEY);
        h.put("User-Agent", "MiniMaxAgent");
        h.put("X-Mavis-Agent-Id", "main");
        java.util.TimeZone tz = java.util.TimeZone.getDefault();
        int offsetSec = timezoneOffsetSeconds(tz, System.currentTimeMillis());
        h.put("X-Mavis-Timezone-Offset", String.valueOf(offsetSec));
        if (sessionId == null || sessionId.isEmpty()) {
            sessionId = "magpie-" + Long.toHexString(System.currentTimeMillis());
        }
        h.put("X-Mavis-Session-Id", sessionId);
        h.put("anthropic-version", "2023-06-01");
        return h;
    }
}
