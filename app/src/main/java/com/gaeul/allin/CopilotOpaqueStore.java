package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * GitHub Copilot Chat API 的 {@code reasoning_opaque} 跨轮绑定缓存（按账号范围 + 规范化模型/家族 + tool_call id 隔离）。
 * 对齐 magpie {@code copilot_opaque.go}：客户端转发下一轮 tool_result 时往往会丢失 {@code reasoning_opaque}，
 * 本缓存将其按工具调用 ID 保留 14 天、上限 512 条原子落盘，并在客户端未自带该字段时自动回填。
 */
final class CopilotOpaqueStore {
    static final int MAX_ENTRIES = 512;
    static final long TTL_MS = 14L * 24L * 60L * 60L * 1000L;
    static final int MAX_SEAL_BYTES = 1024 * 1024;
    static final int MAX_TOTAL_BYTES = 6 * 1024 * 1024;
    static final int MAX_LOAD_BYTES = 8 * 1024 * 1024;
    static final int MAX_LINE_BYTES = 1024 * 1024 + 65536;

    private static final int DISK_VERSION = 2;
    private static final int MAX_SCOPE_CHARS = 512;
    private static final int MAX_CALL_ID_CHARS = 1024;
    private static final int MAX_STREAM_CHOICES = 8;
    private static final int MAX_CALLS_PER_CHOICE = 32;

    private static final class OpaqueRecord {
        String seal;
        long savedAt;
        int utf8Bytes;

        OpaqueRecord(String seal, long savedAt, int utf8Bytes) {
            this.seal = seal;
            this.savedAt = savedAt;
            this.utf8Bytes = utf8Bytes;
        }
    }

    private final File storageFile;
    private boolean loaded;
    private int totalBytes;
    private final LinkedHashMap<String, OpaqueRecord> entries = new LinkedHashMap<String, OpaqueRecord>(64, 0.75f, true);

    CopilotOpaqueStore(File storageFile) {
        this.storageFile = storageFile;
    }

    static String normalizeModelScope(String model) {
        if (model == null) return "";
        String m = model.trim().toLowerCase(Locale.ROOT);
        int slash = m.indexOf('/');
        if (slash >= 0) m = m.substring(slash + 1);
        // Gemini 4 各档位之间在同账号内可互用 reasoning_opaque
        if ("gemini-4".equals(m) || m.startsWith("gemini-4-")) return "gemini-4";
        return m;
    }

    private static String scopedKey(String accountScope, String model, String callId) {
        if (!validKeyPart(accountScope, MAX_SCOPE_CHARS) || !validKeyPart(model, MAX_SCOPE_CHARS)
                || !validKeyPart(callId, MAX_CALL_ID_CHARS)) return null;
        String modelScope = normalizeModelScope(model);
        if (modelScope.isEmpty() || !callId.equals(callId.trim())) return null;
        return new JSONArray().put(accountScope).put(modelScope).put(callId).toString();
    }

    private static boolean validKeyPart(String value, int limit) {
        return value != null && value.length() <= limit && !value.isEmpty() && value.indexOf(0) < 0;
    }

    synchronized void put(String accountScope, String model, String callId, String seal) {
        if (putInMemory(accountScope, model, callId, seal)) {
            persistLocked();
        }
    }

    synchronized boolean putInMemory(String accountScope, String model, String callId, String seal) {
        if (accountScope == null || accountScope.isEmpty() || callId == null || callId.trim().isEmpty()
                || seal == null || seal.isEmpty()) return false;
        String key = scopedKey(accountScope, model, callId);
        if (key == null || seal.length() > MAX_SEAL_BYTES) return false;
        int sealBytes = seal.getBytes(StandardCharsets.UTF_8).length;
        if (sealBytes > MAX_SEAL_BYTES) return false;
        ensureLoaded();
        long now = System.currentTimeMillis();
        pruneExpiredLocked(now);
        OpaqueRecord prev = entries.get(key);
        if (prev != null && seal.equals(prev.seal)) return false;
        int entryBytes = key.getBytes(StandardCharsets.UTF_8).length + sealBytes + 48;
        if (prev != null) {
            totalBytes = Math.max(0, totalBytes - prev.utf8Bytes);
        }
        entries.put(key, new OpaqueRecord(seal, now, entryBytes));
        totalBytes += entryBytes;
        evictToBudgetLocked();
        return true;
    }

