package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * WorkBuddy (copilot.tencent.com) & WorkBuddy AI (www.workbuddy.ai) image generation/edit contract.
 * Supports /v2/images/generations and /v2/images/edits as plain JSON (never gzipped).
 */
final class WorkBuddyImages {
    static final String CN_PROVIDER = "workbuddy";
    static final String AI_PROVIDER = "workbuddy-ai";
    static final String CN_ORIGIN = "https://copilot.tencent.com";
    static final String AI_ORIGIN = "https://www.workbuddy.ai";
    static final String GENERATIONS_PATH = "/v2/images/generations";
    static final String EDITS_PATH = "/v2/images/edits";
    static final String DEFAULT_CN_MODEL = "hunyuan-image-alpha";
    static final String DEFAULT_AI_MODEL = "hy-image-3.5";
    static final int MAX_RESPONSE_BYTES = 24 * 1024 * 1024;
    static final int MAX_MULTIPART_IMAGE_BYTES = 8 * 1024 * 1024;

    private static final Pattern BOUNDARY = Pattern.compile("(?i)(?:^|;)\\s*boundary=(?:\"([^\"]+)\"|([^;\\s]+))");
    private static final Pattern DISPOSITION = Pattern.compile("(?i)^Content-Disposition: *form-data; *name=\"([^\"]+)\"(?:; *filename=\"([^\"]*)\")? *$");
    private static final Pattern COS_OR_VENDOR_HOST = Pattern.compile(
            "(?:[a-z0-9-]+\\.)*(?:myqcloud\\.com|tencentcos\\.cn|workbuddy\\.cn|workbuddy\\.ai)");

