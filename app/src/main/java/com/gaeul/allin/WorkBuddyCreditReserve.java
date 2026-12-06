package com.gaeul.allin;

import com.gaeul.allin.json.JSONObject;

/**
 * WorkBuddy 积分保底策略。
 *
 * 背景：WorkBuddy 国内版账号积分被消耗到 0 时会向用户手机发一条提示短信。
 * 频繁用完积分的用户会被反复打扰。这里在选号阶段就跳过「余额已低于保底线」
 * 的账号，让每个号始终留一点积分，从而不触发该短信。
 *
 * 设计取舍：
 * - 只读账号对象上已缓存的 allowance 字段，不发网络请求，选号路径零额外延迟。
 * - 余额未知（从未查过 / 字段缺失）时**不拦截**，避免把没查过余额的号误判为不可用。
 * - 默认预留 10 分，可在面板中调整；设为 0 即关闭保底。
 */
final class WorkBuddyCreditReserve {

    /** 面板/配置键：每个 WorkBuddy 账号保留的最低积分。 */
    static final String KEY_RESERVE = "workbuddyCreditReserve";

    /** 默认保底积分，与用户确认过的取值一致。 */
    static final double DEFAULT_RESERVE = 10d;

    /**
     * 单次请求可能消耗的预估上限（积分）。
     *
     * 来自真实网关日志统计：单次消耗普通在 0.3~31.5 分，极端出现过约 100 分。
     * 取 35 分作为常规预留；这样余额必须 ≥ 保底 + 35 才放行，
     * 避免「检查时还够、跑完一次就归零」的竞态。
     */
    static final double REQUEST_HEADROOM = 35d;

    /** 保底上限，防止误填过大导致全部账号不可用。 */
    static final double MAX_RESERVE = 5000d;

    private WorkBuddyCreditReserve() {}

    /** 仅 WorkBuddy 国内版参与保底；国际版不发该短信，不需要限制。 */
    static boolean applies(String providerId) {
        return "workbuddy".equals(providerId);
    }

    /** 读取配置的保底值；缺失或非法时回落到默认值。 */
    static double reserveOf(JSONObject provider) {
        if (provider == null) return DEFAULT_RESERVE;
        Object raw = provider.opt(KEY_RESERVE);
        Double value = toDouble(raw);
        if (value == null || !Double.isFinite(value)) return DEFAULT_RESERVE;
        if (value < 0d) return 0d;
        return Math.min(value, MAX_RESERVE);
    }

    /**
     * 账号是否因保底被挡住。
     *
     * 判定门槛为「保底值 + 单次请求预估上限」，而不只是保底值本身：
     * 否则余额刚好高于保底时，一次大请求就能把它烧到 0，来不及在下一次拦截。
     *
     * 返回 true 表示余额已知且扣除本次可能消耗后会低于保底线，应当跳过该账号。
     */
    static boolean blocks(JSONObject account, double reserve) {
        if (account == null || reserve <= 0d) return false;
        Double remaining = remainingOf(account);
        if (remaining == null) return false; // 未知不拦
        return remaining - REQUEST_HEADROOM < reserve;
    }

    /**
     * 从账号对象提取当前可用积分。
     *
     * 兼容网关写入 allowance 的几种形态：顶层 remaining / creditsRemaining，
     * 以及 windows 数组中各窗口的剩余量。
     */
    static Double remainingOf(JSONObject account) {
        if (account == null) return null;
        JSONObject allowance = account.optJSONObject("allowance");
        if (allowance == null) {
            Double direct = toDouble(account.opt("creditsRemaining"));
            return direct != null && direct >= 0d ? direct : null;
        }
        Double top = toDouble(allowance.opt("remaining"));
        if (top != null && top >= 0d) return top;
        com.gaeul.allin.json.JSONArray windows = allowance.optJSONArray("windows");
        Double least = null;
        for (int i = 0; windows != null && i < windows.length(); i++) {
            JSONObject w = windows.optJSONObject(i);
            if (w == null || w.optBoolean("aside", false)) continue;
            Double r = toDouble(w.opt("remaining"));
            if (r == null || r < 0d) continue;
            least = least == null ? r : Math.min(least, r);
        }
        return least;
    }

    private static Double toDouble(Object raw) {
        if (raw instanceof Number) {
            double v = ((Number) raw).doubleValue();
            return Double.isFinite(v) ? v : null;
        }
        if (raw instanceof String) {
            try {
                double v = Double.parseDouble(((String) raw).trim());
                return Double.isFinite(v) ? v : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    /** 面板展示用的状态摘要。 */
    static JSONObject status(JSONObject provider, int total, int blocked, double reserve) {
        JSONObject out = new JSONObject();
        try {
            out.put("enabled", reserve > 0d);
            out.put("reserve", reserve);
            out.put("headroom", REQUEST_HEADROOM);
            out.put("threshold", reserve + REQUEST_HEADROOM);
            out.put("accounts", total);
            out.put("blocked", blocked);
        } catch (Throwable ignored) {}
        return out;
    }
}