    synchronized void flush() {
        ensureLoaded();
        pruneExpiredLocked(System.currentTimeMillis());
        evictToBudgetLocked();
        persistLocked();
    }

    synchronized String get(String accountScope, String model, String callId) {
        if (accountScope == null || accountScope.isEmpty() || callId == null || callId.trim().isEmpty()) return null;
        ensureLoaded();
        long now = System.currentTimeMillis();
        String key = scopedKey(accountScope, model, callId);
        if (key == null) return null;
        OpaqueRecord entry = entries.get(key);
        if (entry == null) return null;
        if (now - entry.savedAt > TTL_MS || entry.savedAt > now + 60_000L) {
            entries.remove(key);
            totalBytes = Math.max(0, totalBytes - entry.utf8Bytes);
            return null;
        }
        return entry.seal;
    }

    /** 从非流式 Copilot Chat 完整响应 JSON 中提取 reasoning_opaque 并绑定该 choice 的所有 tool_call id。 */
    void observeCompletion(String accountScope, String model, JSONObject response) {
        if (accountScope == null || accountScope.isEmpty() || response == null) return;
        JSONArray choices = response.optJSONArray("choices");
        if (choices == null) return;
        boolean changed = false;
        for (int i = 0; i < choices.length(); i++) {
            JSONObject choice = choices.optJSONObject(i);
            if (choice == null) continue;
            JSONObject msg = choice.optJSONObject("message");
            if (msg == null) continue;
            Object rawSeal = msg.opt("reasoning_opaque");
            if (!(rawSeal instanceof String)) continue;
            String seal = (String) rawSeal;
            if (seal.isEmpty()) continue;
            JSONArray calls = msg.optJSONArray("tool_calls");
            for (int j = 0; calls != null && j < calls.length(); j++) {
                JSONObject call = calls.optJSONObject(j);
                Object rawId = call == null ? null : call.opt("id");
                if (rawId instanceof String && !((String) rawId).trim().isEmpty()) {
                    changed |= putInMemory(accountScope, model, (String) rawId, seal);
                }
            }
        }
        if (changed) flush();
    }

    /** 为请求体中缺失 reasoning_opaque 的 assistant(tool_calls) 消息回填缓存；若无改动则返回原对象。 */
    JSONObject withOpaque(String accountScope, String model, JSONObject payload) {
        if (accountScope == null || accountScope.isEmpty() || payload == null) return payload;
        JSONArray msgs = payload.optJSONArray("messages");
        if (msgs == null || msgs.length() == 0) return payload;
        JSONObject copy = null;
        JSONArray outMsgs = null;
        for (int i = 0; i < msgs.length(); i++) {
            JSONObject m = msgs.optJSONObject(i);
            if (m == null || !"assistant".equals(m.optString("role"))) continue;
            Object existing = m.opt("reasoning_opaque");
            if (existing instanceof String && !((String) existing).isEmpty()) continue;
            JSONArray calls = m.optJSONArray("tool_calls");
            if (calls == null || calls.length() == 0) continue;
            String seal = null;
            for (int j = 0; j < calls.length(); j++) {
                JSONObject call = calls.optJSONObject(j);
                Object rawId = call == null ? null : call.opt("id");
                String candidate = rawId instanceof String ? get(accountScope, model, (String) rawId) : null;
                if (candidate == null || (seal != null && !seal.equals(candidate))) {
                    seal = null;
                    break;
                }
                seal = candidate;
            }
            if (seal == null || seal.isEmpty()) continue;
            if (copy == null) {
                copy = new JSONObject(payload.toString());
                outMsgs = copy.optJSONArray("messages");
            }
            JSONObject targetMsg = outMsgs == null ? null : outMsgs.optJSONObject(i);
            if (targetMsg != null) {
                targetMsg.put("reasoning_opaque", seal);
            }
        }
        return copy != null ? copy : payload;
    }

