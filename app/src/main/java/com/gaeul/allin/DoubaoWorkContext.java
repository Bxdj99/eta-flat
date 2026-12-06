package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** In-memory idle sessions. A cache hit transfers ownership to exactly one turn. */
final class DoubaoWorkContext {
    static final long TTL_MS = 2L * 60 * 60 * 1000;
    static final int MAX_ENTRIES_PER_ACCOUNT = 32;
    private static final int MAX_ACCOUNTS = 64;
    static final int CLEANUP_QUEUE_LIMIT = 32;
    // A saturated queue drops best-effort deletes and never blocks the request thread.
    private static final ThreadPoolExecutor CLEANUP = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(CLEANUP_QUEUE_LIMIT), task -> {
                Thread thread = new Thread(task, "doubao-cleanup");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.DiscardPolicy());

    static { CLEANUP.allowCoreThreadTimeOut(true); }

    static void enqueueCleanup(Runnable task) { CLEANUP.execute(task); }

    static final class Reuse {
        final String conversationId;
        final int messageIndex;
        final int deltaStartIndex;

        Reuse(String conversationId, int messageIndex, int deltaStartIndex) {
            this.conversationId = conversationId;
            this.messageIndex = messageIndex;
            this.deltaStartIndex = deltaStartIndex;
        }
    }

    private static final class Entry {
        final String id;
        final int nextIndex;
        final long updatedAt;
        final Consumer<String> delete;

        Entry(String id, int nextIndex, long updatedAt, Consumer<String> delete) {
            this.id = id;
            this.nextIndex = nextIndex;
            this.updatedAt = updatedAt;
            this.delete = delete;
        }
    }

    private static final class Bucket {
        final LinkedHashMap<String, Entry> idle = new LinkedHashMap<>();
    }

    final class Turn {
        final Reuse reuse;
        private final String accountKey;
        private final Bucket bucket;
        private final String scope;
        private final DoubaoWorkProtocol.Prepared prepared;
        private final Consumer<String> delete;
        private boolean finished;

        private Turn(Reuse reuse, String accountKey, Bucket bucket, String scope,
                     DoubaoWorkProtocol.Prepared prepared, Consumer<String> delete) {
            this.reuse = reuse;
            this.accountKey = accountKey;
            this.bucket = bucket;
            this.scope = scope;
            this.prepared = prepared;
            this.delete = delete;
        }

        /** Called from the stream close hook, and again from finally if no stream took ownership. */
        void finish(String acknowledgedId, boolean completed, JSONObject assistant) {
            synchronized (DoubaoWorkContext.this) {
                if (finished) return;
                finished = true;
                String id = reuse == null ? acknowledgedId : reuse.conversationId;
                if (!validId(id)) return;
                if (bucket == null || accounts.get(accountKey) != bucket || !completed || assistant == null
                        || !id.equals(acknowledgedId)
                        || (assistant.optString("content").isEmpty() && assistant.optJSONArray("tool_calls") == null)) {
                    deleteLater(id, delete);
                    return;
                }
                long now = clock.getAsLong();
                pruneExpired(now);
                String key = historyKey(scope, prepared.conversation, prepared.conversation.size(), assistant);
                Entry previous = bucket.idle.put(key, new Entry(id, (reuse == null ? 0 : reuse.messageIndex) + 2, now, delete));
                if (previous != null && !id.equals(previous.id)) deleteLater(previous.id, previous.delete);
                if (bucket.idle.size() > maxEntriesPerAccount) evictFirst(bucket.idle);
            }
        }
    }

    private final LinkedHashMap<String, Bucket> accounts = new LinkedHashMap<>(16, 0.75f, true);
    private final int maxEntriesPerAccount;
    private final long ttlMs;
    private final LongSupplier clock;

