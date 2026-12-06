package com.gaeul.allin;

import com.gaeul.allin.json.JSONObject;
import java.io.EOFException;
import java.io.IOException;
import java.net.ProtocolException;
import java.net.SocketException;
import java.util.Locale;

/** Fixed diagnostic vocabulary. Exception messages and request data do not enter this snapshot. */
final class WorkBuddyFailure {
    enum Phase {
        REQUEST_PREPARATION, ACCOUNT_REFRESH, OPEN_CONNECTION, OUTBOUND_ADMISSION,
        OPEN_REQUEST_STREAM, WRITE_REQUEST_BODY, AWAIT_RESPONSE_HEADERS,
        OPEN_RESPONSE_BODY, READ_RESPONSE_BODY, DOWNSTREAM_DELIVERY
    }

    enum Cause {
        DNS, TLS, TIMEOUT, REFUSED, NETWORK, SOCKET, EOF, IO, PROTOCOL,
        HTTP_REJECTION, NO_HTTP_STATUS, LOCAL_REJECTION, CANCELLED, DELIVERY_UNCONFIRMED, UNKNOWN
    }

    final Phase phase;
    final Cause cause;

    private WorkBuddyFailure(Phase phase, Cause cause) {
        this.phase = phase;
        this.cause = cause;
    }

    static void record(UsageLedger.Row row, Phase phase, Cause cause) {
        if (row != null && ("workbuddy".equals(row.prov) || "workbuddy-ai".equals(row.prov)) && row.workBuddyFailure == null)
            row.workBuddyFailure = new WorkBuddyFailure(phase, cause);
    }

    static Cause classify(Throwable failure) {
        switch (FailureLayers.transport(failure)) {
            case DNS: return Cause.DNS;
            case TLS: return Cause.TLS;
            case TIMEOUT: return Cause.TIMEOUT;
            case REFUSED: return Cause.REFUSED;
            case NETWORK: return Cause.NETWORK;
            default: break;
        }
        boolean io = false;
        for (int depth = 0; failure != null && depth < 8; depth++, failure = failure.getCause()) {
            if (failure instanceof EOFException) return Cause.EOF;
            if (failure instanceof ProtocolException) return Cause.PROTOCOL;
            if (failure instanceof SocketException) return Cause.SOCKET;
            io |= failure instanceof IOException;
        }
        return io ? Cause.IO : Cause.UNKNOWN;
    }

    String phaseName() { return phase.name().toLowerCase(Locale.ROOT); }
    String causeName() { return cause.name().toLowerCase(Locale.ROOT); }

    JSONObject json() {
        return new JSONObject().put("phase", phaseName()).put("cause", causeName());
    }

