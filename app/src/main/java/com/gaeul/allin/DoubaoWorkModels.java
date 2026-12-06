package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Doubao Work (豆包工作) office-mode model catalog, multipliers, and effort mapping. */
public final class DoubaoWorkModels {
    public static final String PROVIDER_ID = "doubao-work";
    private static final int LIMIT = 256;

    private static final Pattern RATE_X = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*[xX×]");
    private static final Pattern RATE_BEI = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*倍");
    private static final Pattern DATE_SUFFIX = Pattern.compile("-(261017|261111|260813|261010|\\d{6})$");

    static final Map<Integer, String> EFFORT_NAMES;
    static final Map<String, Integer> EFFORT_LEVELS;
    static {
        Map<Integer, String> names = new LinkedHashMap<>();
        names.put(3, "low");
        names.put(4, "medium");
        names.put(5, "high");
        names.put(6, "xhigh");
        names.put(7, "max");
        names.put(8, "auto");
        EFFORT_NAMES = Collections.unmodifiableMap(names);
        Map<String, Integer> levels = new LinkedHashMap<>();
        for (Map.Entry<Integer, String> e : names.entrySet()) levels.put(e.getValue(), e.getKey());
        EFFORT_LEVELS = Collections.unmodifiableMap(levels);
    }

    private static final Map<String, String> STABLE_IDS;
    static {
        Map<String, String> m = new HashMap<>();
        m.put("person-qwen4-max", "qwen4-max");
        m.put("person-qwen-4-max", "qwen4-max");
        m.put("person-qwen3-8-max", "qwen3-8-max");
        m.put("person-qwen-3.8-max", "qwen3-8-max");
        m.put("person-qwen3-8-flash", "qwen3-8-flash");
        m.put("person-qwen-3.8-flash", "qwen3-8-flash");
        m.put("person-mimo-v2-6-pro", "mimo-v2-6-pro");
        m.put("person-mimo-v2.6-pro", "mimo-v2-6-pro");
        m.put("person-mimo-v2-6-flash", "mimo-v2-6-flash");
        m.put("person-mimo-v2.6-flash", "mimo-v2-6-flash");
        m.put("person-glm-5-4", "glm-5-4");
        m.put("person-glm-5.4", "glm-5-4");
        m.put("person-glm-5-3", "glm-5-3");
        m.put("person-glm-5.3", "glm-5-3");
        m.put("person-glm-5-3-flash", "glm-5-3-flash");
        m.put("person-glm-5.3-flash", "glm-5-3-flash");
        m.put("person-kimi-k3", "kimi-k3");
        m.put("person-kimi-k3-1-pro", "kimi-k3-1-pro");
        m.put("person-kimi-k3.1-pro", "kimi-k3-1-pro");
        m.put("person-kimi-k3-1-pro-highspeed", "kimi-k3-1-pro-highspeed");
        m.put("person-deepseek-v4-pro-ga", "deepseek-v4-pro-ga");
        m.put("person-deepseek-v4-pro", "deepseek-v4-pro");
        m.put("person-deepseek-v4-1-flash", "deepseek-v4-1-flash");
        m.put("person-deepseek-v4.1-flash", "deepseek-v4-1-flash");
        STABLE_IDS = Collections.unmodifiableMap(m);
    }

    private DoubaoWorkModels() {}

    static final class RateInfo {
        final Double rate;
        final boolean free;
        final String text;
        RateInfo(Double rate, boolean free, String text) { this.rate = rate; this.free = free; this.text = text; }
    }

    static final class Entry {
        final String id, name, key, modeId, defaultEffort, tag, rateText;
        final int itemId, agentMode, contextWindow;
        final JSONObject extraParams;
        final Map<String, Integer> levels;
        final Double rate;
        final boolean free;

        Entry(String id, String name, String key, int itemId, String modeId, int agentMode,
              JSONObject extraParams, Map<String, Integer> levels, String defaultEffort,
              int contextWindow, String tag, Double rate, boolean free, String rateText) {
            this.id = id;
            this.name = name;
            this.key = key;
            this.itemId = itemId;
            this.modeId = modeId;
            this.agentMode = agentMode;
            this.extraParams = extraParams;
            this.levels = levels;
            this.defaultEffort = defaultEffort;
            this.contextWindow = contextWindow;
            this.tag = tag;
            this.rate = rate;
            this.free = free;
            this.rateText = rateText;
        }