    /** 包装上游 SSE 字节流，在不改动任何字节的前提下提取每个 choice 的 reasoning_opaque 与 tool_calls id。 */
    InputStream tapSseStream(InputStream upstream, final String accountScope, final String model) {
        if (upstream == null || accountScope == null || accountScope.isEmpty()) return upstream;
        return new FilterInputStream(upstream) {
            private final ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(512);
            private final Map<Integer, ChoiceState> choices = new HashMap<Integer, ChoiceState>();
            private boolean overflowed = false;
            private boolean dirty = false;
            private boolean tapClosed;

            @Override
            public int read() throws IOException {
                int b = in.read();
                synchronized (this) {
                    if (!tapClosed) {
                        if (b < 0) finishObservation();
                        else feedByte(b);
                    }
                }
                return b;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                int n = in.read(b, off, len);
                synchronized (this) {
                    if (!tapClosed) {
                        if (n < 0) finishObservation();
                        else for (int i = 0; i < n; i++) feedByte(b[off + i] & 0xFF);
                    }
                }
                return n;
            }

            @Override
            public void close() throws IOException {
                try { super.close(); }
                finally {
                    synchronized (this) {
                        tapClosed = true;
                        lineBuf.reset();
                        finishObservation();
                    }
                }
            }

            private void finishObservation() {
                flushLine();
                choices.clear();
                if (dirty) {
                    dirty = false;
                    flush();
                }
            }

            private void feedByte(int b) {
                if (b == '\n') {
                    flushLine();
                    return;
                }
                if (b == '\r' || overflowed) return;
                if (lineBuf.size() >= MAX_LINE_BYTES) {
                    overflowed = true;
                    lineBuf.reset();
                    return;
                }
                lineBuf.write(b);
            }

            private void flushLine() {
                if (overflowed) {
                    overflowed = false;
                    lineBuf.reset();
                    return;
                }
                if (lineBuf.size() == 0) return;
                String line = new String(lineBuf.toByteArray(), StandardCharsets.UTF_8).trim();
                lineBuf.reset();
                if (!line.startsWith("data:")) return;
                String data = line.substring(5).trim();
                if (data.isEmpty() || "[DONE]".equals(data) || !data.startsWith("{")) return;
                try {
                    JSONObject chunk = new JSONObject(data);
                    JSONArray chs = chunk.optJSONArray("choices");
                    if (chs == null) return;
                    for (int i = 0; i < chs.length(); i++) {
                        JSONObject ch = chs.optJSONObject(i);
                        if (ch == null) continue;
                        int ci = ch.optInt("index", i);
                        JSONObject delta = ch.optJSONObject("delta");
                        if (delta == null) continue;
                        Object rawSeal = delta.opt("reasoning_opaque");
                        JSONArray calls = delta.optJSONArray("tool_calls");
                        if (!(rawSeal instanceof String) && calls == null) continue;
                        ChoiceState st = choices.get(ci);
                        if (st == null) {
                            if (choices.size() >= MAX_STREAM_CHOICES) continue;
                            st = new ChoiceState();
                            choices.put(ci, st);
                        }
                        if (rawSeal instanceof String && !((String) rawSeal).isEmpty() && !rawSeal.equals(st.seal)) {
                            String candidate = (String) rawSeal;
                            st.seal = candidate.length() <= MAX_SEAL_BYTES
                                    && candidate.getBytes(StandardCharsets.UTF_8).length <= MAX_SEAL_BYTES
                                    ? candidate : null;
                            st.pendingIds.addAll(st.callIds);
                        }
                        for (int j = 0; calls != null && j < calls.length(); j++) {
                            JSONObject call = calls.optJSONObject(j);
                            Object rawId = call == null ? null : call.opt("id");
                            if (rawId instanceof String && !((String) rawId).trim().isEmpty()) {
                                String id = (String) rawId;
                                if (validKeyPart(id, MAX_CALL_ID_CHARS) && st.callIds.size() < MAX_CALLS_PER_CHOICE) {
                                    if (st.callIds.add(id)) st.pendingIds.add(id);
                                }
                            }
                        }
                        if (st.seal != null) {
                            for (String id : st.pendingIds) {
                                if (putInMemory(accountScope, model, id, st.seal)) {
                                    dirty = true;
                                }
                            }
                            st.pendingIds.clear();
                        }
                    }
                } catch (Throwable ignored) {
                    // SSE 嗅探绝不能破坏流读取
                }
            }
        };
    }

