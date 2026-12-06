package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 流式响应死循环熔断器（对齐 magpie internal/gateway/loop_guard.go）。
 *
 * <p>识别模型在思考或正文输出阶段陷入短句/短行反复打转或无断句长复读，
 * 在手机端即时熔断切断上游 SSE 连接，防止无谓烧额度、长时持锁发热与电量消耗；
 * 同时通过纯数字/代码符号过滤、周期行校验和词数下限防止代码/表格/十六进制正常输出误杀。
 */
final class StreamLoopGuard {
    static final int LOOP_WINDOW = 256;
    static final int LOOP_DISTINCT = 24;
    static final int UNIT_MOST = 4096;
    static final int RUN_ON_UNITS = 2;
    static final int RUN_ON_DISTINCT = 8;

    static final class Trip {
        final boolean reasoning;
        final List<String> units;
        final int window;
        final boolean runOn;
        final int cycle;

        Trip(boolean reasoning, List<String> units, int window, boolean runOn, int cycle) {
            this.reasoning = reasoning;
            this.units = units == null ? Collections.<String>emptyList() : Collections.unmodifiableList(units);
            this.window = window;
            this.runOn = runOn;
            this.cycle = cycle;
        }

        /** 用于响应与账本的无隐私泄露摘要文案。 */
        String diagnosticMessage() {
            String channel = reasoning ? "thinking" : "content";
            if (runOn) {
                return "Upstream stream aborted due to run-on repetition loop (" + channel + ", chars=" + window + ")";
            }
            if (cycle > 0) {
                return "Upstream stream aborted due to repeating block loop (" + channel + ", cycle=" + cycle + ", window=" + window + ")";
            }
            return "Upstream stream aborted due to repetition loop (" + channel + ", window=" + window + ", unique=" + units.size() + ")";
        }
    }

    private final UnitRun think = new UnitRun();
    private final UnitRun text = new UnitRun();
    private final Map<String, StreamLoopGuard> candidates = new HashMap<>();

    private Trip feedCandidate(String protocol, int index, String reasoning, String content) {
        if ((reasoning == null || reasoning.isEmpty()) && (content == null || content.isEmpty())) return null;
        if (index == 0) return feed(reasoning, content);
        String key = protocol + index;
        StreamLoopGuard candidate = candidates.get(key);
        if (candidate == null) {
            if (candidates.size() >= 15) return null;
            candidate = new StreamLoopGuard();
            candidates.put(key, candidate);
        }
        return candidate.feed(reasoning, content);
    }

    Trip feed(String thinkingDelta, String textDelta) {
        if (thinkingDelta != null && !thinkingDelta.isEmpty()) {
            Trip t = think.add(thinkingDelta);
            if (t != null) {
                return new Trip(true, t.units, t.window, t.runOn, t.cycle);
            }
        }
        if (textDelta != null && !textDelta.isEmpty()) {
            Trip t = text.add(textDelta);
            if (t != null) {
                return new Trip(false, t.units, t.window, t.runOn, t.cycle);
            }
        }
        return null;
    }

