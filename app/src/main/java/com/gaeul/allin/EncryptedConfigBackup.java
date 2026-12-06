package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.charset.CodingErrorAction;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Locale;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Authenticated encrypted backup envelope (PBKDF2-HMAC-SHA256 + AES-256-GCM; 40-byte header as AAD).
 *
 * <ul>
 *   <li>Version 1: config.json bytes only (legacy read-compatible).</li>
 *   <li>Version 2: framed manifest (version, KDF params, component lengths & SHA-256 digests) +
 *       config.json bytes + matched account refresh-protection summary (BackupProtectionState).</li>
 * </ul>
 */
final class EncryptedConfigBackup {
    static final int MAX_CONFIG_BYTES = 4 * 1024 * 1024;
    static final int MAX_PROTECTION_BYTES = BackupProtectionState.MAX_BYTES;
    static final int MAX_MANIFEST_BYTES = 16 * 1024;
    static final int HEADER_BYTES = 40, TAG_BYTES = 16, ITERATIONS = 600000;
    static final int VERSION_1 = 1, VERSION_2 = 2;
    static final short FLAG_HAS_PROTECTION = 1;
    static final int MAX_BACKUP_BYTES = HEADER_BYTES + MAX_MANIFEST_BYTES + MAX_CONFIG_BYTES + MAX_PROTECTION_BYTES + 16 + TAG_BYTES;
    static final int MAX_DEPTH = 48, MAX_NODES = 100000;
    private static final int MAGIC = 0x4149424b; // AIBK
    private EncryptedConfigBackup() {}

    static final class Payload implements AutoCloseable {
        final int version;
        final byte[] config;
        final byte[] protection;
        final boolean protectionIncluded;
        final int protectedEntries;

        Payload(int version, byte[] config, byte[] protection, boolean protectionIncluded, int protectedEntries) {
            this.version = version;
            this.config = config;
            this.protection = protection;
            this.protectionIncluded = protectionIncluded;
            this.protectedEntries = protectedEntries;
        }

        @Override public void close() {
            clear(config);
            clear(protection);
        }
    }

    static byte[] encrypt(byte[] config, char[] password) throws Exception {
        return encryptEnvelope(VERSION_1, (short) 0, config, password, true);
    }

    /** Version 2 authenticated envelope carrying config.json + verified refresh-protection component + manifest digests. */
    static byte[] encryptV2(byte[] config, byte[] protection, char[] password) throws Exception {
        byte[] framed = null;
        try {
            validateConfig(config);
            BackupProtectionState.validate(protection);
            requirePassword(password);
            checkInterrupted();
            JSONObject manifest = new JSONObject()
                    .put("format", VERSION_2)
                    .put("kdf", "pbkdf2-hmac-sha256")
                    .put("iterations", ITERATIONS)
                    .put("components", new JSONArray()
                            .put(new JSONObject().put("name", "config").put("length", config.length).put("sha256", sha256Hex(config)))
                            .put(new JSONObject().put("name", "protection").put("length", protection.length).put("sha256", sha256Hex(protection))));
            byte[] manifestBytes = manifest.toString().getBytes(StandardCharsets.UTF_8);
            if (manifestBytes.length > MAX_MANIFEST_BYTES) throw new IllegalArgumentException("manifest size");
            framed = ByteBuffer.allocate(12 + manifestBytes.length + config.length + protection.length)
                    .putInt(manifestBytes.length).put(manifestBytes)
                    .putInt(config.length).put(config)
                    .putInt(protection.length).put(protection)
                    .array();
            return encryptEnvelope(VERSION_2, FLAG_HAS_PROTECTION, framed, password, false);
        } finally {
            clear(framed);
            clear(password);
        }
    }

    private static byte[] encryptEnvelope(int version, short flags, byte[] plain, char[] password, boolean validatePlainAsConfig) throws Exception {
        byte[] key = null;
        try {
            if (validatePlainAsConfig) validateConfig(plain);
            requirePassword(password);
            checkInterrupted();
            byte[] salt = new byte[16], nonce = new byte[12];
            SecureRandom random = new SecureRandom(); random.nextBytes(salt); random.nextBytes(nonce);
            byte[] header = ByteBuffer.allocate(HEADER_BYTES).putInt(MAGIC).put((byte) version)
                    .put((byte) 1).putShort(flags).putInt(ITERATIONS).put(salt).put(nonce).array();
            key = derive(password, salt, ITERATIONS);
            checkInterrupted();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            cipher.updateAAD(header);
            byte[] encrypted = cipher.doFinal(plain);
            return ByteBuffer.allocate(header.length + encrypted.length).put(header).put(encrypted).array();
        } finally { clear(key); clear(password); }
    }

    static byte[] decrypt(byte[] backup, char[] password) throws Exception {
        Payload payload = decryptPayload(backup, password);
        clear(payload.protection);
        return payload.config;
    }

