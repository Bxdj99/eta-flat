package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * WorkBuddy 流式思考分片合并流（对齐 opencode-workbuddy-auth 0.2.41 {@code coalesced}，#1393）。
 *
 * <p>WorkBuddy 会以 1–4 字符为粒度流式推送 {@code reasoning_content} / {@code reasoning}，
 * 并在每个 delta 携带空 {@code tool_calls: []}、{@code content: ""} 等空字段，导致下游客户端
 * 产生数千个碎片 part。本流将连续的纯思考帧缓冲合并，达到 {@value #MERGE_CHARS} 字符、
 * 超过 {@value #DEFAULT_FLUSH_MS} ms、遇到非纯思考帧或 EOF 时即时吐出，零额外线程、文本逐字不变。
 */
final class WorkBuddyReasoningCoalesceStream extends InputStream {
    static final int MERGE_CHARS = 8192;
    static final long DEFAULT_FLUSH_MS = 300L;
    private static final int MAX_EVENT_CHARS = 1024 * 1024;

    private final BufferedReader in;
    private final int mergeChars;
    private final long flushNanos;
    private final LongSupplier clock;

    private byte[] buffer = new byte[0];
    private int offset;
    private boolean eofDrained;

    private JSONObject heldEnvelope;
    private String heldField;
    private String heldRole;
    private final StringBuilder heldText = new StringBuilder();
    private long holdStartedNanos;
    private boolean emittedFirstReasoning;
    private final List<String> pending = new ArrayList<String>(4);

    WorkBuddyReasoningCoalesceStream(InputStream source) {
        this(source, MERGE_CHARS, DEFAULT_FLUSH_MS, System::nanoTime);
    }

    WorkBuddyReasoningCoalesceStream(InputStream source, int mergeChars, long flushMs, LongSupplier clock) {
        if (source == null) throw new IllegalArgumentException("upstream");
        this.in = new BoundedSseReader(new InputStreamReader(source, StandardCharsets.UTF_8));
        this.mergeChars = Math.max(1, mergeChars);
        this.flushNanos = Math.max(0L, flushMs) * 1_000_000L;
        this.clock = clock == null ? System::nanoTime : clock;
    }

    private void pump() throws IOException {
        while (offset >= buffer.length) {
            if (pending.isEmpty()) {
                if (eofDrained) return;
                step();
                if (pending.isEmpty() && eofDrained) return;
                if (pending.isEmpty()) continue;
            }
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < pending.size(); i++) {
                out.append(pending.get(i)).append("\n\n");
            }
            pending.clear();
            buffer = out.toString().getBytes(StandardCharsets.UTF_8);
            offset = 0;
        }
    }

    private void step() throws IOException {
        String event = readEvent();
        if (event == null) {
            flushHeld();
            eofDrained = true;
            return;
        }
        accept(event);
    }

    private String readEvent() throws IOException {
        StringBuilder sb = null;
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isEmpty()) return sb == null ? "" : sb.toString();
            if (sb == null) sb = new StringBuilder(line.length() + 8);
            else sb.append('\n');
            sb.append(line);
            if (sb.length() > MAX_EVENT_CHARS) throw new IOException("WorkBuddy event exceeds size limit");
        }
        return sb == null ? null : sb.toString();
    }

    private void accept(String event) {
        JSONObject frame = parseDataFrame(event);
        if (frame == null) {
            flushHeld();
            pending.add(event);
            return;
        }
        ReasoningChunk rc = asPureReasoning(frame);
        if (rc == null) {
            flushHeld();
            pending.add(event);
            return;
        }
        long now = clock.getAsLong();
        JSONObject envelope = buildEnvelope(frame);
        if (heldEnvelope != null && (!rc.field.equals(heldField)
                || (rc.role != null && !rc.role.equals(heldRole))
                || !heldEnvelope.toString().equals(envelope.toString()))) {
            flushHeld();
        }
        if (heldEnvelope == null) {
            heldEnvelope = envelope;
            heldField = rc.field;
            heldRole = rc.role;
            holdStartedNanos = now;
        }
        heldText.append(rc.text);
        if (!emittedFirstReasoning || heldText.length() >= mergeChars
                || (flushNanos > 0L && now - holdStartedNanos >= flushNanos)) {
            emittedFirstReasoning = true;
            flushHeld();
        }
    }

    private void flushHeld() {
        if (heldEnvelope == null || heldText.length() == 0) {
            heldEnvelope = null;
            heldField = null;
            heldRole = null;
            heldText.setLength(0);
            return;
        }
        JSONObject delta = new JSONObject();
        if (heldRole != null && !heldRole.isEmpty()) delta.put("role", heldRole);
        delta.put(heldField, heldText.toString());
        JSONObject choice = new JSONObject()
                .put("index", 0)
                .put("delta", delta)
                .put("finish_reason", JSONObject.NULL);
        JSONObject out = new JSONObject(heldEnvelope.toString());
        out.put("choices", new JSONArray().put(choice));
        pending.add("data: " + out.toString());
        heldEnvelope = null;
        heldField = null;
        heldRole = null;
        heldText.setLength(0);
    }

    private static JSONObject buildEnvelope(JSONObject frame) {
        JSONObject env = new JSONObject();
        Iterator<String> keys = frame.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            if ("choices".equals(k) || "usage".equals(k)) continue;
            env.put(k, frame.opt(k));
        }
        return env;
    }

    private static final class ReasoningChunk {
        final String field;
        final String text;
        final String role;

        ReasoningChunk(String field, String text, String role) {
            this.field = field;
            this.text = text;
            this.role = role;
        }
    }

    private static boolean isFilled(Object v) {
        if (v == null || v == JSONObject.NULL) return false;
        if (v instanceof String) return !((String) v).isEmpty();
        if (v instanceof JSONArray) return ((JSONArray) v).length() > 0;
        if (v instanceof JSONObject) return ((JSONObject) v).length() > 0;
        return true;
    }

    /** 仅当事件是单 choice(index=0)、无 finish/usage/error、delta 只含思考文本（与可选 role）时可合并。 */
    private static ReasoningChunk asPureReasoning(JSONObject frame) {
        if (isFilled(frame.opt("error")) || isFilled(frame.opt("usage"))) return null;
        JSONArray choices = frame.optJSONArray("choices");
        if (choices == null || choices.length() != 1) return null;
        JSONObject choice = choices.optJSONObject(0);
        if (choice == null || choice.optInt("index", 0) != 0) return null;
        if (isFilled(choice.opt("finish_reason"))) return null;
        Iterator<String> choiceKeys = choice.keys();
        while (choiceKeys.hasNext()) {
            String key = choiceKeys.next();
            if (!"index".equals(key) && !"delta".equals(key) && !"finish_reason".equals(key)) return null;
        }
        JSONObject delta = choice.optJSONObject("delta");
        if (delta == null) return null;

        String field = null;
        String text = null;
        String role = null;
        Iterator<String> keys = delta.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            Object v = delta.opt(k);
            if ("reasoning_content".equals(k) || "reasoning".equals(k)) {
                if (v instanceof String && !((String) v).isEmpty()) {
                    if (field != null) return null;
                    field = k;
                    text = (String) v;
                } else if (isFilled(v)) {
                    return null;
                }
            } else if ("role".equals(k)) {
                if (v instanceof String && !((String) v).isEmpty()) role = (String) v;
                else if (isFilled(v)) return null;
            } else if (isFilled(v)) {
                // content / tool_calls(非空) / extra_fields / refusal 等任意有效字段均停止合并并原样透传
                return null;
            }
        }
        return field == null ? null : new ReasoningChunk(field, text, role);
    }

    private static JSONObject parseDataFrame(String event) {
        if (event == null || event.isEmpty()) return null;
        int at = 0;
        String dataPayload = null;
        while (at <= event.length()) {
            int end = event.indexOf('\n', at);
            if (end < 0) end = event.length();
            String line = event.substring(at, end);
            if (line.startsWith("data:")) {
                if (dataPayload != null) return null;
                String payload = line.substring(5);
                if (payload.startsWith(" ")) payload = payload.substring(1);
                dataPayload = payload.trim();
            } else if (!line.isEmpty()) {
                // 带 event: / id: / 注释等非纯 data 帧不参与合并
                return null;
            }
            if (end >= event.length()) break;
            at = end + 1;
        }
        if (dataPayload == null || dataPayload.isEmpty() || "[DONE]".equals(dataPayload)) return null;
        try {
            return new JSONObject(dataPayload);
        } catch (Exception ignored) {
            return null;
        }
    }

    @Override
    public int read() throws IOException {
        pump();
        if (offset >= buffer.length) return -1;
        return buffer[offset++] & 255;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        if (b == null) throw new NullPointerException();
        if (off < 0 || len < 0 || off > b.length - len) throw new IndexOutOfBoundsException();
        if (len == 0) return 0;
        pump();
        if (offset >= buffer.length) return -1;
        int n = Math.min(len, buffer.length - offset);
        System.arraycopy(buffer, offset, b, off, n);
        offset += n;
        return n;
    }

    @Override
    public void close() throws IOException {
        eofDrained = true;
        in.close();
    }
}