    static WorkBuddyFailure parse(JSONObject value) {
        if (value == null) return null;
        try {
            return new WorkBuddyFailure(Phase.valueOf(value.optString("phase").toUpperCase(Locale.ROOT)),
                    Cause.valueOf(value.optString("cause").toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    static final int SAID_MAX_CODE_POINTS = 300;
    private static final int REQUEST_ID_MAX_LEN = 128;

    /** 只保留已知的标量诊断字段，交由网关脱敏。 */
    static void stripUnsafeExtErrorPayloads(JSONObject envelope) {
        if (envelope == null) return;
        retainExtErrorDetails(envelope);
        retainExtErrorDetails(envelope.optJSONObject("data"));
        JSONObject error = envelope.optJSONObject("error");
        if (error != null) {
            retainExtErrorDetails(error);
            retainExtErrorDetails(error.optJSONObject("data"));
        }
    }

    private static void retainExtErrorDetails(JSONObject envelope) {
        if (envelope == null || !envelope.has("extError")) return;
        JSONObject ext = envelope.optJSONObject("extError");
        envelope.remove("extError");
        if (ext == null) return;
        JSONObject details = new JSONObject();
        for (String key : new String[]{"message", "param", "code"}) {
            Object value = ext.opt(key);
            if (value instanceof String || ("code".equals(key) && value instanceof Number)) {
                details.put(key, value);
            }
        }
        if (details.length() > 0) envelope.put("extError", details);
    }

    /**
     * 对齐 opencode-workbuddy-auth 0.2.47 {@code saidOf()}（#1697）：
     * 从 WorkBuddy 错误信封 {@code {code, msg, requestId, extError}} 提取真实原因
     * （{@code extError.message} / {@code param} / {@code code}，限 300 字符），返回拼装后的
     * {@code msg}；若 {@code extError} 无增量信息则返回 null。
     */
    static String saidOf(JSONObject envelope) {
        if (envelope == null || envelope.has("error")) return null;
        Object rawMsg = envelope.opt("msg");
        if (!(rawMsg instanceof String)) return null;
        String msg = ((String) rawMsg).trim();
        if (msg.isEmpty()) return null;
        JSONObject ext = envelope.optJSONObject("extError");
        if (ext == null) return null;

        Object rawSaid = ext.opt("message");
        String said = rawSaid instanceof String ? clip((String) rawSaid, SAID_MAX_CODE_POINTS) : "";
        String more = (!said.isEmpty() && !msg.toLowerCase(Locale.ROOT).contains(said.toLowerCase(Locale.ROOT))) ? said : "";

        java.util.List<String> named = new java.util.ArrayList<String>(2);
        Object rawParam = ext.opt("param");
        if (rawParam instanceof String && !((String) rawParam).trim().isEmpty()) {
            named.add("param " + clip((String) rawParam, SAID_MAX_CODE_POINTS));
        }
        if (more.isEmpty() && named.isEmpty()) return null;

        Object rawExtCode = ext.opt("code");
        String extCode = (rawExtCode instanceof String || rawExtCode instanceof Number)
                ? clip(String.valueOf(rawExtCode), SAID_MAX_CODE_POINTS) : "";
        Object topCode = envelope.opt("code");
        String topCodeStr = (topCode == null || topCode == JSONObject.NULL) ? "" : String.valueOf(topCode);
        if (!extCode.isEmpty() && !extCode.equals(topCodeStr)) {
            named.add("model provider's code " + extCode);
        }

        StringBuilder out = new StringBuilder(msg);
        if (!more.isEmpty()) out.append(": ").append(more);
        if (!named.isEmpty()) {
            out.append(" (");
            for (int i = 0; i < named.size(); i++) {
                if (i > 0) out.append(", ");
                out.append(named.get(i));
            }
            out.append(')');
        }
        return out.toString();
    }

    /** 对齐 opencode-workbuddy-auth 0.2.47 {@code requestIdOf()}：提取可引用排障的请求 ID。 */
    static String requestIdOf(JSONObject envelope) {
        if (envelope == null) return "";
        JSONObject err = envelope.optJSONObject("error");
        JSONObject errData = err == null ? null : err.optJSONObject("data");
        JSONObject topData = envelope.optJSONObject("data");
        Object[] candidates = new Object[]{
                envelope.opt("requestId"),
                envelope.opt("request_id"),
                err == null ? null : err.opt("requestId"),
                err == null ? null : err.opt("request_id"),
                errData == null ? null : errData.opt("requestId"),
                topData == null ? null : topData.opt("requestId")
        };
        for (Object c : candidates) {
            if (!(c instanceof String)) continue;
            String id = ((String) c).trim();
            if (id.isEmpty() || id.length() > REQUEST_ID_MAX_LEN) continue;
            boolean safe = true;
            for (int i = 0; i < id.length(); i++) {
                char ch = id.charAt(i);
                if (ch < 32 || ch == 127) { safe = false; break; }
            }
            if (safe) return id;
        }
        return "";
    }

    /** 对已脱敏的 WorkBuddy 错误 JSON 补齐 extError 详情到 msg，并统一保留 request_id。 */
    static JSONObject enrichErrorEnvelope(JSONObject safeEnvelope) {
        if (safeEnvelope == null) return null;
        stripUnsafeExtErrorPayloads(safeEnvelope);
        String enriched = saidOf(safeEnvelope);
        if (enriched != null) safeEnvelope.put("msg", enriched);
        String requestId = requestIdOf(safeEnvelope);
        if (!requestId.isEmpty()) {
            JSONObject err = safeEnvelope.optJSONObject("error");
            if (err != null) {
                if (!err.has("request_id") || err.optString("request_id", "").trim().isEmpty()) {
                    err.put("request_id", requestId);
                }
            } else if (!safeEnvelope.has("request_id") || safeEnvelope.optString("request_id", "").trim().isEmpty()) {
                safeEnvelope.put("request_id", requestId);
            }
        }
        return safeEnvelope;
    }

    private static String clip(String raw, int maxCodePoints) {
        if (raw == null) return "";
        String normalized = raw.trim().replaceAll("\\s+", " ");
        if (normalized.isEmpty()) return "";
        int count = normalized.codePointCount(0, normalized.length());
        if (count <= maxCodePoints) return normalized;
        int endIndex = normalized.offsetByCodePoints(0, maxCodePoints);
        return normalized.substring(0, endIndex) + "\u2026";
    }
}