        JSONObject toMetaJson(long observedAt) throws Exception {
            JSONObject out = new JSONObject();
            out.put("name", name);
            out.put("displayName", name);
            out.put("key", key);
            out.put("itemId", itemId);
            out.put("modeId", modeId);
            out.put("agentMode", agentMode);
            if (extraParams != null && extraParams.length() > 0) out.put("extraParams", new JSONObject(extraParams.toString()));
            if (contextWindow > 0) out.put("contextWindow", contextWindow);
            out.put("multimodal", true);
            JSONArray efforts = new JSONArray();
            JSONObject levelMap = new JSONObject();
            for (Map.Entry<String, Integer> e : levels.entrySet()) {
                efforts.put(e.getKey());
                levelMap.put(e.getKey(), e.getValue());
            }
            if (efforts.length() > 0) {
                out.put("efforts", efforts);
                out.put("levelMap", levelMap);
            }
            if (defaultEffort != null && !defaultEffort.isEmpty()) out.put("defaultEffort", defaultEffort);
            if (tag != null && !tag.isEmpty()) out.put("tag", tag);
            if (rateText != null && !rateText.isEmpty()) out.put("rateText", rateText);
            if (rate != null && Double.isFinite(rate)) {
                out.put("doubaoRate", rate);
                out.put("multiplier", rate);
                out.put("free", rate == 0.0);
            } else if (free) {
                out.put("doubaoRate", 0.0);
                out.put("multiplier", 0.0);
                out.put("free", true);
            }
            if (observedAt > 0) out.put("catalogObservedAt", observedAt);
            return ModelBillingMetadata.normalize(PROVIDER_ID, out);
        }