    DoubaoWorkContext() {
        this(MAX_ENTRIES_PER_ACCOUNT, TTL_MS, () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime()));
    }

    DoubaoWorkContext(int maxEntriesPerAccount, long ttlMs, LongSupplier clock) {
        this.maxEntriesPerAccount = maxEntriesPerAccount;
        this.ttlMs = ttlMs;
        this.clock = clock;
    }

    static String sha256Hex32(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(32);
            for (int i = 0; i < 16; i++) {
                int value = digest[i] & 0xff;
                hex.append(Character.forDigit(value >>> 4, 16)).append(Character.forDigit(value & 15, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean validId(String id) { return id != null && id.matches("[1-9][0-9]{0,39}"); }

    private static void deleteLater(String id, Consumer<String> delete) {
        enqueueCleanup(() -> delete.accept(id));
    }

    private static void evictFirst(LinkedHashMap<String, Entry> entries) {
        Iterator<Entry> iterator = entries.values().iterator();
        Entry entry = iterator.next();
        iterator.remove();
        deleteLater(entry.id, entry.delete);
    }

    private void pruneExpired(long now) {
        for (Bucket bucket : accounts.values()) {
            Iterator<Entry> entries = bucket.idle.values().iterator();
            while (entries.hasNext()) {
                Entry entry = entries.next();
                if (now - entry.updatedAt >= ttlMs) {
                    entries.remove();
                    deleteLater(entry.id, entry.delete);
                }
            }
        }
    }

    private static String historyKey(String scope, List<JSONObject> messages, int end, JSONObject assistant) {
        JSONArray history = new JSONArray();
        for (int i = 0; i < end; i++) history.put(messages.get(i));
        if (assistant != null) history.put(assistant);
        return sha256Hex32(new JSONArray().put(scope).put(history).toString());
    }

    /** clientScope must identify an authenticated client and an explicit conversation within that client. */
    synchronized Turn begin(String accountKey, String credentialScope, String clientScope,
                            DoubaoWorkProtocol.Prepared prepared, DoubaoWorkModels.Selected selected,
                            Consumer<String> delete) {
        pruneExpired(clock.getAsLong());
        if (clientScope == null || clientScope.isEmpty() || credentialScope == null || credentialScope.isEmpty()
                || prepared.promptTruncated || prepared.hasImageHistory) {
            return new Turn(null, accountKey, null, "", prepared, delete);
        }
        String scope = sha256Hex32(new JSONArray().put(credentialScope).put(clientScope)
                .put(selected.entry.key).put(selected.entry.modeId).put(selected.entry.agentMode)
                .put(selected.level).put(prepared.instructionsDigest).put(prepared.toolsDigest)
                .put(prepared.toolChoice).put(prepared.parallel).put(prepared.responseFormat).toString());
        Bucket bucket = accounts.get(accountKey);
        if (bucket == null) {
            if (accounts.size() >= MAX_ACCOUNTS) {
                Iterator<Bucket> iterator = accounts.values().iterator();
                Bucket oldest = iterator.next();
                iterator.remove();
                while (!oldest.idle.isEmpty()) evictFirst(oldest.idle);
            }
            bucket = new Bucket();
            accounts.put(accountKey, bucket);
        }
        List<JSONObject> history = prepared.conversation;
        int start = history.size();
        while (start > 0 && "tool".equals(history.get(start - 1).optString("role"))) start--;
        if (start == history.size() && start > 0 && "user".equals(history.get(start - 1).optString("role"))) start--;
        Reuse reuse = null;
        if (start > 0 && start < history.size() && "assistant".equals(history.get(start - 1).optString("role"))
                && DoubaoWorkProtocol.buildDelta(prepared, start).length() <= DoubaoWorkProtocol.SAFE_CHARS) {
            Entry entry = bucket.idle.remove(historyKey(scope, history, start, null));
            if (entry != null) reuse = new Reuse(entry.id, entry.nextIndex, start);
        }
        return new Turn(reuse, accountKey, bucket, scope, prepared, delete);
    }

    synchronized void clearAccount(String accountKey) {
        Bucket bucket = accounts.remove(accountKey);
        if (bucket != null) while (!bucket.idle.isEmpty()) evictFirst(bucket.idle);
    }

    synchronized void clearAll() {
        while (!accounts.isEmpty()) clearAccount(accounts.keySet().iterator().next());
    }
}
