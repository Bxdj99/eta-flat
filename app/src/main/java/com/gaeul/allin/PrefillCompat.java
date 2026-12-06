package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.util.regex.Pattern;

/**
 * 尾轮助手预填充（assistant prefill）兼容性退让（对齐 magpie {@code prefill.go}）：
 * 当来自 Chat / Responses 等非 Anthropic 直传客户端的请求以纯助手消息结尾，且上游明确拒绝
 * assistant prefill / model-turn ending 时，自动补一条最小 user 轮次并允许单次重放；
 * 原生 Anthropic {@code /v1/messages} 客户端发起的预填充保留原样错误，不替客户端猜测补全。
 */
final class PrefillCompat {
    static final String CONTINUE_TEXT = "Continue.";
    static final String COMPACT_TEXT = "Write the summary of the conversation above that the system prompt asks for.";

    private static final Pattern PREFILL_REFUSAL = Pattern.compile(
            "(?i)does not support (?:assistant message )?prefill|requests ending with a model turn are not supported");
    private static final Pattern COMPACTING_HINT = Pattern.compile(
            "(?i)\\b(compact|compacting|summariz|summary of the conversation)\\b");

    private PrefillCompat() { }

    static boolean isPrefillRefusal(int status, String errBody) {
        return (status == 400 || status == 422)
                && errBody != null
                && !errBody.isEmpty()
                && PREFILL_REFUSAL.matcher(ContextLimitRetry.extractErrorText(errBody)).find();
    }

    /** Chat / translated Anthropic 格式下以非 tool_calls 的 assistant 结尾时补一轮 user。 */
    static JSONObject appendContinueIfMessagesRefused(JSONObject payload, int status, String errBody,
                                                      boolean nativeAnthropicClient) {
        if (nativeAnthropicClient || payload == null || !isPrefillRefusal(status, errBody)) return null;
        JSONArray messages = payload.optJSONArray("messages");
        if (messages == null || messages.length() == 0) return null;
        JSONObject last = messages.optJSONObject(messages.length() - 1);
        if (last == null || !"assistant".equals(last.optString("role", ""))) return null;
        if (!isTextPrefill(last)) return null;

        try {
            JSONObject next = new JSONObject(payload.toString());
            JSONArray outMsgs = next.optJSONArray("messages");
            String text = isCompactingPrompt(next) ? COMPACT_TEXT : CONTINUE_TEXT;
            outMsgs.put(new JSONObject().put("role", "user").put("content", text));
            return next;
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Responses 格式（input 数组以非 function_call 的 assistant 消息结尾）补一轮 user。 */
    static JSONObject appendContinueIfResponsesRefused(JSONObject request, int status, String errBody,
                                                       boolean nativeAnthropicClient) {
        if (nativeAnthropicClient || request == null || !isPrefillRefusal(status, errBody)) return null;
        Object rawInput = request.opt("input");
        if (!(rawInput instanceof JSONArray)) return null;
        JSONArray input = (JSONArray) rawInput;
        if (input.length() == 0) return null;
        JSONObject last = input.optJSONObject(input.length() - 1);
        if (last == null) return null;
        String type = last.optString("type", "");
        if (!type.isEmpty() && !"message".equals(type)) return null;
        if (!"assistant".equals(last.optString("role", "")) || !isTextPrefill(last)) return null;

        try {
            JSONObject next = new JSONObject(request.toString());
            JSONArray outInput = next.optJSONArray("input");
            String text = isCompactingResponses(next) ? COMPACT_TEXT : CONTINUE_TEXT;
            outInput.put(new JSONObject()
                    .put("type", "message")
                    .put("role", "user")
                    .put("content", new JSONArray().put(new JSONObject().put("type", "input_text").put("text", text))));
            return next;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean isTextPrefill(JSONObject message) {
        Object calls = message.opt("tool_calls");
        if (calls != null && calls != JSONObject.NULL
                && (!(calls instanceof JSONArray) || ((JSONArray) calls).length() > 0)) return false;
        if (message.has("function_call") && !message.isNull("function_call")) return false;
        Object content = message.opt("content");
        if (content instanceof String) return !((String) content).trim().isEmpty();
        if (!(content instanceof JSONArray)) return false;
        JSONArray blocks = (JSONArray) content;
        if (blocks.length() == 0) return false;
        for (int i = 0; i < blocks.length(); i++) {
            JSONObject block = blocks.optJSONObject(i);
            if (block == null || !(block.opt("text") instanceof String)) return false;
            String type = block.optString("type");
            if (!"text".equals(type) && !"output_text".equals(type) && !"input_text".equals(type)) return false;
        }
        return true;
    }

    private static boolean isCompactingPrompt(JSONObject payload) {
        Object sys = payload.opt("system");
        if (sys != null && COMPACTING_HINT.matcher(String.valueOf(sys)).find()) return true;
        JSONArray messages = payload.optJSONArray("messages");
        for (int i = 0; messages != null && i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m != null && "system".equals(m.optString("role", ""))
                    && COMPACTING_HINT.matcher(String.valueOf(m.opt("content"))).find()) {
                return true;
            }
        }
        return false;
    }

    private static boolean isCompactingResponses(JSONObject request) {
        Object inst = request.opt("instructions");
        if (inst != null && COMPACTING_HINT.matcher(String.valueOf(inst)).find()) return true;
        JSONArray input = request.optJSONArray("input");
        for (int i = 0; input != null && i < input.length(); i++) {
            JSONObject item = input.optJSONObject(i);
            if (item == null) continue;
            String role = item.optString("role", "");
            if (("system".equals(role) || "developer".equals(role))
                    && COMPACTING_HINT.matcher(String.valueOf(item.opt("content"))).find()) {
                return true;
            }
        }
        return false;
    }
}
