package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import com.gaeul.allin.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Bounded, credential-free refresh-protection summary sealed inside EncryptedConfigBackup v2.
 *
 * <p>Only carries domain-separated SHA-256 digests matching accounts present in the exported
 * configuration (never raw tokens, refresh secrets, account identifiers, or device-local HMAC keys).
 * Restore merges monotonically (union only; unknown -> spent upgrade allowed; never removes or
 * downgrades any local protection record).
 */
final class BackupProtectionState {
    static final int SCHEMA_VERSION = 1;
    static final String SCOPE = "matched_account_fences";
    static final int MAX_BYTES = 512 * 1024;
    static final int MAX_ENTRIES = 16384;
    private static final int SEGMENT_LIMIT = 4096;
    private static final int MAX_SEGMENTS = 16;
    private static final int MAX_FENCE_FILE_BYTES = 512 * 1024;
    private static final String ARCHIVE_INFIX = ".archive.";
    private static final String ORIGIN_FILE = "backup-origin.id";
    static final String MODE_SAME_DEVICE = "same_device";
    static final String MODE_CROSS_DEVICE = "cross_device";
    static final String MODE_LEGACY_UNPROTECTED = "legacy_unprotected";
    private static final Set<String> ONE_USE_REFRESH_PROVIDERS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("minimax-code", "workbuddy", "workbuddy-ai", "qoder_cn", "raccoon", "cline")));

    private BackupProtectionState() {}

    /** Read or create a random, non-sensitive local installation origin digest (never hardware/account ID). */
    static String originFingerprint(File filesDir, boolean createIfMissing) throws Exception {
        if (filesDir == null || !filesDir.isDirectory()) return null;
        File origin = new File(filesDir, ORIGIN_FILE);
        String raw;
        if (origin.isFile()) {
            byte[] b = BackupFiles.readFile(origin, 128);
            raw = new String(b, StandardCharsets.US_ASCII).trim();
            if (!raw.matches("[0-9a-f]{64}")) return null;
        } else {
            if (!createIfMissing) return null;
            byte[] rnd = new byte[32];
            new java.security.SecureRandom().nextBytes(rnd);
            StringBuilder sb = new StringBuilder(64);
            for (byte x : rnd) sb.append(String.format(Locale.US, "%02x", x & 255));
            raw = sb.toString();
            boolean durable = AtomicConfigFile.writeFence(origin, raw + "\n");
            syncFenceDirectory(filesDir, durable);
        }
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        md.update("allin-backup-origin".getBytes(StandardCharsets.UTF_8));
        md.update((byte) 0);
        md.update(raw.getBytes(StandardCharsets.US_ASCII));
        byte[] d = md.digest();
        StringBuilder hex = new StringBuilder(64);
        for (byte x : d) hex.append(String.format(Locale.US, "%02x", x & 255));
        return hex.toString();
    }

    /** Classify restore path: legacy_unprotected (v1), same_device (matching origin digest), or cross_device. */
    static String classifyRestoreMode(File filesDir, byte[] protectionBytes) {
        if (protectionBytes == null) return MODE_LEGACY_UNPROTECTED;
        try {
            JSONObject prot = validate(protectionBytes);
            String incomingOrigin = prot.optString("origin", "");
            if (!incomingOrigin.matches("[0-9a-f]{64}")) return MODE_CROSS_DEVICE;
            String localOrigin = originFingerprint(filesDir, false);
            if (localOrigin != null && java.security.MessageDigest.isEqual(
                    incomingOrigin.getBytes(StandardCharsets.US_ASCII),
                    localOrigin.getBytes(StandardCharsets.US_ASCII))) {
                return MODE_SAME_DEVICE;
            }
        } catch (Exception ignored) { }
        return MODE_CROSS_DEVICE;
    }

    /** Capture matched protection digests for all accounts in {@code configBytes}; fail closed if any local fence/journal is damaged. */
    static byte[] capture(File filesDir, byte[] configBytes) throws Exception {
        return capture(filesDir, configBytes, null, null);
    }

    static byte[] capture(File filesDir, byte[] configBytes, MiniMaxRefreshJournal journalOverride) throws Exception {
        return capture(filesDir, configBytes, null, journalOverride);
    }

    static byte[] capture(File filesDir, byte[] configBytes,
                          Map<String, String> nativeRecordsOverride,
                          MiniMaxRefreshJournal journalOverride) throws Exception {
        JSONObject root = EncryptedConfigBackup.validateConfig(configBytes);
        Map<String, String> nativeRecords = nativeRecordsOverride != null ? nativeRecordsOverride
                : (filesDir == null ? Collections.<String, String>emptyMap()
                : AccountTransferProtection.readAllFromDirectory(filesDir));
        MiniMaxRefreshJournal mmJournal = journalOverride != null ? journalOverride
                : (filesDir != null ? new MiniMaxRefreshJournal(filesDir) : null);
        // Fail closed unconditionally if MiniMax journal, any archive, or its key is damaged.
        if (mmJournal != null) mmJournal.verifyReadable();

        JSONObject fences = new JSONObject();
        JSONArray providers = root.optJSONArray("providers");
        for (int i = 0; providers != null && i < providers.length(); i++) {
            JSONObject p = providers.optJSONObject(i);
            if (p == null) continue;
            String provider = p.optString("id", "").trim();
            if (!validProvider(provider)) continue;
            JSONArray accounts = p.optJSONArray("accounts");
            if (accounts == null) continue;
            LinkedHashMap<String, String> matched = new LinkedHashMap<String, String>();
            for (int j = 0; j < accounts.length(); j++) {
                JSONObject a = accounts.optJSONObject(j);
                if (a == null) continue;
                if (a.has(AccountTransferProtection.FIELD)) {
                    AccountTransferProtection.validate(a);
                    JSONObject carried = a.optJSONObject(AccountTransferProtection.FIELD);
                    if (carried != null) {
                        for (Iterator<String> it = carried.keys(); it.hasNext(); ) {
                            String key = it.next();
                            putMonotonic(matched, key, carried.optString(key, "unknown"));
                        }
                    }
                }
                for (String field : AccountTransferProtection.MATERIAL) {
                    String value = a.optString(field, "");
                    if (value.isEmpty()) continue;
                    String digest = AccountTransferProtection.digest(provider, value);
                    if (digest == null) continue;
                    String tag = nativeRecords.get(digest);
                    if (tag != null) putMonotonic(matched, digest, normalizeTag(tag));
                    if ("minimax-code".equals(provider) && "refresh".equals(field) && mmJournal != null) {
                        String mmTag = mmJournal.protectionTag(value);
                        if (!mmTag.isEmpty()) putMonotonic(matched, digest, normalizeTag(mmTag));
                    }
                }
            }
            if (!matched.isEmpty()) {
                JSONObject map = new JSONObject();
                for (String key : new TreeSet<String>(matched.keySet())) {
                    map.put(key, matched.get(key));
                }
                fences.put(provider, map);
            }
        }
        JSONObject envelope = new JSONObject()
                .put("schemaVersion", SCHEMA_VERSION)
                .put("scope", SCOPE)
                .put("fences", fences);
        String origin = originFingerprint(filesDir, true);
        if (origin != null) envelope.put("origin", origin);
        byte[] bytes = envelope.toString().getBytes(StandardCharsets.UTF_8);
        validate(bytes);
        return bytes;
    }

    /** Strict schema + bounds validation for protection component bytes. */
    static JSONObject validate(byte[] data) throws Exception {
        if (data == null || data.length == 0 || data.length > MAX_BYTES) {
            throw new IllegalArgumentException("protection size");
        }
        String text = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(data)).toString();
        new BoundedStrictJson(text).run();
        JSONTokener tokener = new JSONTokener(text);
        Object parsed = tokener.nextValue();
        if (!(parsed instanceof JSONObject) || tokener.nextClean() != 0) {
            throw new IllegalArgumentException("protection root");
        }
        JSONObject root = (JSONObject) parsed;
        Object sv = root.opt("schemaVersion");
        if (!exactIntEquals(sv, SCHEMA_VERSION)) {
            throw new IllegalArgumentException("unsupported protection schema");
        }
        Object scopeObj = root.opt("scope");
        if (!(scopeObj instanceof String) || !SCOPE.equals(scopeObj)) {
            throw new IllegalArgumentException("unsupported protection scope");
        }
        JSONObject fences = root.optJSONObject("fences");
        boolean hasOrigin = root.has("origin");
        if (fences == null || root.length() != (hasOrigin ? 4 : 3)) {
            throw new IllegalArgumentException("invalid protection envelope");
        }
        if (hasOrigin) {
            Object originObj = root.opt("origin");
            if (!(originObj instanceof String) || !((String) originObj).matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("invalid protection origin");
            }
        }
        int total = 0;
        for (Iterator<String> pit = fences.keys(); pit.hasNext(); ) {
            String provider = pit.next();
            if (!validProvider(provider)) throw new IllegalArgumentException("invalid protection provider");
            JSONObject entries = fences.optJSONObject(provider);
            if (entries == null) throw new IllegalArgumentException("invalid protection map");
            for (Iterator<String> dit = entries.keys(); dit.hasNext(); ) {
                String digest = dit.next();
                Object tag = entries.opt(digest);
                if (!digest.matches("[0-9a-f]{64}") || !(tag instanceof String)
                        || (!"spent".equals(tag) && !"unknown".equals(tag))) {
                    throw new IllegalArgumentException("invalid protection entry");
                }
                if (++total > MAX_ENTRIES) throw new IllegalArgumentException("protection entries exceed limit");
            }
        }
        return root;
    }

    static int countEntries(JSONObject validated) {
        if (validated == null) return 0;
        JSONObject fences = validated.optJSONObject("fences");
        if (fences == null) return 0;
        int total = 0;
        for (Iterator<String> pit = fences.keys(); pit.hasNext(); ) {
            JSONObject entries = fences.optJSONObject(pit.next());
            if (entries != null) total += entries.length();
        }
        return total;
    }

    /**
     * Monotonic union merge into local private protection files before restarting the gateway.
     * Never removes or downgrades any existing local spent/unknown/pending record.
     */
    static void mergeMonotonically(File filesDir, byte[] configBytes, byte[] protectionBytes) throws Exception {
        mergeMonotonically(filesDir, configBytes, protectionBytes, null);
    }

    private static final class PreparedMerge {
        final String provider;
        final File activeFile;
        final LinkedHashMap<String, String> active, archived, incoming;
        final List<File> archives;
        final int maxArchiveIdx;
        PreparedMerge(String provider, File activeFile, LinkedHashMap<String, String> active,
                      LinkedHashMap<String, String> archived, LinkedHashMap<String, String> incoming,
                      List<File> archives, int maxArchiveIdx) {
            this.provider = provider; this.activeFile = activeFile; this.active = active;
            this.archived = archived; this.incoming = incoming; this.archives = archives;
            this.maxArchiveIdx = maxArchiveIdx;
        }
    }

    static void mergeMonotonically(File filesDir, byte[] configBytes, byte[] protectionBytes,
                                   MiniMaxRefreshJournal journalOverride) throws Exception {
        if (protectionBytes == null || filesDir == null) return;
        JSONObject protection = validate(protectionBytes);
        JSONObject config = EncryptedConfigBackup.validateConfig(configBytes);
        if (!filesDir.isDirectory()) throw new IOException("protection directory unavailable");

        // Phase 1 (Fail-closed pre-validation BEFORE any write): validate legacy baseline fence,
        // MiniMax journal/key integrity, and every target provider compartment upfront.
        File legacyFile = new File(filesDir, AccountTransferProtection.FILE);
        Map<String, String> legacyRecords = legacyFile.exists()
                ? AccountTransferProtection.read(legacyFile)
                : Collections.<String, String>emptyMap();
        MiniMaxRefreshJournal mmJournal = journalOverride != null ? journalOverride : new MiniMaxRefreshJournal(filesDir);
        mmJournal.verifyReadable();

        JSONObject fences = protection.getJSONObject("fences");
        if (fences.length() == 0) return;

        List<PreparedMerge> plan = new ArrayList<PreparedMerge>();
        for (Iterator<String> pit = fences.keys(); pit.hasNext(); ) {
            String provider = pit.next();
            JSONObject incomingObj = fences.getJSONObject(provider);
            if (incomingObj.length() == 0) continue;
            LinkedHashMap<String, String> incoming = new LinkedHashMap<String, String>();
            for (Iterator<String> dit = incomingObj.keys(); dit.hasNext(); ) {
                String digest = dit.next();
                incoming.put(digest, incomingObj.getString(digest));
            }
            plan.add(prepareProviderCompartment(filesDir, provider, incoming, legacyRecords));
        }

        // Phase 2 (Commit monotonic writes after full pre-validation passed).
        for (PreparedMerge item : plan) {
            commitProviderCompartment(filesDir, item, legacyRecords);
            if ("minimax-code".equals(item.provider)) {
                mergeMiniMaxJournal(filesDir, config, item.incoming, mmJournal);
            }
        }
    }

    /**
     * Legacy v1 backup recovery policy (no protection state carried in backup):
     * cannot prove one-use refresh tokens were not already rotated elsewhere, so monotonically
     * fences them as "unknown" (requiring official re-authorization on next refresh) while
     * preserving every existing local spent/unknown anti-replay record untouched.
     */
    static void fenceLegacyBackupOneUseTokens(File filesDir, byte[] configBytes) throws Exception {
        fenceLegacyBackupOneUseTokens(filesDir, configBytes, null);
    }

    static void fenceLegacyBackupOneUseTokens(File filesDir, byte[] configBytes,
                                              MiniMaxRefreshJournal journalOverride) throws Exception {
        if (filesDir == null || configBytes == null) return;
        JSONObject config = EncryptedConfigBackup.validateConfig(configBytes);
        JSONObject fences = new JSONObject();
        JSONArray providers = config.optJSONArray("providers");
        for (int i = 0; providers != null && i < providers.length(); i++) {
            JSONObject p = providers.optJSONObject(i);
            if (p == null) continue;
            String provider = p.optString("id", "").trim();
            if (!ONE_USE_REFRESH_PROVIDERS.contains(provider)) continue;
            JSONArray accounts = p.optJSONArray("accounts");
            if (accounts == null) continue;
            JSONObject map = new JSONObject();
            for (int j = 0; j < accounts.length(); j++) {
                JSONObject a = accounts.optJSONObject(j);
                if (a == null) continue;
                for (String field : new String[]{"refresh", "deviceRefresh"}) {
                    String value = a.optString(field, "");
                    if (value.isEmpty()) continue;
                    String digest = AccountTransferProtection.digest(provider, value);
                    if (digest != null) map.put(digest, "unknown");
                }
            }
            if (map.length() > 0) fences.put(provider, map);
        }
        byte[] syntheticProtection = new JSONObject()
                .put("schemaVersion", SCHEMA_VERSION)
                .put("scope", SCOPE)
                .put("fences", fences)
                .toString().getBytes(StandardCharsets.UTF_8);
        mergeMonotonically(filesDir, configBytes, syntheticProtection, journalOverride);
    }

    private static void mergeMiniMaxJournal(File filesDir, JSONObject config,
                                            Map<String, String> incoming,
                                            MiniMaxRefreshJournal journal) throws IOException {
        JSONArray providers = config.optJSONArray("providers");
        for (int i = 0; providers != null && i < providers.length(); i++) {
            JSONObject p = providers.optJSONObject(i);
            if (p == null || !"minimax-code".equals(p.optString("id", "").trim())) continue;
            JSONArray accounts = p.optJSONArray("accounts");
            for (int j = 0; accounts != null && j < accounts.length(); j++) {
                JSONObject a = accounts.optJSONObject(j);
                if (a == null) continue;
                String refresh = a.optString("refresh", "");
                if (refresh.isEmpty()) continue;
                String digest = AccountTransferProtection.digest("minimax-code", refresh);
                String tag = digest == null ? null : incoming.get(digest);
                if (tag != null) {
                    journal.importFence(a.optString("id", "backup"), refresh, "spent".equals(tag));
                }
            }
        }
    }

    private static PreparedMerge prepareProviderCompartment(File dir, String provider,
                                                            LinkedHashMap<String, String> incoming,
                                                            Map<String, String> legacyRecords) throws IOException {
        String archPrefix = AccountTransferProtection.PREFIX + provider + ARCHIVE_INFIX;
        File[] entries = dir.listFiles();
        if (entries == null) throw new IOException("fence directory unreadable");
        List<File> archives = new ArrayList<File>();
        int maxArchiveIdx = 0;
        for (File f : entries) {
            String name = f.getName();
            if (name.startsWith(archPrefix) && name.endsWith(AccountTransferProtection.SUFFIX)) {
                String seq = name.substring(archPrefix.length(), name.length() - AccountTransferProtection.SUFFIX.length());
                if (!seq.matches("[0-9]{4}") || Integer.parseInt(seq) <= 0) {
                    throw new IOException("corrupt fence archive filename");
                }
                int idx = Integer.parseInt(seq);
                if (idx > maxArchiveIdx) maxArchiveIdx = idx;
                archives.add(f);
            }
        }
        Collections.sort(archives, Comparator.comparing(File::getName));
        LinkedHashMap<String, String> archived = new LinkedHashMap<String, String>();
        for (File af : archives) {
            parseFenceInto(af, provider, archived);
        }

        File activeFile = new File(dir, AccountTransferProtection.PREFIX + provider + AccountTransferProtection.SUFFIX);
        LinkedHashMap<String, String> active = new LinkedHashMap<String, String>();
        if (activeFile.exists()) {
            parseFenceInto(activeFile, provider, active);
        }
        // Pre-check capacity against total budget before any file mutation.
        int newAdds = 0;
        for (Map.Entry<String, String> e : incoming.entrySet()) {
            String digest = e.getKey();
            String desiredTag = "spent".equals(e.getValue()) ? "s" : "u";
            String leg = legacyRecords.get(digest);
            if ("spent".equals(leg) || ("unknown".equals(leg) && "u".equals(desiredTag))) continue;
            String archTag = archived.get(digest);
            if ("s".equals(archTag) || ("u".equals(archTag) && "u".equals(desiredTag))) continue;
            if (!active.containsKey(digest)) newAdds++;
        }
        if (uniqueCount(active, archived) + newAdds > SEGMENT_LIMIT * MAX_SEGMENTS) {
            throw new IOException("refresh fence compartment full during backup restore");
        }
        return new PreparedMerge(provider, activeFile, active, archived, incoming, archives, maxArchiveIdx);
    }

    private static void commitProviderCompartment(File dir, PreparedMerge item,
                                                  Map<String, String> legacyRecords) throws IOException {
        int maxArchiveIdx = item.maxArchiveIdx;
        boolean changed = false;
        for (Map.Entry<String, String> e : item.incoming.entrySet()) {
            String digest = e.getKey();
            String desiredTag = "spent".equals(e.getValue()) ? "s" : "u";
            String leg = legacyRecords.get(digest);
            if ("spent".equals(leg)) continue;
            if ("unknown".equals(leg) && "u".equals(desiredTag)) continue;
            String archTag = item.archived.get(digest);
            if ("s".equals(archTag)) continue;
            if ("u".equals(archTag) && "u".equals(desiredTag)) continue;
            String cur = item.active.get(digest);
            if (cur == null) {
                if (item.active.size() >= SEGMENT_LIMIT) {
                    maxArchiveIdx = rotateSpentToArchive(dir, item.provider, item.active, item.archived, item.archives, maxArchiveIdx);
                }
                if (item.active.size() >= SEGMENT_LIMIT || uniqueCount(item.active, item.archived) >= SEGMENT_LIMIT * MAX_SEGMENTS) {
                    throw new IOException("refresh fence compartment full during backup restore");
                }
                item.active.put(digest, desiredTag);
                changed = true;
            } else if ("s".equals(desiredTag) && !"s".equals(cur)) {
                item.active.put(digest, "s");
                changed = true;
            }
        }
        if (!changed) return;
        writeFenceFile(item.activeFile, item.provider, item.active);
    }

    private static int rotateSpentToArchive(File dir, String provider,
                                            LinkedHashMap<String, String> active,
                                            LinkedHashMap<String, String> archived,
                                            List<File> archives, int maxArchiveIdx) throws IOException {
        for (Iterator<Map.Entry<String, String>> it = active.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, String> e = it.next();
            if ("s".equals(e.getValue()) && "s".equals(archived.get(e.getKey()))) it.remove();
        }
        if (active.size() < SEGMENT_LIMIT || archives.size() >= MAX_SEGMENTS - 1) return maxArchiveIdx;
        LinkedHashMap<String, String> spent = new LinkedHashMap<String, String>();
        for (Map.Entry<String, String> e : active.entrySet()) {
            if ("s".equals(e.getValue())) spent.put(e.getKey(), "s");
        }
        if (spent.isEmpty() || maxArchiveIdx >= 9999) return maxArchiveIdx;
        int nextIdx = maxArchiveIdx + 1;
        File archiveFile = new File(dir, String.format(Locale.US, "%s%s%s%04d%s",
                AccountTransferProtection.PREFIX, provider, ARCHIVE_INFIX, nextIdx, AccountTransferProtection.SUFFIX));
        if (archiveFile.exists()) throw new IOException("fence archive collision");
        writeFenceFile(archiveFile, provider, spent);
        archives.add(archiveFile);
        for (String k : spent.keySet()) {
            archived.put(k, "s");
            active.remove(k);
        }
        return nextIdx;
    }

    private static int uniqueCount(Map<String, String> a, Map<String, String> b) {
        Set<String> all = new HashSet<String>(a.size() + b.size());
        all.addAll(a.keySet());
        all.addAll(b.keySet());
        return all.size();
    }

    private static void parseFenceInto(File file, String provider, LinkedHashMap<String, String> target) throws IOException {
        if (!file.isFile() || file.length() > MAX_FENCE_FILE_BYTES) {
            throw new IOException("invalid fence file");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[4096];
            int n, total = 0;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > MAX_FENCE_FILE_BYTES) throw new IOException("fence file exceeds max size");
                out.write(buf, 0, n);
            }
        }
        for (String line : new String(out.toByteArray(), StandardCharsets.US_ASCII).split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            String[] parts = trimmed.split(" ");
            String digest, tag;
            if (parts.length == 1 && parts[0].matches("[0-9a-f]{64}")) {
                digest = parts[0]; tag = "u";
            } else if (parts.length == 2 && parts[1].matches("[0-9a-f]{64}")) {
                digest = parts[1]; tag = "u";
            } else if (parts.length == 3 && parts[2].matches("[0-9a-f]{64}")
                    && ("u".equals(parts[0]) || "s".equals(parts[0]))) {
                digest = parts[2];
                tag = "s".equals(parts[0]) ? "s" : "u";
            } else {
                throw new IOException("corrupt fence line");
            }
            String prev = target.get(digest);
            if (prev == null || ("s".equals(tag) && !"s".equals(prev))) target.put(digest, tag);
        }
    }

    private static void writeFenceFile(File file, String provider, Map<String, String> entries) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (String digest : new TreeSet<String>(entries.keySet())) {
            String tag = "s".equals(entries.get(digest)) ? "s" : "u";
            sb.append(tag).append(' ').append(provider).append(' ').append(digest).append('\n');
        }
        boolean metadataDurable = AtomicConfigFile.writeFence(file, sb.toString());
        syncFenceDirectory(file.getAbsoluteFile().getParentFile(), metadataDurable);
    }

    private static void syncFenceDirectory(File directory, boolean metadataDurable) throws IOException {
        if (directory == null || metadataDurable) return;
        if (AtomicConfigFile.isAndroidRuntime(System.getProperty("java.vm.name", ""))) {
            try {
                java.io.FileDescriptor fd = android.system.Os.open(directory.getAbsolutePath(), android.system.OsConstants.O_RDONLY, 0);
                try { android.system.Os.fsync(fd); } finally { android.system.Os.close(fd); }
            } catch (Exception e) { throw new IOException("protection directory sync failed", e); }
        } else DesktopDirSync.sync(directory);
    }

    @android.annotation.TargetApi(26)
    private static final class DesktopDirSync {
        static void sync(File directory) throws IOException {
            try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(
                    directory.toPath(), java.nio.file.StandardOpenOption.READ)) { ch.force(true); }
        }
    }

    private static boolean exactIntEquals(Object v, int expected) {
        if (!(v instanceof Number)) return false;
        if (v instanceof java.math.BigDecimal) {
            java.math.BigDecimal bd = ((java.math.BigDecimal) v).stripTrailingZeros();
            return bd.scale() <= 0 && bd.compareTo(java.math.BigDecimal.valueOf(expected)) == 0;
        }
        double d = ((Number) v).doubleValue();
        return Double.isFinite(d) && d == Math.floor(d) && ((Number) v).longValue() == expected;
    }

    private static boolean validProvider(String provider) {
        return provider != null && provider.matches("[a-zA-Z0-9_-]{1,64}");
    }

    private static String normalizeTag(String raw) {
        if (raw == null) return "unknown";
        String s = raw.trim();
        return ("spent".equals(s) || "s".equals(s) || s.startsWith("spent ") || s.startsWith("s ")) ? "spent" : "unknown";
    }

    private static void putMonotonic(Map<String, String> target, String digest, String tag) {
        if (digest == null || !digest.matches("[0-9a-f]{64}")) return;
        String prev = target.get(digest);
        if (prev == null || ("spent".equals(tag) && !"spent".equals(prev))) {
            target.put(digest, "spent".equals(tag) ? "spent" : "unknown");
        }
    }
}
