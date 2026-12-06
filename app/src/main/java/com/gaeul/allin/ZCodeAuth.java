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
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * ZCode（智谱 GLM Coding Plan / Z.ai / BigModel）登录与换 Key。
 *
 * 移植自 magpie-community/plugins 的 packages/zcode（MIT），流程与字段名逐一对齐：
 *
 *  1. App 自己 POST {ZCODE}/api/v1/oauth/cli/init 开一个登录流程（不需要用户先打开网页）
 *  2. 拿回 authorize_url，补上 redirect_uri，丢给 WebView 让用户登录
 *  3. App 轮询 {ZCODE}/api/v1/oauth/cli/poll/{flow_id}，ready 时拿到
 *     zai.access_token（站点 token）+ token（ZCode 自己的 JWT）
 *  4. 用站点 token 换业务 token，读 getCustomerInfo 找默认机构/项目，
 *     在该项目里找到或创建名为 zcode-api-key 的 Key，读 secretKey → "<id>.<secret>"
 *  5. 这把 key 就是标准 Anthropic Messages API Key，可直接进供应商池
 *
 * 所以整个登录只需要 WebView 负责「让人登录」，其余全在原生侧完成，
 * 不需要抓 cookie、不需要本地监听端口。
 */
public class ZCodeAuth {

    public static final String ZCODE = "https://zcode.z.ai";
    public static final String ZAI_API = "https://api.z.ai";
    public static final String BIGMODEL_API = "https://bigmodel.cn";
    // 官方文档：GLM Coding Plan 同时支持两套协议
    //   Anthropic Messages : https://api.z.ai/api/anthropic
    //   OpenAI Chat        : https://api.z.ai/api/coding/paas/v4
    // 本项目只实现了 OpenAI 入口（/v1/chat/completions），没有 OpenAI→Anthropic
    // 的请求体转换，所以这里必须用 OpenAI 兼容地址，否则上游会返回 404。
    public static final String ZAI_BASE = "https://api.z.ai/api/coding/paas/v4";
    public static final String BIGMODEL_BASE = "https://open.bigmodel.cn/api/coding/paas/v4";
    /**
     * 向 ZCode 自称的客户端版本：登录换 Key/PAT、取余额、领取、能力同步都带上它，ZCode 也按它放行。
     *
     * 上游 packages/zcode 0.1.74+（plugins#1639）已升级至 4.0.0：过旧版本在 Start Plan 通道会
     * 收到空 200 {"code":0,"msg":""}；且 BigModel 自 12-03 起关闭 /api_keys/copy（403），
     * ZCode 4.0 改用 POST /api_keys/{id}/access_tokens 短期 PAT，携带 clientVersion = 4.0.0。
     */
    public static final String APP_VERSION = "4.0.0";
    public static final String UA = "ZCode/" + APP_VERSION;
    /** 建 Key 时的 usageScene：1 = GLM Coding Plan（对齐 ZCode 4.0 CODING_PLAN_SCENE） */
    public static final int CODING_PLAN_SCENE = 1;
    /** PAT 到期前提前 2 分钟续换（对齐上游 projectToken: exp - 120_000） */
    static final long PAT_RENEW_LEAD_MS = 120_000L;
    /** 续换遇网络抖动时，旧未过期 PAT 的短退避间隔 */
    static final long PAT_RETRY_BACKOFF_MS = 5_000L;

    /** 一个进行中的登录流程 */
    public static class Flow {
        public String site;        // zai / bigmodel（套餐与业务 API 站点）
        public String login;       // zai / zai_cn / bigmodel（OAuth 登录入口）
        public String flowId;
        public String device;      // X-Device-Mid
        public String pollAuth;    // "Bearer <64 hex>"
        public long intervalMs;
        public long deadline;
        public String authorizeUrl;
    }

    /** signedIn 的产物 */
    public static class SignIn {
        public String key;        // <id>.<secret>（传统模式）；PAT 模式下为空
        public String base;       // OpenAI / Coding Plan 端点
        public String plan;       // 套餐名，可空
        public String jwt;        // ZCode session token（只有它能花 gift / Start Plan 额度）
        public String device;     // X-Device-Mid，gift 请求必须与签到登录一致
        public String uid;        // ZCode user_id / id（用于精准去重）
        public boolean pat;       // BigModel 等关闭 copy secret (403) 时走 ZCode 4.0 短期 PAT
        public String patOrigin;  // 如 https://bigmodel.cn
        public String patOrg;     // organizationId
        public String patProject; // projectId
        public String patApiKeyId;// zcode-api-key 的 apiKey id
        public String bizToken;   // 裸业务登录令牌（不带 Bearer），用于按需换取短期 PAT
        public String initialPat; // 登录验证阶段换出的首张短期 PAT（仅用于内存预热，不落盘）
        public String error;      // 失败原因
    }

    /** 密钥副本接口返回 403（BigModel 「请求地址不允许访问」），改走 ZCode 4.0 短期 PAT。 */
    public static final class CopyRefusedException extends Exception {
        public final String apiKeyId;
        public CopyRefusedException(String apiKeyId, String message) {
            super(message);
            this.apiKeyId = apiKeyId == null ? "" : apiKeyId;
        }
    }

    /** 一张内存态短期 Project Access Token（PAT）。 */
    public static final class ProjectToken {
        public final String key;
        public final long expiresAtMs;
        public final long renewAtMs;
        public ProjectToken(String key, long expiresAtMs, long renewAtMs) {
            this.key = key;
            this.expiresAtMs = expiresAtMs;
            this.renewAtMs = renewAtMs;
        }
    }

    interface PatTransport {
        JSONObject post(String url, String auth, JSONObject body) throws Exception;
    }

    private static final PatTransport DEFAULT_PAT_TRANSPORT = (url, auth, body) ->
            call("POST", url, auth, body, null, 20000);
    private static volatile PatTransport patTransportForTests;
    static void setPatTransportForTests(PatTransport transport) { patTransportForTests = transport; }
    private static final Map<String, ProjectToken> PAT_CACHE = new LinkedHashMap<String, ProjectToken>();
    private static final Object PAT_LOCK = new Object();
    private static final Object[] PAT_RENEW_LOCKS = new Object[64];
    static {
        for (int i = 0; i < PAT_RENEW_LOCKS.length; i++) PAT_RENEW_LOCKS[i] = new Object();
    }

    private static void cacheProjectToken(String cacheKey, ProjectToken token, long nowMs) {
        synchronized (PAT_LOCK) {
            PAT_CACHE.values().removeIf(cached -> cached.expiresAtMs <= nowMs);
            if (PAT_CACHE.size() >= 64 && !PAT_CACHE.containsKey(cacheKey)) {
                PAT_CACHE.remove(PAT_CACHE.keySet().iterator().next());
            }
            PAT_CACHE.put(cacheKey, token);
        }
    }

    interface PollTransport {
        JSONObject poll(Flow flow) throws Exception;
    }

    interface SignInResolver {
        SignIn resolve(String site, String token, String jwt, String device) throws Exception;
    }

    private static final PollTransport DEFAULT_POLL_TRANSPORT = flow ->
            call("GET", ZCODE + "/api/v1/oauth/cli/poll/" + URLEncoder.encode(flow.flowId, "UTF-8"),
                    flow.pollAuth, null, flow.device, 20000);

    // 进行中的流程缓存：flowId -> Flow（有界且线程安全，防止遗弃登录泄漏）
    private static final Map<String, Flow> FLOWS = new LinkedHashMap<String, Flow>();
    private static final int MAX_ACTIVE_FLOWS = 32;

    static void putFlowForTests(Flow flow) {
        synchronized (FLOWS) {
            FLOWS.put(flow.flowId, flow);
        }
    }

    static boolean hasFlowForTests(String flowId) {
        synchronized (FLOWS) {
            return FLOWS.containsKey(flowId);
        }
    }

    static void clearFlowsForTests() {
        synchronized (FLOWS) {
            FLOWS.clear();
        }
    }

    private static void log(String msg) {
        android.util.Log.i("MagpieZCode", msg);
    }

    // ===================== 基础 HTTP =====================

    private static String readAll(InputStream is) throws Exception {
        return BoundedResponse.readUtf8(is, BoundedResponse.MAX_BYTES, 60000);
    }

    public static final long MAX_RETRY_AFTER_MS = 6L * 60 * 60 * 1000;

    /** Structured service failure; never contains an upstream response body. */
    public static class ServiceException extends Exception {
        public final int status;
        public final int businessCode;
        public final long retryAfterMs;
        public ServiceException(int status, int businessCode, long retryAfterMs) {
            this(status, businessCode, retryAfterMs, businessCode == 3002 || status == 429 ? "ZCode rate limited" :
                    "ZCode request failed (" + status + ")" + (businessCode != 0 ? " code " + businessCode : ""));
        }
        private ServiceException(int status, int businessCode, long retryAfterMs, String message) {
            super(message);
            this.status = status;
            this.businessCode = businessCode;
            this.retryAfterMs = Math.max(0, Math.min(MAX_RETRY_AFTER_MS, retryAfterMs));
        }
        public boolean isRateLimited() { return status == 429 || businessCode == 3002; }
    }

    /**
     * 领取要 ZCode 自己客户端的阿里云 captcha 证明（X-Aliyun-Captcha-Verify-Param），
     * 本应用造不出来：配置说校验开着时一个请求都不发，交给 ZCode 客户端领。
     *
     * 对齐上游 claimDaily 的 captcha 分支（它给的是 outcome "captcha"，不发 claim）。
     */
    public static final class CaptchaRequiredException extends Exception {
        CaptchaRequiredException(String message) { super(message); }
    }

