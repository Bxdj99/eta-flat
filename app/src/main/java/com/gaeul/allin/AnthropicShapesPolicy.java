package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Anthropic Messages 形状兼容性收口：当部分中继/官方端点因 {@code messages[i].role == "system"}
 * 拒绝请求（返回 {@code messages.N.role} 或 {@code messages[N]} 且该下标确认为 {@code system}）时，
 * 仅将该类内联 {@code system} 消息安全折叠到顶层 {@code system} 字段并允许单次重放。
 */
final class AnthropicShapesPolicy {
    private static final Pattern INDEXED_MESSAGE_ERR = Pattern.compile("\\bmessages(?:\\.(\\d+)|\\[(\\d+)\\])(?:\\.role\\b|:)");

    private AnthropicShapesPolicy() { }

    static JSONObject collapseSystemOnRefusal(JSONObject anth, int status, String errBody) {
        if (anth == null || (status != 400 && status != 422) || errBody == null || errBody.isEmpty()) return null;
        JSONArray messages = anth.optJSONArray("messages");
        if (messages == null || messages.length() == 0) return null;

        Integer idx = refusedMessageIndex(ContextLimitRetry.extractErrorText(errBody));
        if (idx == null || idx < 0 || idx >= messages.length()) return null;
        JSONObject badMsg = messages.optJSONObject(idx);
        if (badMsg == null || !"system".equals(badMsg.optString("role", ""))) return null;

        try {
            JSONObject next = new JSONObject(anth.toString());
            JSONArray nextMessages = next.optJSONArray("messages");
            JSONArray keptMessages = new JSONArray();
            List<JSONObject> foldedBlocks = new ArrayList<JSONObject>();
            Object topSystem = next.opt("system");
            if (topSystem != null && topSystem != JSONObject.NULL
                    && !(topSystem instanceof String) && !(topSystem instanceof JSONArray)) return null;

            for (int i = 0; i < nextMessages.length(); i++) {
                JSONObject m = nextMessages.optJSONObject(i);
                if (m != null && "system".equals(m.optString("role", ""))) {
                    if (!collectSystemContent(m.opt("content"), foldedBlocks)) return null;
                    continue;
                }
                if (m == null) return null;
                keptMessages.put(m);
            }
            if (keptMessages.length() == 0) return null;

            next.put("messages", keptMessages);
            mergeTopSystem(next, foldedBlocks);
            return next;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static Integer refusedMessageIndex(String errBody) {
        Matcher m = INDEXED_MESSAGE_ERR.matcher(errBody);
        if (!m.find()) return null;
        String num = m.group(1) != null ? m.group(1) : m.group(2);
        if (num == null || num.isEmpty()) return null;
        try {
            return Integer.valueOf(num);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static boolean collectSystemContent(Object content, List<JSONObject> out) {
        if (content instanceof String) {
            String text = (String) content;
            if (!text.trim().isEmpty()) {
                out.add(new JSONObject().put("type", "text").put("text", text));
            }
            return true;
        }
        if (content instanceof JSONArray) {
            JSONArray arr = (JSONArray) content;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject b = arr.optJSONObject(i);
                if (b == null || !"text".equals(b.optString("type")) || !(b.opt("text") instanceof String)) return false;
                out.add(b);
            }
            return true;
        }
        return false;
    }

    private static void mergeTopSystem(JSONObject body, List<JSONObject> foldedBlocks) {
        if (foldedBlocks.isEmpty()) return;
        Object existing = body.opt("system");
        boolean plainOnly = !(existing instanceof JSONArray);
        if (plainOnly) {
            for (JSONObject b : foldedBlocks) {
                if (!"text".equals(b.optString("type", "")) || b.length() != 2) {
                    plainOnly = false;
                    break;
                }
            }
        }
        if (plainOnly) {
            StringBuilder sb = new StringBuilder();
            if (existing instanceof String && !((String) existing).isEmpty()) {
                sb.append((String) existing);
            }
            for (JSONObject b : foldedBlocks) {
                String t = b.optString("text", "");
                if (t.isEmpty()) continue;
                if (sb.length() > 0) sb.append("\n\n");
                sb.append(t);
            }
            if (sb.length() > 0) body.put("system", sb.toString());
            return;
        }
        JSONArray sysArr = new JSONArray();
        if (existing instanceof String) {
            String s = (String) existing;
            if (!s.isEmpty()) sysArr.put(new JSONObject().put("type", "text").put("text", s));
        } else if (existing instanceof JSONArray) {
            JSONArray cur = (JSONArray) existing;
            for (int i = 0; i < cur.length(); i++) {
                Object item = cur.opt(i);
                if (item != null && item != JSONObject.NULL) sysArr.put(item);
            }
        }
        for (JSONObject b : foldedBlocks) sysArr.put(b);
        if (sysArr.length() > 0) body.put("system", sysArr);
    }
}