    static Payload decryptPayload(byte[] backup, char[] password) throws Exception {
        byte[] key = null, plain = null, config = null, protection = null;
        boolean success = false;
        try {
            requirePassword(password);
            checkInterrupted();
            if (backup == null || backup.length < HEADER_BYTES + TAG_BYTES || backup.length > MAX_BACKUP_BYTES)
                throw new IllegalArgumentException("backup size");
            ByteBuffer b = ByteBuffer.wrap(backup);
            if (b.getInt() != MAGIC) throw new IllegalArgumentException("unsupported backup format");
            int version = b.get() & 0xff;
            int kdf = b.get() & 0xff;
            short flags = b.getShort();
            if (kdf != 1 || (version != VERSION_1 && version != VERSION_2))
                throw new IllegalArgumentException("unsupported backup format");
            if (version == VERSION_1 && flags != 0) throw new IllegalArgumentException("unsupported backup flags");
            if (version == VERSION_2 && flags != FLAG_HAS_PROTECTION) throw new IllegalArgumentException("unsupported backup flags");
            int iterations = b.getInt();
            // Reject attacker-controlled CPU amplification and silent work-factor weakening.
            if (iterations != ITERATIONS) throw new IllegalArgumentException("unsupported KDF parameters");
            byte[] salt = new byte[16], nonce = new byte[12]; b.get(salt); b.get(nonce);
            key = derive(password, salt, iterations);
            checkInterrupted();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            cipher.updateAAD(backup, 0, HEADER_BYTES);
            plain = cipher.doFinal(backup, HEADER_BYTES, backup.length - HEADER_BYTES);
            checkInterrupted();
            if (version == VERSION_1) {
                validateConfig(plain);
                config = plain;
                plain = null;
                success = true;
                return new Payload(VERSION_1, config, null, false, 0);
            }
            // Version 2: verify framed manifest, component lengths, SHA-256 digests and schemas.
            ByteBuffer frame = ByteBuffer.wrap(plain);
            byte[] manifestBytes = readFramedSlice(frame, MAX_MANIFEST_BYTES);
            config = readFramedSlice(frame, MAX_CONFIG_BYTES);
            protection = readFramedSlice(frame, MAX_PROTECTION_BYTES);
            if (frame.hasRemaining()) throw new IllegalArgumentException("unexpected trailing backup bytes");
            verifyV2Manifest(manifestBytes, config, protection);
            validateConfig(config);
            JSONObject validatedProtection = BackupProtectionState.validate(protection);
            int entries = BackupProtectionState.countEntries(validatedProtection);
            success = true;
            return new Payload(VERSION_2, config, protection, true, entries);
        } finally {
            clear(key); clear(password); clear(plain);
            if (!success) { clear(config); clear(protection); }
        }
    }

    private static byte[] readFramedSlice(ByteBuffer frame, int maxBytes) {
        if (frame.remaining() < 4) throw new IllegalArgumentException("truncated backup component");
        int len = frame.getInt();
        if (len <= 0 || len > maxBytes || len > frame.remaining())
            throw new IllegalArgumentException("invalid backup component length");
        byte[] out = new byte[len];
        frame.get(out);
        return out;
    }

    private static void verifyV2Manifest(byte[] manifestBytes, byte[] config, byte[] protection) throws Exception {
        String text = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(manifestBytes)).toString();
        new BoundedStrictJson(text).run();
        com.gaeul.allin.json.JSONTokener tokener = new com.gaeul.allin.json.JSONTokener(text);
        Object parsed = tokener.nextValue();
        if (!(parsed instanceof JSONObject) || tokener.nextClean() != 0)
            throw new IllegalArgumentException("invalid backup manifest");
        JSONObject manifest = (JSONObject) parsed;
        if (!exactIntEquals(manifest.opt("format"), VERSION_2)
                || !(manifest.opt("kdf") instanceof String)
                || !"pbkdf2-hmac-sha256".equals(manifest.opt("kdf"))
                || !exactIntEquals(manifest.opt("iterations"), ITERATIONS)
                || manifest.length() != 4) {
            throw new IllegalArgumentException("invalid backup manifest header");
        }
        JSONArray components = manifest.optJSONArray("components");
        if (components == null || components.length() != 2)
            throw new IllegalArgumentException("incomplete backup manifest components");
        boolean sawConfig = false, sawProtection = false;
        for (int i = 0; i < components.length(); i++) {
            JSONObject comp = components.optJSONObject(i);
            if (comp == null || comp.length() != 3) throw new IllegalArgumentException("invalid manifest component");
            Object nameObj = comp.opt("name");
            Object lenObj = comp.opt("length");
            Object shaObj = comp.opt("sha256");
            if (!(nameObj instanceof String) || !(shaObj instanceof String))
                throw new IllegalArgumentException("invalid manifest component types");
            String name = (String) nameObj;
            String sha = (String) shaObj;
            if ("config".equals(name) && !sawConfig) {
                if (!exactIntEquals(lenObj, config.length) || !constantTimeEqualsAscii(sha, sha256Hex(config)))
                    throw new IllegalArgumentException("config component digest mismatch");
                sawConfig = true;
            } else if ("protection".equals(name) && !sawProtection) {
                if (!exactIntEquals(lenObj, protection.length) || !constantTimeEqualsAscii(sha, sha256Hex(protection)))
                    throw new IllegalArgumentException("protection component digest mismatch");
                sawProtection = true;
            } else {
                throw new IllegalArgumentException("unexpected manifest component");
            }
        }
        if (!sawConfig || !sawProtection) throw new IllegalArgumentException("missing manifest component");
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

