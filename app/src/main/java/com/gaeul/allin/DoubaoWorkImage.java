package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.zip.CRC32;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Four-step Doubao Work image upload with AWS S3 V4 signing (imagex) and TOS direct upload. */
public final class DoubaoWorkImage {
    static final String IMAGEX_SERVICE = "a9rns2rl98";
    static final String PREPARE_PATH = "/alice/resource/prepare_upload";
    private static final String REGION = "cn-north-1";
    private static final String SERVICE = "imagex";
    private static final String IMAGEX_VERSION = "2018-08-01";
    static final int MAX_IMAGE_BYTES = 20 * 1024 * 1024;

    private DoubaoWorkImage() {}

    static final class ImageInfo {
        final String format, mime;
        final int width, height;
        ImageInfo(String format, String mime, int width, int height) {
            this.format = format; this.mime = mime; this.width = width; this.height = height;
        }
    }

    static ImageInfo sniff(byte[] b) {
        if (b == null || b.length < 12) return null;
        if ((b[0] & 0xff) == 0x89 && b[1] == 0x50 && b[2] == 0x4e && b[3] == 0x47) {
            int w = b.length >= 24 ? u32be(b, 16) : 0;
            int h = b.length >= 24 ? u32be(b, 20) : 0;
            return new ImageInfo("png", "image/png", w, h);
        }
        if ((b[0] & 0xff) == 0xff && (b[1] & 0xff) == 0xd8) {
            int at = 2;
            while (at + 9 < b.length) {
                if ((b[at] & 0xff) != 0xff) { at++; continue; }
                int marker = b[at + 1] & 0xff;
                if ((marker >= 0xc0 && marker <= 0xc3) || (marker >= 0xc5 && marker <= 0xc7)
                        || (marker >= 0xc9 && marker <= 0xcb) || (marker >= 0xcd && marker <= 0xcf)) {
                    int h = u16be(b, at + 5);
                    int w = u16be(b, at + 7);
                    return new ImageInfo("jpeg", "image/jpeg", w, h);
                }
                int segLen = u16be(b, at + 2);
                if (segLen < 2) break;
                at += 2 + segLen;
            }
            return new ImageInfo("jpeg", "image/jpeg", 0, 0);
        }
        if (b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
            return new ImageInfo("webp", "image/webp", 0, 0);
        }
        if (b[0] == 'G' && b[1] == 'I' && b[2] == 'F') {
            int w = u16le(b, 6), h = u16le(b, 8);
            return new ImageInfo("gif", "image/gif", w, h);
        }
        return null;
    }

