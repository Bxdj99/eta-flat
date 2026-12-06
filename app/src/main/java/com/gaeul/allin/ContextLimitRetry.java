package com.gaeul.allin;

import com.gaeul.allin.json.JSONObject;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 解析上游返回的「上下文窗口 + 输出上限超限」拒绝信息，计算窗口剩余可用输出 token 数
 * （对齐 magpie {@code maxoutput.go#replyLeft}），在满足安全阈值时单次下调输出上限并重放。
 */
final class ContextLimitRetry {
    /** 剩余可用输出空间低于该值时不再重试，直接把原始溢出错误还给客户端触发压缩。 */
    static final int MIN_REPLY_LEFT = 8192;

    private static final Pattern WINDOW_AND_PROMPT = Pattern.compile(
            "(?i)maximum context length is (\\d+) tokens\\.\\s*(?:however,\\s*)?you requested \\d+ tokens\\s*\\(\\s*(\\d+)\\s+in\\s+the\\s+messages");
    private static final Pattern WINDOW_AND_MIN_INPUT = Pattern.compile(
            "(?i)maximum context length is (\\d+) tokens\\.\\s*(?:however,\\s*)?you requested \\d+ output tokens and your prompt contains at least (\\d+) input tokens");
    private static final Pattern OPENROUTER_WINDOW = Pattern.compile(
            "(?i)maximum context length is (\\d+) tokens\\.\\s*(?:however,\\s*)?you requested (?:about\\s+)?\\d+ tokens\\s*\\(([^()]+?),\\s*\\d+\\s+in\\s+the\\s+output\\s*\\)");
    private static final Pattern OPENROUTER_PART = Pattern.compile(
            "(?i)(\\d+)\\s+of\\s+[a-z0-9_-]+\\s+input");
    private static final Pattern ANTHROPIC_INPUT_PLUS_MAX = Pattern.compile(
            "(?i)input length and [`'\"]?max_tokens[`'\"]? exceed context limit:\\s*(\\d+)\\s*\\+\\s*\\d+\\s*>\\s*(\\d+)");

    private ContextLimitRetry() { }

    /** 从错误响应体或纯文本中解析剩余可用输出 token；未命中或提示词已占满窗口返回 0。 */
    static int replyLeft(String rawBody) {
        if (rawBody == null || rawBody.isEmpty()) return 0;
        String text = extractErrorText(rawBody).replaceAll("\\s+", " ").trim();
        if (text.isEmpty()) return 0;

        Matcher m = WINDOW_AND_PROMPT.matcher(text);
        if (m.find()) {
            return diffPositive(parseSafeInt(m.group(1)), parseSafeInt(m.group(2)));
        }
        m = WINDOW_AND_MIN_INPUT.matcher(text);
        if (m.find()) {
            return diffPositive(parseSafeInt(m.group(1)), parseSafeInt(m.group(2)));
        }
        m = OPENROUTER_WINDOW.matcher(text);
        if (m.find()) {
            int window = parseSafeInt(m.group(1));
            int prompt = 0;
            for (String component : m.group(2).split(",", -1)) {
                Matcher part = OPENROUTER_PART.matcher(component.trim());
                if (!part.matches()) return 0;
                int v = parseSafeInt(part.group(1));
                if (v < 0) return 0;
                prompt = saturatingAdd(prompt, v);
            }
            return diffPositive(window, prompt);
        }
        m = ANTHROPIC_INPUT_PLUS_MAX.matcher(text);
        if (m.find()) {
            return diffPositive(parseSafeInt(m.group(2)), parseSafeInt(m.group(1)));
        }
        return 0;
    }

    /** 对 OpenAI Chat 请求下调输出上限；不符合条件或未收紧时返回 null。 */
    static JSONObject capChatPayload(JSONObject payload, String errBody, ContextGuard.Config guardCfg) {
        if (payload == null) return null;
        int targetCap = effectiveTargetCap(replyLeft(errBody), guardCfg);
        if (targetCap <= 0) return null;
        int curTok = positiveInt(payload.opt("max_tokens"));
        int curComp = positiveInt(payload.opt("max_completion_tokens"));
        int curMax = curTok > 0 && curComp > 0 ? Math.min(curTok, curComp) : Math.max(curTok, curComp);
        if (curMax > 0 && targetCap >= curMax) return null;
        try {
            JSONObject next = new JSONObject(payload.toString());
            if (curComp > 0) next.put("max_completion_tokens", targetCap);
            if (curTok > 0) next.put("max_tokens", targetCap);
            if (curComp <= 0 && curTok <= 0) next.put("max_tokens", targetCap);
            clampThinkingBudgetIfNeeded(next, targetCap);
            if (guardCfg != null && guardCfg.enabled) {
                ContextGuard.Result checked = ContextGuard.fit(next, guardCfg);
                if (checked.error != null || checked.budgetExceeded) return null;
            }
            return next;
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 对 Responses 请求下调 max_output_tokens；不符合条件或未收紧时返回 null。 */
    static JSONObject capResponsesPayload(JSONObject request, String errBody, ContextGuard.Config guardCfg) {
        if (request == null) return null;
        int targetCap = effectiveTargetCap(replyLeft(errBody), guardCfg);
        if (targetCap <= 0) return null;
        int curMax = positiveInt(request.opt("max_output_tokens"));
        if (curMax > 0 && targetCap >= curMax) return null;
        try {
            JSONObject next = new JSONObject(request.toString());
            next.put("max_output_tokens", targetCap);
            if (guardCfg != null && guardCfg.enabled && guardCfg.maxBodyBytes > 0) {
                ContextGuard.Result checked = ContextGuard.fit(next, guardCfg);
                if (checked.error != null || checked.budgetExceeded) return null;
            }
            return next;
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 对 Anthropic Messages 请求下调 max_tokens（并同步收紧/移除越界的 thinking.budget_tokens）。 */
    static JSONObject capAnthropicPayload(JSONObject anth, String errBody, ContextGuard.Config guardCfg) {
        if (anth == null) return null;
        int targetCap = effectiveTargetCap(replyLeft(errBody), guardCfg);
        if (targetCap <= 0) return null;
        int curMax = positiveInt(anth.opt("max_tokens"));
        if (curMax > 0 && targetCap >= curMax) return null;
        try {
            JSONObject next = new JSONObject(anth.toString());
            next.put("max_tokens", targetCap);
            clampThinkingBudgetIfNeeded(next, targetCap);
            AnthropicReasoningPolicy.validateOutputCompatibility(next);
            return next;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static int effectiveTargetCap(int left, ContextGuard.Config guardCfg) {
        if (left < MIN_REPLY_LEFT) return 0;
        if (guardCfg != null && guardCfg.enabled && guardCfg.maxOutputTokens > 0) {
            return Math.min(left, guardCfg.maxOutputTokens);
        }
        return left;
    }

    private static void clampThinkingBudgetIfNeeded(JSONObject payload, int targetCap) {
        Object rawThinking = payload.opt("thinking");
        if (!(rawThinking instanceof JSONObject)) return;
        JSONObject thinking = (JSONObject) rawThinking;
        if (!"enabled".equals(thinking.optString("type", ""))) return;
        Object rawBudget = thinking.opt("budget_tokens");
        if (!(rawBudget instanceof Number)) return;
        double budget = ((Number) rawBudget).doubleValue();
        if (!Double.isFinite(budget) || budget < targetCap) return;
        if (targetCap > 1024) {
            thinking.put("budget_tokens", targetCap - 1);
        } else {
            payload.remove("thinking");
        }
    }

    static String extractErrorText(String rawBody) {
        if (rawBody == null) return "";
        String trimmed = rawBody.trim();
        if (trimmed.startsWith("<") || trimmed.startsWith("[")) return "";
        if (trimmed.startsWith("{")) {
            try {
                JSONObject json = new JSONObject(trimmed);
                Object error = json.opt("error");
                if (error instanceof String) return (String) error;
                JSONObject err = json.optJSONObject("error");
                if (err != null && err.opt("message") instanceof String) {
                    return err.optString("message", "");
                }
                if (json.opt("message") instanceof String) {
                    return json.optString("message", "");
                }
                if (json.opt("msg") instanceof String) {
                    return json.optString("msg", "");
                }
            } catch (Exception ignored) {
                // A malformed error envelope is insufficient evidence for a replay.
            }
            return "";
        }
        return trimmed;
    }

    private static int diffPositive(int window, int prompt) {
        if (window <= 0 || prompt < 0 || window <= prompt) return 0;
        return window - prompt;
    }

    private static int parseSafeInt(String digits) {
        if (digits == null || digits.isEmpty()) return -1;
        try {
            long val = Long.parseLong(digits);
            if (val <= 0 || val > Integer.MAX_VALUE) return val == 0 ? 0 : -1;
            return (int) val;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static int saturatingAdd(int a, int b) {
        long sum = (long) a + (long) b;
        return sum > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) sum;
    }

    private static int positiveInt(Object val) {
        if (!(val instanceof Number)) return 0;
        double d = ((Number) val).doubleValue();
        return Double.isFinite(d) && d > 0 && d <= Integer.MAX_VALUE ? (int) d : 0;
    }
}