    private static boolean constantTimeEqualsAscii(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.US_ASCII), b.getBytes(StandardCharsets.US_ASCII));
    }

    private static String sha256Hex(byte[] data) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
        try {
            StringBuilder hex = new StringBuilder(64);
            for (byte x : digest) hex.append(String.format(Locale.US, "%02x", x & 255));
            return hex.toString();
        } finally {
            clear(digest);
        }
    }

    private static byte[] derive(char[] password, byte[] salt, int iterations) throws GeneralSecurityException {
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (NoSuchAlgorithmException fallback) {
            return pbkdf2HmacSha256(password, salt, iterations, 32);
        } finally {
            spec.clearPassword();
        }
    }

    /** RFC 2898 PBKDF2-HMAC-SHA256 fallback for Android 7.x (API 24-25 lacks SecretKeyFactory PBKDF2WithHmacSHA256). */
    static byte[] pbkdf2HmacSha256(char[] password, byte[] salt, int iterations, int keyLengthBytes) throws GeneralSecurityException {
        java.nio.ByteBuffer encoded = StandardCharsets.UTF_8.encode(java.nio.CharBuffer.wrap(password));
        byte[] passBytes = new byte[encoded.remaining()];
        encoded.get(passBytes);
        if (encoded.hasArray()) Arrays.fill(encoded.array(), (byte) 0);
        byte[] dk = null, u = null, t = null;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(passBytes, "HmacSHA256"));
            int hLen = mac.getMacLength();
            int blocks = (keyLengthBytes + hLen - 1) / hLen;
            dk = new byte[blocks * hLen];
            u = new byte[hLen];
            t = new byte[hLen];
            byte[] blockIndex = new byte[4];
            for (int i = 1; i <= blocks; i++) {
                blockIndex[0] = (byte) (i >>> 24);
                blockIndex[1] = (byte) (i >>> 16);
                blockIndex[2] = (byte) (i >>> 8);
                blockIndex[3] = (byte) i;
                mac.reset();
                mac.update(salt);
                mac.update(blockIndex);
                mac.doFinal(u, 0);
                System.arraycopy(u, 0, t, 0, hLen);
                for (int c = 2; c <= iterations; c++) {
                    if ((c & 4095) == 0 && Thread.currentThread().isInterrupted()) {
                        throw new GeneralSecurityException("PBKDF2 interrupted");
                    }
                    mac.reset();
                    mac.update(u);
                    mac.doFinal(u, 0);
                    for (int k = 0; k < hLen; k++) t[k] ^= u[k];
                }
                System.arraycopy(t, 0, dk, (i - 1) * hLen, hLen);
            }
            return Arrays.copyOf(dk, keyLengthBytes);
        } finally {
            clear(passBytes);
            clear(dk);
            clear(u);
            clear(t);
        }
    }
    private static void requirePassword(char[] p) {
        if (p == null || p.length == 0 || p.length > 1024) throw new IllegalArgumentException("password length");
    }
    static void checkInterrupted() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("backup interrupted");
    }
    static void clear(byte[] v) { if (v != null) Arrays.fill(v, (byte)0); }
    static void clear(char[] v) { if (v != null) Arrays.fill(v, '\0'); }

    static JSONObject validateConfig(byte[] data) throws Exception {
        if (data == null || data.length == 0 || data.length > MAX_CONFIG_BYTES)
            throw new IllegalArgumentException("config size");
        String s = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString();
        new BoundedStrictJson(s).run();
        com.gaeul.allin.json.JSONTokener tokener = new com.gaeul.allin.json.JSONTokener(s);
        Object parsed = tokener.nextValue();
        if (!(parsed instanceof JSONObject) || tokener.nextClean() != 0) throw new IllegalArgumentException("config root");
        JSONObject root = (JSONObject) parsed;
        Object schema = root.opt("schemaVersion");
        if (schema != null && schema != JSONObject.NULL && (!(schema instanceof Number)
                || ((Number)schema).doubleValue() != ((Number)schema).intValue()
                || ((Number)schema).intValue() < 1 || ((Number)schema).intValue() > 4))
            throw new IllegalArgumentException("unsupported config schema");
        int[] count = {0}; countNodes(root, count);
        if (!(root.opt("providers") instanceof JSONArray) || !(root.opt("server") instanceof JSONObject))
            throw new IllegalArgumentException("config schema");
        BackupConfigSchema.validate(root);
        return root;
    }
    private static void countNodes(Object value, int[] count) {
        if (++count[0] > MAX_NODES) throw new IllegalArgumentException("config count");
        if (value instanceof JSONObject) {
            JSONObject o = (JSONObject)value; Iterator<String> it = o.keys();
            while (it.hasNext()) countNodes(o.opt(it.next()), count);
        } else if (value instanceof JSONArray) {
            JSONArray a = (JSONArray)value; for (int i = 0; i < a.length(); i++) countNodes(a.opt(i), count);
        }
    }
}