    /** 统一解析 Chat / Anthropic / Responses / Gemini SSE 事件 JSON。 */
    Trip feedSseJson(JSONObject event) {
        if (event == null) return null;
        String type = stringField(event, "type");
        if ("content_block_delta".equals(type)) {
            JSONObject delta = event.optJSONObject("delta");
            if (delta == null) return null;
            String dType = stringField(delta, "type");
            if ("text_delta".equals(dType)) return feed(null, stringField(delta, "text"));
            if ("thinking_delta".equals(dType)) return feed(stringField(delta, "thinking"), null);
            return null;
        }
        if ("response.output_text.delta".equals(type)) {
            return feedCandidate("responses-text", event.optInt("output_index", 0), null, stringField(event, "delta"));
        }
        if ("response.reasoning_text.delta".equals(type) || "response.reasoning_summary_text.delta".equals(type)) {
            return feedCandidate("responses-thinking", event.optInt("output_index", 0), stringField(event, "delta"), null);
        }
        JSONArray choices = event.optJSONArray("choices");
        for (int i = 0; choices != null && i < choices.length(); i++) {
            JSONObject c = choices.optJSONObject(i);
            JSONObject delta = c == null ? null : c.optJSONObject("delta");
            if (delta == null) continue;
            String r = firstNonEmpty(
                    stringField(delta, "reasoning_content"),
                    stringField(delta, "reasoning"),
                    stringField(delta, "reasoning_text"));
            Trip trip = feedCandidate("chat", c.optInt("index", i), r, stringField(delta, "content"));
            if (trip != null) return trip;
        }
        JSONArray candidates = event.optJSONArray("candidates");
        for (int i = 0; candidates != null && i < candidates.length(); i++) {
            JSONObject c = candidates.optJSONObject(i);
            JSONObject content = c == null ? null : c.optJSONObject("content");
            JSONArray parts = content == null ? null : content.optJSONArray("parts");
            for (int j = 0; parts != null && j < parts.length(); j++) {
                JSONObject part = parts.optJSONObject(j);
                if (part == null) continue;
                String partText = stringField(part, "text");
                if (partText.isEmpty()) continue;
                boolean thought = part.optBoolean("thought", false);
                Trip trip = feedCandidate("gemini", c.optInt("index", i),
                        thought ? partText : null, thought ? null : partText);
                if (trip != null) return trip;
            }
        }
        return null;
    }

    private static String stringField(JSONObject obj, String key) {
        if (obj == null) return "";
        Object val = obj.opt(key);
        return val instanceof String ? (String) val : "";
    }

    private static String firstNonEmpty(String a, String b, String c) {
        if (a != null && !a.isEmpty()) return a;
        if (b != null && !b.isEmpty()) return b;
        return c == null ? "" : c;
    }

    private static final class UnitCount {
        int n;
        final String text;
        final int at;

        UnitCount(String text, int at) {
            this.text = text;
            this.at = at;
        }
    }

    private static final class UnitCycle {
        final long[] ring = new long[LOOP_WINDOW];
        final boolean[] words = new boolean[LOOP_WINDOW];
        int n;

        void add(String raw, boolean word) {
            String s = trimWhitespace(raw);
            if (s.isEmpty()) return;
            int slot = n % LOOP_WINDOW;
            ring[slot] = fnv1a64(s);
            words[slot] = word;
            n++;
        }

        int[] period() {
            for (int p = 1; p <= LOOP_WINDOW / 4; p++) {
                int window = Math.max(LOOP_WINDOW / 2, 4 * p);
                if (n < window) continue;
                int matched = 0;
                while (matched < window - p) {
                    int idxA = (n - 1 - matched) % LOOP_WINDOW;
                    int idxB = (n - 1 - matched - p) % LOOP_WINDOW;
                    if (ring[idxA] != ring[idxB]) break;
                    matched++;
                }
                if (matched == window - p) {
                    int wordUnits = 0;
                    for (int j = 0; j < window; j++) {
                        if (words[(n - 1 - j) % LOOP_WINDOW]) wordUnits++;
                    }
                    if (wordUnits >= window / 2) {
                        return new int[]{p, window};
                    }
                }
            }
            return null;
        }
    }

    private static final class UnitRun {
        final StringBuilder cur = new StringBuilder();
        boolean stop;
        boolean lettered;
        final long[] ring = new long[LOOP_WINDOW];
        int n;
        Map<Long, UnitCount> counts;
        final UnitCycle cycle = new UnitCycle();
        int runOn;