    private static int u16be(byte[] b, int off) { return ((b[off] & 0xff) << 8) | (b[off + 1] & 0xff); }
    private static int u16le(byte[] b, int off) { return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8); }
    private static int u32be(byte[] b, int off) {
        return ((b[off] & 0xff) << 24) | ((b[off + 1] & 0xff) << 16) | ((b[off + 2] & 0xff) << 8) | (b[off + 3] & 0xff);
    }

    static String crc32Hex(byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(data);
        return String.format(Locale.ROOT, "%08x", crc.getValue() & 0xffffffffL);
    }

    private static byte[] hmacSha256(byte[] key, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256Hex(byte[] data) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
        return hex(digest);
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return sb.toString();
    }

    private static String pctEncode(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8").replace("+", "%20").replace("*", "%2A").replace("%7E", "~");
    }

    static Map<String, String> signS3V4(String accessKeyId, String secretAccessKey, String sessionToken,
                                        String method, String host, String path, Map<String, String> query,
                                        byte[] body, long nowMillis) throws Exception {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        String amzDate = fmt.format(new Date(nowMillis));
        String shortDate = amzDate.substring(0, 8);
        String payloadHash = sha256Hex(body == null ? new byte[0] : body);

        TreeMap<String, String> baseHeaders = new TreeMap<>();
        baseHeaders.put("host", host);
        baseHeaders.put("x-amz-date", amzDate);
        if (sessionToken != null && !sessionToken.isEmpty()) baseHeaders.put("x-amz-security-token", sessionToken);

        StringBuilder canonicalHeaders = new StringBuilder();
        StringBuilder signedHeaders = new StringBuilder();
        for (Map.Entry<String, String> e : baseHeaders.entrySet()) {
            canonicalHeaders.append(e.getKey()).append(':').append(e.getValue()).append('\n');
            if (signedHeaders.length() > 0) signedHeaders.append(';');
            signedHeaders.append(e.getKey());
        }

        TreeMap<String, String> sortedQuery = new TreeMap<>();
        if (query != null) sortedQuery.putAll(query);
        StringBuilder canonicalQuery = new StringBuilder();
        for (Map.Entry<String, String> e : sortedQuery.entrySet()) {
            if (canonicalQuery.length() > 0) canonicalQuery.append('&');
            canonicalQuery.append(pctEncode(e.getKey())).append('=').append(pctEncode(e.getValue()));
        }

        String canonicalRequest = method.toUpperCase(Locale.ROOT) + "\n" + path + "\n" + canonicalQuery
                + "\n" + canonicalHeaders + "\n" + signedHeaders + "\n" + payloadHash;
        String scope = shortDate + "/" + REGION + "/" + SERVICE + "/aws4_request";
        String stringToSign = "AWS4-HMAC-SHA256\n" + amzDate + "\n" + scope + "\n"
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));

        byte[] kDate = hmacSha256(("AWS4" + secretAccessKey).getBytes(StandardCharsets.UTF_8), shortDate);
        byte[] kRegion = hmacSha256(kDate, REGION);
        byte[] kService = hmacSha256(kRegion, SERVICE);
        byte[] kSigning = hmacSha256(kService, "aws4_request");
        String signature = hex(hmacSha256(kSigning, stringToSign));

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("x-amz-date", amzDate);
        headers.put("x-amz-content-sha256", payloadHash);
        if (sessionToken != null && !sessionToken.isEmpty()) headers.put("x-amz-security-token", sessionToken);
        headers.put("Authorization", "AWS4-HMAC-SHA256 Credential=" + accessKeyId + "/" + scope
                + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature);
        return headers;
    }

    static byte[] readImageBytes(String url, RequestContext req) throws Exception {
        if (url == null || url.trim().isEmpty()) {
            throw new DoubaoWorkAuth.Failure(400, "unsupported_image", "图片地址为空");
        }
        String trimmed = url.trim();
        if (trimmed.startsWith("data:")) {
            int comma = trimmed.indexOf(',');
            if (comma < 0) throw new DoubaoWorkAuth.Failure(400, "unsupported_image", "data URL 格式无效");
            String meta = trimmed.substring(5, comma);
            String payload = trimmed.substring(comma + 1);
            byte[] decoded;
            try {
                if (meta.endsWith(";base64")) {
                    decoded = decodeBase64(payload);
                } else {
                    decoded = java.net.URLDecoder.decode(payload, "UTF-8").getBytes(StandardCharsets.UTF_8);
                }
            } catch (Exception e) {
                throw new DoubaoWorkAuth.Failure(400, "unsupported_image", "图片 Base64 解码失败");
            }
            if (decoded.length > MAX_IMAGE_BYTES) throw new DoubaoWorkAuth.Failure(400, "image_too_large", "图片超过 20MB 限制");
            return decoded;
        }
        if (trimmed.startsWith("https://") || trimmed.startsWith("http://")) {
            return DoubaoWorkImageSource.download(trimmed, req);
        }
        throw new DoubaoWorkAuth.Failure(400, "unsupported_image", "仅支持 data: 或 http(s): 图片地址");
    }

    private static byte[] decodeBase64(String input) {
        ByteArrayOutputStream out = new ByteArrayOutputStream((input.length() * 3) / 4);
        int buf = 0, bits = 0;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == ' ' || c == '\r' || c == '\n' || c == '\t') continue;
            if (c == '=') break;
            int v;
            if (c >= 'A' && c <= 'Z') v = c - 'A';
            else if (c >= 'a' && c <= 'z') v = c - 'a' + 26;
            else if (c >= '0' && c <= '9') v = c - '0' + 52;
            else if (c == '+' || c == '-') v = 62;
            else if (c == '/' || c == '_') v = 63;
            else throw new IllegalArgumentException("invalid base64 char");
            buf = (buf << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((buf >> bits) & 0xff);
            }
        }
        return out.toByteArray();
    }

    static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n, total = 0;
        try (InputStream s = in) {
            while ((n = s.read(buf)) >= 0) {
                total += n;
                if (total > maxBytes) throw new DoubaoWorkAuth.Failure(400, "image_too_large", "图片超过 20MB 限制");
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    private static JSONObject imagexCall(JSONObject token, String host, String action, Map<String, String> extraQuery,
                                         byte[] body, String method, DoubaoWorkAuth.ConnectionFactory factory,
                                         RequestContext req) throws Exception {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("Action", action);
        query.put("Version", IMAGEX_VERSION);
        if (extraQuery != null) query.putAll(extraQuery);

        String ak = token.optString("access_key", "");
        String sk = token.optString("secret_key", "");
        String st = token.optString("session_token", "");
        Map<String, String> headers = signS3V4(ak, sk, st, method, host, "/", query, body, System.currentTimeMillis());

        StringBuilder qs = new StringBuilder();
        for (Map.Entry<String, String> e : query.entrySet()) {
            if (qs.length() > 0) qs.append('&');
            qs.append(pctEncode(e.getKey())).append('=').append(pctEncode(e.getValue()));
        }
        HttpURLConnection conn = factory.open("https://" + host + "/?" + qs);
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod(method);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            for (Map.Entry<String, String> e : headers.entrySet()) conn.setRequestProperty(e.getKey(), e.getValue());
            conn.setRequestProperty("Connection", "close");
            if (!"GET".equals(method)) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                byte[] bytes = body == null ? new byte[0] : body;
                conn.setFixedLengthStreamingMode(bytes.length);
                if (req != null) { req.check(); req.attach(conn); }
                try (OutputStream os = conn.getOutputStream()) { os.write(bytes); }
            } else if (req != null) {
                req.check(); req.attach(conn);
            }
            int code = conn.getResponseCode();
            String text = DoubaoWorkAuth.readText(code >= 400 ? conn.getErrorStream() : conn.getInputStream(), 256 * 1024);
            JSONObject json = null;
            try { json = new JSONObject(text); } catch (Exception ignored) {}
            JSONObject meta = json == null ? null : json.optJSONObject("ResponseMetadata");
            JSONObject err = meta == null ? null : meta.optJSONObject("Error");
            if (code < 200 || code >= 300 || err != null) {
                String c = err != null ? err.optString("Code", String.valueOf(code)) : String.valueOf(code);
                throw new DoubaoWorkAuth.Failure(502, "image_upload_failed", "豆包图片" + ("ApplyImageUpload".equals(action) ? "申请" : "提交") + "失败（" + c + "）");
            }
            JSONObject result = json == null ? null : json.optJSONObject("Result");
            return result == null ? new JSONObject() : result;
        } finally {
            if (req != null) req.detach(conn);
            conn.disconnect();
        }
    }

    static String trustedUploadHost(String value, boolean storage) throws DoubaoWorkAuth.Failure {
        String host = value.toLowerCase(Locale.ROOT);
        boolean api = host.equals("imagex.bytedanceapi.com") || host.equals("imagex.volcengineapi.com");
        // The official ApplyImageUpload response rotates between region-specific TOS nodes.
        boolean tos = host.matches("tos-d-(x-)?(hl|lf|lq)[.]bytedancevod[.]com");
        if (host.length() > 253 || (!api && !(storage && tos))) {
            throw new DoubaoWorkAuth.Failure(502, "image_upload_failed", "豆包返回的图片上传主机不受信任");
        }
        return host;
    }

    public static JSONObject upload(JSONObject account, String imageUrl, DoubaoWorkAuth.ConnectionFactory factory,
                                    String baseUrlOverride, RequestContext req) throws Exception {
        byte[] bytes = readImageBytes(imageUrl, req);
        ImageInfo info = sniff(bytes);
        if (info == null) throw new DoubaoWorkAuth.Failure(400, "unsupported_image", "仅支持 png / jpeg / webp / gif 图片");
        if (bytes.length > MAX_IMAGE_BYTES) throw new DoubaoWorkAuth.Failure(400, "image_too_large", "图片超过 20MB 限制");

        // Step 1: prepare_upload
        JSONObject prepBody = new JSONObject().put("tenant_id", "5").put("scene_id", "5").put("resource_type", 2);
        JSONObject prepared = DoubaoWorkAuth.apiJson(account, PREPARE_PATH, prepBody, null, factory, baseUrlOverride, req);
        JSONObject token = prepared.optJSONObject("upload_auth_token");
        String host = prepared.optString("upload_host", "");
        String serviceId = prepared.optString("service_id", IMAGEX_SERVICE);
        if (token == null || token.optString("access_key").isEmpty() || token.optString("secret_key").isEmpty() || host.isEmpty()) {
            throw new DoubaoWorkAuth.Failure(502, "image_upload_failed", "豆包未返回图片上传凭据");
        }

        host = trustedUploadHost(host, false);

        // Step 2: ApplyImageUpload
        Map<String, String> applyQuery = new LinkedHashMap<>();
        applyQuery.put("ServiceId", serviceId);
        applyQuery.put("NeedFallback", "true");
        applyQuery.put("FileSize", String.valueOf(bytes.length));
        applyQuery.put("FileExtension", "." + ("jpeg".equals(info.format) ? "jpg" : info.format));
        JSONObject applied = imagexCall(token, host, "ApplyImageUpload", applyQuery, new byte[0], "GET", factory, req);
        JSONObject address = applied.optJSONObject("UploadAddress");
        JSONArray storeInfos = address == null ? null : address.optJSONArray("StoreInfos");
        JSONArray uploadHosts = address == null ? null : address.optJSONArray("UploadHosts");
        JSONObject store = storeInfos != null && storeInfos.length() > 0 ? storeInfos.optJSONObject(0) : null;
        String uploadHost = uploadHosts != null && uploadHosts.length() > 0 ? uploadHosts.optString(0, "") : "";
        String storeUri = store == null ? "" : store.optString("StoreUri", "");
        String storeAuth = store == null ? "" : store.optString("Auth", "");
        String sessionKey = address == null ? "" : address.optString("SessionKey", "");
        if (storeUri.isEmpty() || storeAuth.isEmpty() || uploadHost.isEmpty() || sessionKey.isEmpty()) {
            throw new DoubaoWorkAuth.Failure(502, "image_upload_failed", "豆包未返回图片上传地址");
        }

        // Step 3: Direct TOS upload
        uploadHost = trustedUploadHost(uploadHost, true);
        if (!storeUri.matches("[A-Za-z0-9_./~-]+") || storeUri.startsWith("/")
                || Arrays.asList(storeUri.split("/", -1)).contains("..")) {
            throw new DoubaoWorkAuth.Failure(502, "image_upload_failed", "豆包返回的图片对象路径不受信任");
        }
        HttpURLConnection put = factory.open("https://" + uploadHost + "/upload/v1/" + storeUri);
        try {
            put.setInstanceFollowRedirects(false);
            put.setRequestMethod("POST");
            put.setDoOutput(true);
            put.setConnectTimeout(15000);
            put.setReadTimeout(60000);
            put.setRequestProperty("Content-CRC32", crc32Hex(bytes));
            put.setRequestProperty("Content-Type", "application/octet-stream");
            put.setRequestProperty("Authorization", storeAuth);
            String uid = account.optString("uid", "").trim();
            if (!uid.isEmpty()) put.setRequestProperty("X-Storage-U", uid);
            put.setRequestProperty("Connection", "close");
            put.setFixedLengthStreamingMode(bytes.length);
            if (req != null) { req.check(); req.attach(put); }
            try (OutputStream os = put.getOutputStream()) { os.write(bytes); }
            int st = put.getResponseCode();
            DoubaoWorkAuth.readText(st >= 400 ? put.getErrorStream() : put.getInputStream(), 16 * 1024);
            if (st < 200 || st >= 300) {
                throw new DoubaoWorkAuth.Failure(502, "image_upload_failed", "图片上传至 TOS 失败（HTTP " + st + "）");
            }
        } finally {
            if (req != null) req.detach(put);
            put.disconnect();
        }

        // Step 4: CommitImageUpload
        Map<String, String> commitQuery = new LinkedHashMap<>();
        commitQuery.put("ServiceId", serviceId);
        byte[] commitBody = new JSONObject()
                .put("SessionKey", sessionKey)
                .put("SuccessOids", new JSONArray().put(storeUri))
                .toString().getBytes(StandardCharsets.UTF_8);
        JSONObject committed = imagexCall(token, host, "CommitImageUpload", commitQuery, commitBody, "POST", factory, req);
        JSONArray results = committed.optJSONArray("Results");
        JSONArray plugins = committed.optJSONArray("PluginResult");
        JSONObject firstPlugin = plugins != null && plugins.length() > 0 ? plugins.optJSONObject(0) : null;
        String imageUri = results != null && results.length() > 0 && results.optJSONObject(0) != null
                ? results.optJSONObject(0).optString("Uri", "") : "";
        if (imageUri.isEmpty() && firstPlugin != null) imageUri = firstPlugin.optString("ImageUri", "");
        if (imageUri.isEmpty()) imageUri = storeUri;

        int width = firstPlugin != null && firstPlugin.has("ImageWidth") ? firstPlugin.optInt("ImageWidth", info.width) : info.width;
        int height = firstPlugin != null && firstPlugin.has("ImageHeight") ? firstPlugin.optInt("ImageHeight", info.height) : info.height;
        String format = (firstPlugin != null && !firstPlugin.optString("ImageFormat", "").isEmpty()
                ? firstPlugin.optString("ImageFormat") : info.format).toLowerCase(Locale.ROOT);

        JSONObject imageOri = new JSONObject()
                .put("url", "")
                .put("width", width)
                .put("height", height)
                .put("format", format)
                .put("url_formats", new JSONObject());
        JSONObject imageObj = new JSONObject()
                .put("name", "image." + format)
                .put("uri", imageUri)
                .put("image_ori", imageOri);
        return new JSONObject()
                .put("type", 1)
                .put("identifier", UUID.randomUUID().toString())
                .put("image", imageObj)
                .put("parse_state", 0)
                .put("review_state", 1)
                .put("upload_status", 1)
                .put("progress", 100)
                .put("src", "");
    }
}