        static Entry fromMeta(String id, JSONObject meta) {
            if (meta == null) return null;
            String key = meta.optString("key", "").trim();
            if (key.isEmpty()) return null;
            Map<String, Integer> levels = new LinkedHashMap<>();
            JSONObject lm = meta.optJSONObject("levelMap");
            if (lm != null) {
                Iterator<String> it = lm.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    int v = lm.optInt(k, 0);
                    if (v > 0) levels.put(k, v);
                }
            }
            if (levels.isEmpty()) {
                JSONArray effs = meta.optJSONArray("efforts");
                if (effs != null) {
                    for (int i = 0; i < effs.length(); i++) {
                        String e = effs.optString(i, "");
                        Integer v = EFFORT_LEVELS.get(e);
                        if (v != null) levels.put(e, v);
                    }
                }
            }
            String def = meta.optString("defaultEffort", "");
            if (def.isEmpty() || !levels.containsKey(def)) {
                def = levels.isEmpty() ? "" : levels.keySet().iterator().next();
            }
            JSONObject extra = meta.optJSONObject("extraParams");
            JSONObject extraCopy = extra == null ? new JSONObject() : new JSONObject(extra.toString());
            int ctx = meta.optInt("contextWindow", 256000);
            if (!extraCopy.has("total_window_size") && ctx > 0) extraCopy.put("total_window_size", String.valueOf(ctx));
            if (!extraCopy.has("memory_profile")) extraCopy.put("memory_profile", ctx >= 300000 ? "300k_230" : "256k");
            Double rate = meta.has("multiplier") && meta.opt("multiplier") instanceof Number ? ((Number) meta.opt("multiplier")).doubleValue() : null;
            return new Entry(id, meta.optString("name", id), key, meta.optInt("itemId", 10001),
                    meta.optString("modeId", "3"), meta.optInt("agentMode", 1), extraCopy, levels, def, ctx,
                    meta.optString("tag", ""), rate, meta.optBoolean("free", false), meta.optString("rateText", ""));
        }
    }

    static final class Selected {
        final Entry entry;
        final String effort;
        final int level;
        Selected(Entry entry, String effort, int level) { this.entry = entry; this.effort = effort; this.level = level; }
    }

    static String normalizeFullwidth(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= '０' && c <= '９') sb.append((char) (c - 0xfee0));
            else if (c == '．') sb.append('.');
            else if (c == 'ｘ' || c == 'Ｘ') sb.append('x');
            else sb.append(c);
        }
        return sb.toString().trim();
    }

    static RateInfo readRate(JSONArray tags) {
        if (tags == null) return new RateInfo(null, false, "");
        for (int i = 0; i < tags.length(); i++) {
            JSONObject tag = tags.optJSONObject(i);
            if (tag == null) continue;
            String text = normalizeFullwidth(tag.optString("text", ""));
            if (text.isEmpty()) continue;
            Double r = rateFromText(text);
            if (r != null) return new RateInfo(r, r == 0.0, text);
            if (text.contains("免费")) return new RateInfo(null, true, text);
        }
        return new RateInfo(null, false, "");
    }

    static Double rateFromText(String raw) {
        String text = normalizeFullwidth(raw);
        for (Pattern p : new Pattern[]{RATE_X, RATE_BEI}) {
            Matcher m = p.matcher(text);
            if (m.find()) {
                try {
                    double v = Double.parseDouble(m.group(1));
                    if (Double.isFinite(v) && v >= 0) return v;
                } catch (NumberFormatException ignored) {}
            }
        }
        return null;
    }

    static String slugify(String name, String key) {
        String k = key == null ? "" : key.trim();
        if (k.matches("\\d+")) {
            int n = Integer.parseInt(k);
            if (n == 0) return "fast";
            if (n == 3) return "expert";
            if (n == 5) return "pro";
            if (n == 9) return "auto";
            String fromName = (name == null ? "" : name).replaceAll("[^a-zA-Z0-9.]+", "-")
                    .toLowerCase(Locale.ROOT).replaceAll("^-+|-+$", "");
            return fromName.matches(".*[a-z].*") ? fromName : "mode-" + k;
        }
        String bare = DATE_SUFFIX.matcher(k).replaceFirst("");
        if (STABLE_IDS.containsKey(bare)) return STABLE_IDS.get(bare);
        if (STABLE_IDS.containsKey(k)) return STABLE_IDS.get(k);
        String fromKey = bare.replaceFirst("^person-", "");
        String base = fromKey.matches("(?i)^[a-z0-9-]+$") ? fromKey : (name == null ? k : name);
        return base.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9.]+", "-").replaceAll("^-+|-+$", "");
    }

    private static Entry toEntry(JSONObject item, String modeId, int modeAgentMode) {
        if (item == null) return null;
        JSONObject sub = item.optJSONObject("subscribe_config");
        if ((sub != null && sub.optBoolean("need_upgrade", false)) || item.optBoolean("needUpgrade", false)) return null;
        String key = item.optString("model_item_key", item.optString("key", "")).trim();
        if (key.isEmpty()) return null;
        JSONArray modesList = item.optJSONArray("conversation_mode_list");
        if (modesList == null) modesList = item.optJSONArray("modes");
        if (modesList != null && modesList.length() > 0) {
            boolean hasOffice = false;
            for (int i = 0; i < modesList.length(); i++) {
                if ("office".equals(modesList.optString(i, ""))) { hasOffice = true; break; }
            }
            if (!hasOffice) return null;
        }
        String name = item.optString("name", key);
        String id = slugify(name, key);
        if (id.isEmpty()) return null;

        Map<String, Integer> levels = new LinkedHashMap<>();
        JSONObject rcfg = item.optJSONObject("reasoning_effort_config");
        JSONArray optList = rcfg == null ? null : rcfg.optJSONArray("option_list");
        if (optList != null) {
            for (int i = 0; i < optList.length(); i++) {
                JSONObject o = optList.optJSONObject(i);
                int lvl = o == null ? 0 : o.optInt("level", 0);
                String eff = EFFORT_NAMES.get(lvl);
                if (eff != null && !levels.containsKey(eff)) levels.put(eff, lvl);
            }
        } else {
            JSONArray rawLevels = item.optJSONArray("levels");
            if (rawLevels != null) {
                for (int i = 0; i < rawLevels.length(); i++) {
                    int lvl = rawLevels.optInt(i, 0);
                    String eff = EFFORT_NAMES.get(lvl);
                    if (eff != null && !levels.containsKey(eff)) levels.put(eff, lvl);
                }
            }
        }
        int rawDef = rcfg != null ? rcfg.optInt("default_level", 0) : item.optInt("defaultLevel", 0);
        String defEff = EFFORT_NAMES.get(rawDef);
        if (defEff == null || !levels.containsKey(defEff)) {
            defEff = levels.isEmpty() ? "" : levels.keySet().iterator().next();
        }

        JSONObject extra = item.optJSONObject("model_extra_params");
        JSONObject extraCopy = extra == null ? new JSONObject() : new JSONObject(extra.toString());
        int window = parseIntSafe(extraCopy.opt("total_window_size"));
        if (window <= 0) window = parseIntSafe(item.opt("window"));
        if (!extraCopy.has("total_window_size") && window > 0) extraCopy.put("total_window_size", String.valueOf(window));
        if (!extraCopy.has("memory_profile")) extraCopy.put("memory_profile", window >= 300000 ? "300k_230" : "256k");

        JSONArray tagList = item.optJSONArray("tag_list");
        String tag = "";
        if (tagList != null && tagList.length() > 0 && tagList.optJSONObject(0) != null) {
            tag = tagList.optJSONObject(0).optString("text", "");
        } else {
            tag = item.optString("tag", "");
            if (!tag.isEmpty()) tagList = new JSONArray().put(new JSONObject().put("text", tag));
        }
        RateInfo rate = readRate(tagList);
        int itemId = item.optInt("item_id", item.optInt("itemId", 0));
        int agentMode = item.optInt("agent_mode", item.optInt("agentMode", modeAgentMode));
        return new Entry(id, name, key, itemId, modeId == null ? "3" : modeId, agentMode,
                extraCopy, levels, defEff, Math.max(0, window), tag, rate.rate, rate.free, rate.text);
    }

    private static int parseIntSafe(Object v) {
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            return Double.isFinite(d) && d > 0 && d <= Integer.MAX_VALUE ? (int) d : 0;
        }
        if (v instanceof String) {
            try { return Integer.parseInt(((String) v).trim()); } catch (NumberFormatException ignored) {}
        }
        return 0;
    }

    public static Map<String, Entry> parseModels(JSONObject payload) {
        if (payload == null) return null;
        JSONObject data = payload.optJSONObject("data");
        if (data == null) data = payload;
        JSONObject modeSelect = data.optJSONObject("modeSelectData");
        JSONObject conf = modeSelect != null ? modeSelect.optJSONObject("menuConfV2") : data.optJSONObject("menuConfV2");
        JSONObject modeList = conf == null ? null : conf.optJSONObject("mode_list");
        JSONArray modes = modeList == null ? null : modeList.optJSONArray("item_list");
        if (modes == null || modes.length() == 0) return null;

        JSONObject workMode = null;
        for (int i = 0; i < Math.min(modes.length(), LIMIT); i++) {
            JSONObject m = modes.optJSONObject(i);
            if (m != null && "office".equals(m.optString("default_conversation_mode", ""))) {
                JSONObject ml = m.optJSONObject("model_list");
                JSONArray items = ml == null ? null : ml.optJSONArray("item_list");
                if (items != null && items.length() > 0) { workMode = m; break; }
            }
        }
        if (workMode == null) return null;
        String modeId = workMode.optString("mode_id", "3");
        int modeAgent = workMode.optInt("agent_mode", 1);
        JSONArray items = workMode.getJSONObject("model_list").getJSONArray("item_list");
        Map<String, Entry> out = new LinkedHashMap<>();
        for (int i = 0; i < Math.min(items.length(), LIMIT); i++) {
            Entry e = toEntry(items.optJSONObject(i), modeId, modeAgent);
            if (e != null && !out.containsKey(e.id)) out.put(e.id, e);
        }
        return out.isEmpty() ? null : out;
    }

    public static Map<String, Entry> parseSsrModels(String html) {
        if (html == null || html.isEmpty()) return null;
        final String key = "\"modeSelectData\"";
        int at = 0;
        while (true) {
            int found = html.indexOf(key, at);
            if (found < 0) return null;
            at = found + key.length();
            int i = at;
            while (i < html.length() && Character.isWhitespace(html.charAt(i))) i++;
            if (i >= html.length() || html.charAt(i) != ':') continue;
            i++;
            while (i < html.length() && Character.isWhitespace(html.charAt(i))) i++;
            if (i >= html.length() || html.charAt(i) != '{') continue;
            int end = endOfJsonObject(html, i);
            if (end < 0) continue;
            try {
                JSONObject obj = new JSONObject(html.substring(i, end));
                Map<String, Entry> parsed = parseModels(new JSONObject().put("modeSelectData", obj));
                if (parsed != null && !parsed.isEmpty()) return parsed;
            } catch (Exception ignored) {}
        }
    }

    static int endOfJsonObject(String source, int start) {
        int depth = 0;
        boolean quoted = false, escaped = false;
        for (int i = start; i < source.length(); i++) {
            char c = source.charAt(i);
            if (escaped) { escaped = false; continue; }
            if (quoted && c == '\\') { escaped = true; continue; }
            if (c == '"') { quoted = !quoted; continue; }
            if (quoted) continue;
            if (c == '{') depth++;
            else if (c == '}' && --depth == 0) return i + 1;
        }
        return -1;
    }

    public static Map<String, Entry> fallbackModels() {
        Map<String, Entry> out = new LinkedHashMap<>();
        String[][] specs = {
            {"9", "自动", "9", "256000", "3,8,5", "8", "小额免费"},
            {"seed-lite-7b", "豆包 2.1 Lite", "10001", "256000", "3,4,5", "5", "限时优惠 0.01x"},
            {"person-deepseek-v4-1-flash-261017", "DeepSeek V4.1 Flash", "10001", "300000", "3,4,5,6,7", "5", "限时优惠 0.01x"},
            {"person-kimi-k3-1-pro-261111", "Kimi K3.1 Pro", "10001", "300000", "3,4,5,6,7", "5", "0.95x"},
            {"person-kimi-k3-1-pro-highspeed-261111", "Kimi K3.1 Pro 高速", "10001", "300000", "3,4,5,6,7", "5", "1.44x"},
            {"person-kimi-k3-261111", "Kimi K3", "10001", "300000", "3,4,5,6,7", "5", "1.48x"},
            {"person-glm-5-3-261111", "GLM 5.3", "10001", "300000", "3,5,7", "5", "0.80x"},
            {"person-glm-5-3-flash-261111", "GLM 5.3 Flash", "10001", "300000", "3,5,7", "5", "0.08x"},
            {"person-deepseek-v4-pro-ga-260813", "DeepSeek V4 Pro", "10001", "300000", "3,4,5,6,7", "5", "0.46x"},
        };
        for (String[] s : specs) {
            JSONObject item = new JSONObject();
            item.put("key", s[0]).put("name", s[1]).put("itemId", Integer.parseInt(s[2]))
                .put("agentMode", 1).put("window", Integer.parseInt(s[3]))
                .put("defaultLevel", Integer.parseInt(s[5])).put("tag", s[6]);
            JSONArray lvls = new JSONArray();
            for (String p : s[4].split(",")) lvls.put(Integer.parseInt(p));
            item.put("levels", lvls);
            Entry e = toEntry(item, "3", 1);
            if (e != null) out.put(e.id, e);
        }
        return out;
    }

    @SafeVarargs
    public static Map<String, Entry> mergeCatalogs(Map<String, Entry>... catalogs) {
        Map<String, Entry> merged = new LinkedHashMap<>();
        if (catalogs != null) {
            for (Map<String, Entry> one : catalogs) {
                if (one == null) continue;
                for (Map.Entry<String, Entry> e : one.entrySet()) {
                    if (!merged.containsKey(e.getKey())) merged.put(e.getKey(), e.getValue());
                }
            }
        }
        return merged;
    }

    public static JSONObject toCatalogPayload(Map<String, Entry> catalog, long observedAt) throws Exception {
        JSONArray models = new JSONArray();
        JSONObject modelMeta = new JSONObject();
        for (Entry e : catalog.values()) {
            models.put(e.id);
            modelMeta.put(e.id, e.toMetaJson(observedAt));
        }
        return new JSONObject().put("models", models).put("modelMeta", modelMeta);
    }

    public static Selected selectModel(Map<String, Entry> catalog, String requestedModel, String requestedEffort) throws DoubaoWorkAuth.Failure {
        if (requestedModel == null || requestedModel.trim().isEmpty()) {
            throw new DoubaoWorkAuth.Failure(400, "invalid_request", "请求缺少模型名称");
        }
        String clean = requestedModel.trim();
        Entry entry = catalog == null ? null : catalog.get(clean);
        if (entry == null && catalog != null && clean.startsWith("doubao-")) {
            entry = catalog.get(clean.substring("doubao-".length()));
        }
        if (entry == null) {
            throw new DoubaoWorkAuth.Failure(404, "unknown_model", "当前豆包工作账号没有模型 " + clean + "，请先同步模型列表");
        }
        String eff = requestedEffort == null ? "" : requestedEffort.trim().toLowerCase(Locale.ROOT);
        if (eff.isEmpty() || !entry.levels.containsKey(eff)) {
            eff = entry.defaultEffort;
        }
        int level = eff != null && entry.levels.containsKey(eff) ? entry.levels.get(eff) : 5;
        return new Selected(entry, eff == null ? "" : eff, level);
    }
}