        Trip add(String s) {
            for (int i = 0; i < s.length(); ) {
                int cp = s.codePointAt(i);
                i += Character.charCount(cp);
                if (cp == '\n') {
                    Trip t = end();
                    if (t != null) return t;
                    continue;
                }
                if (stop && Character.isWhitespace(cp)) {
                    Trip t = end();
                    if (t != null) return t;
                    continue;
                }
                cur.appendCodePoint(cp);
                if (cp == '.' || cp == '!' || cp == '?') {
                    stop = lettered;
                } else if (cp == '。' || cp == '！' || cp == '？') {
                    Trip t = end();
                    if (t != null) return t;
                    continue;
                } else {
                    stop = false;
                    lettered = lettered || Character.isLetter(cp);
                }
                if (cur.length() >= UNIT_MOST) {
                    List<String> words = runOnWords(cur.toString());
                    if (words != null) {
                        runOn++;
                        if (runOn >= RUN_ON_UNITS) {
                            return new Trip(false, words, runOn * UNIT_MOST, true, 0);
                        }
                    } else {
                        runOn = 0;
                    }
                    Trip t = end();
                    if (t != null) return t;
                }
            }
            return null;
        }

        private Trip end() {
            String raw = cur.toString();
            if (cur.length() < UNIT_MOST) {
                if (raw.length() < UNIT_MOST / 8 || runOnWords(raw) == null) {
                    runOn = 0;
                }
            }
            cur.setLength(0);
            stop = false;
            lettered = false;
            String key = unitKey(raw);
            boolean ok = key != null;
            cycle.add(raw, ok);
            if (!ok) return null;

            long sum = fnv1a64(key);
            if (counts == null) counts = new HashMap<Long, UnitCount>();
            int slot = n % LOOP_WINDOW;
            if (n >= LOOP_WINDOW) {
                long old = ring[slot];
                UnitCount prev = counts.get(old);
                if (prev != null) {
                    prev.n--;
                    if (prev.n == 0) counts.remove(old);
                }
            }
            ring[slot] = sum;
            UnitCount uc = counts.get(sum);
            if (uc == null) {
                String preview = trimWhitespace(raw);
                if (preview.codePointCount(0, preview.length()) > 40) {
                    int endIdx = preview.offsetByCodePoints(0, 40);
                    preview = preview.substring(0, endIdx) + "…";
                }
                uc = new UnitCount(preview, n);
                counts.put(sum, uc);
            }
            uc.n++;
            n++;
            if (counts.size() > LOOP_DISTINCT) {
                int[] periodWin = cycle.period();
                if (periodWin != null) {
                    return new Trip(false, Collections.<String>emptyList(), periodWin[1], false, periodWin[0]);
                }
                return null;
            }
            if (n < LOOP_WINDOW) return null;

            List<UnitCount> all = new ArrayList<UnitCount>(counts.values());
            Collections.sort(all, new Comparator<UnitCount>() {
                @Override
                public int compare(UnitCount a, UnitCount b) {
                    if (a.n != b.n) return b.n - a.n;
                    return a.at - b.at;
                }
            });
            List<String> units = new ArrayList<String>(all.size());
            for (int i = 0; i < all.size(); i++) units.add(all.get(i).text);
            return new Trip(false, units, LOOP_WINDOW, false, 0);
        }
    }