    private static final class ChoiceState {
        String seal;
        final java.util.Set<String> callIds = new java.util.LinkedHashSet<>();
        final java.util.Set<String> pendingIds = new java.util.LinkedHashSet<>();
    }

    private void ensureLoaded() {
        if (loaded) return;
        loaded = true;
        if (storageFile == null || !storageFile.isFile()) return;
        try {
            long fileLen = storageFile.length();
            if (fileLen <= 0L || fileLen > MAX_LOAD_BYTES) return;
            ByteArrayOutputStream buf = new ByteArrayOutputStream((int) fileLen);
            try (FileInputStream in = new FileInputStream(storageFile)) {
                byte[] chunk = new byte[4096];
                int n;
                while ((n = in.read(chunk)) != -1) {
                    if (buf.size() + n > MAX_LOAD_BYTES) return;
                    buf.write(chunk, 0, n);
                }
            }
            JSONObject root = new JSONObject(new String(buf.toByteArray(), StandardCharsets.UTF_8));
            if (root.optInt("version", 0) != DISK_VERSION) return;
            JSONArray list = root.optJSONArray("entries");
            if (list == null) return;
            long now = System.currentTimeMillis();
            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item == null) continue;
                Object key = item.opt("k");
                Object seal = item.opt("v");
                if (!(key instanceof String) || !(seal instanceof String)) continue;
                String k = (String) key;
                String v = (String) seal;
                long at = item.optLong("t", 0L);
                if (k.isEmpty() || v.isEmpty() || at <= 0L) continue;
                if (now - at > TTL_MS || at > now + 60_000L) continue;
                int sealBytes = v.getBytes(StandardCharsets.UTF_8).length;
                if (sealBytes > MAX_SEAL_BYTES) continue;
                int bytes = k.getBytes(StandardCharsets.UTF_8).length + sealBytes + 48;
                OpaqueRecord prev = entries.put(k, new OpaqueRecord(v, at, bytes));
                if (prev != null) totalBytes = Math.max(0, totalBytes - prev.utf8Bytes);
                totalBytes += bytes;
            }
            evictToBudgetLocked();
        } catch (Throwable ignored) {
            // 损坏文件视为空缓存，等待下次正常覆写
        }
    }

    private void pruneExpiredLocked(long now) {
        Iterator<Map.Entry<String, OpaqueRecord>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            OpaqueRecord e = it.next().getValue();
            if (now - e.savedAt > TTL_MS || e.savedAt > now + 60_000L) {
                totalBytes = Math.max(0, totalBytes - e.utf8Bytes);
                it.remove();
            }
        }
    }

    private void evictToBudgetLocked() {
        Iterator<Map.Entry<String, OpaqueRecord>> it = entries.entrySet().iterator();
        while (it.hasNext() && (entries.size() > MAX_ENTRIES || totalBytes > MAX_TOTAL_BYTES)) {
            OpaqueRecord evicted = it.next().getValue();
            totalBytes = Math.max(0, totalBytes - evicted.utf8Bytes);
            it.remove();
        }
    }

    private void persistLocked() {
        if (storageFile == null) return;
        File parent = storageFile.getParentFile();
        if (parent == null) return;
        try {
            if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory()) return;
            java.util.List<Map.Entry<String, OpaqueRecord>> recent = new java.util.ArrayList<>(entries.entrySet());
            java.util.List<String> records = new java.util.ArrayList<>();
            int remaining = MAX_LOAD_BYTES - 64;
            for (int i = recent.size() - 1; i >= 0; i--) {
                Map.Entry<String, OpaqueRecord> e = recent.get(i);
                String record = new JSONObject().put("k", e.getKey()).put("v", e.getValue().seal)
                        .put("t", e.getValue().savedAt).toString();
                remaining -= record.getBytes(StandardCharsets.UTF_8).length + 1;
                if (remaining < 0) break;
                records.add(record);
            }
            StringBuilder disk = new StringBuilder("{\"version\":").append(DISK_VERSION).append(",\"entries\":[");
            for (int i = records.size() - 1; i >= 0; i--) {
                if (i != records.size() - 1) disk.append(',');
                disk.append(records.get(i));
            }
            AtomicConfigFile.write(storageFile, disk.append("]}").toString());
        } catch (Throwable ignored) {
            // 持久化失败不阻断正常请求转发，内存缓存仍然有效
        }
    }
}