    private static final Map<String, String> CN_DEFAULTS = new LinkedHashMap<>();
    private static final Map<String, String> AI_DEFAULTS = new LinkedHashMap<>();
    private static final Map<String, String> MODEL_PROVIDER = new HashMap<>();
    private static final Set<String> DEAD_MODELS = Collections.unmodifiableSet(new HashSet<>(Collections.singletonList(
            "gpt-image-2.5-sunburst")));
    private static final Set<String> IMAGE_TAGS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "text-to-image", "image-to-image")));
    private static final Set<String> VIDEO_TAGS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "text-to-video", "image-to-video")));
    private static final Set<String> KNOWN_VIDEO_MODELS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "kling-video-v3", "minimax-video-h3", "seedance-2.5")));

    static {
        CN_DEFAULTS.put("hunyuan-image-alpha", "Hunyuan Image Alpha");
        CN_DEFAULTS.put("hunyuan-image-alpha-edit", "Hunyuan Image Alpha Edit");
        AI_DEFAULTS.put("hy-image-3.5", "HY-Image-3.5");

        MODEL_PROVIDER.put("hunyuan-image-alpha", CN_PROVIDER);
        MODEL_PROVIDER.put("hunyuan-image-alpha-edit", CN_PROVIDER);
        MODEL_PROVIDER.put("hy-image-3.5", AI_PROVIDER);
    }

    private static final okhttp3.OkHttpClient ASSET_CLIENT = new okhttp3.OkHttpClient.Builder()
            .proxy(java.net.Proxy.NO_PROXY)
            .dns(host -> DoubaoWorkImageSource.requirePublicAnswers(okhttp3.Dns.SYSTEM.lookup(host)))
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS).build();

    static okhttp3.Call assetCall(String url) throws IOException {
        if (!isAllowedAssetUrl(url)) throw new IOException("Invalid WorkBuddy asset destination");
        return ASSET_CLIENT.newCall(new okhttp3.Request.Builder().url(url).header("Accept", "image/*").build());
    }

    private WorkBuddyImages() {}

    static final class Failure extends IOException {
        final int status;

        Failure(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    static final class Resolution {
        final String providerId;
        final String bareModel;
        final String ref;

        Resolution(String providerId, String bareModel) {
            this.providerId = providerId;
            this.bareModel = bareModel;
            this.ref = providerId + "/" + bareModel;
        }
    }

    static boolean isProvider(String providerId) {
        return CN_PROVIDER.equals(providerId) || AI_PROVIDER.equals(providerId);
    }

    static String origin(String providerId) {
        return AI_PROVIDER.equals(providerId) ? AI_ORIGIN : CN_ORIGIN;
    }

    static boolean hasImageTag(JSONArray tags) {
        return matchesAnyTag(tags, IMAGE_TAGS);
    }

    static boolean hasVideoTag(JSONArray tags) {
        return matchesAnyTag(tags, VIDEO_TAGS);
    }

    static boolean hasMediaTag(JSONArray tags) {
        return hasImageTag(tags) || hasVideoTag(tags);
    }

    private static boolean matchesAnyTag(JSONArray tags, Set<String> targets) {
        if (tags == null) return false;
        for (int i = 0; i < tags.length(); i++) {
            String t = tags.optString(i, "").trim().toLowerCase(Locale.ROOT);
            if (targets.contains(t)) return true;
        }
        return false;
    }

    static boolean isKnownImageModel(String bareId) {
        if (bareId == null) return false;
        String norm = bareId.trim();
        return CN_DEFAULTS.containsKey(norm) || AI_DEFAULTS.containsKey(norm) || DEAD_MODELS.contains(norm);
    }

    static boolean isKnownVideoModel(String bareId) {
        if (bareId == null) return false;
        return KNOWN_VIDEO_MODELS.contains(bareId.trim().toLowerCase(Locale.ROOT));
    }

    static boolean hasImageMetadata(JSONObject provider, String bareId) {
        if (provider == null || bareId == null) return false;
        JSONObject meta = provider.optJSONObject("modelMeta");
        JSONObject row = meta == null ? null : meta.optJSONObject(bareId);
        return row != null && ("image".equals(row.optString("media_type")) || hasImageTag(row.optJSONArray("tags")));
    }

    static boolean allowedForProvider(String providerId, String bareId) {
        if (!isProvider(providerId) || bareId == null) return false;
        String id = bareId.trim();
        if (id.isEmpty() || DEAD_MODELS.contains(id) || isKnownVideoModel(id)) return false;
        String pinned = MODEL_PROVIDER.get(id);
        return pinned == null || providerId.equals(pinned);
    }

    static boolean usableAccount(JSONObject account, long now) {
        if (account == null || !account.optBoolean("enabled", true) || account.optBoolean("off", false)
                || "off".equalsIgnoreCase(account.optString("status", ""))) {
            return false;
        }
        String token = account.optString("access", account.optString("token", "")).trim();
        if (token.isEmpty()) return false;
        try {
            WorkBuddyLogin.enterpriseValue(account);
        } catch (IOException invalid) {
            return false;
        }
        if ("oauth".equals(account.optString("type"))) {
            long expires = account.optLong("expires", 0);
            if (expires > 0 && expires <= now) {
                String refresh = account.optString("refresh", "").trim();
                long refreshExpires = account.optLong("refreshExpiresAt", 0);
                if (refresh.isEmpty() || (refreshExpires > 0 && refreshExpires <= now)) return false;
            }
        }
        return true;
    }

    static List<JSONObject> pickAccounts(JSONObject provider, String bareModel, long now) {
        List<JSONObject> out = new ArrayList<>();
        if (provider == null || !provider.optBoolean("enabled", true)) return out;
        String pid = provider.optString("id", "");
        if (!allowedForProvider(pid, bareModel)) return out;
        List<JSONObject> accounts = AccountPoolPolicy.routingAccounts(provider);
        boolean scoped = accounts.stream().anyMatch(a -> a.optJSONArray("imageModels") != null);
        for (JSONObject account : accounts) {
            if (!usableAccount(account, now)) continue;
            JSONObject metadata = account.optJSONObject("modelMeta");
            JSONObject model = metadata == null ? null : metadata.optJSONObject(bareModel);
            if (model != null && model.optBoolean("disabled", false)) continue;
            JSONArray accountImages = account.optJSONArray("imageModels");
            if (scoped && !contains(accountImages, bareModel) && !isDefaultForProvider(pid, bareModel)) {
                continue;
            }
            out.add(account);
        }
        return out;
    }

    private static boolean isDefaultForProvider(String pid, String bareModel) {
        return CN_PROVIDER.equals(pid) ? CN_DEFAULTS.containsKey(bareModel)
                : AI_PROVIDER.equals(pid) && AI_DEFAULTS.containsKey(bareModel);
    }

    private static boolean contains(JSONArray arr, String target) {
        for (int i = 0; arr != null && i < arr.length(); i++) {
            if (target.equals(arr.optString(i, ""))) return true;
        }
        return false;
    }

    static List<JSONObject> catalogEntries(JSONObject config, long now, boolean enforceExposure) {
        List<JSONObject> result = new ArrayList<>();
        if (config == null) return result;
        JSONArray providers = config.optJSONArray("providers");
        if (providers == null) return result;
        for (String pid : new String[]{CN_PROVIDER, AI_PROVIDER}) {
            JSONObject provider = findProvider(providers, pid);
            if (provider == null || !provider.optBoolean("enabled", true)
                    || "placeholder".equalsIgnoreCase(provider.optString("status", "").trim())) {
                continue;
            }
            if (!catalogEligibleProvider(provider, now)) {
                continue;
            }
            if (pickAccounts(provider, pid.equals(AI_PROVIDER) ? DEFAULT_AI_MODEL : DEFAULT_CN_MODEL, now).isEmpty()
                    && !hasAnyUsableAccount(provider, now)) {
                continue;
            }
            Map<String, String> models = collectProviderImages(provider, pid);
            String providerName = provider.optString("name", AI_PROVIDER.equals(pid) ? "WorkBuddy AI" : "WorkBuddy");
            JSONObject exposed = config.optJSONObject("exposed");
            for (Map.Entry<String, String> entry : models.entrySet()) {
                String bare = entry.getKey();
                if (pickAccounts(provider, bare, now).isEmpty()) continue;
                String ref = pid + "/" + bare;
                if (enforceExposure && !MiniMaxMediaInput.modelExposed(exposed, ref)) continue;
                String display = entry.getValue();
                result.add(new JSONObject()
                        .put("id", ref)
                        .put("name", display)
                        .put("display_name", display)
                        .put("provider", pid)
                        .put("providerName", providerName)
                        .put("kind", "model")
                        .put("media_type", "image")
                        .put("modalities", new JSONObject()
                                .put("input", new JSONArray().put("text").put("image"))
                                .put("output", new JSONArray().put("image"))));
            }
        }
        return result;
    }

    private static boolean catalogEligibleProvider(JSONObject provider, long now) {
        boolean ownCatalog = GatewayAccessCatalog.hasAccountCatalog(provider.optJSONArray("accounts"))
                || provider.optJSONObject("legacyKeyCatalog") != null;
        if (provider.has("accessCatalogPool")
                && !provider.optString("accessCatalogPool").equals(GatewayAccessCatalog.poolFingerprint(provider))
                && !ownCatalog) {
            return false;
        }
        boolean hasEndpoint = !provider.optString("baseUrl", "").trim().isEmpty()
                || provider.has("imageModels");
        boolean hasModernCredential = false;
        boolean scoped = provider.optBoolean("accessAccountCatalogScoped", false) || ownCatalog;
        boolean hasScopedAccount = false;
        for (JSONObject account : AccountPoolPolicy.routingAccounts(provider)) {
            if (!usableAccount(account, now)) continue;
            if (!"legacy-key".equals(account.optString("source"))
                    && ("oauth".equals(account.optString("type"))
                            || "api".equals(account.optString("type"))
                            || !account.optString("access", "").trim().isEmpty()
                            || account.has("imageModels"))) {
                hasModernCredential = true;
            }
            if (!scoped || account.optJSONArray("models") != null || account.optJSONArray("imageModels") != null) {
                hasScopedAccount = true;
            }
        }
        return (hasEndpoint || hasModernCredential) && (!scoped || hasScopedAccount);
    }

    private static boolean hasAnyUsableAccount(JSONObject provider, long now) {
        for (JSONObject account : AccountPoolPolicy.routingAccounts(provider)) {
            if (usableAccount(account, now)) return true;
        }
        return false;
    }

    private static Map<String, String> collectProviderImages(JSONObject provider, String pid) {
        Map<String, String> out = new LinkedHashMap<>();
        Map<String, String> defaults = AI_PROVIDER.equals(pid) ? AI_DEFAULTS : CN_DEFAULTS;
        JSONObject meta = provider.optJSONObject("modelMeta");
        for (Map.Entry<String, String> d : defaults.entrySet()) {
            out.put(d.getKey(), metaDisplayName(meta, d.getKey(), d.getValue()));
        }
        collectFromArray(provider.optJSONArray("imageModels"), meta, pid, out);
        JSONArray providerModels = provider.optJSONArray("models");
        for (int i = 0; providerModels != null && i < providerModels.length(); i++) {
            String m = providerModels.optString(i, "").trim();
            if (allowedForProvider(pid, m) && (isKnownImageModel(m) || hasImageMetadata(provider, m))) {
                out.put(m, metaDisplayName(meta, m, m));
            }
        }
        for (JSONObject acc : AccountPoolPolicy.routingAccounts(provider)) {
            JSONObject accMeta = acc.optJSONObject("modelMeta");
            collectFromArray(acc.optJSONArray("imageModels"), accMeta, pid, out);
        }
        return out;
    }

    private static void collectFromArray(JSONArray arr, JSONObject meta, String pid, Map<String, String> out) {
        for (int i = 0; arr != null && i < arr.length(); i++) {
            String id = arr.optString(i, "").trim();
            if (!allowedForProvider(pid, id)) continue;
            if (!out.containsKey(id)) {
                out.put(id, metaDisplayName(meta, id, id));
            }
        }
    }

    private static String metaDisplayName(JSONObject meta, String id, String fallback) {
        if (meta == null) return fallback;
        JSONObject row = meta.optJSONObject(id);
        if (row == null) return fallback;
        String name = row.optString("display_name", row.optString("name", "")).trim();
        return name.isEmpty() ? fallback : name;
    }

    private static JSONObject findProvider(JSONArray providers, String id) {
        for (int i = 0; providers != null && i < providers.length(); i++) {
            JSONObject p = providers.optJSONObject(i);
            if (p != null && id.equals(p.optString("id"))) return p;
        }
        return null;
    }

    /** Fast non-throwing check for whether a request model targets WorkBuddy image generation. */
    static boolean matchesRequestModel(JSONObject config, String rawModel) {
        if (rawModel == null) return false;
        String trimmed = rawModel.trim();
        if (trimmed.isEmpty()) return false;
        int slash = trimmed.indexOf('/');
        if (slash >= 0) {
            String prefix = trimmed.substring(0, slash);
            return isProvider(prefix);
        }
        if (MODEL_PROVIDER.containsKey(trimmed) || DEAD_MODELS.contains(trimmed)) return true;
        if (config != null) {
            JSONArray providers = config.optJSONArray("providers");
            for (String pid : new String[]{CN_PROVIDER, AI_PROVIDER}) {
                JSONObject p = findProvider(providers, pid);
                if (p != null && collectProviderImages(p, pid).containsKey(trimmed)) return true;
            }
        }
        return false;
    }

    static Resolution resolve(JSONObject config, String rawModel) throws Failure {
        String value = rawModel == null ? "" : rawModel.trim();
        if (value.isEmpty()) throw new Failure(400, "WorkBuddy image model is required");
        int slash = value.indexOf('/');
        String pid;
        String bare;
        if (slash >= 0) {
            pid = value.substring(0, slash).trim();
            bare = value.substring(slash + 1).trim();
            if (!isProvider(pid) || bare.isEmpty()) {
                throw new Failure(400, "Unknown WorkBuddy image model: " + value);
            }
        } else {
            bare = value;
            pid = MODEL_PROVIDER.get(bare);
            if (pid == null && config != null) {
                JSONArray providers = config.optJSONArray("providers");
                for (String cand : new String[]{CN_PROVIDER, AI_PROVIDER}) {
                    JSONObject p = findProvider(providers, cand);
                    if (p != null && collectProviderImages(p, cand).containsKey(bare)) {
                        pid = cand;
                        break;
                    }
                }
            }
            if (pid == null) throw new Failure(400, "Unknown WorkBuddy image model: " + value);
        }
        if (DEAD_MODELS.contains(bare)) {
            throw new Failure(400, "Image model " + bare + " is discontinued upstream");
        }
        String pinned = MODEL_PROVIDER.get(bare);
        if (pinned != null && !pinned.equals(pid)) {
            throw new Failure(400, "Image model " + bare + " is only served by " + pinned);
        }
        if (pinned == null) {
            JSONObject provider = config == null ? null : findProvider(config.optJSONArray("providers"), pid);
            if (provider == null || !collectProviderImages(provider, pid).containsKey(bare))
                throw new Failure(400, "Unknown or unsupported WorkBuddy image model");
        }
        return new Resolution(pid, bare);
    }

    static JSONObject parseRequest(String rawBody, String contentType, boolean edit) throws Failure {
        try {
            if (!MiniMaxMediaInput.multipart(contentType)) {
                if (rawBody == null || rawBody.trim().isEmpty()) {
                    throw new Failure(400, "Empty image payload");
                }
                new BoundedStrictJson(rawBody).run();
                return new JSONObject(rawBody);
            }
            if (!edit) {
                throw new Failure(400, "Image generations requires application/json");
            }
            return parseMultipart(rawBody, contentType, false);
        } catch (Failure f) {
            throw f;
        } catch (Exception bad) {
            throw new Failure(400, "Invalid WorkBuddy image request body");
        }
    }

    /** Peeks model name from JSON or multipart form body without mutating MiniMax/Loomy payloads. */
    static String peekEditModel(String rawBody, String contentType) {
        if (rawBody == null || rawBody.isEmpty()) return "";
        if (!MiniMaxMediaInput.multipart(contentType)) {
            try {
                new BoundedStrictJson(rawBody).run();
                return new JSONObject(rawBody).optString("model", "").trim();
            } catch (Exception ignored) {
                return "";
            }
        }
        try {
            return parseMultipart(rawBody, contentType, true).optString("model", "").trim();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static JSONObject parseMultipart(String raw, String contentType, boolean modelOnly) throws Exception {
        Matcher boundary = BOUNDARY.matcher(contentType == null ? "" : contentType);
        if (!boundary.find()) throw new Failure(400, "Missing multipart boundary");
        String token = boundary.group(1) != null ? boundary.group(1) : boundary.group(2);
        if (!token.matches("[A-Za-z0-9'()+_,./:=? -]{1,70}")) throw new Failure(400, "Invalid multipart boundary");
        String marker = "--" + token;
        JSONObject fields = new JSONObject();
        JSONArray images = new JSONArray();
        int at = 0;
        for (int count = 0; count < 48; count++) {
            if (!raw.startsWith(marker, at)) throw new Failure(400, "Malformed multipart body");
            at += marker.length();
            if (raw.startsWith("--", at) && (raw.length() == at + 2
                    || (raw.length() == at + 4 && raw.startsWith("\r\n", at + 2)))) {
                if (images.length() > 0) fields.put("image", images);
                return fields;
            }
            if (!raw.startsWith("\r\n", at)) throw new Failure(400, "Malformed multipart section");
            int headersEnd = raw.indexOf("\r\n\r\n", at + 2);
            if (headersEnd < 0 || headersEnd - at > 8192) throw new Failure(400, "Invalid multipart headers");
            String name = null;
            String file = null;
            String mime = "";
            for (String header : raw.substring(at + 2, headersEnd).split("\r\n")) {
                Matcher disposition = DISPOSITION.matcher(header);
                if (disposition.matches() && name == null) {
                    name = disposition.group(1);
                    file = disposition.group(2);
                } else if (header.regionMatches(true, 0, "Content-Type:", 0, 13) && mime.isEmpty()) {
                    mime = header.substring(13).trim().toLowerCase(Locale.ROOT);
                } else {
                    throw new Failure(400, "Unsupported multipart header");
                }
            }
            if (name == null) throw new Failure(400, "Missing multipart field name");
            int from = headersEnd + 4;
            int end = raw.indexOf("\r\n" + marker, from);
            while (end >= 0 && !raw.startsWith("\r\n", end + 2 + marker.length())
                    && !raw.startsWith("--", end + 2 + marker.length())) {
                end = raw.indexOf("\r\n" + marker, end + 1);
            }
            if (end < 0) throw new Failure(400, "Unterminated multipart field");
            if (modelOnly && (file != null || !"model".equals(name))) {
                at = end + 2;
                continue;
            }
            if (file != null && end - from > MAX_MULTIPART_IMAGE_BYTES)
                throw new Failure(413, "Uploaded image exceeds 8 MiB limit");
            if (file == null && end - from > 16 * 1024)
                throw new Failure(413, "Multipart text field exceeds 16 KiB limit");
            byte[] data = raw.substring(from, end).getBytes(StandardCharsets.ISO_8859_1);
            if (file != null) {
                if (data.length == 0 || data.length > MAX_MULTIPART_IMAGE_BYTES) {
                    throw new Failure(400, "Uploaded image is empty or exceeds 8 MiB limit");
                }
                if (mime.isEmpty()) mime = "image/png";
                if (!mime.matches("image/(jpeg|png|webp|heic|heif)")) {
                    throw new Failure(400, "Unsupported image MIME type: " + mime);
                }
                String encoded = "data:" + mime + ";base64," + MediaBase64.standard(data);
                if ("image".equals(name) || "image[]".equals(name) || "images".equals(name)) {
                    if (images.length() >= 10) throw new Failure(400, "Too many images");
                    images.put(encoded);
                } else if ("mask".equals(name)) {
                    fields.put("mask", encoded);
                } else {
                    throw new Failure(400, "Unsupported file field: " + name);
                }
            } else {
                String value = BoundedResponse.utf8(data);
                if ("n".equals(name)) {
                    try {
                        fields.put("n", Integer.parseInt(value.trim()));
                    } catch (NumberFormatException badN) {
                        throw new Failure(400, "Invalid n value");
                    }
                } else if ("image".equals(name) && value.trim().startsWith("[")) {
                    fields.put("image", new JSONArray(value));
                } else if (!fields.has(name)) {
                    fields.put(name, value);
                }
            }
            at = end + 2;
        }
        throw new Failure(400, "Too many multipart sections");
    }

    static JSONObject buildUpstreamBody(JSONObject input, String bareModel, String maskedPrompt, boolean edit) throws Failure {
        if (maskedPrompt == null || maskedPrompt.trim().isEmpty()) {
            throw new Failure(400, "Image prompt is required");
        }
        JSONObject out = new JSONObject()
                .put("model", bareModel)
                .put("prompt", maskedPrompt);
        if (input.has("n") && !input.isNull("n")) {
            Object rawN = input.opt("n");
            long nVal;
            if (rawN instanceof Integer || rawN instanceof Long) {
                nVal = ((Number) rawN).longValue();
            } else if (rawN instanceof String) {
                try {
                    nVal = Long.parseLong(((String) rawN).trim());
                } catch (NumberFormatException e) {
                    throw new Failure(400, "n must be an integer");
                }
            } else {
                throw new Failure(400, "n must be an integer");
            }
            if (nVal < 1 || nVal > 1) {
                throw new Failure(400, "n>1 is not supported: upstream produces one image per request");
            }
            out.put("n", 1);
        }
        for (String field : new String[]{"size", "quality", "user"}) {
            Object v = input.opt(field);
            if (v == null || v == JSONObject.NULL) continue;
            if (!(v instanceof String)) throw new Failure(400, field + " must be a string");
            String s = ((String) v).trim();
            if (!s.isEmpty()) out.put(field, s);
        }
        if (edit) {
            JSONArray imgs = new JSONArray();
            Object rawImg = input.opt("image");
            if (rawImg instanceof String) {
                String s = ((String) rawImg).trim();
                if (!s.isEmpty()) imgs.put(s);
            } else if (rawImg instanceof JSONArray) {
                JSONArray src = (JSONArray) rawImg;
                for (int i = 0; i < src.length(); i++) {
                    String s = src.optString(i, "").trim();
                    if (!s.isEmpty()) imgs.put(s);
                }
            }
            if (imgs.length() == 0 || imgs.length() > 10) {
                throw new Failure(400, "Image edit requires one to ten images");
            }
            for (int i = 0; i < imgs.length(); i++) validateEditImage(imgs.getString(i));
            out.put("image", imgs);
            Object mask = input.opt("mask");
            if (mask != null && mask != JSONObject.NULL) {
                if (!(mask instanceof String)) throw new Failure(400, "Image mask must be a string");
                String value = ((String) mask).trim();
                if (!value.isEmpty()) {
                    validateEditImage(value);
                    out.put("mask", value);
                }
            }
        }
        return out;
    }

    /**
     * Unwraps WorkBuddy envelope {"code":0,"data":{...}} when present and validates image payload.
     * Throws Failure on explicit non-zero upstream error codes or invalid empty responses.
     */
    private static void validateEditImage(String value) throws Failure {
        if (value.startsWith("data:")) {
            int comma = value.indexOf(',');
            if (comma < 0 || comma > 64 || !value.substring(0, comma).matches("data:image/(jpeg|png|webp|heic|heif);base64")) {
                throw new Failure(400, "Invalid image data URL");
            }
            int end = value.length();
            while (end > comma + 1 && value.charAt(end - 1) == '=') end--;
            long encoded = end - comma - 1L;
            if (encoded * 3 / 4 > MAX_MULTIPART_IMAGE_BYTES) throw new Failure(413, "Image exceeds 8 MiB limit");
            if (encoded == 0 || value.length() - end > 2 || encoded % 4 == 1)
                throw new Failure(400, "Invalid image base64");
            return;
        }
        if (value.length() > 8192) throw new Failure(400, "Image URL is too long");
        try { DoubaoWorkImageSource.validateUrl(okhttp3.HttpUrl.parse(value)); }
        catch (IOException rejected) { throw new Failure(400, "Image URL must be a valid public HTTP(S) address"); }
    }

    static JSONObject unwrapResponse(String rawJson, int httpStatus) throws Failure {
        JSONObject root;
        try {
            new BoundedStrictJson(rawJson).run();
            root = new JSONObject(rawJson);
        } catch (Exception invalid) {
            throw new Failure(502, "WorkBuddy returned invalid image response JSON");
        }
        if (root.has("code") && !root.isNull("code")) {
            Object rawCode = root.opt("code");
            boolean zero = (rawCode instanceof Number && ((Number) rawCode).intValue() == 0)
                    || "0".equals(String.valueOf(rawCode).trim());
            if (!zero) {
                String msg = root.optString("msg", root.optString("message", "code=" + rawCode)).trim();
                int mappedStatus = httpStatus >= 400 && httpStatus <= 599 ? httpStatus : 502;
                throw new Failure(mappedStatus, msg.isEmpty() ? ("WorkBuddy image error code=" + rawCode) : msg);
            }
            JSONObject data = root.optJSONObject("data");
            if (data != null && (data.has("data") || data.has("created") || data.has("usage"))) {
                root = data;
            }
        }
        if (!hasImage(root)) {
            throw new Failure(502, "WorkBuddy did not return an image");
        }
        return root;
    }

    static void restoreResponseText(JSONObject response, PrivacyMasker.Session mask) throws Failure {
        JSONArray data = response.optJSONArray("data");
        if (data == null || mask.placeholderToReal.isEmpty()) return;
        int remaining = 128 * 1024;
        for (int i = 0; i < data.length(); i++) {
            JSONObject image = data.optJSONObject(i);
            if (image == null) continue;
            for (String field : new String[]{"url", "revised_prompt"}) {
                Object value = image.opt(field);
                if (!(value instanceof String)) continue;
                try {
                    String restored = PrivacyMasker.unmaskTextBounded((String) value, mask, remaining);
                    image.put(field, restored);
                    remaining -= restored.length();
                } catch (PrivacyMasker.PrivacyException limit) {
                    throw new Failure(502, "WorkBuddy image response text exceeds privacy output budget");
                }
            }
        }
    }

    static boolean hasImage(JSONObject response) {
        JSONArray images = response == null ? null : response.optJSONArray("data");
        if (images == null) return false;
        for (int i = 0; i < images.length(); i++) {
            JSONObject item = images.optJSONObject(i);
            if (item == null) continue;
            for (String field : new String[]{"url", "b64_json"}) {
                String v = item.optString(field, "").trim();
                if (!v.isEmpty()) return true;
            }
        }
        return false;
    }

    static boolean isAllowedAssetUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return false;
        try {
            URI u = new URI(rawUrl.trim());
            String scheme = u.getScheme();
            String host = u.getHost();
            if (host == null || u.getRawUserInfo() != null) return false;
            String lowerHost = host.toLowerCase(Locale.ROOT);
            return "https".equalsIgnoreCase(scheme) && u.getPort() == -1
                    && COS_OR_VENDOR_HOST.matcher(lowerHost).matches();
        } catch (Exception invalid) {
            return false;
        }
    }
}