    static List<String> runOnWords(String s) {
        if (!hasWord(s)) return null;
        int len = s.length();
        for (int p = 1; 4 * p <= len; p++) {
            if (s.charAt(p) != s.charAt(0)) continue;
            int i = p;
            while (i < len && s.charAt(i) == s.charAt(i - p)) i++;
            if (i == len) {
                int start = 0;
                while (start < p && Character.isLowSurrogate(s.charAt(start))) start++;
                if (start >= p) start = 0;
                if (p > 64) {
                    int sliceEnd = Math.min(len, start + p);
                    while (sliceEnd > start && Character.isHighSurrogate(s.charAt(sliceEnd - 1))) sliceEnd--;
                    String round = trimWhitespace(s.substring(start, sliceEnd));
                    if (round.codePointCount(0, round.length()) > 40) {
                        round = round.substring(0, round.offsetByCodePoints(0, 40)) + "…";
                    }
                    return Collections.singletonList(round);
                }
                int end = Math.min(len, start + 3 * p);
                while (end < len && Character.isLowSurrogate(s.charAt(end))) end++;
                return Collections.singletonList(trimWhitespace(s.substring(start, end)));
            }
        }
        final Map<String, Integer> counts = new HashMap<String, Integer>();
        List<String> order = new ArrayList<String>();
        int words = 0;
        String lower = s.toLowerCase(Locale.ROOT);
        int tokenStart = -1;
        for (int i = 0; i <= lower.length(); ) {
            boolean isTokenChar = i < lower.length();
            int cp = 0;
            if (isTokenChar) {
                cp = lower.codePointAt(i);
                isTokenChar = Character.isLetterOrDigit(cp) || cp == '_';
            }
            if (isTokenChar) {
                if (tokenStart < 0) tokenStart = i;
                i += Character.charCount(cp);
                continue;
            }
            if (tokenStart >= 0) {
                String w = lower.substring(tokenStart, i);
                tokenStart = -1;
                words++;
                Integer curCount = counts.get(w);
                if (curCount == null) {
                    counts.put(w, 1);
                    order.add(w);
                    if (counts.size() > RUN_ON_DISTINCT) return null;
                } else {
                    counts.put(w, curCount.intValue() + 1);
                }
            }
            if (i >= lower.length()) break;
            i += Character.charCount(cp);
        }
        if (words * 32 < len) return null;
        Collections.sort(order, new Comparator<String>() {
            @Override
            public int compare(String a, String b) {
                return counts.get(b) - counts.get(a);
            }
        });
        return order;
    }

    static String unitKey(String raw) {
        String s = trimWhitespace(raw);
        s = trimTrailingPunctuationAndSpace(s);
        if (!hasWord(s)) return null;
        return s.toLowerCase(Locale.ROOT);
    }

    static boolean hasWord(String s) {
        if (s == null || s.isEmpty() || isSingleCharFill(s)) return false;
        boolean letters = false;
        boolean digits = false;
        for (int i = 0; i <= s.length(); ) {
            if (i < s.length()) {
                int cp = s.codePointAt(i);
                if (Character.isLetterOrDigit(cp) || cp == '_') {
                    letters = letters || Character.isLetter(cp);
                    digits = digits || Character.isDigit(cp);
                    i += Character.charCount(cp);
                    continue;
                }
                i += Character.charCount(cp);
            } else {
                i++;
            }
            if (letters && !digits) return true;
            letters = false;
            digits = false;
        }
        return false;
    }

    private static boolean isSingleCharFill(String s) {
        if (s.length() < 16) return false;
        int first = -1;
        int nonSpace = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp)) continue;
            nonSpace++;
            if (first < 0) first = cp;
            else if (cp != first) return false;
        }
        return nonSpace >= 16;
    }

    private static String trimWhitespace(String s) {
        if (s == null || s.isEmpty()) return "";
        int start = 0;
        int end = s.length();
        while (start < end) {
            int cp = s.codePointAt(start);
            if (!Character.isWhitespace(cp)) break;
            start += Character.charCount(cp);
        }
        while (end > start) {
            int cp = s.codePointBefore(end);
            if (!Character.isWhitespace(cp)) break;
            end -= Character.charCount(cp);
        }
        return s.substring(start, end);
    }

    private static String trimTrailingPunctuationAndSpace(String s) {
        int end = s.length();
        while (end > 0) {
            int cp = s.codePointBefore(end);
            if (Character.isWhitespace(cp) || ".!?。！？,，;；:：…".indexOf(cp) >= 0) {
                end -= Character.charCount(cp);
            } else {
                break;
            }
        }
        return s.substring(0, end);
    }

    private static long fnv1a64(String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < bytes.length; i++) {
            h ^= (bytes[i] & 0xffL);
            h *= 0x100000001b3L;
        }
        return h;
    }
}