    /**
     * 领取前的「要不要验证码」读不出来：不知道就等于不能发。
     *
     * 上游把这种情形算 failed（unknown），从不当成「没有校验」。
     */
    public static final class ClaimUnknownException extends Exception {
        ClaimUnknownException(String message) { super(message); }
    }

    static long parseRetryAfter(String value, long now) {
        if (value == null || value.trim().isEmpty()) return 0;
        String v = value.trim();
        try {
            double seconds = Double.parseDouble(v);
            if (!Double.isFinite(seconds) || seconds <= 0) return 0;
            return (long)Math.min(MAX_RETRY_AFTER_MS, seconds * 1000.0);
        } catch (NumberFormatException ignored) { }
        try {
            java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US);
            fmt.setLenient(false);
            java.text.ParsePosition pos = new java.text.ParsePosition(0);
            java.util.Date date = fmt.parse(v, pos);
            if (date == null || pos.getIndex() != v.length()) return 0;
            long at = date.getTime();
            if (at <= now) return 0;
            return at - now < 0 ? MAX_RETRY_AFTER_MS : Math.min(MAX_RETRY_AFTER_MS, at - now);
        } catch (Exception ignored) { return 0; }
    }

    /** Z.ai 系接口统一返回 {code,msg,data}，code 为 0 或 200 是成功 */
    private static JSONObject call(String method, String url, String auth, JSONObject body,
                                   String device, int timeoutMs) throws Exception {
        return call(method, url, auth, body, device, timeoutMs, null);
    }

    /** extra 是这个请求要额外带的头（marketing 通道的版本/平台/语言头），按给定顺序补上 */
    private static JSONObject call(String method, String url, String auth, JSONObject body,
                                   String device, int timeoutMs, Map<String,String> extra) throws Exception {
        JSONObject envelope = callEnvelope(method, url, auth, body, device, timeoutMs, extra);
        JSONObject data = envelope.optJSONObject("data");
        return data == null ? new JSONObject() : data;
    }

    /**
     * 同一个请求，返回整包 {code,msg,data}。
     *
     * 只有 marketing/touch 用它：data 是数组或标量时说明这份 feed 读不懂，不能当成
     * 「没有可领」，而 call() 交给其他调用方的契约是 data 对象本身。
     */
    private static JSONObject callEnvelope(String method, String url, String auth, JSONObject body,
                                           String device, int timeoutMs, Map<String,String> extra) throws Exception {
        String host = "";
        try {
            host = new URL(url).getHost();
        } catch (Exception ignored) {
        }

        ZCodeCatalogRefresh.Lookup catalogLookup = ZCodeCatalogRefresh.currentLookup();
        if (catalogLookup != null) catalogLookup.check();
        HttpURLConnection conn = NetworkPolicy.openHttp(url);
        try {
        if (catalogLookup != null) catalogLookup.attach(conn);
        conn.setRequestMethod(method);
        conn.setConnectTimeout(catalogLookup == null ? 15000 : catalogLookup.timeout(15000));
        conn.setReadTimeout(catalogLookup == null ? timeoutMs : catalogLookup.timeout(timeoutMs));
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("User-Agent", UA);
        if (auth != null && !auth.isEmpty()) conn.setRequestProperty("Authorization", auth);
        // 只有打 zcode.z.ai 时才带设备号，和原插件一致
        if (url.startsWith(ZCODE + "/")) {
            conn.setRequestProperty("X-Device-Mid", device == null || device.isEmpty()
                    ? UUID.randomUUID().toString() : device);
        }
        if (extra != null) {
            for (Map.Entry<String,String> header : extra.entrySet()) {
                if (header.getKey() != null && header.getValue() != null) {
                    conn.setRequestProperty(header.getKey(), header.getValue());
                }
            }
        }

        if (body != null && !"GET".equals(method)) {
            conn.setDoOutput(true);
            OutputStream os = conn.getOutputStream();
            os.write(body.toString().getBytes("UTF-8"));
            os.flush();
            os.close();
        }

        int code;
        InputStream is;
        String text;
        try {
            code = conn.getResponseCode();
            is = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
            if (conn.getContentLengthLong() > BoundedResponse.MAX_BYTES) throw new java.io.IOException("response body too large");
            text = readAll(is);
        } catch (Exception netErr) {
            // 连接层面失败时才诊断 DNS：代理正常工作的情况下 fake-ip 也能连通，
            // 所以不能提前拦截，只能在真失败后给一个可读的原因。
            if (catalogLookup != null) catalogLookup.check();
            String hint = catalogLookup == null ? dnsHint(host) : null;
            throw new Exception(hint != null ? hint : (netErr.getMessage() == null ? "网络错误" : netErr.getMessage()));
        }

        JSONObject env = null;
        try {
            env = new JSONObject(text);
        } catch (Exception ignored) {
        }

        String bizCode = (env == null || env.isNull("code")) ? "" : String.valueOf(env.opt("code"));
        int businessCode = 0;
        try { businessCode = Integer.parseInt(bizCode); } catch (Exception ignored) { }
        if (code < 200 || code >= 400 || (!bizCode.isEmpty() && !"0".equals(bizCode) && !"200".equals(bizCode))) {
            throw new ServiceException(code, businessCode, parseRetryAfter(conn.getHeaderField("Retry-After"), System.currentTimeMillis()));
        }
        if (env == null) throw new Exception("上游返回的不是 JSON");
        JSONObject data = env.optJSONObject("data");
        // Only an explicitly successful answer can mean "nothing to claim" — for the
        // old preview and for the feed that replaced it. A reply without the success
        // marker is unread, and unread is never none. Keep other shared call sites'
        // response contracts unchanged.
        if ((GIFT_BASE + "/billing/preview").equals(url) || url.startsWith(TOUCH + "?")) {
            if (!"0".equals(bizCode) && !"200".equals(bizCode))
                throw new GiftDataException("gift 可领取计划响应缺少成功标志");
            if (data == null && env.has("data") && !env.isNull("data"))
                throw new GiftDataException("gift 可领取计划数据不完整");
        }
        // 领取和它的验证码配置也只认显式的成功标志：一个没有 code 的 200 既不是
        // 「领到了」也不是「不用验证码」，是读不懂（上游把这两种都算 unknown，
        // 从不把没读懂的回复当成成功）。
        if ((GIFT_BASE + "/billing/claim").equals(url) || url.startsWith(CLIENT_CONFIGS + "?")) {
            if (!"0".equals(bizCode) && !"200".equals(bizCode))
                throw new ServiceException(code, businessCode,
                        parseRetryAfter(conn.getHeaderField("Retry-After"), System.currentTimeMillis()));
        }
        return env;
        } finally { if (catalogLookup != null) catalogLookup.detach(conn); conn.disconnect(); }
    }

    /**
     * 连接失败时判断是否被代理软件的 fake-ip 坑了，给出可读提示。
     *
     * 代理开 fake-ip 时域名会解析到 28.x.x.x / 198.18.x.x / 0.x.x.x 这类保留地址，
     * 一旦该 App 的流量没被代理接管，就会去连假 IP 并失败，原始报错是
     * "Failed to connect to api.z.ai/28.0.0.187:443"，用户看不懂。
     *
     * @return 可读提示；不像 fake-ip 时返回 null，由调用方沿用原始错误
     */
    private static String dnsHint(String host) {
        if (host == null || host.isEmpty()) return null;
        String fake = null;
        try {
            java.net.InetAddress[] addrs = java.net.InetAddress.getAllByName(host);
            if (addrs != null) {
                for (java.net.InetAddress a : addrs) {
                    String ip = a.getHostAddress();
                    if (ip != null && looksLikeFakeIp(ip)) {
                        fake = ip;
                        break;
                    }
                }
            }
        } catch (Exception ignored) {
            return "解析不了 " + host + "，请检查手机网络";
        }
        if (fake == null) return null;
        return "连不上 " + host + "：它被解析到 " + fake
                + "（代理软件的 fake-ip 假地址）。请关闭代理，或把本应用设为直连后重试。";
    }

    /** fake-ip 常见段：28/8（Clash 等）、198.18/15（基准测试保留段）、0.x */
    private static boolean looksLikeFakeIp(String ip) {
        if (ip == null) return false;
        if (ip.startsWith("28.")) return true;
        if (ip.startsWith("198.18.") || ip.startsWith("198.19.")) return true;
        if (ip.startsWith("0.")) return true;
        return false;
    }

    private static String first(String... ss) {
        for (String s : ss) {
            if (s != null && !s.trim().isEmpty()) return s.trim();
        }
        return "";
    }

    private static String hex(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    /** 归一化登录入口：支持 zai（国际 chat.z.ai）、zai_cn（国内 zchat.z.ai）、bigmodel（bigmodel.cn） */
    static String normalizeLogin(String site) {
        if ("bigmodel".equals(site)) return "bigmodel";
        if ("zai_cn".equals(site)) return "zai_cn";
        return "zai";
    }

    /** 各登录入口对应的套餐与业务 API 站点：zai_cn 与 bigmodel 均落到 BigModel 站点 */
    static String siteForLogin(String login) {
        String norm = normalizeLogin(login);
        return ("bigmodel".equals(norm) || "zai_cn".equals(norm)) ? "bigmodel" : "zai";
    }

    /**
     * 校验并返回 cli/init 下发的原始授权页 URL。
     *
     * 不再把 redirect / redirect_uri 强行改写成桌面端中转页 /app/oauth/login?redirect=zcode://...：
     * Android WebView 在该中转页同步执行 fetch(/api/v1/oauth/cli/callback/...) + location.assign(zcode://...)
     * 时，自定义协议顶层导航会中断异步 fetch 导致页面报错「授权失败」。
     * 直接保留 cli/init 原始指向 /api/v1/oauth/cli/callback/{zai|zai_cn|bigmodel} 的服务端回调，
     * 登录完成后由 WebView 直接 GET 回调页即可在服务端完成换码并让 cli/poll 立即返回 ready。
     */
    static String resolveAuthorizeUrl(String authorizeUrl) throws Exception {
        String trimmed = authorizeUrl == null ? "" : authorizeUrl.trim();
        if (trimmed.isEmpty()) throw new Exception("ZCode 没有返回登录页");
        if (!trimmed.startsWith("https://")) throw new Exception("ZCode 返回的登录页地址不合法");
        try {
            java.net.URI parsed = new java.net.URI(trimmed);
            if (!"https".equalsIgnoreCase(parsed.getScheme())
                    || parsed.getHost() == null || parsed.getHost().trim().isEmpty()) {
                throw new Exception("ZCode 返回的登录页地址不合法");
            }
        } catch (java.net.URISyntaxException e) {
            throw new Exception("ZCode 返回的登录页地址不合法");
        }
        return trimmed;
    }

    /** 判断 cli/poll 异常是否为不可恢复的终态错误（如 HTTP 4xx 除 408/429，或 HTTP 200 下的 3004 invalid_flow） */
    static boolean isFatalPollError(Throwable e) {
        if (e == null) return false;
        if (e instanceof ServiceException) {
            ServiceException se = (ServiceException) e;
            if (se.isRateLimited()) return false;
            if (se.status >= 400 && se.status < 500 && se.status != 408) return true;
            return se.businessCode == 3004
                    || se.businessCode == 3001
                    || se.businessCode == 3003
                    || se.businessCode == 400
                    || se.businessCode == 401
                    || se.businessCode == 403
                    || se.businessCode == 404;
        }
        String m = e.getMessage() == null ? "" : e.getMessage();
        return m.contains("(4") && !m.contains("(408") && !m.contains("(429");
    }

    static String formatFatalPollError(Throwable e) {
        if (e instanceof ServiceException && ((ServiceException) e).businessCode == 3004) {
            return "登录流程已失效或授权回调未通过，请重新发起登录";
        }
        String m = e == null || e.getMessage() == null ? "流程失败" : e.getMessage();
        return "ZCode 登录: " + m;
    }

    /** 判断 ZCode WebView 当前停留页面是否已进入服务端回调页，或被分流到了丢失 OAuth 参数的工作台首页 */
    static String pageHint(String loginSite, String url) {
        if (url == null || url.trim().isEmpty()) return "";
        try {
            java.net.URI u = new java.net.URI(url.trim());
            String host = u.getHost() == null ? "" : u.getHost().toLowerCase(java.util.Locale.ROOT);
            String path = u.getPath() == null ? "" : u.getPath();
            if ("zcode.z.ai".equals(host) && path.startsWith("/api/v1/oauth/cli/callback/")) {
                return "授权回调已送达 ZCode，正在自动换取凭证并入池…";
            }
            boolean isAuthOrOAuthPath = path.startsWith("/auth") || path.startsWith("/api/oauth/");
            if ("zchat.z.ai".equals(host) && !isAuthOrOAuthPath) {
                if ("zai".equals(loginSite)) {
                    return "检测到页面已被按地区跳转至 zchat.z.ai 工作台首页（OAuth 参数已丢失）。请返回改点「登录 Z.ai 国内」或「登录 BigModel」，或切海外代理后重试。";
                }
                return "检测到页面已停留在 Z.ai 国内站工作台首页（OAuth 参数已丢失），请点右上角「检查状态」重新发起登录。";
            }
            if ("chat.z.ai".equals(host) && !isAuthOrOAuthPath) {
                return "检测到页面已进入 Z.ai 工作台首页（OAuth 参数已丢失）。国内网络请返回改点「登录 Z.ai 国内」或「登录 BigModel」，否则点右上角「检查状态」重新发起。";
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    // ===================== 1. 开启登录流程 =====================

    /**
     * 开一个 ZCode 登录流程，返回可丢给 WebView 的授权页 URL。
     * @param site "zai"（国际站）、"zai_cn"（国内 zchat.z.ai）或 "bigmodel"
     */
    public static Flow start(String site) throws Exception {
        String login = normalizeLogin(site);
        String targetSite = siteForLogin(login);
        Flow f = new Flow();
        f.login = login;
        f.site = targetSite;
        f.device = UUID.randomUUID().toString();
        f.pollAuth = "Bearer " + hex(32);

        JSONObject body = new JSONObject();
        body.put("provider", login);

        JSONObject data;
        try {
            data = call("POST", ZCODE + "/api/v1/oauth/cli/init", f.pollAuth, body, f.device, 20000);
        } catch (Exception e) {
            throw new Exception("ZCode 登录初始化失败: " + e.getMessage());
        }

        f.flowId = data.optString("flow_id", "");
        String authorizeUrl = data.optString("authorize_url", "");
        if (f.flowId.isEmpty() || authorizeUrl.isEmpty()) {
            throw new Exception("ZCode 没有返回登录页");
        }
        f.authorizeUrl = resolveAuthorizeUrl(authorizeUrl);

        int intervalSec = data.optInt("poll_interval_sec", 0);
        f.intervalMs = Math.max(intervalSec, 1) * 1000L;
        long now = System.currentTimeMillis();
        long expiresAt = data.optLong("expires_at", 0);
        f.deadline = expiresAt > 0 ? expiresAt * 1000L : now + 5 * 60 * 1000L;

        synchronized (FLOWS) {
            FLOWS.values().removeIf(existing -> existing == null || existing.deadline <= now);
            while (FLOWS.size() >= MAX_ACTIVE_FLOWS) {
                FLOWS.remove(FLOWS.keySet().iterator().next());
            }
            FLOWS.put(f.flowId, f);
        }
        log("flow started: " + f.flowId + " login=" + login + " site=" + targetSite);
        return f;
    }

    // ===================== 2. 轮询结果 =====================

    public static class PollResult {
        public String status;   // pending / ready / failed
        public String error;
        public SignIn signIn;
        public String account;
        public String uid;
        public String access;   // 成功时的 access（key / initialPat / jwt），供展示/兜底
    }

    /** 对齐上游 who()（0.1.70+）：兼容 ZCode 3.18+ 的 displayName/username/id 并清洗 @phone.local。 */
    static String formatAccountName(JSONObject user) {
        if (user == null) return "";
        String email = user.optString("email", "").trim();
        if (email.toLowerCase(java.util.Locale.ROOT).endsWith("@phone.local")) {
            email = email.substring(0, email.length() - "@phone.local".length()).trim();
        }
        return first(email, user.optString("name"), user.optString("user_id"),
                user.optString("displayName"), user.optString("username"), user.optString("id"));
    }

    /** 对齐上游 uidOf()（0.1.70+）：提取稳定的 user_id / id 用于多号精准去重。 */
    static String extractUserId(JSONObject user) {
        if (user == null) return "";
        return first(user.optString("user_id"), user.optString("id"));
    }

    public static PollResult poll(String flowId) throws Exception {
        return poll(flowId, DEFAULT_POLL_TRANSPORT, ZCodeAuth::signedIn, System::currentTimeMillis);
    }

    static PollResult poll(String flowId, PollTransport transport, SignInResolver signInResolver,
                           LongSupplier clock) throws Exception {
        Flow f;
        synchronized (FLOWS) {
            f = FLOWS.get(flowId);
        }
        if (f == null) throw new Exception("登录流程不存在或已结束，请重新发起");

        PollResult out = new PollResult();
        if (clock.getAsLong() > f.deadline) {
            synchronized (FLOWS) { FLOWS.remove(flowId); }
            out.status = "failed";
            out.error = "登录已超时，请重新发起";
            return out;
        }

        JSONObject data;
        try {
            data = transport.poll(f);
            if (data == null) data = new JSONObject();
        } catch (Exception e) {
            // 终态错误（HTTP 4xx 除 408/429，或 HTTP 200 下的 3004 invalid_flow 等）立即终止，
            // 避免像 3004 一样卡死轮询直到 6 分钟超时；其余瞬时网络异常或 3002 限流继续问。
            if (isFatalPollError(e)) {
                synchronized (FLOWS) { FLOWS.remove(flowId); }
                out.status = "failed";
                out.error = formatFatalPollError(e);
                return out;
            }
            out.status = "pending";
            return out;
        }

        String status = data.optString("status", "");
        JSONObject user = data.optJSONObject("user");
        out.account = formatAccountName(user);
        out.uid = extractUserId(user);

        if (status.isEmpty() || "pending".equals(status)) {
            out.status = "pending";
            return out;
        }
        if ("failed".equals(status)) {
            synchronized (FLOWS) { FLOWS.remove(flowId); }
            out.status = "failed";
            out.error = "登录被拒绝";
            return out;
        }
        if (!"ready".equals(status)) {
            synchronized (FLOWS) { FLOWS.remove(flowId); }
            out.status = "failed";
            out.error = "未知状态: " + status;
            return out;
        }

        // ready：按登录入口取站点 token（bigmodel 与 zai_cn 均取 data.bigmodel.access_token）
        String login = (f.login == null || f.login.isEmpty()) ? normalizeLogin(f.site) : normalizeLogin(f.login);
        String targetSite = siteForLogin(login);
        String token = "";
        if ("zai".equals(login)) {
            JSONObject zai = data.optJSONObject("zai");
            if (zai != null) token = first(zai.optString("access_token"), zai.optString("accessToken"));
        } else {
            JSONObject bm = data.optJSONObject("bigmodel");
            if (bm != null) token = first(bm.optString("access_token"), bm.optString("accessToken"));
        }
        String jwt = data.optString("token", "");
        if ("zai_cn".equals(login)) {
            if (jwt.isEmpty() && token.isEmpty()) {
                synchronized (FLOWS) { FLOWS.remove(flowId); }
                out.status = "failed";
                out.error = "Z.ai 国内站登录未返回会话令牌，请重新发起";
                return out;
            }
            if (token.isEmpty()) {
                synchronized (FLOWS) { FLOWS.remove(flowId); }
                out.status = "failed";
                out.error = "该 Z.ai 国内站账号未关联 BigModel 账号，无法获取 GLM Coding Plan 凭证；请用同一手机号在 bigmodel.cn 开通后再试，或直接点「登录 BigModel」";
                return out;
            }
        } else if (token.isEmpty()) {
            synchronized (FLOWS) { FLOWS.remove(flowId); }
            out.status = "failed";
            out.error = "ZCode 没有返回访问令牌";
            return out;
        }

        try {
            SignIn si = signInResolver.resolve(targetSite, token, jwt, f.device);
            si.uid = out.uid;
            out.signIn = si;
            out.status = "ready";
            out.access = first(si.key, si.initialPat, si.jwt);
            synchronized (FLOWS) { FLOWS.remove(flowId); }
        } catch (Exception e) {
            synchronized (FLOWS) { FLOWS.remove(flowId); }
            out.status = "failed";
            out.error = e.getMessage();
        }
        return out;
    }

    // ===================== 3. 换出 API Key =====================

    // ===================== 4. Gift / Start Plan（只有 session JWT 能花） =====================
    //
    // 关键事实（packages/zcode README + checkin/gift 测试）：
    //   API Key 只能花 GLM Coding Plan，花不到 ZCode 送的 gift（夜晚赠送 / Start Plan / Trust Build）。
    //   gift 挂在 ZCode 自己的 session token（登录时 data.token 那个 JWT）上，
    //   走 zcode.z.ai 的 /api/v1/zcode-plan/anthropic，而不是 api.z.ai 的 /api/anthropic。
    //   所以「key 有值但调用 1113」= 这个号本身没 Plan 或 Plan 额度用完，额度在 gift 里。

    public static final String GIFT_BASE = ZCODE + "/api/v1/zcode-plan";

    private static String giftAuth(String jwt) {
        if (jwt == null || jwt.trim().isEmpty()) return "";
        String j = jwt.trim();
        return j.startsWith("Bearer ") ? j : "Bearer " + j;
    }

    /** 旧的可领取列表（billing/preview）。v3.17 客户端已不再读它，只留给兼容调用方。 */
    public static JSONObject giftPreview(String jwt, String device) throws Exception {
        return call("GET", GIFT_BASE + "/billing/preview", giftAuth(jwt), null, device, 20000);
    }

    /**
     * 各 gift 包剩多少（balances[].remaining_units / total_units）。
     *
     * app_version 不能省：上游每次取余额都是 billing/balance?app_version=APP_VERSION，
     * 注释写明 Start Plan 余额 "judges capability by the real app_version"；不带它
     * 等于让上游按一个读不出能力的版本回答，能力标签可能为空，gift 路由就会以为
     * 这个号没有可花的额度。
     */
    public static JSONObject giftBalance(String jwt, String device) throws Exception {
        return call("GET", GIFT_BASE + "/billing/balance?app_version=" + APP_VERSION,
                giftAuth(jwt), null, device, 20000);
    }

    /**
     * 领取某个额度包；plan_id 来自 marketing/touch 里的 claim_zcode_plan 动作。
     *
     * 领取同样按客户端版本放行：上游 claimOne 带 UA、X-Device-Mid 和整组
     * marketingHeaders，这里也带版本/平台/语言三个头。
     *
     * 发之前先问 client/configs 要不要验证码（上游 claimDaily 的 claimNeedsCaptcha）：
     * 说开着、或者读不懂，这里一个请求都不发——没有 App 的 captcha 证明，
     * 发出去只会换一个 3007。读不懂是 unknown，不是「不用校验」。
     */
    public static JSONObject giftClaim(String jwt, String device, String planId) throws Exception {
        Boolean guarded;
        try {
            guarded = giftClaimNeedsCaptcha(giftClientConfigs(jwt, device));
        } catch (Exception unread) {
            throw new ClaimUnknownException("读不到 ZCode 的领取校验配置，未发送领取请求");
        }
        if (guarded == null) throw new ClaimUnknownException("ZCode 的领取校验配置读不懂，未发送领取请求");
        if (guarded.booleanValue()) throw new CaptchaRequiredException("ZCode 的领取要它自己客户端的验证码，请在 ZCode 客户端里领取");
        JSONObject body = new JSONObject();
        body.put("plan_id", planId);
        return call("POST", GIFT_BASE + "/billing/claim", giftAuth(jwt), body, device, 20000, marketingHeaders());
    }

    // ===================== 领取前的验证码配置：client/configs =====================
    //
    // 上游 clientConfigs 读 /api/v1/client/configs?app_version=…&platform=…：读通了留
    // 10 分钟，读失败不留也不吞（抛给调用方当未知）。claimNeedsCaptcha 只看
    // data.configs.captcha：缺省=不校验；不是对象=未知；否则 enabled !== false。

    static final String CLIENT_CONFIGS = ZCODE + "/api/v1/client/configs";
    private static final long CLIENT_CONFIGS_TTL_MS = 10 * 60_000L;
    private static volatile JSONObject clientConfigsCached;
    private static volatile long clientConfigsAt;

    static String clientConfigsUrl() {
        return CLIENT_CONFIGS + "?app_version=" + APP_VERSION + "&platform=" + ZCodeGift.platform();
    }

    /** 读 ZCode 给这个客户端版本的配置；读失败不缓存，也不当成「没有配置」。 */
    public static JSONObject giftClientConfigs(String jwt, String device) throws Exception {
        JSONObject cached = clientConfigsCached;
        long at = clientConfigsAt;
        long now = System.currentTimeMillis();
        if (cached != null && now >= at && now - at < CLIENT_CONFIGS_TTL_MS) return cached;
        JSONObject read = call("GET", clientConfigsUrl(), null, null, device, 20000);
        clientConfigsCached = read;
        clientConfigsAt = now;
        return read;
    }

    /** 只给测试：让下一次读真的去问上游。 */
    static void resetGiftClientConfigsCache() { clientConfigsCached = null; clientConfigsAt = 0; }

    /** 上游 claimNeedsCaptcha：true=要校验，false=不校验，null=读不懂（未知）。 */
    static Boolean giftClaimNeedsCaptcha(JSONObject configs) {
        JSONObject cfg = configs == null ? null : configs.optJSONObject("configs");
        if (cfg == null || !cfg.has("captcha") || cfg.isNull("captcha")) return Boolean.FALSE;
        Object captcha = cfg.opt("captcha");
        if (!(captcha instanceof JSONObject)) return null;
        return Boolean.valueOf(((JSONObject) captcha).optBoolean("enabled", true));
    }

    // ===================== 可领取计划：marketing/touch =====================
    //
    // v3.17 客户端把老的 billing/preview 轮询换成 marketing/touch 这一个 feed
    // （上游 toClaim 的注释、README 的 The daily claim 一节都是这么写的），而且
    // 横幅型计划（ZCODE WEEKEND BUILD 那一类）只在 feed 里、从不进 preview
    // （#503）：只读 preview 会把它漏掉，所以可领取计划必须读 feed。
    // 每个 claim_zcode_plan 动作就是一个可领取计划，名字在同一条 banner 的
    // zcode_plan.name 上（feed 里放哪儿不固定，所以按整棵 deliveries 找）。

    private static final String TOUCH = ZCODE + "/api/v1/marketing/touch";
    private static final String CLAIM_ACTION = "claim_zcode_plan";
    private static final java.util.concurrent.atomic.AtomicInteger TOUCH_SEQ =
            new java.util.concurrent.atomic.AtomicInteger();

    /** feed 和领取都按客户端版本/平台/语言放行（上游 marketingHeaders） */
    private static Map<String,String> marketingHeaders() {
        Map<String,String> headers = new LinkedHashMap<String,String>();
        headers.put("X-ZCode-App-Version", APP_VERSION);
        headers.put("X-Platform", ZCodeGift.platform());
        headers.put("X-Client-Language", clientLanguage());
        return headers;
    }

    /** marketing/touch 只认 ZCode 的两种界面语言：zh-CN / en-US */
    private static String clientLanguage() {
        String language = "";
        try {
            java.util.Locale l = java.util.Locale.getDefault();
            language = l == null ? "" : l.getLanguage();
        } catch (Exception ignored) { }
        return language != null && language.toLowerCase(java.util.Locale.US).startsWith("zh") ? "zh-CN" : "en-US";
    }

    /**
     * GET marketing/touch：seq 是 ZCode 客户端进程内的 feed 请求序号（bootRequestSeq
     * 的等价物，只供服务端日志定位、不改变投放），每次问都自增后带上。
     */
    public static JSONObject giftTouch(String jwt, String device) throws Exception {
        int seq = TOUCH_SEQ.getAndIncrement();
        if (seq < 0) { TOUCH_SEQ.set(0); seq = 0; }
        return callEnvelope("GET", TOUCH + "?seq=" + seq, giftAuth(jwt), null, device, 20000, marketingHeaders());
    }

    /**
     * feed 里每个 delivery 的 claim_zcode_plan 动作 = 一个可领取计划。
     * 空数组表示 feed 读懂了但没有可领的；null 表示读不懂（未知，不能当成没有）。
     *
     * 按上游 touchPlans 走整条 delivery（它的注释写明理由是「按钮被挪进 banner 里也还认」），
     * 一条 delivery 的 plan_id 与名字成对取，跨 delivery 不混。名字取这条 delivery 里第一个
     * zcode_plan.name，取不到就用 plan_id 本身（上游 first(names[0] ?? "", id)）；
     * 同一个 plan_id 只留一次（上游 toClaim 的 add）。真正决定「要不要发领取」的是用户
     * 点的那一下和 captcha 门，扫描面只决定列出哪些计划。
     */
    static JSONArray touchPlans(JSONObject envelope) {
        if (envelope == null) return new JSONArray();
        JSONObject data = envelope.optJSONObject("data");
        // data 不是对象（数组/标量）：这不是「没有可领」，是读不懂
        if (data == null && envelope.has("data") && !envelope.isNull("data")) return null;
        if (data == null) return new JSONArray();
        if (!data.has("deliveries") || data.isNull("deliveries")) return new JSONArray();
        JSONArray deliveries = data.optJSONArray("deliveries");
        if (deliveries == null) return null;
        JSONArray out = new JSONArray();
        for (int i = 0; i < deliveries.length(); i++) {
            JSONObject delivery = deliveries.optJSONObject(i);
            if (delivery == null) continue;
            java.util.List<String> ids = new java.util.ArrayList<String>();
            java.util.List<String> names = new java.util.ArrayList<String>();
            java.util.List<Long> ends = new java.util.ArrayList<Long>();
            collectClaimActions(delivery, 0, ids);
            collectPlanNames(delivery, 0, names, ends);
            for (int k = 0; k < ids.size(); k++) {
                String id = ids.get(k);
                if (id == null || id.isEmpty() || containsPlan(out, id)) continue;
                try {
                    JSONObject plan = new JSONObject().put("planId", id);
                    plan.put("name", names.isEmpty() ? id : names.get(0));
                    Long end = ends.isEmpty() ? null : ends.get(0);
                    if (end != null && end.longValue() > 0) plan.put("endsAt", end.longValue());
                    out.put(plan);
                } catch (Exception ignored) { }
            }
        }
        return out;
    }

    private static boolean containsPlan(JSONArray plans, String id) {
        for (int i = 0; i < plans.length(); i++) {
            JSONObject known = plans.optJSONObject(i);
            if (known != null && id.equals(known.optString("planId", ""))) return true;
        }
        return false;
    }

    /** 一条 delivery 里找 claim_zcode_plan 的 args.plan_id，位置不限（上游 walk 同口径） */
    private static void collectClaimActions(Object node, int depth, java.util.List<String> ids) {
        if (node == null || depth > 12) return;
        if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) collectClaimActions(arr.opt(i), depth + 1, ids);
            return;
        }
        if (!(node instanceof JSONObject)) return;
        JSONObject obj = (JSONObject) node;
        if (CLAIM_ACTION.equals(obj.optString("type", ""))) {
            JSONObject args = obj.optJSONObject("args");
            String id = args == null ? "" : args.optString("plan_id", "").trim();
            if (!id.isEmpty()) ids.add(id);
        }
        java.util.Iterator<String> keys = obj.keys();
        while (keys.hasNext()) collectClaimActions(obj.opt(keys.next()), depth + 1, ids);
    }

    /** 同一条 delivery 里找 zcode_plan.name / ends_at */
    private static void collectPlanNames(Object node, int depth, java.util.List<String> names,
                                         java.util.List<Long> ends) {
        if (node == null || depth > 12) return;
        if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) collectPlanNames(arr.opt(i), depth + 1, names, ends);
            return;
        }
        if (!(node instanceof JSONObject)) return;
        JSONObject obj = (JSONObject) node;
        JSONObject plan = obj.optJSONObject("zcode_plan");
        if (plan != null) {
            String name = plan.optString("name", "");
            if (name != null && !name.trim().isEmpty()) names.add(name);
            ends.add(plan.optLong("ends_at", 0));
        }
        java.util.Iterator<String> keys = obj.keys();
        while (keys.hasNext()) collectPlanNames(obj.opt(keys.next()), depth + 1, names, ends);
    }

    private static final class GiftDataException extends Exception {
        GiftDataException(String message) { super(message); }
    }

    // ===================== gift 余额：有效计划 + 模型能力 =====================
    //
    // 对齐上游 startPlan / giftOf 的判定（只有它能说明「现在能花什么」）：
    //   · 一个计划算数要 status == active、已经开始了（starts_at 不在未来）、没结束（ends_at）；
    //   · 余额包要属于一个算数的计划：两边都有 user_plan_id 就比它，否则比 plan_id；
    //   · 包自己过期（expires_at <= now）也算花完；
    //   · 一个数都没有的包摆不出额度，跳过（不是「剩 0」）；
    //   · 旧的余额可能没有 remaining_units，但给了 used/total —— 那时 spent 用 used >= total 判断，
    //     剩余量按 total - used 算（上游 giftSpent 正是这么读的）；
    //   · capabilities 里 model:x 才是模型，tool:y 这类不算，没有冒号的也当模型名。

    /**
     * 上游 num()：数字或数字字符串；其余是未知（null），不拿 0 冒充。
     *
     * 返回值保留小数：上游 giftSpent 判的是 `num(x.remaining_units) <= 0`，0.4 是没花完。
     * 这里若先 long 截断，0.4 会变成 0 而被判成「已用完」—— 那是把「还剩一点」说成
     * 「一点不剩」，正好会把这个号推去花付费 Plan。
     */
    static Double giftNum(JSONObject o, String key) {
        if (o == null || key == null || !o.has(key) || o.isNull(key)) return null;
        Object raw = o.opt(key);
        double value;
        if (raw instanceof Number) value = ((Number) raw).doubleValue();
        else if (raw instanceof String) {
            String text = ((String) raw).trim();
            if (text.isEmpty()) return null;
            try { value = Double.parseDouble(text); } catch (Exception ignored) { return null; }
        } else return null;
        if (!Double.isFinite(value)) return null;
        return Double.valueOf(value);
    }

    /** 整数照旧给 Long（既有调用方 optLong 读得到），有小数就给 Double，不截断也不四舍五入。 */
    static Object giftNumber(double value) {
        if (value == Math.rint(value) && Math.abs(value) < 9.0e15) return Long.valueOf((long) value);
        return Double.valueOf(value);
    }

    private static String giftStatus(JSONObject plan) {
        return plan == null ? "" : plan.optString("status", "").trim().toLowerCase(java.util.Locale.US);
    }

    /** 上游 notStarted：starts_at 在未来、且状态不是 expired。 */
    static boolean giftNotStarted(JSONObject plan, long now) {
        Double at = giftNum(plan, "starts_at");
        return at != null && at.doubleValue() > now && !"expired".equals(giftStatus(plan));
    }

    /** 上游 startPlan：这个计划现在算数（active、已开始、没结束）。 */
    static boolean giftPlanLive(JSONObject plan, long now) {
        if (plan == null || !"active".equals(giftStatus(plan))) return false;
        Double end = giftNum(plan, "ends_at");
        if (end != null && end.doubleValue() > 0 && end.doubleValue() <= now) return false;
        return !giftNotStarted(plan, now);
    }

    /** 上游 same()：两个 user_plan_id 都有就比它，否则比 plan_id 字符串。 */
    static boolean giftSamePlan(JSONObject bucket, JSONObject plan) {
        if (bucket == null || plan == null) return false;
        String mine = bucket.optString("user_plan_id", "");
        String theirs = plan.optString("user_plan_id", "");
        if (!mine.isEmpty() && !theirs.isEmpty()) return mine.equals(theirs);
        return bucket.optString("plan_id", "").equals(plan.optString("plan_id", ""));
    }

    /** 上游 bucketModels：capabilities 里 "model:x" 取 x；没有冒号的当模型名；tool: 之类不算。 */
    static JSONArray giftBucketModels(JSONObject bucket) {
        JSONArray out = new JSONArray();
        JSONArray caps = bucket == null ? null : bucket.optJSONArray("capabilities");
        java.util.List<String> seen = new java.util.ArrayList<String>();
        for (int i = 0; caps != null && i < caps.length(); i++) {
            Object raw = caps.opt(i);
            if (!(raw instanceof String)) continue;
            String cap = ((String) raw).trim();
            if (cap.isEmpty()) continue;
            String model;
            if (cap.startsWith("model:")) model = cap.substring(6).trim();
            else if (cap.indexOf(':') < 0) model = cap;
            else continue;
            if (model.isEmpty()) continue;
            boolean duplicate = false;
            for (int k = 0; k < seen.size(); k++) if (seen.get(k).equalsIgnoreCase(model)) { duplicate = true; break; }
            if (duplicate) continue;
            seen.add(model);
            out.put(model);
        }
        return out;
    }

    private static boolean modelsHas(JSONArray models, String model) {
        for (int i = 0; i < models.length(); i++) if (model.equals(models.optString(i, ""))) return true;
        return false;
    }

    /**
     * 汇总：今天可领几个、各包还剩多少、能花哪些模型。
     *
     * 三条边界，都是「未知就明确未知」：
     *
     * <ul>
     *   <li>可领列表（feed）和余额分开读：feed 读失败只让 {@code claimableKnown=false}，
     *       余额照样报（上游 toClaim 失败只让 claimHint 为 null，卡片照样读余额）；</li>
     *   <li>余额没答 {@code plans} 就是未知（{@code ok=false}），不是「没有计划」，更不是
     *       零额度；计划列表明确为空才是「现在没有生效中的赠送」（{@code noLivePlan=true}）；</li>
     *   <li>剩多少只报读得出的：remaining_units 缺失但有 total/used 就按 total-used；
     *       只有一边的数算不出剩多少，那个包 {@code remaining=-1, remainderUnknown=true}，
     *       合计整个不报（{@code remainingKnown=false}），绝不补 0。</li>
     * </ul>
     *
     * {@code hasGift} 跟的是能不能花（{@code models} 非空），不是合计多少：算不出剩多少的包
     * 不算花完（上游 giftSpent 如此），所以「未知余量」与「可路由」在这里是同一句话。
     */
    public static JSONObject giftSummary(String jwt, String device) {
        JSONObject out = new JSONObject();
        try {
            // 可领取计划和余额是两件事，各自读、各自判：feed 读失败只说明「可领列表未知」，
            // 不能把已经读出来的余额一起判成未知（上游 toClaim 失败只是让 claimHint 为 null，
            // 卡片照样读余额）。所以这里先读 feed，失败只记在 claimableKnown 上。
            JSONArray claimable = new JSONArray();
            String claimableError = "";
            try {
                JSONArray read = touchPlans(giftTouch(jwt, device));
                if (read == null) claimableError = "gift 可领取计划数据不完整";
                else claimable = read;
            } catch (Exception feed) {
                claimableError = feed instanceof ServiceException || feed instanceof GiftDataException
                        ? feed.getMessage() : "gift 可领取计划读取失败";
            }
            out.put("claimable", claimable);
            out.put("claimableKnown", claimableError.isEmpty());
            if (!claimableError.isEmpty()) out.put("claimableError", claimableError);

            JSONObject bal = giftBalance(jwt, device);
            JSONArray buckets = bal.optJSONArray("balances");
            if (buckets == null) throw new GiftDataException("gift 余额数据不完整");
            // 计划是这份余额唯一能证明「这笔额度现在算数」的东西。余额没答 plans 就是没答，
            // 不是「没有计划」，更不是「零额度」：上游 giftOf 在没有 live plan 时给的是
            // NO_START，从不给一张零卡。所以这里按未知报，交给调用方显示未知，
            // 也不让它被当成「确认没有赠送」而去花付费 Plan。
            if (!bal.has("plans") || bal.isNull("plans") || bal.optJSONArray("plans") == null)
                throw new GiftDataException("gift 计划数据不完整");
            Double serverTime = giftNum(bal, "server_time");
            long now = serverTime != null && serverTime.doubleValue() > 0
                    ? (long) Math.floor(serverTime.doubleValue()) : System.currentTimeMillis() / 1000L;
            JSONArray plans = bal.optJSONArray("plans");
            JSONArray live = new JSONArray(), models = new JSONArray(), allModels = new JSONArray();
            double remaining = 0;
            int livePlans = 0;
            boolean unknownRemainder = false;
            for (int p = 0; p < plans.length(); p++) if (giftPlanLive(plans.optJSONObject(p), now)) livePlans++;
            for (int i = 0; i < buckets.length(); i++) {
                JSONObject bucket = buckets.optJSONObject(i);
                if (bucket == null) throw new GiftDataException("gift 余额数据不完整");

                // 计划是这份余额唯一能证明「这笔额度现在算数」的东西：没有它就不猜。
                JSONObject owner = null;
                for (int p = 0; plans != null && p < plans.length(); p++) {
                    JSONObject plan = plans.optJSONObject(p);
                    if (giftSamePlan(bucket, plan)) { owner = plan; break; }
                }
                if (owner == null || !giftPlanLive(owner, now)) continue;

                Double expires = giftNum(bucket, "expires_at");
                if (expires != null && expires.doubleValue() > 0 && expires.doubleValue() <= now) continue;

                Double left = giftNum(bucket, "remaining_units");
                Double total = giftNum(bucket, "total_units");
                Double used = giftNum(bucket, "used_units");
                if (left == null && total == null && used == null) continue;   // 一个数都没有：摆不出额度

                boolean spent;
                double leftOf = -1;
                if (left != null) {
                    // 上游 giftSpent：有 remaining_units 就只看它，<= 0 即花完；0.4 是没花完
                    spent = left.doubleValue() <= 0;
                    leftOf = spent ? 0 : left.doubleValue();
                } else if (total != null && used != null) {
                    spent = used.doubleValue() >= total.doubleValue();         // 旧余额：用 used/total 判断
                    leftOf = Math.max(0, total.doubleValue() - used.doubleValue());
                } else {
                    spent = false;                                             // 只有一边的数：剩多少未知
                }
                boolean remainderUnknown = leftOf < 0;

                // 上游 bucketModels：capabilities 不是数组时是空列表（这个包一个模型都说不出），
                // 不是「读不懂」——整份余额照样读得完，只是这个包不参与路由。
                JSONArray caps = bucket.optJSONArray("capabilities");
                // 这个包到底有没有说过它覆盖哪些模型：missing 与「明确说了一个也没有」在
                // 上游读出来都是空列表，但对要决定「要不要为它回落到付费 Plan」的一侧不是一回事，
                // 所以如实地把这点记下来，行为不变、也不替它补模型。
                boolean modelsStated = caps != null;
                if (caps == null) caps = new JSONArray();
                JSONArray bucketModels = giftBucketModels(bucket);
                JSONObject o = new JSONObject();
                o.put("planId", bucket.optString("plan_id", ""));
                o.put("name", bucket.optString("show_name", bucket.optString("name", "")));
                if (total != null) o.put("total", giftNumber(total.doubleValue()));
                if (used != null) o.put("used", giftNumber(used.doubleValue()));
                o.put("remaining", giftNumber(leftOf));
                o.put("remainderUnknown", remainderUnknown);
                o.put("spent", spent);
                o.put("expiresAt", expires == null ? 0L : giftNumber(expires.doubleValue()));
                o.put("capabilities", caps);
                o.put("models", bucketModels);
                o.put("modelsKnown", modelsStated);
                live.put(o);

                for (int k = 0; k < bucketModels.length(); k++) {
                    String model = bucketModels.optString(k, "");
                    if (model.isEmpty()) continue;
                    if (!modelsHas(allModels, model)) allModels.put(model);
                    // 花完的包仍然说得出它的模型名，但一个都花不到（上游 models / allModels 的区别）
                    if (!spent && !modelsHas(models, model)) models.put(model);
                }
                if (leftOf > 0) remaining += leftOf;
                if (remainderUnknown) unknownRemainder = true;
            }
            out.put("buckets", live);
            out.put("models", models);
            out.put("allModels", allModels);
            out.put("livePlans", livePlans);
            out.put("noLivePlan", livePlans == 0);
            out.put("plansKnown", true);
            // 有一个生效中的包算不出剩多少，就不报合计：报 0 是拿未知冒充「已经用完」。
            if (!unknownRemainder) out.put("remainingUnits", giftNumber(remaining));
            out.put("remainingKnown", !unknownRemainder);
            // 能不能花看模型：算不出剩多少的包不算花完（上游 giftSpent 就是这样读的），
            // 所以这里不能因为合计是 0 就说这个号没有赠送 —— 那和路由自相矛盾。
            out.put("hasGift", models.length() > 0);
            out.put("ok", true);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", e instanceof ServiceException || e instanceof GiftDataException ? e.getMessage() : "gift 查询失败，请检查网络后重试");
                if (e instanceof ServiceException) {
                    ServiceException failure = (ServiceException)e;
                    out.put("status", failure.status);
                    out.put("businessCode", failure.businessCode);
                    out.put("retryAfterMs", failure.retryAfterMs);
                }
            } catch (Exception ignored) {}
        }
        return out;
    }

    /** Z.ai 的 token 要换一次业务 token；BigModel 直接用 */
    private static String bizAuth(String site, String token) throws Exception {
        if ("bigmodel".equals(site)) return token;
        JSONObject body = new JSONObject();
        body.put("token", token);
        JSONObject biz;
        try {
            biz = call("POST", ZAI_API + "/api/auth/z/login", null, body, null, 20000);
        } catch (Exception e) {
            throw new Exception("Z.ai 登录: " + e.getMessage());
        }
        String at = biz.optString("access_token", "");
        if (at.isEmpty()) throw new Exception("Z.ai 登录: 没有返回业务令牌");
        return "Bearer " + at;
    }

    private static String keysUrl(String root, String org, String project) throws Exception {
        return root + "/api/biz/v1/organization/" + URLEncoder.encode(org, "UTF-8")
                + "/projects/" + URLEncoder.encode(project, "UTF-8") + "/api_keys";
    }

    static String bareToken(String token) {
        if (token == null) return "";
        String s = token.trim();
        if (s.regionMatches(true, 0, "Bearer ", 0, 7)) return s.substring(7).trim();
        return s;
    }

    static boolean isAllowedPatOrigin(String origin) {
        return BIGMODEL_API.equals(origin) || ZAI_API.equals(origin);
    }

    static boolean hasPatLocation(JSONObject account) {
        if (account == null || !account.optBoolean("pat", false)) return false;
        return isAllowedPatOrigin(first(account.optString("patOrigin")))
                && !first(account.optString("patOrg")).isEmpty()
                && !first(account.optString("patProject")).isEmpty()
                && !first(account.optString("patApiKeyId")).isEmpty()
                && !bareToken(account.optString("bizToken")).isEmpty();
    }

    private static String patCacheKey(String origin, String org, String project, String apiKeyId, String bizToken) {
        return origin + "\0" + org + "\0" + project + "\0" + apiKeyId + "\0" + bareToken(bizToken);
    }

    /** 推理上游返回 401/403 或账号切换为静态 Key 时立即驱逐缓存中的短期 PAT，避免复用已失效令牌。 */
    static void evictProjectToken(JSONObject account) {
        evictProjectToken(account, null);
    }

    static void evictProjectToken(JSONObject account, String rejectedKey) {
        if (!hasPatLocation(account)) return;
        String cacheKey = patCacheKey(
                first(account.optString("patOrigin")),
                first(account.optString("patOrg")),
                first(account.optString("patProject")),
                first(account.optString("patApiKeyId")),
                bareToken(account.optString("bizToken")));
        synchronized (PAT_LOCK) {
            ProjectToken cached = PAT_CACHE.get(cacheKey);
            if (cached != null && (rejectedKey == null || rejectedKey.equals(cached.key))) {
                PAT_CACHE.remove(cacheKey);
            }
        }
    }

    /** 重复登录刷新 PAT 定位或 bizToken 时，仅在旧缓存键变化时清理旧项，保留新登录已预热的 PAT。 */
    static void evictProjectTokenIfChanged(JSONObject previous, String origin, String org,
                                           String project, String apiKeyId, String bizToken) {
        if (previous == null || !hasPatLocation(previous)) return;
        String oldKey = patCacheKey(
                first(previous.optString("patOrigin")),
                first(previous.optString("patOrg")),
                first(previous.optString("patProject")),
                first(previous.optString("patApiKeyId")),
                bareToken(previous.optString("bizToken")));
        String newKey = patCacheKey(first(origin), first(org), first(project), first(apiKeyId), bareToken(bizToken));
        if (!oldKey.equals(newKey)) {
            synchronized (PAT_LOCK) {
                PAT_CACHE.remove(oldKey);
            }
        }
    }

    static void clearPatCacheForTests() {
        synchronized (PAT_LOCK) { PAT_CACHE.clear(); }
    }

    /**
     * 向 ZCode 4.0 接口换取短期 Project Access Token（POST .../api_keys/{apiKeyId}/access_tokens）。
     */
    static ProjectToken fetchProjectToken(String origin, String org, String project,
                                          String apiKeyId, String bizToken) throws Exception {
        ProjectToken token = fetchProjectToken(origin, org, project, apiKeyId, bizToken,
                System.currentTimeMillis(), DEFAULT_PAT_TRANSPORT);
        if (token.expiresAtMs <= System.currentTimeMillis()) throw new ServiceException(200, 0, 0, "ZCode 项目访问令牌已过期");
        return token;
    }

    static ProjectToken fetchProjectToken(String origin, String org, String project,
                                          String apiKeyId, String bizToken,
                                          long nowMs, PatTransport transport) throws Exception {
        String bare = bareToken(bizToken);
        String o = first(origin), g = first(org), p = first(project), k = first(apiKeyId);
        if (bare.isEmpty() || !isAllowedPatOrigin(o) || g.isEmpty() || p.isEmpty() || k.isEmpty()) {
            throw new IllegalArgumentException("ZCode PAT location invalid");
        }
        String url = keysUrl(o, g, p) + "/" + URLEncoder.encode(k, "UTF-8") + "/access_tokens";
        JSONObject body = new JSONObject();
        body.put("clientType", "zcode");
        body.put("clientVersion", APP_VERSION);
        JSONObject d = transport.post(url, "Bearer " + bare, body);
        if (d != null && d.has("enable") && Boolean.FALSE.equals(d.opt("enable"))) {
            throw new ServiceException(200, 0, 0, "ZCode 项目访问令牌已停用");
        }
        Object rawToken = d == null ? null : d.opt("accessToken");
        String accessToken = rawToken instanceof String ? first((String) rawToken) : "";
        long expAtMs = 0L;
        if (d != null && d.has("expiresAt") && !d.isNull("expiresAt")) {
            double value = d.optDouble("expiresAt", Double.NaN);
            double millis = value < 1e12 ? value * 1000.0 : value;
            if (millis > 0 && millis < (double) Long.MAX_VALUE) expAtMs = (long) millis;
        }
        long expInMs = 0L;
        if (d != null && d.has("expiresIn") && !d.isNull("expiresIn")) {
            double millis = d.optDouble("expiresIn", Double.NaN) * 1000.0;
            if (millis >= 1 && millis < (double) (Long.MAX_VALUE - nowMs)) expInMs = nowMs + (long) millis;
        }
        long exp = 0L;
        if (expAtMs > 0L && expInMs > 0L) exp = Math.min(expAtMs, expInMs);
        else if (expAtMs > 0L) exp = expAtMs;
        else if (expInMs > 0L) exp = expInMs;
        if (accessToken.isEmpty() || exp <= nowMs) {
            throw new ServiceException(200, 0, 0, "ZCode 没有返回有效的项目访问令牌");
        }
        long renewAt = Math.max(nowMs, exp - PAT_RENEW_LEAD_MS);
        return new ProjectToken(accessToken, exp, renewAt);
    }

    /**
     * 统一解析 ZCode 账号的可用 Bearer Key：
     * - 静态 Key 账号直接返回 token；
     * - PAT 账号从内存缓存读取，距到期 <= 2 分钟时自动续换；
     * - 续换遇瞬时网络异常时若旧 PAT 尚未过期，继续复用并短退避 5 秒；
     * - 遇 401/403 明确拒绝则清缓存并向上抛出以便提示重新登录。
     */
    public static String resolveAccountKey(JSONObject account) throws Exception {
        PatTransport t = patTransportForTests;
        return resolveAccountKey(account, System::currentTimeMillis, t != null ? t : DEFAULT_PAT_TRANSPORT);
    }

    static String resolveAccountKey(JSONObject account, long nowMs, PatTransport transport) throws Exception {
        return resolveAccountKey(account, () -> nowMs, transport);
    }

    static String resolveAccountKey(JSONObject account, LongSupplier clock, PatTransport transport) throws Exception {
        if (account == null) return "";
        if (!hasPatLocation(account)) {
            return first(account.optString("token"), account.optString("access"));
        }
        String origin = first(account.optString("patOrigin"));
        String org = first(account.optString("patOrg"));
        String project = first(account.optString("patProject"));
        String apiKeyId = first(account.optString("patApiKeyId"));
        String bizToken = bareToken(account.optString("bizToken"));
        String cacheKey = patCacheKey(origin, org, project, apiKeyId, bizToken);
        synchronized (PAT_LOCK) {
            ProjectToken ready = PAT_CACHE.get(cacheKey);
            if (ready != null && clock.getAsLong() < ready.renewAtMs) return ready.key;
        }
        Object renewLock = PAT_RENEW_LOCKS[cacheKey.hashCode() & (PAT_RENEW_LOCKS.length - 1)];
        synchronized (renewLock) {
            long nowMs = clock.getAsLong();
            ProjectToken cached;
            synchronized (PAT_LOCK) {
                cached = PAT_CACHE.get(cacheKey);
                if (cached != null && nowMs < cached.renewAtMs) return cached.key;
            }
            ProjectToken fresh;
            try {
                fresh = fetchProjectToken(origin, org, project, apiKeyId, bizToken, nowMs, transport);
            } catch (Exception e) {
                long finishedAt = clock.getAsLong();
                synchronized (PAT_LOCK) {
                    if (cached != null && PAT_CACHE.get(cacheKey) == cached) {
                        int status = e instanceof ServiceException ? ((ServiceException)e).status : 0;
                        if (status == 401 || status == 403 || status == 404 || status == 200
                                || finishedAt >= cached.expiresAtMs) {
                            PAT_CACHE.remove(cacheKey);
                        } else if ((e instanceof java.io.IOException || status == 408 || status == 429 || status >= 500)
                                && !Thread.currentThread().isInterrupted()) {
                            long nextTry = Math.min(cached.expiresAtMs, finishedAt + PAT_RETRY_BACKOFF_MS);
                            PAT_CACHE.put(cacheKey, new ProjectToken(cached.key, cached.expiresAtMs, nextTry));
                            return cached.key;
                        }
                    }
                }
                throw e;
            }
            long finishedAt = clock.getAsLong();
            if (fresh.expiresAtMs <= finishedAt) throw new java.io.IOException("ZCode 项目访问令牌已过期");
            synchronized (PAT_LOCK) {
                if (PAT_CACHE.get(cacheKey) == cached) cacheProjectToken(cacheKey, fresh, finishedAt);
            }
            return fresh.key;
        }
    }

    /** 找到或创建项目里名为 zcode-api-key 的 Key，并读出 <id>.<secret>；403 拒读时抛 CopyRefusedException */
    private static String projectKey(String site, String keys, String auth, JSONObject headers, String wantName)
            throws Exception {
        String name = "bigmodel".equals(site) ? "BigModel" : "Z.ai";
        // 列表接口的 data 是数组，走 fetchArray
        JSONArray arr;
        try {
            arr = fetchArray(keys, auth);
        } catch (Exception e) {
            throw new Exception(name + " API keys: " + e.getMessage());
        }
        String id = "";
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject k = arr.optJSONObject(i);
                if (k == null) continue;
                if (wantName.equals(k.optString("name")) && !first(k.optString("apiKey")).isEmpty()) {
                    id = first(k.optString("apiKey"));
                }
            }
        }
        if (id.isEmpty()) {
            JSONObject body = new JSONObject();
            body.put("name", wantName);
            body.put("usageScene", CODING_PLAN_SCENE);
            JSONObject created;
            try {
                created = postForData(keys, auth, body);
            } catch (Exception e) {
                throw new Exception(name + " API key: " + e.getMessage());
            }
            id = first(created.optString("apiKey"));
        }
        String secret = "";
        if (!id.isEmpty()) {
            JSONObject copied;
            try {
                copied = call("GET", keys + "/copy/" + URLEncoder.encode(id, "UTF-8"),
                        auth, null, null, 20000);
            } catch (ServiceException se) {
                if (se.status == 403) {
                    throw new CopyRefusedException(id, name + " API key: " + se.getMessage());
                }
                throw new Exception(name + " API key: " + se.getMessage());
            } catch (Exception e) {
                throw new Exception(name + " API key: " + e.getMessage());
            }
            secret = first(copied.optString("secretKey"));
        }
        if (id.isEmpty() || secret.isEmpty()) throw new Exception(name + " 没有给出可用的 API Key");
        return id + "." + secret;
    }

    /** A failed list request must never look like an empty project key list. */
    private static JSONArray fetchArray(String url, String auth) throws Exception {
        HttpURLConnection conn = NetworkPolicy.openHttp(url);
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", UA);
            if (auth != null && !auth.isEmpty()) conn.setRequestProperty("Authorization", auth);
            int status = conn.getResponseCode();
            if (status < 200 || status >= 300) throw new java.io.IOException("HTTP " + status);
            if (conn.getContentLengthLong() > BoundedResponse.MAX_BYTES) {
                throw new java.io.IOException("response body too large");
            }
            return parsePersonalList(readAll(conn.getInputStream()));
        } finally {
            conn.disconnect();
        }
    }

    static JSONArray parsePersonalList(String text) throws java.io.IOException {
        com.gaeul.allin.json.JSONTokener parser = new com.gaeul.allin.json.JSONTokener(text);
        Object value = parser.nextValue();
        if (parser.nextClean() != 0) throw new java.io.IOException("unexpected data after list");
        if (value instanceof JSONObject) {
            JSONObject envelope = (JSONObject) value;
            String code = envelope.optString("code");
            if (envelope.has("code") && !"0".equals(code) && !"200".equals(code)) {
                throw new java.io.IOException("ZCode list request failed");
            }
            value = envelope.opt("data");
        }
        if (!(value instanceof JSONArray)) throw new java.io.IOException("ZCode did not return a list");
        return (JSONArray) value;
    }

    private static JSONObject postForData(String url, String auth, JSONObject body) throws Exception {
        return call("POST", url, auth, body, null, 20000);
    }

    /** ZCode 0.1.68 mintKey: first named default, otherwise first eligible personal project. */
    static String[] personalProject(JSONObject info) {
        JSONArray organizations = info == null ? null : info.optJSONArray("organizations");
        if (organizations == null) return null;
        String[] fallback = null;
        for (int i = 0; i < organizations.length(); i++) {
            JSONObject organization = organizations.optJSONObject(i);
            if (organization == null) continue;
            String org = organization.optString("organizationId", "");
            JSONArray projects = organization.optJSONArray("projects");
            if (org.isEmpty() || projects == null) continue;
            String selected = "";
            for (int j = 0; j < projects.length(); j++) {
                JSONObject project = projects.optJSONObject(j);
                if (project == null) continue;
                String id = project.optString("projectId", "");
                if (id.isEmpty() || "2".equals(project.optString("projectType", ""))) continue;
                if (project.optString("projectName", "").contains("默认项目")) {
                    selected = id;
                    break;
                }
                if (selected.isEmpty()) selected = id;
            }
            if (selected.isEmpty()) continue;
            String[] candidate = {org, selected};
            if (organization.optString("organizationName", "").contains("默认机构")) return candidate;
            if (fallback == null) fallback = candidate;
        }
        return fallback;
    }

    /** 账号默认机构/默认项目里建档，再读套餐名 */
    private static SignIn signedIn(String site, String token, String jwt, String device) throws Exception {
        String apiRoot = "bigmodel".equals(site) ? BIGMODEL_API : ZAI_API;
        String base = "bigmodel".equals(site) ? BIGMODEL_BASE : ZAI_BASE;
        String name = "bigmodel".equals(site) ? "BigModel" : "Z.ai";

        String auth = bizAuth(site, token);

        JSONObject info;
        try {
            info = call("GET", apiRoot + "/api/biz/customer/getCustomerInfo", auth, null, null, 20000);
        } catch (Exception e) {
            throw new Exception(name + " 账号: " + e.getMessage());
        }

        String[] project = personalProject(info);
        if (project == null) {
            throw new Exception("这个 " + name + " 账号还没有可用于创建 API Key 的项目");
        }

        SignIn out = new SignIn();
        out.jwt = jwt;
        out.device = device;
        out.base = base;
        String activeKey;
        try {
            String key = projectKey(site, keysUrl(apiRoot, project[0], project[1]), auth, null, "zcode-api-key");
            out.key = key;
            activeKey = key;
        } catch (CopyRefusedException cre) {
            // BigModel 等站点对 copy secret 返回 403：切换为 ZCode 4.0 短期 PAT，
            // 持久化定位信息 + 业务登录令牌，并将首张短期 PAT 预热进内存缓存。
            String bare = bareToken(auth);
            ProjectToken pt;
            try {
                pt = fetchProjectToken(apiRoot, project[0], project[1], cre.apiKeyId, bare);
            } catch (Exception patErr) {
                throw new Exception(name + " 项目访问令牌: " + patErr.getMessage());
            }
            out.pat = true;
            out.key = "";
            out.patOrigin = apiRoot;
            out.patOrg = project[0];
            out.patProject = project[1];
            out.patApiKeyId = cre.apiKeyId;
            out.bizToken = bare;
            out.initialPat = pt.key;
            activeKey = pt.key;
            String cacheKey = patCacheKey(apiRoot, project[0], project[1], cre.apiKeyId, bare);
            cacheProjectToken(cacheKey, pt, System.currentTimeMillis());
        }

        // 读套餐名（失败不影响登录）
        try {
            JSONArray subs = fetchArray(apiRoot + "/api/biz/subscription/list", activeKey);
            if (subs != null) {
                for (int i = 0; i < subs.length(); i++) {
                    JSONObject s = subs.optJSONObject(i);
                    if (s == null) continue;
                    if ("VALID".equalsIgnoreCase(s.optString("status", ""))) {
                        out.plan = s.optString("productName", "");
                        break;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 用已有的 API Key 补一次套餐名（供绑定时展示） */
    public static String planOf(String site, String key) {
        try {
            String apiRoot = "bigmodel".equals(site) ? BIGMODEL_API : ZAI_API;
            JSONArray subs = fetchArray(apiRoot + "/api/biz/subscription/list", key);
            if (subs != null) {
                for (int i = 0; i < subs.length(); i++) {
                    JSONObject s = subs.optJSONObject(i);
                    if (s != null && "VALID".equalsIgnoreCase(s.optString("status", ""))) {
                        return s.optString("productName", "");
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    public static String baseOf(String site) {
        return "bigmodel".equals(site) ? BIGMODEL_BASE : ZAI_BASE;
    }

    /**
     * 用 key 打一次 /models，判断该端点在这条网络链路上是否真的可用。
     * 背景：api.z.ai 在国内部分网络会被直接切断（TLS 握手阶段 EOF），
     * 端口能连但拿不到响应，表现为「供应商配好了却一直调不通」。
     */
    public static boolean probeBase(String base, String key) {
        java.net.HttpURLConnection conn = null;
        try {
            conn = NetworkPolicy.openHttp(
                    base.replaceAll("/+$", "") + "/models");
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(6000);
            conn.setRequestProperty("Authorization", "Bearer " + key);
            return conn.getResponseCode() == 200;
        } catch (Throwable t) {
            return false;
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * 选一个真正可达的端点：优先用户登录的站点，不通就换另一个。
     * 两个都不通返回 null（调用方自行回退到 baseOf）。
     */
    public static String pickReachableBase(String site, String key) {
        String primary = baseOf(site);
        String alt = ZAI_BASE.equals(primary) ? BIGMODEL_BASE : ZAI_BASE;
        if (probeBase(primary, key)) return primary;
        if (probeBase(alt, key)) return alt;
        return null;
    }
}
