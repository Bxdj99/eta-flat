package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.EOFException;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * 用量账本：每一次调用一行，追加写、不掉数据，汇总口径对齐 yetone/magpie
 * 的 internal/usage（Totals / Row）。
 *
 * 口径（照抄上游，别自己拍脑袋）：
 *   - Tokens      = Input + Output（不含缓存流量）
 *   - 缓存命中率   = 已知缓存的 CacheRead / 相应的 Input token；未知覆盖单独报告
 *   - 速度        = DecodeOut / DecodeMs，解码窗口取「首字 → 结束」这段时间
 *                   窗口 < 100ms 或折算 > 10000 tok/s 视为「一次性吐完」，不计速度（但 TTFT 仍计）
 *   - 失败        = status >= 400 或 err 非空
 *   - 重试        = tries > 1（第一次失败、后面成功的那次，算成功）
 *
 * 落盘格式：filesDir/usage/ledger-YYYYMM.jsonl，一行一条，只追加从不重写。
 */
public class UsageLedger {

    private static final Object LOCK = new Object();
    private static final String DIR = "usage";
    /** 内存里保留的天数（更早的只留在文件里） */
    private static final int MEMORY_DAYS = 90;
    static final int MAX_RETAINED_ROWS=2048, MAX_PENDING_ROWS=512, MAX_PENDING_PATCHES=512, MAX_PATCH_CACHE=65536, MAX_PATCH_BUCKET_DEPTH=8;
    static int patchCacheLimit = MAX_PATCH_CACHE;
    static int patchBucketDepthLimit = MAX_PATCH_BUCKET_DEPTH;
    private static volatile long ledgerMutationSeq;
    private static volatile String cachedSummaryKey = "";
    private static volatile String cachedSummaryJson = "";
    private static volatile long cachedSummaryAt;
    private static volatile String cachedHeatmapKey = "";
    private static volatile String cachedHeatmapJson = "";
    private static volatile long cachedHeatmapAt;
    static final long MAX_RETAINED_BYTES=4L*1024*1024, MAX_PENDING_BYTES=1024L*1024;
    static long retainedBytes,pendingBytes,droppedPendingRows,cacheEvictions;
    static long maxFileBytes=32L*1024*1024; // Test threshold; production uses 32 MiB.
    private static final Map<Long, LostBucket> lostHours=new LinkedHashMap<>();
    private static long aggregateOverflowRows;
    private static boolean gapsDirty,gapStateUncertain;

    private static File baseDir;
    private static File currentFile;
    private static OutputStreamWriter writer;
    private static String currentMonth = "";
    private static final Object REBUILD_LOCK = new Object();
    private static Map<String, HeatCounts> heatDays = new LinkedHashMap<String, HeatCounts>();
    private static TimeZone heatZone;
    private static long firstTimestamp = Long.MAX_VALUE;
    private static long invalidLines, readErrors, persistenceErrors, uncertainWrites;
    // Timestamp precision from the indexed local day onward supports clock rollback.
    private static long precisionStart;
    private static boolean initializing;
    // Package-private fault hooks for deterministic offline tests.
    interface RollbackHook { boolean rollback(File file, long length) throws Exception; }
    static RollbackHook rollbackHook;
    static Runnable rebuildSnapshotHook;
    private static List<Row> rebuildDelta;
    private static final List<Row> unpersisted = new ArrayList<Row>();
    private static final Map<String, DeliveryPatch> unpersistedPatches = new LinkedHashMap<String, DeliveryPatch>();
    private static long generation;

    private static final class HeatCounts {
        long input, output, requests, failed, attempts, attemptFailed;
        void add(Row r) {
            if (r.isTerminal()) { requests++; if (r.failed()) failed++; }
            if (r.isAttempt()) { attempts++; if (r.failed()) attemptFailed++; }
            if (r.countTokens()) { input += r.countedInput(); output += r.countedOutput(); }
        }
        void add(HeatCounts c) { input += c.input; output += c.output; requests += c.requests; failed += c.failed; attempts += c.attempts; attemptFailed += c.attemptFailed; }
        void subtract(HeatCounts c) { input -= c.input; output -= c.output; requests -= c.requests; failed -= c.failed; attempts -= c.attempts; attemptFailed -= c.attemptFailed; }
        JSONObject json() { JSONObject o = new JSONObject(); o.put("tokens", input + output); o.put("input", input); o.put("output", output); o.put("requests", requests); o.put("failed", failed); o.put("attempts", attempts); o.put("attemptFailed", attemptFailed); return o; }
    }
    private static void addHeat(Map<String, HeatCounts> index, Row r, DayKeyCache dayCache) {
        String key = dayCache.format(r.t);
        HeatCounts c = index.get(key);
        if (c == null) { c = new HeatCounts(); index.put(key, c); }
        c.add(r);
    }


    /** 内存索引：按天分桶，天 -> 行列表 */
    private static final LinkedHashMap<String, List<Row>> DAYS = new LinkedHashMap<String, List<Row>>();

    private UsageLedger() {
    }

    // ---------------------------------------------------------------- 一行

    private static final java.util.regex.Pattern SETTLED_CREDITS_PATTERN =
            java.util.regex.Pattern.compile("[0-9]{1,20}(?:[.][0-9]{1,12})?");

    static String validSettledCredits(String value) {
        return value != null && !value.isEmpty() && SETTLED_CREDITS_PATTERN.matcher(value).matches() ? value : "";
    }

    public static class Row {
        transient long ledgerEstimate;
        public long t;              // 毫秒时间戳
        public String prov = "";    // 供应商 id
        public String model = "";   // 实际应答的模型
        public String req = "";     // 客户端请求的模型（可能是 group/ 或别名）
        public int in, out, cacheRead, cacheWrite, reasoning;
        transient int compatBaseIn, compatBaseOut, compatBaseCacheRead, compatBaseCacheWrite, compatBaseReasoning;
        // A bit is set when the current physical send reported that dimension.
        transient int compatUsageSends, compatCurrentMask, compatCompleteMask = 31;
        transient long compatBaseCacheInput;
        transient boolean compatCacheUnknown, compatCacheEstimated, compatReasoningEstimated;
        void beginCompatUsageSend() {
            if (compatUsageSends > 0) compatCompleteMask &= compatCurrentMask;
            compatUsageSends++;
            compatCurrentMask = 0;
            compatBaseIn=in; compatBaseOut=out; compatBaseCacheRead=cacheRead;
            compatBaseCacheWrite=cacheWrite; compatBaseReasoning=reasoning;
            compatBaseCacheInput=cacheInputTokens;
            cacheInputStyleKnown=false;cacheInputExcludesCache=false;
            if (inputKnown || outputKnown) usageSource = "estimated".equals(usageSource) ? "estimated" : "partial";
            if (compatUsageSends > 1) {
                if (!cacheSource.isEmpty() && !"unknown".equals(cacheSource)) cacheSource = "partial";
                if (!reasoningSource.isEmpty() && !"unknown".equals(reasoningSource)) reasoningSource = "partial";
                cacheInputTokens = -1;
            }
        }
        boolean compatComplete(int mask) {
            return compatUsageSends == 0 || ((compatCompleteMask & compatCurrentMask & mask) == mask);
        }
        public boolean cacheUnknown;
        public long ttft = -1;      // 首字延迟 ms，-1 未知
        public long decMs = -1;     // 解码窗口 ms
        public int decOut;          // 窗口内产出 token
        public long ms;             // 整请求耗时
        public int status;
        public String err = "";
        public int tries = 1;
        public String ep = "";
        public String session = "";      // 会话标识（客户端 header 或 Anthropic metadata.user_id）
        // Empty requestId denotes an immutable legacy row. New attempts use ordinal 1+;
        // ordinal 0 is a terminal-only marker and never counts as an attempt.
        public String requestId = "", credentialId = "", accountId = "";
        public int attempt = 1;
        public boolean terminal = true;
        // New rows: known, estimated or unknown. Empty source is treated as unknown.
        public String usageSource = "", cacheSource = "", reasoningSource = "";
        public boolean inputKnown, outputKnown;
        // Protocol-normalized cache hit denominator; -1 means unavailable.
        public long cacheInputTokens = -1;
        public String settledCredits = "";
        // In-flight protocol state: Anthropic input excludes cache counters.
        public transient boolean cacheInputExcludesCache, cacheInputStyleKnown;
        public transient RecentUsageScheduler.Lease recentUsageLease;
        public transient RecentUsageScheduler.Lease accountRoutingLease;
        public transient GatewayServer liveServer;
        public transient java.util.concurrent.atomic.AtomicBoolean entryCounted;
        public transient boolean liveSynced;
        /** Bounded transport metadata, never prompt/header/credential material. */
        public long outboundAt, queuedMs;
        WorkBuddyFailure workBuddyFailure;
        public String failureKind="", upstreamErrorCode="", upstreamRetryAfter="";
        public String failurePhase="", transportKind="";
        public int upstreamHttpStatus;
        public String lastSseEvent="";
        public Boolean sseTerminal;
        public String failureReason="";
        public String bridgeStatus="";
        public String deliveryStatus="";
        public transient boolean upstreamSseObserved;
        transient boolean ledgerPersisted;
        public RequestDiagnostics.Snapshot diagnostics;
        public CallEvidence.Snapshot callEvidence;
        transient CallEvidence.Builder callObservation;
        transient RequestDiagnostics.Observation diagnosticObservation;
        transient java.util.List<String> activeSecrets;
        public boolean isLegacy() { return requestId == null || requestId.isEmpty(); }
        public boolean isTerminal() { return isLegacy() || terminal; }
        public boolean isAttempt() { return isLegacy() || attempt > 0; }
        public String effectiveUsageSource() {
            if (isLegacy()) return "legacy";
            if ("known".equals(usageSource) || "estimated".equals(usageSource) || "partial".equals(usageSource)) return usageSource;
            return "unknown";
        }
        // A known source without flags is the pre-dimension compatibility form.
        public boolean effectiveInputKnown() {
            return isLegacy() || "known".equals(usageSource) ||
                    (("partial".equals(usageSource) || "estimated".equals(usageSource)) && inputKnown);
        }
        public boolean effectiveOutputKnown() {
            return isLegacy() || "known".equals(usageSource) ||
                    (("partial".equals(usageSource) || "estimated".equals(usageSource)) && outputKnown);
        }
        public boolean countTokens() { return isLegacy() ? !failed() : isAttempt() && (effectiveInputKnown() || effectiveOutputKnown()); }
        public long countedInput() { return countTokens() && effectiveInputKnown() ? in : 0; }
        public long countedOutput() { return countTokens() && effectiveOutputKnown() ? out : 0; }
        public long countedTokens() { return countedInput() + countedOutput(); }
        public boolean cacheKnown() { return isLegacy() ? !cacheUnknown : !cacheUnknown && "known".equals(cacheSource); }
        public int hour = -1;            // 本地小时 0-23，用于时段热力图

        public boolean failed() {
            return status >= 400 || (err != null && !err.isEmpty());
        }

        public String effectiveFailurePhase() {
            if (failurePhase != null && !failurePhase.isEmpty()) return failurePhase;
            return workBuddyFailure != null ? workBuddyFailure.phaseName() : "";
        }

        public String effectiveFailureCause() {
            if (transportKind != null && !transportKind.isEmpty()) return transportKind;
            return workBuddyFailure != null ? workBuddyFailure.causeName() : "";
        }

        public int effectiveUpstreamHttpStatus() {
            if (upstreamHttpStatus > 0) return upstreamHttpStatus;
            return callEvidence != null ? Math.max(0, callEvidence.json().optInt("upstreamStatus", 0)) : 0;
        }

        public String effectiveLastSseEvent() {
            return lastSseEvent == null ? "" : lastSseEvent;
        }

        public String effectiveFailureReason() {
            if (failureReason != null && !failureReason.isEmpty()) return failureReason;
            if (!failed()) return "";
            String tr = effectiveFailureCause();
            String ph = effectiveFailurePhase();
            String fk = failureKind == null ? "" : failureKind;
            String errLower = err == null ? "" : err.toLowerCase(Locale.ROOT);
            if ("tls".equals(tr)) return "tls_error";
            if ("timeout".equals(tr)) return "open_connection".equals(ph) ? "connect_timeout" : "read_timeout";
            if ("eof".equals(tr)) return "premature_eof";
            if ("protocol".equals(tr)) return "conversion_validation_failed";
            if ("http_rejection".equals(tr)) return "upstream_explicit_error";
            if ("local_rejection".equals(tr)) {
                if ("outbound_admission".equals(ph) || "admission".equals(fk)) {
                    if (errLower.contains("unsupported") || errLower.contains("invalid") || errLower.contains("convert")) {
                        return "conversion_validation_failed";
                    }
                    return "admission_rejected";
                }
                return "conversion_validation_failed";
            }
            if ("cancelled".equals(tr) || "cancelled".equals(fk)) return "downstream_cancelled";
            if ("dns".equals(tr)) return "dns_error";
            if ("refused".equals(tr)) return "connection_refused";
            if ("reset".equals(tr)) return "connection_reset";
            if ("network".equals(tr)) return "network_error";
            if ("no_http_status".equals(tr)) return "no_http_status";
            if (sseTerminal == Boolean.FALSE) {
                if (errLower.contains("invalid") || errLower.contains("unsupported") || errLower.contains("convert")) {
                    return "conversion_validation_failed";
                }
                if ((errLower.contains("error") || errLower.contains("failed")) && !errLower.contains("before") && !errLower.contains("incomplete")) {
                    return "upstream_explicit_error";
                }
                return "premature_eof";
            }
            if (errLower.contains("timed out") || errLower.contains("timeout") || "deadline".equals(fk)) return "read_timeout";
            if (errLower.contains("ssl") || errLower.contains("tls") || errLower.contains("certificate")) return "tls_error";
            if (errLower.contains("invalid") || errLower.contains("unsupported") || errLower.contains("cannot convert")) return "conversion_validation_failed";
            if (effectiveUpstreamHttpStatus() >= 400 || (status >= 400 && status != 499 && status != 502 && status != 503 && status != 504)) {
                return "upstream_explicit_error";
            }
            return "";
        }

        public boolean isReadTimeout() { return "read_timeout".equals(effectiveFailureReason()); }
        public boolean isTlsError() { return "tls_error".equals(effectiveFailureReason()); }
        public boolean isPrematureEof() { return "premature_eof".equals(effectiveFailureReason()); }
        public boolean isUpstreamExplicitError() { return "upstream_explicit_error".equals(effectiveFailureReason()); }
        public boolean isConversionValidationFailed() { return "conversion_validation_failed".equals(effectiveFailureReason()); }

        public long tokens() {
            return (long) in + out;
        }
    }

    // ---------------------------------------------------------------- 汇总

    public static class Totals {
        public long input, output, cacheRead, cacheWrite, reasoning;
        public long requests, failed, retried;
        public long timed;          // 有 TTFT 的成功调用数
        public long ttftSum;
        public long msSum;
        public long decodeMs;
        public long decodeOut;
        public long cacheUnknown, cacheKnownInput, cacheUnknownInput;
        public long attempts, attemptFailed, usageKnown, usageUnknown, usageEstimated, usagePartial, usageLegacy, inputKnownCount, outputKnownCount;
        public long cacheKnown, cacheEstimated, reasoningKnown, reasoningUnknown, reasoningEstimated, cacheKnownRead;

        void merge(Totals other) {
            input+=other.input;
            output+=other.output;
            cacheRead+=other.cacheRead;
            cacheWrite+=other.cacheWrite;
            reasoning+=other.reasoning;
            requests+=other.requests;
            failed+=other.failed;
            retried+=other.retried;
            timed+=other.timed;
            ttftSum+=other.ttftSum;
            msSum+=other.msSum;
            decodeMs+=other.decodeMs;
            decodeOut+=other.decodeOut;
            cacheUnknown+=other.cacheUnknown;
            cacheKnownInput+=other.cacheKnownInput;
            cacheUnknownInput+=other.cacheUnknownInput;
            attempts+=other.attempts;
            attemptFailed+=other.attemptFailed;
            usageKnown+=other.usageKnown;
            usageUnknown+=other.usageUnknown;
            usageEstimated+=other.usageEstimated;
            usagePartial+=other.usagePartial;
            usageLegacy+=other.usageLegacy;
            inputKnownCount+=other.inputKnownCount;
            outputKnownCount+=other.outputKnownCount;
            cacheKnown+=other.cacheKnown;
            cacheEstimated+=other.cacheEstimated;
            reasoningKnown+=other.reasoningKnown;
            reasoningUnknown+=other.reasoningUnknown;
            reasoningEstimated+=other.reasoningEstimated;
            cacheKnownRead+=other.cacheKnownRead;
        }

        void add(Row r) {
            if (r.isTerminal()) {
                requests++; msSum += r.ms;
                if (r.failed()) failed++;
                if (r.tries > 1) retried++;
                if (!r.failed() && r.ttft >= 0) { timed++; ttftSum += r.ttft; }
                if (!r.failed() && r.decMs >= 100) {
                    double sp = r.decOut / (r.decMs / 1000.0);
                    if (sp <= 10000) { decodeMs += r.decMs; decodeOut += r.decOut; }
                }
            }
            if (!r.isAttempt()) return;
            attempts++; if (r.failed()) attemptFailed++;
            String source = r.effectiveUsageSource();
            if ("legacy".equals(source)) usageLegacy++;
            else if ("unknown".equals(source)) usageUnknown++;
            else if ("estimated".equals(source)) usageEstimated++;
            else if ("partial".equals(source)) usagePartial++;
            else usageKnown++;
            if (!r.isLegacy() && r.effectiveInputKnown()) inputKnownCount++;
            if (!r.isLegacy() && r.effectiveOutputKnown()) outputKnownCount++;
            // A normalized denominator can be known independently of the input dimension.
            // An unknown usage source cannot establish a true denominator.
            boolean cacheDenominatorKnown = !"unknown".equals(source) &&
                    (r.isLegacy() ? !r.failed() : r.cacheInputTokens >= 0 || r.effectiveInputKnown());
            if (r.cacheKnown() && cacheDenominatorKnown) {
                cacheKnown++;
                cacheKnownInput += r.isLegacy() || r.cacheInputTokens < 0 ? r.countedInput() : r.cacheInputTokens;
                cacheKnownRead += r.cacheRead;
            } else {
                if ("estimated".equals(r.cacheSource)) cacheEstimated++; else cacheUnknown++;
                cacheUnknownInput += r.countedInput();
            }
            if (!r.countTokens()) { reasoningUnknown++; return; }
            input += r.countedInput(); output += r.countedOutput();
            cacheRead += r.cacheRead; cacheWrite += r.cacheWrite; reasoning += r.reasoning;
            if (r.isLegacy() || "known".equals(r.reasoningSource)) reasoningKnown++;
            else if ("estimated".equals(r.reasoningSource)) reasoningEstimated++;
            else reasoningUnknown++;
        }

        public long tokens() {
            return input + output;
        }

        public long meanTtft() {
            return timed == 0 ? 0 : ttftSum / timed;
        }

        public double speed() {
            return decodeMs <= 0 ? 0 : decodeOut / (decodeMs / 1000.0);
        }

        /** @return 命中率 0..1，和一个「是否可算」的标志 */
        public double[] hitRate() {
            long p = cacheKnownInput;
            if (p <= 0) return new double[]{0, 0};
            return new double[]{(double) cacheKnownRead / p, 1};
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("input", input);
                o.put("output", output);
                o.put("cacheRead", cacheRead);
                o.put("cacheWrite", cacheWrite);
                o.put("reasoning", reasoning);
                o.put("tokens", tokens());
                o.put("requests", requests);
                o.put("failed", failed);
                o.put("retried", retried);
                o.put("attempts", attempts); o.put("attemptFailed", attemptFailed);
                o.put("usageKnown", usageKnown); o.put("usageUnknown", usageUnknown); o.put("usageEstimated", usageEstimated); o.put("usagePartial", usagePartial); o.put("usageLegacy", usageLegacy);
                o.put("inputKnown", inputKnownCount); o.put("outputKnown", outputKnownCount);
                o.put("cacheKnown", cacheKnown); o.put("cacheUnknown", cacheUnknown); o.put("cacheEstimated", cacheEstimated);
                o.put("cacheKnownInputTokens", cacheKnownInput); o.put("cacheUnknownInputTokens", cacheUnknownInput);
                o.put("cacheCoverage", attempts == 0 ? JSONObject.NULL : Math.round(cacheKnown * 1000.0 / attempts) / 10.0);
                o.put("usageCoverage", attempts == 0 ? JSONObject.NULL : Math.round(usageKnown * 1000.0 / attempts) / 10.0);
                o.put("inputCoverage", attempts == 0 ? JSONObject.NULL : Math.round(inputKnownCount * 1000.0 / attempts) / 10.0);
                o.put("outputCoverage", attempts == 0 ? JSONObject.NULL : Math.round(outputKnownCount * 1000.0 / attempts) / 10.0);
                o.put("reasoningKnown", reasoningKnown); o.put("reasoningUnknown", reasoningUnknown); o.put("reasoningEstimated", reasoningEstimated);
                o.put("timed", timed);
                o.put("meanTtft", meanTtft());
                o.put("avgMs", requests == 0 ? 0 : msSum / requests);
                o.put("speed", Math.round(speed() * 10) / 10.0);
                double[] hr = hitRate();
                o.put("hitRate", hr[1] > 0 ? Math.round(hr[0] * 1000) / 10.0 : JSONObject.NULL);
                o.put("hitRateExact", hr[1] > 0 ? hr[0] * 100.0 : JSONObject.NULL);
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    // ---------------------------------------------------------------- 生命周期

    public static void ensureInitialized(File filesDir) {
        if (filesDir == null) return;
        synchronized (LOCK) {
            if (baseDir != null) return;
        }
        init(filesDir);
    }

    public static void init(File filesDir) {
        synchronized(REBUILD_LOCK) {
            synchronized(LOCK) {
                closeWriter();currentFile=null;currentMonth="";baseDir=filesDir==null?null:new File(filesDir,DIR);DAYS.clear();unpersisted.clear();unpersistedPatches.clear();fileRanges.clear();
                heatDays.clear();lostHours.clear();retainedBytes=pendingBytes=0;
                droppedPendingRows=cacheEvictions=aggregateOverflowRows=0;gapsDirty=gapStateUncertain=false;
                firstTimestamp=Long.MAX_VALUE;invalidLines=readErrors=persistenceErrors=uncertainWrites=0;
                if(baseDir!=null&&!baseDir.exists()&&!baseDir.mkdirs())persistenceErrors++;
                if(baseDir!=null)loadGaps();
                generation++;ledgerMutationSeq++;fileHeatCache.clear();invalidateQueryCaches();ledgerMayHavePatches=baseDir!=null;initializing=false;LOCK.notifyAll();
            }
            // Deterministic init concurrency seam: records may arrive here, never counted twice.
            Runnable hook=rebuildSnapshotHook;if(hook!=null)hook.run();
            synchronized(LOCK){if(baseDir!=null)openWriter();}
        }
    }

    private static void invalidateQueryCaches() {
        cachedSummaryKey = "";
        cachedSummaryJson = "";
        cachedSummaryAt = 0L;
        cachedHeatmapKey = "";
        cachedHeatmapJson = "";
        cachedHeatmapAt = 0L;
    }

    private static final class DayKeyCache {
        private final Calendar cal;
        private final SimpleDateFormat fmt;
        private long dayStart = Long.MAX_VALUE;
        private long dayEnd = Long.MIN_VALUE;
        private String cached = "";

        DayKeyCache(TimeZone zone) {
            this.cal = Calendar.getInstance(zone, Locale.US);
            this.fmt = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            this.fmt.setTimeZone(zone);
        }

        String format(long t) {
            if (t >= dayStart && t < dayEnd) return cached;
            cal.setTimeInMillis(t);
            cal.set(Calendar.HOUR_OF_DAY, 0);
            cal.set(Calendar.MINUTE, 0);
            cal.set(Calendar.SECOND, 0);
            cal.set(Calendar.MILLISECOND, 0);
            long start = cal.getTimeInMillis();
            cal.add(Calendar.DAY_OF_MONTH, 1);
            long end = cal.getTimeInMillis();
            if (t >= start && t < end) {
                dayStart = start;
                dayEnd = end;
                cached = fmt.format(new Date(start));
                return cached;
            }
            return fmt.format(new Date(t));
        }
    }

    private static String dayKey(long t) { return dayKey(t, TimeZone.getDefault()); }
    private static String dayKey(long t, TimeZone zone) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        f.setTimeZone(zone);
        return f.format(new Date(t));
    }

    private static void closeWriter() {
        if (writer != null) {
            try { writer.close(); } catch (Exception e) { persistenceErrors++; }
            writer = null;
        }
    }

    private static long midnight(long now, TimeZone zone) {
        Calendar c = Calendar.getInstance(zone, Locale.US); c.setTimeInMillis(now);
        c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0); c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    private static String monthKey(long t) {
        SimpleDateFormat f = new SimpleDateFormat("yyyyMM", Locale.US);
        return f.format(new Date(t));
    }

    private static void openWriter() {
        if(baseDir==null)return;
        try {
            closeWriter();String m=monthKey(System.currentTimeMillis());currentMonth=m;
            int sequence=0;File chosen=new File(baseDir,"ledger-"+m+".jsonl");
            File[] files=baseDir.listFiles();
            if(files!=null)for(File f:files){String name=f.getName(),prefix="ledger-"+m+"-";
                if(name.startsWith(prefix)&&name.endsWith(".jsonl"))try{int n=Integer.parseInt(name.substring(prefix.length(),name.length()-6));if(n>sequence){sequence=n;chosen=f;}}catch(NumberFormatException ignored){}
            }
            if(chosen.exists()&&chosen.length()>=maxFileBytes)chosen=new File(baseDir,String.format(Locale.US,"ledger-%s-%04d.jsonl",m,++sequence));
            currentFile=chosen;
            fileRanges.remove(chosen);
            if(currentFile.exists()&&currentFile.length()>0)try(RandomAccessFile f=new RandomAccessFile(currentFile,"rw")){
                f.seek(f.length()-1);if(f.read()!='\n'){f.seek(f.length());f.write('\n');}
            }
            writer=new OutputStreamWriter(new FileOutputStream(currentFile,true),"UTF-8");
        }catch(Exception e){writer=null;persistenceErrors++;}
    }

    private interface RowVisitor { void accept(Row r); }

    // These bounds come from the rows, since files are named by the write month.
    // Only cache clean, completed scans of immutable (rotated) files.
    private static final Map<File, LedgerRange> fileRanges = new LinkedHashMap<>();
    private static final Map<String, FileHeatSummary> fileHeatCache = new LinkedHashMap<>();
    private static long heatPatchRevision;

    // Delivery patches are stored by write date, which can differ from the affected row’s file.
    private static void invalidateArchiveHeatFor(DeliveryPatch patch) {
        if (!patch.isBenignDeliveredOnly()) {
            heatPatchRevision++;
            fileHeatCache.clear();
        }
    }
    private static final int MAX_FILE_RANGES = 256;
    private static volatile boolean ledgerMayHavePatches = true;
    private static final class FileHeatSummary {
        final long length, modified, first, last;
        final Map<String, HeatCounts> days;
        FileHeatSummary(long length, long modified, long first, long last, Map<String, HeatCounts> days) {
            this.length = length; this.modified = modified; this.first = first; this.last = last; this.days = days;
        }
        boolean matches(long length, long modified) { return this.length == length && this.modified == modified; }
    }
    private static final class LedgerRange {
        final long length, modified, first, last;
        final boolean hasPatches;
        final boolean hasUntimedPatches;
        LedgerRange(long length, long modified, long first, long last, boolean hasPatches, boolean hasUntimedPatches) {
            this.length = length; this.modified = modified; this.first = first; this.last = last;
            this.hasPatches = hasPatches; this.hasUntimedPatches = hasUntimedPatches;
        }
        boolean matches(long length, long modified) { return this.length == length && this.modified == modified; }
    }

    private static String internPatchToken(String s) {
        if (s == null || s.isEmpty()) return "";
        switch (s) {
            case "delivered": return "delivered";
            case "failed": return "failed";
            case "cancelled": return "cancelled";
            case "ok": return "ok";
            case "upstream_aborted": return "upstream_aborted";
            case "downstream_delivery": return "downstream_delivery";
            case "downstream": return "downstream";
            case "downstream_write_failed": return "downstream_write_failed";
            case "downstream_cancelled": return "downstream_cancelled";
            case "conversion": return "conversion";
            default: return s;
        }
    }

    private static final class DeliveryPatch {
        final String requestId;
        final int attempt;
        final long t;
        final String deliveryStatus;
        final int status;
        final String err;
        final String failurePhase;
        final String transportKind;
        final String failureReason;
        final String bridgeStatus;
        DeliveryPatch(String requestId, int attempt, long t, String deliveryStatus, int status,
                      String err, String failurePhase, String transportKind, String failureReason) {
            this(requestId, attempt, t, deliveryStatus, status, err, failurePhase, transportKind, failureReason, "");
        }
        DeliveryPatch(String requestId, int attempt, long t, String deliveryStatus, int status,
                      String err, String failurePhase, String transportKind, String failureReason, String bridgeStatus) {
            this.requestId = requestId;
            this.attempt = attempt;
            this.t = t;
            this.deliveryStatus = internPatchToken(deliveryStatus);
            this.status = status;
            this.err = err == null ? "" : err;
            this.failurePhase = internPatchToken(failurePhase);
            this.transportKind = internPatchToken(transportKind);
            this.failureReason = internPatchToken(failureReason);
            this.bridgeStatus = internPatchToken(bridgeStatus);
        }
        String key() { return requestId + "#" + attempt; }
        boolean isBenignDeliveredOnly() {
            return "delivered".equals(deliveryStatus) && status < 400
                    && err.isEmpty() && failurePhase.isEmpty()
                    && transportKind.isEmpty() && failureReason.isEmpty()
                    && bridgeStatus.isEmpty();
        }
        void apply(Row r) {
            if (r == null) return;
            boolean delivered = "delivered".equals(deliveryStatus);
            boolean conversionPatch = "conversion".equals(failurePhase) || "failed".equals(bridgeStatus);
            boolean errorDeliveryOnly = status == 0 && "upstream_aborted".equals(bridgeStatus)
                    && failurePhase.isEmpty() && transportKind.isEmpty() && failureReason.isEmpty();
            if (delivered && !conversionPatch && !errorDeliveryOnly && r.failed()) return;
            if (!deliveryStatus.isEmpty()) r.deliveryStatus = deliveryStatus;
            if (!bridgeStatus.isEmpty() && (r.bridgeStatus == null || r.bridgeStatus.isEmpty()
                    || (!errorDeliveryOnly && ("ok".equals(r.bridgeStatus) || "failed".equals(bridgeStatus))))) {
                r.bridgeStatus = bridgeStatus;
            }
            if (!delivered || conversionPatch) {
                if (status >= 400 && (r.status < 400 || conversionPatch)) r.status = status;
                if (!err.isEmpty() && (r.err == null || r.err.isEmpty())) r.err = err;
                String existingPhase = r.effectiveFailurePhase();
                String existingCause = r.effectiveFailureCause();
                String existingReason = r.effectiveFailureReason();
                boolean upstreamAlreadyFailed = r.failed() && !"downstream_delivery".equals(existingPhase)
                        && (!existingPhase.isEmpty() || !existingCause.isEmpty() || !existingReason.isEmpty()
                        || r.effectiveUpstreamHttpStatus() >= 400);
                boolean patchIsDownstream = "downstream_delivery".equals(failurePhase);
                boolean canUpgradeDownstream = "downstream_delivery".equals(existingPhase) && !patchIsDownstream;
                if (!failurePhase.isEmpty() && (!patchIsDownstream || !upstreamAlreadyFailed)
                        && (existingPhase.isEmpty() || canUpgradeDownstream)) {
                    r.failurePhase = failurePhase;
                }
                if (!transportKind.isEmpty() && (!patchIsDownstream || !upstreamAlreadyFailed)
                        && (existingCause.isEmpty() || canUpgradeDownstream)) {
                    r.transportKind = transportKind;
                }
                if (!failureReason.isEmpty() && (!patchIsDownstream || !upstreamAlreadyFailed)
                        && (existingReason.isEmpty() || canUpgradeDownstream)) {
                    r.failureReason = failureReason;
                }
            }
        }
    }

    private static DeliveryPatch parseDeliveryPatch(String line) {
        if (line == null || !line.startsWith("{") || !line.contains("\"_patch\"")) return null;
        try {
            JSONObject o = new JSONObject(line);
            if (!"delivery".equals(o.optString("_patch"))) return null;
            String reqId = o.optString("requestId", "");
            int attempt = o.optInt("attempt", -1);
            if (reqId.isEmpty() || attempt < 0) return null;
            return new DeliveryPatch(reqId, attempt, o.optLong("t", 0L),
                    o.optString("deliveryStatus", ""), o.optInt("st", 0),
                    o.optString("err", ""), o.optString("failurePhase", ""),
                    o.optString("transportKind", ""), o.optString("failureReason", ""),
                    o.optString("bridgeStatus", ""));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String toDeliveryPatchJson(DeliveryPatch p) {
        JSONObject o = new JSONObject();
        try {
            o.put("_patch", "delivery");
            o.put("requestId", p.requestId);
            o.put("attempt", p.attempt);
            if (p.t > 0) o.put("t", p.t);
            if (!p.deliveryStatus.isEmpty()) o.put("deliveryStatus", shorten(p.deliveryStatus, 32));
            if (p.status >= 400) o.put("st", p.status);
            if (!p.err.isEmpty()) o.put("err", shorten(p.err, 256));
            if (!p.failurePhase.isEmpty()) o.put("failurePhase", shorten(p.failurePhase, 48));
            if (!p.transportKind.isEmpty()) o.put("transportKind", shorten(p.transportKind, 48));
            if (!p.failureReason.isEmpty()) o.put("failureReason", shorten(p.failureReason, 64));
            if (!p.bridgeStatus.isEmpty()) o.put("bridgeStatus", shorten(p.bridgeStatus, 32));
        } catch (Exception ignored) { }
        return o.toString();
    }

    private static final int APPEND_OK = 0;
    private static final int APPEND_FAILED_ROLLED_BACK = 1;
    private static final int APPEND_FAILED_UNCERTAIN = 2;

    private static boolean appendRawLine(String line) {
        return appendRawLineResult(line) != APPEND_FAILED_ROLLED_BACK;
    }

    private static int appendRawLineResult(String line) {
        if(baseDir==null)return APPEND_FAILED_ROLLED_BACK;
        long before=-1;
        try {
            if(writer==null||!monthKey(System.currentTimeMillis()).equals(currentMonth)||currentFile.length()>=maxFileBytes)openWriter();
            if(writer==null)throw new IOException("Ledger writer unavailable");
            if(gapsDirty)saveGaps();
            before=currentFile.length();
            if(line.length()>512*1024)throw new IOException("Ledger row size limit");
            writer.write(line);writer.write("\n");writer.flush();return APPEND_OK;
        } catch(Exception failure) {
            persistenceErrors++;closeWriter();boolean rolledBack=false;
            if(before>=0&&currentFile!=null)try{if(rollbackHook!=null)rolledBack=rollbackHook.rollback(currentFile,before);else try(RandomAccessFile file=new RandomAccessFile(currentFile,"rw")){file.setLength(before);rolledBack=file.length()==before;}}catch(Exception ignored){}
            if(before>=0&&!rolledBack){uncertainWrites++;return APPEND_FAILED_UNCERTAIN;}return APPEND_FAILED_ROLLED_BACK;
        }
    }

    private static File[] sortLedgerFiles(File[] found) {
        if (found == null) return new File[0];
        List<File> list = new ArrayList<>();
        for (File f : found) {
            if (f != null && f.getName().startsWith("ledger-") && f.getName().endsWith(".jsonl")) list.add(f);
        }
        list.sort((a, b) -> {
            String na = a.getName(), nb = b.getName();
            String ma = na.length() >= 13 ? na.substring(7, 13) : na;
            String mb = nb.length() >= 13 ? nb.substring(7, 13) : nb;
            int mc = ma.compareTo(mb);
            if (mc != 0) return mc;
            return Integer.compare(fileSequence(na), fileSequence(nb));
        });
        return list.toArray(new File[0]);
    }

    private static int fileSequence(String name) {
        int dash = name.indexOf('-', 7);
        if (dash < 0) return 0;
        try { return Integer.parseInt(name.substring(dash + 1, name.length() - 6)); }
        catch (NumberFormatException ignored) { return 0; }
    }

    private static final class BucketFilter {
        final int mod;
        final int rem;
        final int salt;
        final BucketFilter parent;
        BucketFilter(int mod, int rem, int salt, BucketFilter parent) {
            this.mod = mod; this.rem = rem; this.salt = salt; this.parent = parent;
        }
        boolean matches(String key) {
            if (parent != null && !parent.matches(key)) return false;
            if (mod <= 1) return true;
            int h = salt == 0 ? key.hashCode() : mixHash(key, salt);
            return (h & 0x7fffffff) % mod == rem;
        }
    }

    private static int mixHash(String s, int salt) {
        int h = 0x811c9dc5 ^ (salt * 0x9e3779b9);
        for (int i = 0; i < s.length(); i++) {
            h ^= s.charAt(i);
            h *= 0x01000193;
        }
        h ^= (h >>> 16);
        return h;
    }

    private static final class PatchScanResult {
        Map<String, DeliveryPatch> patches;
        boolean anyFileHasPatches;
        boolean overflowed;
        int inWindowLines;
    }

    private interface BoundedLineConsumer {
        /** Return false to stop scanning early. */
        boolean accept(String line);
    }

    /**
     * Fast 16KB buffered chunked line reader for bounded [0..prefix) ledger scans.
     * Avoids per-character synchronized BufferedReader.read() calls while enforcing
     * the exact byte prefix, EOF detection on truncated files, and 512KB line limit.
     */
    private static void forEachBoundedLine(File f, long prefix, BoundedLineConsumer consumer) throws IOException {
        final int maxLineChars = 512 * 1024;
        char[] cbuf = new char[16384];
        StringBuilder lineBuf = new StringBuilder(1024);
        boolean skipLf = false;
        try (InputStream raw = new FileInputStream(f);
             InputStream bounded = new java.io.FilterInputStream(raw) {
                 long left = prefix;
                 public int read() throws IOException {
                     if (left <= 0L) return -1;
                     int n = in.read();
                     if (n < 0) throw new EOFException("Ledger file shortened");
                     left--;
                     return n;
                 }
                 public int read(byte[] b, int off, int len) throws IOException {
                     if (len == 0) return 0;
                     if (left <= 0L) return -1;
                     int n = in.read(b, off, (int) Math.min(left, len));
                     if (n < 0) throw new EOFException("Ledger file shortened");
                     left -= n;
                     return n;
                 }
             };
             InputStreamReader reader = new InputStreamReader(new java.io.BufferedInputStream(bounded, 16384), "UTF-8")) {
            int n;
            while ((n = reader.read(cbuf, 0, cbuf.length)) != -1) {
                for (int p = 0; p < n; p++) {
                    char ch = cbuf[p];
                    if (skipLf) {
                        skipLf = false;
                        if (ch == '\n') continue;
                    }
                    if (ch == '\r' || ch == '\n') {
                        if (ch == '\r') skipLf = true;
                        if (lineBuf.length() > 0) {
                            String line = lineBuf.toString();
                            lineBuf.setLength(0);
                            if (!consumer.accept(line)) return;
                        }
                    } else {
                        if (lineBuf.length() >= maxLineChars) throw new IOException("Ledger line limit exceeded");
                        lineBuf.append(ch);
                    }
                }
            }
            if (lineBuf.length() > 0) {
                consumer.accept(lineBuf.toString());
            }
        }
    }

    private static final String AMBIGUOUS_KEY = "\0AMBIGUOUS";

    /** Fast timestamp extraction for standard toJsonLine rows; returns -1 on any ambiguity. */
    private static long fastExtractRowTimestamp(String trimmed) {
        int len = trimmed.length();
        if (len < 16 || !trimmed.startsWith("{\"t\":") || trimmed.charAt(len - 1) != '}' || trimmed.indexOf("\"prov\":") < 0) {
            return -1L;
        }
        int i = 5;
        long val = 0L;
        int digits = 0;
        while (i < len) {
            char c = trimmed.charAt(i);
            if (c >= '0' && c <= '9') {
                val = val * 10L + (c - '0');
                if (++digits > 18) return -1L;
                i++;
            } else if (c == ',' || c == '}') {
                return digits > 0 ? val : -1L;
            } else {
                return -1L;
            }
        }
        return -1L;
    }

    /** Fast requestId#attempt extraction for bucket filtering; returns null if no requestId, AMBIGUOUS_KEY on escapes/ambiguity. */
    private static String fastExtractRowKey(String trimmed) {
        int idx = trimmed.indexOf("\"requestId\":\"");
        if (idx < 0) {
            return trimmed.indexOf("\"requestId\"") >= 0 ? AMBIGUOUS_KEY : null;
        }
        int start = idx + 13;
        int end = start;
        int len = trimmed.length();
        while (end < len) {
            char c = trimmed.charAt(end);
            if (c == '\\') return AMBIGUOUS_KEY;
            if (c == '"') break;
            end++;
        }
        if (end >= len || end == start) return end == start ? null : AMBIGUOUS_KEY;
        String reqId = trimmed.substring(start, end);
        int attempt = 1;
        int aIdx = trimmed.indexOf("\"attempt\":");
        if (aIdx >= 0) {
            int p = aIdx + 10;
            while (p < len && trimmed.charAt(p) == ' ') p++;
            boolean neg = false;
            if (p < len && trimmed.charAt(p) == '-') { neg = true; p++; }
            int aVal = 0;
            int aDigits = 0;
            while (p < len) {
                char c = trimmed.charAt(p);
                if (c >= '0' && c <= '9') {
                    aVal = aVal * 10 + (c - '0');
                    if (++aDigits > 9) return AMBIGUOUS_KEY;
                    p++;
                } else if (c == ',' || c == '}' || c == ' ') {
                    break;
                } else {
                    return AMBIGUOUS_KEY;
                }
            }
            if (aDigits == 0) return AMBIGUOUS_KEY;
            attempt = neg ? -aVal : aVal;
        }
        return reqId + "#" + attempt;
    }

    private static boolean isFastBenignDeliveredPatchLine(String rawLine) {
        return rawLine.indexOf("\"deliveryStatus\":\"delivered\"") >= 0
                && rawLine.indexOf("\"st\":") < 0
                && rawLine.indexOf("\"err\":") < 0
                && rawLine.indexOf("\"failurePhase\":") < 0
                && rawLine.indexOf("\"transportKind\":") < 0
                && rawLine.indexOf("\"failureReason\":") < 0
                && rawLine.indexOf("\"bridgeStatus\":") < 0;
    }

    private static PatchScanResult scanPatches(File[] files, long[] lengths, long[] modified, LedgerRange[] ranges,
                                             List<DeliveryPatch> pendingPatches, long from, long through,
                                             BucketFilter filter, boolean checkDisk, boolean skipBenignDelivered) {
        final PatchScanResult res = new PatchScanResult();
        if (checkDisk) {
            for (int i = 0; i < files.length; i++) {
                File f = files[i];
                if (!f.getName().startsWith("ledger-") || !f.getName().endsWith(".jsonl")) continue;
                LedgerRange known = ranges[i];
                if (known != null && known.matches(lengths[i], modified[i])) {
                    if (!known.hasPatches) continue;
                    if (!known.hasUntimedPatches && (known.last < from || known.first > through)) continue;
                }
                final long prefix = lengths[i];
                try {
                    forEachBoundedLine(f, prefix, rawLine -> {
                        if (rawLine.indexOf("\"_patch\"") < 0) return true;
                        if (skipBenignDelivered && isFastBenignDeliveredPatchLine(rawLine)) {
                            res.anyFileHasPatches = true;
                            return true;
                        }
                        String trimmed = rawLine.trim();
                        if (filter != null) {
                            String fastKey = fastExtractRowKey(trimmed);
                            if (fastKey != null && fastKey != AMBIGUOUS_KEY && !filter.matches(fastKey)) {
                                res.anyFileHasPatches = true;
                                return true;
                            }
                        }
                        DeliveryPatch patch = parseDeliveryPatch(trimmed);
                        if (patch == null) return true;
                        res.anyFileHasPatches = true;
                        if (skipBenignDelivered && patch.isBenignDeliveredOnly()) return true;
                        if (patch.t > 0 && (patch.t < from || patch.t > through)) return true;
                        String key = patch.key();
                        if (filter != null && !filter.matches(key)) return true;
                        res.inWindowLines++;
                        if (res.overflowed) return true;
                        if (res.patches == null) res.patches = new LinkedHashMap<>();
                        if (res.patches.size() >= Math.max(1, patchCacheLimit) && !res.patches.containsKey(key)) {
                            res.overflowed = true;
                            res.patches = null;
                            return true;
                        }
                        res.patches.put(key, patch);
                        return true;
                    });
                } catch (Exception ignored) { }
            }
        }
        if (pendingPatches != null && !pendingPatches.isEmpty()) {
            for (DeliveryPatch patch : pendingPatches) {
                if (patch == null) continue;
                if (skipBenignDelivered && patch.isBenignDeliveredOnly()) continue;
                if (patch.t > 0 && (patch.t < from || patch.t > through)) continue;
                String key = patch.key();
                if (filter != null && !filter.matches(key)) continue;
                res.inWindowLines++;
                if (res.overflowed) continue;
                if (res.patches == null) res.patches = new LinkedHashMap<>();
                if (res.patches.size() >= Math.max(1, patchCacheLimit) && !res.patches.containsKey(key)) {
                    res.overflowed = true;
                    res.patches = null;
                    continue;
                }
                res.patches.put(key, patch);
            }
        }
        return res;
    }

    private static final class VisitResult {
        final long firstInTime;
        final boolean patchBucketOverflow;
        VisitResult(long firstInTime, boolean patchBucketOverflow) {
            this.firstInTime = firstInTime;
            this.patchBucketOverflow = patchBucketOverflow;
        }
    }

    private static long visitRows(long from, long through, RowVisitor visitor) {
        return visitRowsWithState(from, through, true, visitor).firstInTime;
    }

    private static VisitResult visitRowsWithState(long from, long through, RowVisitor visitor) {
        return visitRowsWithState(from, through, false, visitor);
    }

    private static VisitResult visitRowsWithState(long from, long through, boolean failurePatchesOnly, RowVisitor visitor) {
        final boolean skipBenignDelivered = failurePatchesOnly && patchCacheLimit == MAX_PATCH_CACHE;
        final File[] files;
        final long[] lengths, modified;
        final LedgerRange[] ranges;
        final List<Row> pending;
        final List<DeliveryPatch> pendingPatches;
        final long scanGeneration;
        final boolean checkPatches;
        synchronized (LOCK) {
            files = sortLedgerFiles(baseDir == null ? null : baseDir.listFiles());
            lengths = new long[files.length];
            modified = new long[files.length];
            ranges = new LedgerRange[files.length];
            for (int i = 0; i < files.length; i++) {
                File file = files[i];
                lengths[i] = file.length();
                modified[i] = file.lastModified();
                if (!file.equals(currentFile)) ranges[i] = fileRanges.get(file);
            }
            pending = new ArrayList<>(unpersisted);
            pendingPatches = unpersistedPatches.isEmpty() ? Collections.emptyList() : new ArrayList<>(unpersistedPatches.values());
            scanGeneration = generation;
            checkPatches = ledgerMayHavePatches;
        }

        PatchScanResult initialScan = null;
        int buckets = 1;
        if (checkPatches || !pendingPatches.isEmpty()) {
            initialScan = scanPatches(files, lengths, modified, ranges, pendingPatches, from, through, null, checkPatches, skipBenignDelivered);
            if (!initialScan.anyFileHasPatches && pendingPatches.isEmpty()) {
                synchronized (LOCK) {
                    if (generation == scanGeneration && unpersisted.isEmpty() && unpersistedPatches.isEmpty()) {
                        ledgerMayHavePatches = false;
                    }
                }
            }
            if (initialScan.overflowed) {
                int targetPerBucket = Math.max(1, Math.max(1, patchCacheLimit) / 2);
                buckets = Math.max(2, (initialScan.inWindowLines + targetPerBucket - 1) / targetPerBucket);
            }
        }

        long bad=0,errors=0,first=Long.MAX_VALUE,firstInTime=Long.MAX_VALUE;
        boolean[] metadataDone = {false};
        boolean[] patchOverflow = {false};
        if (buckets == 1) {
            long[] stats = visitFilesForBucket(files, lengths, modified, ranges, scanGeneration, from, through, visitor,
                    initialScan == null ? null : initialScan.patches, null, true, new long[]{bad, errors, first, firstInTime});
            if (stats != null) {
                bad = stats[0]; errors = stats[1]; first = stats[2]; firstInTime = stats[3];
            }
            metadataDone[0] = true;
        } else {
            long[] stats = {bad, errors, first, firstInTime};
            for (int bucket = 0; bucket < buckets; bucket++) {
                BucketFilter filter = new BucketFilter(buckets, bucket, 0, null);
                visitBucketNode(files, lengths, modified, ranges, scanGeneration, from, through, visitor,
                        pendingPatches, checkPatches, skipBenignDelivered, filter, bucket == 0, 1, metadataDone, stats, patchOverflow);
            }
            bad = stats[0]; errors = stats[1]; first = stats[2]; firstInTime = stats[3];
        }
        Map<String, DeliveryPatch> pendingPatchMap = null;
        if (!pendingPatches.isEmpty() && !pending.isEmpty()) {
            pendingPatchMap = new LinkedHashMap<>();
            for (DeliveryPatch p : pendingPatches) {
                if (p != null && !(skipBenignDelivered && p.isBenignDeliveredOnly())) pendingPatchMap.put(p.key(), p);
            }
        }
        for (Row r : pending) {
            if (pendingPatchMap != null && r.requestId != null && !r.requestId.isEmpty()) {
                DeliveryPatch p = pendingPatchMap.get(r.requestId + "#" + r.attempt);
                if (p != null) p.apply(r);
            }
            first = Math.min(first, r.t);
            if (r.t <= through) firstInTime = Math.min(firstInTime, r.t);
            if (r.t >= from && r.t <= through) visitor.accept(r);
        }
        synchronized (LOCK) {
            if (generation == scanGeneration) {
                invalidLines=bad;readErrors=errors;firstTimestamp=Math.min(firstTimestamp,first);
            }
        }
        return new VisitResult(firstInTime, patchOverflow[0]);
    }

    private static void visitBucketNode(File[] files, long[] lengths, long[] modified, LedgerRange[] ranges,
                                        long scanGeneration, long from, long through, RowVisitor visitor,
                                        List<DeliveryPatch> pendingPatches, boolean checkPatches, boolean skipBenignDelivered,
                                        BucketFilter filter, boolean includeLegacy, int depth,
                                        boolean[] metadataDone, long[] stats, boolean[] patchOverflow) {
        PatchScanResult scan = scanPatches(files, lengths, modified, ranges, pendingPatches, from, through, filter, checkPatches, skipBenignDelivered);
        if (scan.overflowed && depth <= Math.max(0, patchBucketDepthLimit)) {
            int fanout = 4;
            for (int sub = 0; sub < fanout; sub++) {
                BucketFilter child = new BucketFilter(fanout, sub, depth, filter);
                visitBucketNode(files, lengths, modified, ranges, scanGeneration, from, through, visitor,
                        pendingPatches, checkPatches, skipBenignDelivered, child, includeLegacy && sub == 0, depth + 1, metadataDone, stats, patchOverflow);
            }
            return;
        }
        if (scan.overflowed) patchOverflow[0] = true;
        boolean trackMeta = !metadataDone[0];
        if (trackMeta) metadataDone[0] = true;
        long[] res = visitFilesForBucket(files, lengths, modified, ranges, scanGeneration, from, through, visitor,
                scan.patches, filter, includeLegacy, trackMeta ? stats : null);
        if (trackMeta && res != null) {
            System.arraycopy(res, 0, stats, 0, 4);
        }
    }

    private static long[] visitFilesForBucket(File[] files, long[] lengths, long[] modified, LedgerRange[] ranges,
                                              long scanGeneration, long from, long through, RowVisitor visitor,
                                              Map<String, DeliveryPatch> patches, BucketFilter filter,
                                              boolean includeLegacy, long[] outStats) {
        long bad = outStats != null ? outStats[0] : 0;
        long errors = outStats != null ? outStats[1] : 0;
        long first = outStats != null ? outStats[2] : Long.MAX_VALUE;
        long firstInTime = outStats != null ? outStats[3] : Long.MAX_VALUE;
        boolean trackMetadata = outStats != null;
        for (int i = 0; i < files.length; i++) {
            File f = files[i];
            if (!f.getName().startsWith("ledger-") || !f.getName().endsWith(".jsonl")) continue;
            final long prefix = lengths[i];
            LedgerRange known = ranges[i];
            if (known != null && known.matches(prefix, modified[i]) && (known.last < from || known.first > through)) {
                if (trackMetadata) {
                    first = Math.min(first, known.first);
                    if (known.first <= through) firstInTime = Math.min(firstInTime, known.first);
                }
                continue;
            }
            final long[] fileFirstRef = {Long.MAX_VALUE};
            final long[] fileLastRef = {Long.MIN_VALUE};
            final long[] badRef = {bad};
            final long[] firstInTimeRef = {firstInTime};
            final long badBefore = bad;
            final boolean[] fileHasPatchesRef = {false};
            final boolean[] fileHasUntimedPatchesRef = {false};
            try {
                forEachBoundedLine(f, prefix, rawLine -> {
                    String trimmed = rawLine.trim();
                    if (trimmed.isEmpty()) return true;
                    if (rawLine.indexOf("\"_patch\"") >= 0) {
                        DeliveryPatch patch = parseDeliveryPatch(trimmed);
                        if (patch != null) {
                            fileHasPatchesRef[0] = true;
                            if (patch.t > 0) {
                                if (trackMetadata) {
                                    fileFirstRef[0] = Math.min(fileFirstRef[0], patch.t);
                                    fileLastRef[0] = Math.max(fileLastRef[0], patch.t);
                                }
                            } else {
                                fileHasUntimedPatchesRef[0] = true;
                            }
                            return true;
                        }
                    }
                    long fastT = fastExtractRowTimestamp(trimmed);
                    if (fastT > 0L && (fastT < from || fastT > through)) {
                        if (trackMetadata) {
                            fileFirstRef[0] = Math.min(fileFirstRef[0], fastT);
                            if (fastT <= through) firstInTimeRef[0] = Math.min(firstInTimeRef[0], fastT);
                            fileLastRef[0] = Math.max(fileLastRef[0], fastT);
                        }
                        return true;
                    }
                    if (filter != null && !trackMetadata) {
                        String fastKey = fastExtractRowKey(trimmed);
                        if (fastKey != AMBIGUOUS_KEY) {
                            boolean inBucketFast = fastKey == null ? includeLegacy : filter.matches(fastKey);
                            if (!inBucketFast) return true;
                        }
                    }
                    Row r = parse(trimmed);
                    if (r == null || r.t <= 0) { if (trackMetadata) badRef[0]++; return true; }
                    if (trackMetadata) {
                        fileFirstRef[0] = Math.min(fileFirstRef[0], r.t);
                        if (r.t <= through) firstInTimeRef[0] = Math.min(firstInTimeRef[0], r.t);
                        fileLastRef[0] = Math.max(fileLastRef[0], r.t);
                    }
                    if (r.t < from || r.t > through) return true;
                    String rowKey = (r.requestId == null || r.requestId.isEmpty()) ? null : (r.requestId + "#" + r.attempt);
                    boolean inBucket = filter == null ? true : (rowKey == null ? includeLegacy : filter.matches(rowKey));
                    if (!inBucket) return true;
                    if (patches != null && rowKey != null) {
                        DeliveryPatch p = patches.get(rowKey);
                        if (p != null) p.apply(r);
                    }
                    visitor.accept(r);
                    return true;
                });
                bad = badRef[0];
                firstInTime = firstInTimeRef[0];
                if (trackMetadata && bad == badBefore) synchronized (LOCK) {
                    if (generation == scanGeneration && !f.equals(currentFile) && f.length() == prefix && f.lastModified() == modified[i]) {
                        if (fileRanges.size() >= MAX_FILE_RANGES && !fileRanges.containsKey(f))
                            fileRanges.remove(fileRanges.keySet().iterator().next());
                        fileRanges.put(f, new LedgerRange(prefix, modified[i], fileFirstRef[0], fileLastRef[0], fileHasPatchesRef[0], fileHasUntimedPatchesRef[0]));
                    }
                }
            } catch (Exception e) {
                bad = badRef[0];
                firstInTime = firstInTimeRef[0];
                if (trackMetadata) errors++;
            }
            if (trackMetadata) first = Math.min(first, fileFirstRef[0]);
        }
        return trackMetadata ? new long[]{bad, errors, first, firstInTime} : null;
    }
    private static long estimate(Row r){if(r.ledgerEstimate>0)return r.ledgerEstimate;long n=768;for(String v:new String[]{r.prov,r.model,r.req,r.err,r.ep,r.session,r.requestId,r.credentialId,r.accountId,r.failureKind,r.upstreamErrorCode,r.upstreamRetryAfter,r.failurePhase,r.transportKind,r.lastSseEvent,r.failureReason})if(v!=null)n+=2L*v.length();if(r.diagnostics!=null)n+=2L*r.diagnostics.json().toString().length();if(r.callEvidence!=null)n+=2L*r.callEvidence.json().toString().length();r.ledgerEstimate=n;return n;}
    private static void retain(Row r){
        long cutoff=System.currentTimeMillis()-MEMORY_DAYS*86400000L;
        for(java.util.Iterator<Map.Entry<String,List<Row>>> it=DAYS.entrySet().iterator();it.hasNext();){List<Row> rows=it.next().getValue();for(java.util.Iterator<Row> q=rows.iterator();q.hasNext();){Row old=q.next();if(old.t<cutoff){retainedBytes-=estimate(old);q.remove();cacheEvictions++;}}if(rows.isEmpty())it.remove();}
        if(r.t<cutoff)return;bucket(r.t).add(r);retainedBytes+=estimate(r);
        for(;;){int count=0;Row oldest=null;List<Row> source=null;for(List<Row> rows:DAYS.values()){count+=rows.size();for(Row old:rows)if(oldest==null||old.t<oldest.t){oldest=old;source=rows;}}
            if(count<=MAX_RETAINED_ROWS&&retainedBytes<=MAX_RETAINED_BYTES)break;source.remove(oldest);retainedBytes-=estimate(oldest);cacheEvictions++;}
        DAYS.values().removeIf(List::isEmpty);
    }
    private static final class LostBucket {
        final Totals totals = new Totals();
        final HeatCounts heat = new HeatCounts();
        long rows, min = Long.MAX_VALUE, max;
        boolean tokensRecorded;

        void add(Row row) {
            totals.add(row);
            heat.add(row);
            tokensRecorded |= row.countTokens();
            rows++;
            min = Math.min(min, row.t);
            max = Math.max(max, row.t);
        }
    }
    private static void queue(Row r){unpersisted.add(r);pendingBytes+=estimate(r);
        while(unpersisted.size()>MAX_PENDING_ROWS||pendingBytes>MAX_PENDING_BYTES){Row lost=unpersisted.remove(0);pendingBytes-=estimate(lost);droppedPendingRows++;gapsDirty=true;long hour=lost.t/3600000L;
            LostBucket bucket=lostHours.get(hour);if(bucket==null){if(lostHours.size()>=2048){Long first=lostHours.keySet().iterator().next();aggregateOverflowRows+=lostHours.remove(first).rows;}bucket=new LostBucket();lostHours.put(hour,bucket);}bucket.add(lost);}
    }
    private static JSONObject rawTotals(Totals t)throws Exception {JSONObject out=new JSONObject();for(java.lang.reflect.Field f:Totals.class.getFields())if(f.getType()==long.class)out.put(f.getName(),f.getLong(t));return out;}
    private static Totals restoreTotals(JSONObject raw)throws Exception {Totals t=new Totals();for(java.lang.reflect.Field f:Totals.class.getFields())if(f.getType()==long.class){Object n=raw.opt(f.getName());if(!(n instanceof Number))throw new IOException("Invalid aggregate");f.setLong(t,((Number)n).longValue());}return t;}
    private static void saveGaps(){
        if(baseDir==null)return;
        try {JSONArray hours=new JSONArray();for(Map.Entry<Long,LostBucket> e:lostHours.entrySet()){LostBucket b=e.getValue();hours.put(new JSONObject().put("hour",e.getKey()).put("min",b.min).put("max",b.max).put("rows",b.rows).put("totals",rawTotals(b.totals)));}
            JSONObject state=new JSONObject().put("schema",1).put("dropped",droppedPendingRows).put("overflow",aggregateOverflowRows).put("uncertain",gapStateUncertain).put("hours",hours);
            AtomicConfigFile.write(new File(baseDir,"ledger-gaps.json"),state.toString());gapsDirty=false;
        }catch(Exception e){persistenceErrors++;}
    }
    private static void loadGaps(){
        File saved=new File(baseDir,"ledger-gaps.json");if(!saved.exists())return;
        try {JSONObject state=new JSONObject(BoundedResponse.readUtf8(new FileInputStream(saved),2*1024*1024,3000));if(state.optInt("schema")!=1)throw new IOException("Unknown aggregate schema");JSONArray hours=state.getJSONArray("hours");if(hours.length()>2048)throw new IOException("Aggregate capacity exceeded");
            Map<Long,LostBucket> loaded=new LinkedHashMap<>();for(int i=0;i<hours.length();i++){JSONObject item=hours.getJSONObject(i);LostBucket b=new LostBucket();b.min=item.getLong("min");b.max=item.getLong("max");b.rows=item.getLong("rows");b.totals.merge(restoreTotals(item.getJSONObject("totals")));b.heat.input=b.totals.input;b.heat.output=b.totals.output;b.heat.requests=b.totals.requests;b.heat.failed=b.totals.failed;b.heat.attempts=b.totals.attempts;b.heat.attemptFailed=b.totals.attemptFailed;loaded.put(item.getLong("hour"),b);}
            lostHours.putAll(loaded);droppedPendingRows=state.getLong("dropped");aggregateOverflowRows=state.getLong("overflow");gapStateUncertain=state.optBoolean("uncertain");
        }catch(Exception bad){persistenceErrors++;gapStateUncertain=true;}
    }
    private static boolean append(Row r){
        boolean ok = appendRawLine(toJsonLine(r));
        if (ok) r.ledgerPersisted = true;
        return ok;
    }
    private static String limitedKey(Map<?,?> map,String key){return map.containsKey(key)||map.size()<1024?key:"（其它：分组容量限制）";}
    private static final class FilteredRowsResult {
        final List<Row> rows;
        final boolean patchBucketOverflow;
        FilteredRowsResult(List<Row> rows, boolean patchBucketOverflow) {
            this.rows = rows;
            this.patchBucketOverflow = patchBucketOverflow;
        }
    }
    static final class QueryRows {
        final JSONArray rows;
        final boolean patchBucketOverflow;
        QueryRows(JSONArray rows, boolean patchBucketOverflow) {
            this.rows = rows;
            this.patchBucketOverflow = patchBucketOverflow;
        }
    }
    private static final class SequencedRow {
        final Row row;
        final long seq;
        SequencedRow(Row row, long seq) { this.row = row; this.seq = seq; }
    }
    private static int compareSequencedAsc(SequencedRow a, SequencedRow b) {
        int c = Long.compare(a.row.t, b.row.t);
        return c != 0 ? c : Long.compare(a.seq, b.seq);
    }
    /** Hydrates delivery patches for a small bounded set of rows (<=1000) without ever overflowing patchCacheLimit. */
    private static void applyTargetedPatchesForRows(List<Row> rows, File[] files, long[] lengths, List<DeliveryPatch> pendingPatches) {
        if (rows == null || rows.isEmpty()) return;
        final Map<String, List<Row>> byKey = new LinkedHashMap<>();
        for (Row r : rows) {
            if (r == null || r.requestId == null || r.requestId.isEmpty()) continue;
            String k = r.requestId + "#" + r.attempt;
            byKey.computeIfAbsent(k, ignored -> new ArrayList<>(1)).add(r);
        }
        if (byKey.isEmpty()) return;
        final Map<String, DeliveryPatch> matched = new LinkedHashMap<>();
        if (files != null && lengths != null) {
            for (int i = 0; i < files.length; i++) {
                File f = files[i];
                if (!f.getName().startsWith("ledger-") || !f.getName().endsWith(".jsonl")) continue;
                try {
                    forEachBoundedLine(f, lengths[i], rawLine -> {
                        if (rawLine.indexOf("\"_patch\"") < 0) return true;
                        String trimmed = rawLine.trim();
                        String fk = fastExtractRowKey(trimmed);
                        if (fk != null && fk != AMBIGUOUS_KEY && !byKey.containsKey(fk)) return true;
                        DeliveryPatch patch = parseDeliveryPatch(trimmed);
                        if (patch != null && byKey.containsKey(patch.key())) {
                            matched.put(patch.key(), patch);
                        }
                        return true;
                    });
                } catch (Exception ignored) { }
            }
        }
        if (pendingPatches != null) {
            for (DeliveryPatch p : pendingPatches) {
                if (p != null && byKey.containsKey(p.key())) matched.put(p.key(), p);
            }
        }
        for (Map.Entry<String, DeliveryPatch> e : matched.entrySet()) {
            List<Row> targets = byKey.get(e.getKey());
            if (targets != null) {
                for (Row r : targets) e.getValue().apply(r);
            }
        }
    }

    private static List<Row> newest(long from,long through,int limit){return newestFiltered(from,through,limit,false,null);}
    private static FilteredRowsResult newestFilteredWithState(long from,long through,int limit,boolean failedOnly,String providerFilter){
        final int cap=Math.max(1,limit);
        final String provMatch=providerFilter==null?null:providerFilter.trim();
        // Fast reverse-chronological path for unbounded recent-sessions queries in production:
        // scans newest files first and skips archives only when their scanned time bounds prove it safe,
        // and resolves patches only for the <=cap winning rows (never hits patchCacheLimit overflow).
        if (from == Long.MIN_VALUE && through == Long.MAX_VALUE && !failedOnly
                && (provMatch == null || provMatch.isEmpty()) && patchCacheLimit == MAX_PATCH_CACHE) {
            final File[] files;
            final long[] lengths, modified;
            final LedgerRange[] ranges;
            final List<Row> pending;
            final List<DeliveryPatch> pendingPatches;
            final File activeFile;
            synchronized (LOCK) {
                files = sortLedgerFiles(baseDir == null ? null : baseDir.listFiles());
                lengths = new long[files.length];
                modified = new long[files.length];
                ranges = new LedgerRange[files.length];
                activeFile = currentFile;
                for (int i = 0; i < files.length; i++) {
                    File file = files[i];
                    lengths[i] = file.length();
                    modified[i] = file.lastModified();
                    if (!file.equals(activeFile)) ranges[i] = fileRanges.get(file);
                }
                pending = new ArrayList<>(unpersisted);
                pendingPatches = unpersistedPatches.isEmpty() ? Collections.emptyList() : new ArrayList<>(unpersistedPatches.values());
            }
            final java.util.PriorityQueue<SequencedRow> heap = new java.util.PriorityQueue<>(cap, UsageLedger::compareSequencedAsc);
            final long[] seq = {((long) files.length + 1) << 32};
            for (Row r : pending) {
                SequencedRow sr = new SequencedRow(r, ++seq[0]);
                if (heap.size() < cap) heap.add(sr);
                else if (compareSequencedAsc(sr, heap.peek()) > 0) { heap.poll(); heap.add(sr); }
            }
            for (int i = files.length - 1; i >= 0; i--) {
                File f = files[i];
                if (!f.getName().startsWith("ledger-") || !f.getName().endsWith(".jsonl")) continue;
                if (heap.size() >= cap) {
                    long minKept = heap.peek().row.t;
                    LedgerRange known = ranges[i];
                    if (known != null && known.matches(lengths[i], modified[i]) && known.last < minKept) continue;

                }
                seq[0] = ((long) i + 1) << 32;
                try {
                    forEachBoundedLine(f, lengths[i], rawLine -> {
                        if (rawLine.indexOf("\"_patch\"") >= 0) return true;
                        String trimmed = rawLine.trim();
                        if (trimmed.isEmpty()) return true;
                        if (heap.size() >= cap) {
                            long fastT = fastExtractRowTimestamp(trimmed);
                            if (fastT > 0L && fastT < heap.peek().row.t) return true;
                        }
                        Row r = parse(trimmed);
                        if (r == null || r.t <= 0L) return true;
                        SequencedRow sr = new SequencedRow(r, ++seq[0]);
                        if (heap.size() < cap) heap.add(sr);
                        else if (compareSequencedAsc(sr, heap.peek()) > 0) { heap.poll(); heap.add(sr); }
                        return true;
                    });
                } catch (Exception ignored) { }
            }
            List<SequencedRow> sorted = new ArrayList<>(heap);
            sorted.sort((a, b) -> compareSequencedAsc(b, a));
            List<Row> out = new ArrayList<>(sorted.size());
            for (SequencedRow sr : sorted) out.add(sr.row);
            applyTargetedPatchesForRows(out, files, lengths, pendingPatches);
            return new FilteredRowsResult(out, false);
        }
        final java.util.PriorityQueue<SequencedRow> heap=new java.util.PriorityQueue<>(cap,UsageLedger::compareSequencedAsc);
        final long[] seq={0L};
        VisitResult visit = visitRowsWithState(from,through,false,r->{
            if(failedOnly && !r.failed())return;
            if(provMatch!=null && !provMatch.isEmpty() && !provMatch.equalsIgnoreCase(r.prov))return;
            SequencedRow sr=new SequencedRow(r,++seq[0]);
            if(heap.size()<cap)heap.add(sr);else if(compareSequencedAsc(sr,heap.peek())>0){heap.poll();heap.add(sr);}
        });
        List<SequencedRow> sorted=new ArrayList<>(heap);
        sorted.sort((a,b)->compareSequencedAsc(b,a));
        List<Row> out=new ArrayList<>(sorted.size());
        for(SequencedRow sr:sorted)out.add(sr.row);
        return new FilteredRowsResult(out, visit.patchBucketOverflow);
    }
    private static List<Row> newestFiltered(long from,long through,int limit,boolean failedOnly,String providerFilter){
        return newestFilteredWithState(from,through,limit,failedOnly,providerFilter).rows;
    }
    private static JSONObject storageState(){synchronized(LOCK){return new JSONObject().put("retainedRows",DAYS.values().stream().mapToInt(List::size).sum()).put("retainedBytes",retainedBytes).put("pendingRows",unpersisted.size()).put("pendingBytes",pendingBytes).put("pendingPatches",unpersistedPatches.size()).put("droppedPendingRows",droppedPendingRows).put("aggregateOverflowRows",aggregateOverflowRows).put("cacheEvictions",cacheEvictions).put("complete",!gapStateUncertain&&droppedPendingRows==0&&uncertainWrites==0&&readErrors==0&&invalidLines==0&&unpersisted.isEmpty()&&unpersistedPatches.isEmpty());}}

    private static List<Row> bucket(long t) {
        String k = dayKey(t);
        List<Row> l = DAYS.get(k);
        if (l == null) {
            l = new ArrayList<Row>();
            DAYS.put(k, l);
        }
        return l;
    }

    // ---------------------------------------------------------------- 写入

    public static void record(Row r) {
        if (r == null) return;
        RequestDiagnostics.freeze(r);
        CallEvidence.freeze(r);
        r.diagnosticObservation = null;
        r.callObservation = null;
        r.err = scrubTextTokens(r.err);
        r.upstreamErrorCode = scrubCodeTokens(r.upstreamErrorCode);
        r.activeSecrets = null;
        if (r.recentUsageLease != null) r.recentUsageLease.complete(r);
        if (r.accountRoutingLease != null) r.accountRoutingLease.complete(r);
        if (r.t <= 0) r.t = System.currentTimeMillis();
        if (r.hour < 0) {
            java.util.Calendar c = java.util.Calendar.getInstance();
            c.setTimeInMillis(r.t);
            r.hour = c.get(java.util.Calendar.HOUR_OF_DAY);
        }
        synchronized (LOCK) {
            while (initializing) {
                try { LOCK.wait(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
            }
            // Retry only records proven absent after rollback. Confirmed writes leave the queue.
            while(!unpersisted.isEmpty()){
                Row pending=unpersisted.get(0);if(!append(pending))break;
                unpersisted.remove(0);pendingBytes-=estimate(pending);
            }
            flushPendingPatchesLocked();
            if(!append(r))queue(r);retain(r);
            ledgerMutationSeq++;
        }
        // Notify owning gateway instance directly outside LOCK without touching global StatsHooks used by tests,
        // and clear transient references immediately so static cache rows never pin server/request state.
        GatewayServer srv = r.liveServer;
        boolean shouldNotify = srv != null && !r.liveSynced;
        if (shouldNotify) r.liveSynced = true;
        try {
            if (shouldNotify) srv.onLedgerRowRecorded(r);
        } catch (Throwable ignored) {
        } finally {
            r.liveServer = null;
            r.entryCounted = null;
        }
        // 顺带把老的实时计数器续上，老的 /api/quota 不至于变空
        try {
            StatsHooks.onRow(r);
        } catch (Throwable ignored) {
        }
    }

    private static void queuePatchLocked(DeliveryPatch patch) {
        if (patch == null || patch.requestId.isEmpty()) return;
        String key = patch.key();
        if (unpersistedPatches.containsKey(key)) {
            unpersistedPatches.remove(key);
        } else if (unpersistedPatches.size() >= MAX_PENDING_PATCHES) {
            String oldest = unpersistedPatches.keySet().iterator().next();
            unpersistedPatches.remove(oldest);
            droppedPendingRows++;
            gapStateUncertain = true;
            gapsDirty = true;
        }
        unpersistedPatches.put(key, patch);
    }

    private static void flushPendingPatchesLocked() {
        if (unpersistedPatches.isEmpty()) return;
        java.util.Iterator<Map.Entry<String, DeliveryPatch>> it = unpersistedPatches.entrySet().iterator();
        while (it.hasNext()) {
            DeliveryPatch pending = it.next().getValue();
            if (appendRawLineResult(toDeliveryPatchJson(pending)) != APPEND_OK) break;
            it.remove();
        }
    }

    /** Flushes any queued rows or delivery patches whose previous append failed. */
    public static void flushPending() {
        synchronized (LOCK) {
            if (baseDir == null) return;
            boolean changed = false;
            while (!unpersisted.isEmpty()) {
                Row pending = unpersisted.get(0);
                if (!append(pending)) break;
                unpersisted.remove(0);
                pendingBytes -= estimate(pending);
                changed = true;
            }
            int beforePatches = unpersistedPatches.size();
            flushPendingPatchesLocked();
            if (changed || unpersistedPatches.size() != beforePatches) ledgerMutationSeq++;
        }
    }

    /** Settles delivery outcome for a row whose ledger record may already be frozen/persisted. */
    public static void settleDelivery(Row r, boolean delivered, int finalStatus, String error,
                                      String failurePhase, String transportKind, String failureReason) {
        settleDelivery(r, delivered, finalStatus, error, failurePhase, transportKind, failureReason, "");
    }

    /** Settles delivery and optional conversion status for an already frozen/persisted row. */
    public static void settleDelivery(Row r, boolean delivered, int finalStatus, String error,
                                      String failurePhase, String transportKind, String failureReason, String bridgeStatus) {
        if (r == null) return;
        boolean conversionPatch = "conversion".equals(failurePhase) || "failed".equals(bridgeStatus);
        String safeErr = (delivered && !conversionPatch) ? "" : scrubTextTokens(error == null ? "" : error);
        String nextDelivery = delivered ? "delivered" : (finalStatus == 499 || finalStatus == 504 ? "cancelled" : "failed");
        String phase = (delivered && !conversionPatch) ? "" : (failurePhase == null || failurePhase.isEmpty() ? "downstream_delivery" : failurePhase);
        String tr = (delivered && !conversionPatch) ? "" : (transportKind == null || transportKind.isEmpty() ? (finalStatus == 499 || finalStatus == 504 ? "cancelled" : "downstream") : transportKind);
        String reason = (delivered && !conversionPatch) ? "" : (failureReason == null || failureReason.isEmpty() ? (finalStatus == 499 || finalStatus == 504 ? "downstream_cancelled" : "downstream_write_failed") : failureReason);
        String bStatus = bridgeStatus == null ? "" : bridgeStatus;
        synchronized (LOCK) {
            if (delivered && !conversionPatch && r.failed()) return;
            DeliveryPatch patch = new DeliveryPatch(
                    r.requestId == null ? "" : r.requestId, r.attempt, r.t,
                    nextDelivery, (delivered && !conversionPatch) ? 0 : (finalStatus >= 400 ? finalStatus : 502),
                    safeErr, phase, tr, reason, bStatus);
            patch.apply(r);
            invalidateArchiveHeatFor(patch);
            if (r.ledgerPersisted && !patch.requestId.isEmpty()) {
                ledgerMayHavePatches = true;
                flushPendingPatchesLocked();
                if (!unpersistedPatches.isEmpty() || appendRawLineResult(toDeliveryPatchJson(patch)) != APPEND_OK) {
                    queuePatchLocked(patch);
                }
            }
            ledgerMutationSeq++;
        }
    }

    /** Settles downstream SSE error delivery status for an already-failed row without altering failure attribution. */
    public static void settleUpstreamErrorDelivery(Row r, boolean delivered) {
        if (r == null) return;
        String nextDelivery = delivered ? "delivered" : "failed";
        String nextBridge = (r.bridgeStatus == null || r.bridgeStatus.isEmpty()) ? "upstream_aborted" : "";
        synchronized (LOCK) {
            DeliveryPatch patch = new DeliveryPatch(
                    r.requestId == null ? "" : r.requestId, r.attempt, r.t,
                    nextDelivery, 0, "", "", "", "",
                    nextBridge.isEmpty() ? "upstream_aborted" : nextBridge);
            patch.apply(r);
            invalidateArchiveHeatFor(patch);
            if (r.ledgerPersisted && !patch.requestId.isEmpty()) {
                ledgerMayHavePatches = true;
                flushPendingPatchesLocked();
                if (!unpersistedPatches.isEmpty() || appendRawLineResult(toDeliveryPatchJson(patch)) != APPEND_OK) {
                    queuePatchLocked(patch);
                }
            }
            ledgerMutationSeq++;
        }
    }

    /** 让 GatewayServer 把老的 totalRequests/totalTokens 计数器同步上（可选） */
    public interface Hooks {
        void onRow(Row r);
    }

    private static volatile Hooks hooks;

    public static void setHooks(Hooks h) {
        hooks = h;
    }

    private static final class StatsHooks {
        static void onRow(Row r) {
            Hooks h = hooks;
            if (h != null) h.onRow(r);
        }
    }

    static String scrubTextTokens(String s) {
        if (s == null || s.isEmpty()) return s == null ? "" : s;
        String out = s.replaceAll("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]{8,}", "$1[REDACTED]");
        out = out.replaceAll("\\bsk-[A-Za-z0-9_-]{8,}", "[REDACTED]");
        out = out.replaceAll("\\beyJ[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9_-]{6,}(?:\\.[A-Za-z0-9_-]*)?", "[REDACTED]");
        out = out.replaceAll("(?i)([?&](?:key|api_key|apikey|token|access_token|refresh_token|secret|password|auth)=)[^&\\s\"'<>]+", "$1[REDACTED]");
        return out;
    }

    static String scrubCodeTokens(String c) {
        if (c == null || c.isEmpty()) return "";
        String scrubbed = scrubTextTokens(c).trim();
        if (scrubbed.contains("[REDACTED]") || scrubbed.startsWith("sk-") || scrubbed.startsWith("eyJ")) return "";
        return scrubbed;
    }

    private static String toJsonLine(Row r) {
        JSONObject o = new JSONObject();
        try {
            if(r.diagnostics!=null) o.put("diagnostics",r.diagnostics.json());
            if(r.callEvidence!=null)o.put("callEvidence",r.callEvidence.json());
            if(r.workBuddyFailure!=null)o.put("workBuddyFailure",r.workBuddyFailure.json());
            if (!r.isLegacy()) {
                o.put("requestId", r.requestId); o.put("attempt", r.attempt); o.put("terminal", r.terminal);
                if (r.credentialId != null && !r.credentialId.isEmpty()) o.put("credentialId", r.credentialId);
                if (r.accountId != null && !r.accountId.isEmpty()) o.put("accountId", r.accountId);
                o.put("usageSource", r.effectiveUsageSource());
                o.put("outboundAt",r.outboundAt); o.put("queuedMs",r.queuedMs);
                o.put("failureKind",r.failureKind); o.put("upstreamErrorCode",r.upstreamErrorCode); o.put("upstreamRetryAfter",r.upstreamRetryAfter);
                if (r.failurePhase != null && !r.failurePhase.isEmpty()) o.put("failurePhase", r.failurePhase);
                if (r.transportKind != null && !r.transportKind.isEmpty()) o.put("transportKind", r.transportKind);
                if (r.upstreamHttpStatus > 0) o.put("upstreamHttpStatus", r.upstreamHttpStatus);
                if (r.lastSseEvent != null && !r.lastSseEvent.isEmpty()) o.put("lastSseEvent", shorten(r.lastSseEvent, 64));
                if (r.sseTerminal != null) o.put("sseTerminal", r.sseTerminal.booleanValue());
                if (r.failureReason != null && !r.failureReason.isEmpty()) o.put("failureReason", shorten(r.failureReason, 64));
                if (r.bridgeStatus != null && !r.bridgeStatus.isEmpty()) o.put("bridgeStatus", shorten(r.bridgeStatus, 32));
                if (r.deliveryStatus != null && !r.deliveryStatus.isEmpty()) o.put("deliveryStatus", shorten(r.deliveryStatus, 32));
                o.put("inputKnown", r.inputKnown); o.put("outputKnown", r.outputKnown);
                if (r.cacheInputTokens >= 0 && !"partial".equals(r.cacheSource)) o.put("cacheInputTokens", r.cacheInputTokens);
                o.put("cacheSource", r.cacheSource == null || r.cacheSource.isEmpty() ? "unknown" : r.cacheSource);
                o.put("reasoningSource", r.reasoningSource == null || r.reasoningSource.isEmpty() ? "unknown" : r.reasoningSource);
            }
            o.put("t", r.t);
            o.put("prov", r.prov == null ? "" : r.prov);
            o.put("model", r.model == null ? "" : r.model);
            if (r.req != null && !r.req.isEmpty()) o.put("req", r.req);
            if (r.effectiveInputKnown()) o.put("in", r.in);
            if (r.effectiveOutputKnown()) o.put("out", r.out);
            if (!r.settledCredits.isEmpty()) o.put("settledCredits",r.settledCredits);
            if (r.isLegacy() || "known".equals(r.cacheSource) || "estimated".equals(r.cacheSource) || "partial".equals(r.cacheSource)) {
                o.put("cr", r.cacheRead); o.put("cw", r.cacheWrite);
            }
            if ((r.isLegacy() && r.reasoning > 0) || (!r.isLegacy() && ("known".equals(r.reasoningSource) || "estimated".equals(r.reasoningSource) || "partial".equals(r.reasoningSource)))) o.put("reas", r.reasoning);
            if (r.cacheUnknown) o.put("cu", true);
            if (r.ttft >= 0) o.put("ttft", r.ttft);
            if (r.decMs >= 0) {
                o.put("decMs", r.decMs);
                o.put("decOut", r.decOut);
            }
            o.put("ms", r.ms);
            o.put("st", r.status);
            if (r.err != null && !r.err.isEmpty()) o.put("err", shorten(r.err, 512));
            if (r.tries > 1) o.put("tries", r.tries);
            if (r.ep != null && !r.ep.isEmpty()) o.put("ep", r.ep);
            if (r.session != null && !r.session.isEmpty()) o.put("sess", shorten(r.session, 80));
            if (r.hour >= 0) o.put("h", r.hour);
        } catch (Exception ignored) {
        }
        return o.toString();
    }

    private static Row parse(String line) {
        try {
            JSONObject o = new JSONObject(line);
            Row r = new Row();
            r.diagnostics=RequestDiagnostics.Snapshot.parse(o.optJSONObject("diagnostics"));
            r.callEvidence=CallEvidence.Snapshot.parse(o.optJSONObject("callEvidence"));
            r.workBuddyFailure=WorkBuddyFailure.parse(o.optJSONObject("workBuddyFailure"));
            r.requestId = o.optString("requestId", "");
            r.credentialId = o.optString("credentialId", "");
            r.accountId = o.optString("accountId", "");
            r.outboundAt=o.optLong("outboundAt",0); r.queuedMs=o.optLong("queuedMs",0);
            r.failureKind=o.optString("failureKind",""); r.upstreamErrorCode=o.optString("upstreamErrorCode",""); r.upstreamRetryAfter=o.optString("upstreamRetryAfter","");
            r.failurePhase=o.optString("failurePhase",""); r.transportKind=o.optString("transportKind","");
            r.upstreamHttpStatus=o.optInt("upstreamHttpStatus",0);
            r.lastSseEvent=o.optString("lastSseEvent","");
            r.sseTerminal=(o.has("sseTerminal")&&!o.isNull("sseTerminal"))?Boolean.valueOf(o.optBoolean("sseTerminal")):null;
            r.failureReason=o.optString("failureReason","");
            r.bridgeStatus=o.optString("bridgeStatus","");
            r.deliveryStatus=o.optString("deliveryStatus","");
            r.attempt = o.optInt("attempt", 1); r.terminal = o.optBoolean("terminal", true);
            r.inputKnown = o.optBoolean("inputKnown", false); r.outputKnown = o.optBoolean("outputKnown", false);
            r.cacheInputTokens = o.optLong("cacheInputTokens", -1);
            r.settledCredits=validSettledCredits(o.optString("settledCredits",""));
            r.usageSource = o.optString("usageSource", ""); r.cacheSource = o.optString("cacheSource", ""); r.reasoningSource = o.optString("reasoningSource", "");
            if ("partial".equals(r.cacheSource)) r.cacheInputTokens = -1;
            r.t = o.optLong("t", 0);
            r.prov = o.optString("prov", "");
            r.model = o.optString("model", "");
            r.req = o.optString("req", "");
            r.in = o.optInt("in", 0);
            r.out = o.optInt("out", 0);
            r.cacheRead = o.optInt("cr", 0);
            r.cacheWrite = o.optInt("cw", 0);
            r.reasoning = o.optInt("reas", 0);
            r.cacheUnknown = o.optBoolean("cu", false) || (r.isLegacy() && !o.has("cr"));
            r.ttft = o.has("ttft") ? o.optLong("ttft", -1) : -1;
            r.decMs = o.has("decMs") ? o.optLong("decMs", -1) : -1;
            r.decOut = o.optInt("decOut", 0);
            r.ms = o.optLong("ms", 0);
            r.status = o.optInt("st", 0);
            r.err = o.optString("err", "");
            r.tries = o.optInt("tries", 1);
            r.ep = o.optString("ep", "");
            r.session = o.optString("sess", "");
            r.hour = o.has("h") ? o.optInt("h", -1) : -1;
            return r;
        } catch (Throwable e) {
            return null;
        }
    }

    private static String shorten(String s, int n) {
        String t = s == null ? "" : s.replace('\n', ' ').replace('\r', ' ').trim();
        return t.length() > n ? t.substring(0, n) + "…" : t;
    }

    // ---------------------------------------------------------------- 查询

    /**
     * @param days  统计最近多少天（含今天）
     * @param group 按什么维度拆分：model / provider
     */
    public static JSONObject summary(int days, String group) {
        long now = System.currentTimeMillis();
        TimeZone zone = TimeZone.getDefault();
        long seqBefore = ledgerMutationSeq;
        String today = dayKey(now, zone);
        String cacheKey = seqBefore + "|" + days + "|" + group + "|" + zone.getID() + "|" + today + "|" + patchCacheLimit + "|" + patchBucketDepthLimit;
        if (cacheKey.equals(cachedSummaryKey) && !cachedSummaryJson.isEmpty() && (now - cachedSummaryAt) < 10_000L) {
            try { return new JSONObject(cachedSummaryJson); } catch (Exception ignored) { }
        }
        JSONObject out = summary(days, group, now, zone);
        if (ledgerMutationSeq == seqBefore) {
            cachedSummaryKey = cacheKey;
            cachedSummaryJson = out.toString();
            cachedSummaryAt = now;
        }
        return out;
    }

    static JSONObject summary(int days, String group, long now, TimeZone zone) {
        final DayKeyCache dayCache = new DayKeyCache(zone);
        Calendar start = Calendar.getInstance(zone, Locale.US);
        start.setTimeInMillis(now);
        start.set(Calendar.HOUR_OF_DAY, 0); start.set(Calendar.MINUTE, 0); start.set(Calendar.SECOND, 0); start.set(Calendar.MILLISECOND, 0);
        start.add(Calendar.DAY_OF_MONTH, 1 - days);
        long from = start.getTimeInMillis();
        Totals total = new Totals();
        Map<String, Totals> by = new LinkedHashMap<String, Totals>();
        Map<String, Totals> byDay = new LinkedHashMap<String, Totals>();
        Map<String, Totals> byProv = new LinkedHashMap<String, Totals>();
        Map<String, Totals> bySession = new LinkedHashMap<String, Totals>();
        final long[] hourTokens = new long[24];
        final int[] hourReq = new int[24];
        final boolean[] hourActivity = new boolean[24];
        final boolean[] hourTokensRecorded = new boolean[24];
        Map<String, Integer> errCount = new LinkedHashMap<String, Integer>();
        final int[] rows = {0};
        final java.util.PriorityQueue<SequencedRow> recentHeap = new java.util.PriorityQueue<>(50, UsageLedger::compareSequencedAsc);
        final long[] recentSeq = {0L};

        VisitResult visit = visitRowsWithState(from,now,true,r -> {
                    rows[0]++;
                    SequencedRow sr = new SequencedRow(r, ++recentSeq[0]);
                    if (recentHeap.size() < 50) recentHeap.add(sr);
                    else if (compareSequencedAsc(sr, recentHeap.peek()) > 0) { recentHeap.poll(); recentHeap.add(sr); }
                    total.add(r);
                    String key = "model".equals(group)
                            ? (r.model == null || r.model.isEmpty() ? "未知" : r.model)
                            : (r.prov == null || r.prov.isEmpty() ? "未知" : r.prov);
                    key=limitedKey(by,key);Totals t = by.get(key);
                    if (t == null) {
                        t = new Totals();
                        by.put(key, t);
                    }
                    t.add(r);
                    String day = dayCache.format(r.t);
                    Totals d = byDay.get(day);
                    if (d == null) {
                        d = new Totals();
                        byDay.put(day, d);
                    }
                    d.add(r);
                    String pk = r.prov == null || r.prov.isEmpty() ? "未知" : r.prov;
                    Totals pt = byProv.get(pk);
                    if (pt == null) {
                        pt = new Totals();
                        byProv.put(pk, pt);
                    }
                    pt.add(r);

                    String sk = r.session == null || r.session.isEmpty() ? "（未标记会话）" : r.session;sk=limitedKey(bySession,sk);
                    Totals st = bySession.get(sk);
                    if (st == null) {
                        st = new Totals();
                        bySession.put(sk, st);
                    }
                    st.add(r);

                    if (r.hour >= 0 && r.hour < 24) {
                        hourActivity[r.hour] = true;
                        if (r.countTokens()) {
                            hourTokens[r.hour] += r.countedTokens();
                            hourTokensRecorded[r.hour] = true;
                        }
                        if (r.isTerminal()) hourReq[r.hour]++;
                    }
                    if (r.isAttempt() && r.failed()) {
                        String provTag = (r.prov != null && !r.prov.isEmpty()) ? ("[" + r.prov + "] ") : "";
                        String why = provTag + (r.status >= 400 ? ("HTTP " + r.status) : "连接失败");
                        if (r.err != null && !r.err.isEmpty()) {
                            String et = r.err;
                            if (et.length() > 120) et = et.substring(0, 120) + "…";
                            why = why + " · " + et;
                        }
                        why=limitedKey(errCount,why);Integer c = errCount.get(why);
                        errCount.put(why, c == null ? 1 : c + 1);
                    }
        });

        synchronized(LOCK){for(LostBucket lost:lostHours.values())if(lost.min>=from&&lost.max<=now){
            rows[0]+=lost.rows;total.merge(lost.totals);
            String day=dayKey(lost.min,zone);Totals d=byDay.get(day);if(d==null){d=new Totals();byDay.put(day,d);}d.merge(lost.totals);
            String key="（落盘失败：明细已丢弃，汇总保留）";Totals g=by.get(key);if(g==null){g=new Totals();by.put(key,g);}g.merge(lost.totals);Totals pg=byProv.get(key);if(pg==null){pg=new Totals();byProv.put(key,pg);}pg.merge(lost.totals);Totals sg=bySession.get(key);if(sg==null){sg=new Totals();bySession.put(key,sg);}sg.merge(lost.totals);
            Calendar h = Calendar.getInstance(zone);
            h.setTimeInMillis(lost.min);
            int hour = h.get(Calendar.HOUR_OF_DAY);
            hourTokens[hour] += lost.totals.tokens();
            hourReq[hour] += lost.totals.requests;
            hourActivity[hour] = true;
            hourTokensRecorded[hour] |= lost.tokensRecorded;
        }}

        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("days", days);
            out.put("group", group);
            out.put("rows", rows[0]);
            JSONObject stObj = storageState();
            if (visit.patchBucketOverflow) stObj.put("complete", false).put("patchBucketOverflow", true);
            out.put("storage", stObj);
            if (droppedPendingRows > 0 && visit.patchBucketOverflow) {
                out.put("warning", "存储故障导致部分明细丢弃，且补丁分桶达到深度上限导致部分状态未完整应用；完整性请查看 storage 诊断。");
            } else if (droppedPendingRows > 0) {
                out.put("warning", "存储故障导致部分明细丢弃；仅保留有界时段汇总，完整性请查看 storage 诊断。");
            } else if (visit.patchBucketOverflow) {
                out.put("warning", "账本补丁分桶达到深度上限，本次查询部分记录的转换/交付状态可能不完整，完整性请查看 storage 诊断。");
            }
            out.put("totals", total.toJson());

            JSONArray groups = new JSONArray();
            List<Map.Entry<String, Totals>> list = new ArrayList<Map.Entry<String, Totals>>(by.entrySet());
            Collections.sort(list, new Comparator<Map.Entry<String, Totals>>() {
                @Override
                public int compare(Map.Entry<String, Totals> a, Map.Entry<String, Totals> b) {
                    return Long.compare(b.getValue().tokens(), a.getValue().tokens());
                }
            });
            for (Map.Entry<String, Totals> e : list) {
                JSONObject g = e.getValue().toJson();
                g.put("name", e.getKey());
                groups.put(g);
            }
            out.put("groups", groups);

            JSONArray providers = new JSONArray();
            for (Map.Entry<String, Totals> e : byProv.entrySet()) {
                JSONObject g = e.getValue().toJson();
                g.put("name", e.getKey());
                providers.put(g);
            }
            out.put("providers", providers);

            // 补齐区间内的每一天，柱状图不会因为某天没请求而错位
            JSONArray daily = new JSONArray();
            Calendar dayCursor = (Calendar)start.clone();
            for (int i = 0; i < days; i++, dayCursor.add(Calendar.DAY_OF_MONTH, 1)) {
                String k = dayKey(dayCursor.getTimeInMillis(), zone);
                Totals d = byDay.get(k);
                JSONObject o = new JSONObject();
                o.put("day", k);
                if (d == null) {
                    o.put("tokens", 0);
                    o.put("input", 0);
                    o.put("output", 0);
                    o.put("requests", 0);
                    o.put("failed", 0); o.put("attempts", 0); o.put("attemptFailed", 0);
                } else {
                    JSONObject dj = d.toJson();
                    o.put("tokens", dj.optLong("tokens", 0));
                    o.put("input", dj.optLong("input", 0));
                    o.put("output", dj.optLong("output", 0));
                    o.put("requests", dj.optLong("requests", 0));
                    o.put("failed", dj.optLong("failed", 0)); o.put("attempts", dj.optLong("attempts", 0)); o.put("attemptFailed", dj.optLong("attemptFailed", 0));
                }
                daily.put(o);
            }
            out.put("daily", daily);

            JSONArray recent = new JSONArray();
            List<SequencedRow> sortedRecent = new ArrayList<>(recentHeap);
            sortedRecent.sort((a, b) -> compareSequencedAsc(b, a));
            List<Row> all = new ArrayList<>(sortedRecent.size());
            for (SequencedRow sr : sortedRecent) all.add(sr.row);
            if (patchCacheLimit == MAX_PATCH_CACHE && !all.isEmpty()) {
                boolean needsDeliveryHydrate = false;
                for (Row r : all) {
                    if (r.requestId != null && !r.requestId.isEmpty() && !r.failed()
                            && (r.deliveryStatus == null || r.deliveryStatus.isEmpty() || "unknown".equals(r.deliveryStatus))) {
                        needsDeliveryHydrate = true;
                        break;
                    }
                }
                if (needsDeliveryHydrate) {
                    File[] patchFiles;
                    long[] patchLens;
                    List<DeliveryPatch> pPatches;
                    synchronized (LOCK) {
                        patchFiles = sortLedgerFiles(baseDir == null ? null : baseDir.listFiles());
                        patchLens = new long[patchFiles.length];
                        for (int idx = 0; idx < patchFiles.length; idx++) patchLens[idx] = patchFiles[idx].length();
                        pPatches = unpersistedPatches.isEmpty() ? Collections.emptyList() : new ArrayList<>(unpersistedPatches.values());
                    }
                    applyTargetedPatchesForRows(all, patchFiles, patchLens, pPatches);
                }
            }
            for (int i = 0; i < all.size() && i < 50; i++) {
                Row r = all.get(i);
                JSONObject o = new JSONObject();
                o.put("t", r.t);
                o.put("diagnostics",RequestDiagnostics.json(r));
                if(r.callEvidence!=null)o.put("callEvidence",r.callEvidence.json());
                if(r.workBuddyFailure!=null)o.put("workBuddyFailure",r.workBuddyFailure.json());
                o.put("prov", r.prov);
                o.put("requestId", r.requestId); o.put("attempt", r.attempt); o.put("terminal", r.isTerminal());
                o.put("credentialId", r.credentialId); o.put("usageSource", r.effectiveUsageSource());
                o.put("accountId", r.accountId);
                o.put("outboundAt",r.outboundAt); o.put("queuedMs",r.queuedMs);
                putFailureMetadata(o, r);
                o.put("cacheSource", r.cacheSource); o.put("reasoningSource", r.reasoningSource);
                o.put("cacheInputTokens", r.cacheInputTokens >= 0 && !"partial".equals(r.cacheSource) ? r.cacheInputTokens : JSONObject.NULL);
                o.put("model", r.model);
                o.put("in", r.effectiveInputKnown() ? r.in : JSONObject.NULL);
                o.put("out", r.effectiveOutputKnown() ? r.out : JSONObject.NULL);
                o.put("inputKnown", r.effectiveInputKnown()); o.put("outputKnown", r.effectiveOutputKnown());
                if (!r.settledCredits.isEmpty()) o.put("settledCredits",r.settledCredits);
                o.put("cacheRead", !r.isLegacy() && !"known".equals(r.cacheSource) && !"estimated".equals(r.cacheSource) && !"partial".equals(r.cacheSource) ? JSONObject.NULL : r.cacheRead);
                o.put("ms", r.ms);
                o.put("status", r.status);
                if (!r.err.isEmpty()) o.put("err", r.err);
                if (r.ttft >= 0) o.put("ttft", r.ttft);
                if (r.tries > 1) o.put("tries", r.tries);
                recent.put(o);
            }
            out.put("recent", recent);

            // 会话维度（按 token 排序取前 12）
            JSONArray sessArr = new JSONArray();
            List<Map.Entry<String, Totals>> sl = new ArrayList<Map.Entry<String, Totals>>(bySession.entrySet());
            Collections.sort(sl, new Comparator<Map.Entry<String, Totals>>() {
                @Override
                public int compare(Map.Entry<String, Totals> a, Map.Entry<String, Totals> b) {
                    return Long.compare(b.getValue().tokens(), a.getValue().tokens());
                }
            });
            for (int i = 0; i < sl.size() && i < 12; i++) {
                JSONObject o = sl.get(i).getValue().toJson();
                o.put("name", sl.get(i).getKey());
                sessArr.put(o);
            }
            out.put("sessions", sessArr);
            out.put("sessionCount", sl.size());

            // 时段分布：0-23 点各多少 token / 请求
            JSONArray hourly = new JSONArray();
            for (int h = 0; h < 24; h++) {
                JSONObject o = new JSONObject();
                o.put("hour", h);
                o.put("tokens", hourTokens[h]);
                o.put("requests", hourReq[h]);
                o.put("hasActivity", hourActivity[h]);
                o.put("tokensRecorded", hourTokensRecorded[h]);
                hourly.put(o);
            }
            out.put("hourly", hourly);

            // 失败原因 Top
            JSONArray errs = new JSONArray();
            List<Map.Entry<String, Integer>> el = new ArrayList<Map.Entry<String, Integer>>(errCount.entrySet());
            Collections.sort(el, new Comparator<Map.Entry<String, Integer>>() {
                @Override
                public int compare(Map.Entry<String, Integer> a, Map.Entry<String, Integer> b) {
                    return b.getValue() - a.getValue();
                }
            });
            for (int i = 0; i < el.size() && i < 8; i++) {
                JSONObject o = new JSONObject();
                o.put("reason", el.get(i).getKey());
                o.put("count", el.get(i).getValue());
                errs.put(o);
            }
            out.put("errors", errs);
        } catch (Exception ignored) {
        }
        return out;
    }

    public static JSONObject heatmap() { return heatmapInternal(null, TimeZone.getDefault()); }

    static JSONObject heatmap(long now, TimeZone zone) { return heatmapInternal(now, zone); }

    private static JSONObject heatmapInternal(Long fixedNow,TimeZone zone) {
        long now=fixedNow==null?System.currentTimeMillis():fixedNow;
        final DayKeyCache dayCache = new DayKeyCache(zone);
        final long seqBefore = ledgerMutationSeq;
        String cacheKey = null;
        if (fixedNow == null) {
            cacheKey = seqBefore + "|" + zone.getID() + "|" + dayCache.format(now) + "|" + patchCacheLimit + "|" + patchBucketDepthLimit;
            if (cacheKey.equals(cachedHeatmapKey) && !cachedHeatmapJson.isEmpty() && (now - cachedHeatmapAt) < 10_000L) {
                try { return new JSONObject(cachedHeatmapJson); } catch (Exception ignored) { }
            }
        }
        Calendar start=Calendar.getInstance(zone,Locale.US);start.setTimeInMillis(now);start.set(Calendar.HOUR_OF_DAY,0);start.set(Calendar.MINUTE,0);start.set(Calendar.SECOND,0);start.set(Calendar.MILLISECOND,0);
        start.add(Calendar.DAY_OF_MONTH,-((start.get(Calendar.DAY_OF_WEEK)+5)%7)-52*7);
        final Map<String,HeatCounts> counts=new LinkedHashMap<>();
        final long windowFrom = start.getTimeInMillis();
        VisitResult visit;
        if (patchCacheLimit == MAX_PATCH_CACHE) {
            visit = scanHeatmapWithArchiveCache(windowFrom, now, zone, dayCache, counts);
        } else {
            visit = visitRowsWithState(windowFrom, now, false, r -> addHeat(counts, r, dayCache));
        }
        final long[] first = {visit.firstInTime};
        synchronized(LOCK){for(LostBucket bucket:lostHours.values())if(bucket.min>=start.getTimeInMillis()&&bucket.max<=now){String k=dayCache.format(bucket.min);HeatCounts c=counts.get(k);if(c==null){c=new HeatCounts();counts.put(k,c);}c.add(bucket.heat);first[0]=Math.min(first[0],bucket.min);}}
        JSONArray days=new JSONArray();HeatCounts total=new HeatCounts();String end=dayCache.format(now);
        for(Calendar c=(Calendar)start.clone();;c.add(Calendar.DAY_OF_MONTH,1)){String date=dayCache.format(c.getTimeInMillis());if(date.compareTo(end)>0)break;HeatCounts count=counts.get(date);if(count==null)count=new HeatCounts();total.add(count);days.put(count.json().put("date",date));}
        JSONObject out=new JSONObject().put("ok",true).put("timezone",zone.getID()).put("start",dayCache.format(start.getTimeInMillis())).put("end",end).put("weeks",53).put("days",days).put("totals",total.json()).put("firstRecordedDate",first[0]==Long.MAX_VALUE?JSONObject.NULL:dayCache.format(first[0]));
        synchronized(LOCK){out.put("invalidLines",invalidLines).put("readErrors",readErrors).put("persistenceErrors",persistenceErrors).put("uncertainWrites",uncertainWrites);}
        JSONObject stObj = storageState();
        if (visit.patchBucketOverflow) {
            stObj.put("complete", false).put("patchBucketOverflow", true);
            out.put("warning", "账本补丁分桶达到深度上限，部分记录的转换/交付状态可能不完整");
        }
        out.put("storage", stObj).put("generatedAt", now);
        if (cacheKey != null && ledgerMutationSeq == seqBefore) {
            cachedHeatmapKey = cacheKey;
            cachedHeatmapJson = out.toString();
            cachedHeatmapAt = now;
        }
        return out;
    }

    /**
     * Scans 53-week heatmap using per-file immutable summaries for rotated archive files,
     * so long-lived users with many months of history only scan the active currentFile on repeat reads.
     */
    private static VisitResult scanHeatmapWithArchiveCache(long from, long through, TimeZone zone,
                                                           DayKeyCache dayCache, Map<String, HeatCounts> counts) {
        final File[] allFiles;
        final long[] allLengths, allModified;
        final LedgerRange[] allRanges;
        final File activeFile;
        final List<Row> pending;
        final List<DeliveryPatch> pendingPatches;
        final long scanGeneration;
        final long scanHeatPatchRevision;
        final boolean checkPatches;
        final List<File> uncachedFileList = new ArrayList<>();
        final List<Long> uncachedLenList = new ArrayList<>();
        final List<Long> uncachedModList = new ArrayList<>();
        final List<LedgerRange> uncachedRangeList = new ArrayList<>();
        long firstInTime = Long.MAX_VALUE;
        final String zoneId = zone.getID();

        synchronized (LOCK) {
            allFiles = sortLedgerFiles(baseDir == null ? null : baseDir.listFiles());
            allLengths = new long[allFiles.length];
            allModified = new long[allFiles.length];
            allRanges = new LedgerRange[allFiles.length];
            activeFile = currentFile;
            scanHeatPatchRevision = heatPatchRevision;
            for (int i = 0; i < allFiles.length; i++) {
                File f = allFiles[i];
                long len = f.length();
                long mod = f.lastModified();
                allLengths[i] = len;
                allModified[i] = mod;
                if (!f.equals(activeFile)) allRanges[i] = fileRanges.get(f);
                if (!f.equals(activeFile)) {
                    FileHeatSummary cached = fileHeatCache.get(f.getAbsolutePath() + "|" + zoneId);
                    if (cached != null && cached.matches(len, mod)) {
                        if (cached.first <= through) firstInTime = Math.min(firstInTime, cached.first);
                        if (cached.last >= from && cached.first <= through) {
                            String startDay = dayCache.format(from);
                            String endDay = dayCache.format(through);
                            for (Map.Entry<String, HeatCounts> e : cached.days.entrySet()) {
                                String dk = e.getKey();
                                if (dk.compareTo(startDay) < 0 || dk.compareTo(endDay) > 0) continue;
                                HeatCounts target = counts.get(dk);
                                if (target == null) { target = new HeatCounts(); counts.put(dk, target); }
                                target.add(e.getValue());
                            }
                        }
                        continue;
                    }
                }
                uncachedFileList.add(f);
                uncachedLenList.add(len);
                uncachedModList.add(mod);
                uncachedRangeList.add(allRanges[i]);
            }
            pending = new ArrayList<>(unpersisted);
            pendingPatches = unpersistedPatches.isEmpty() ? Collections.emptyList() : new ArrayList<>(unpersistedPatches.values());
            scanGeneration = generation;
            checkPatches = ledgerMayHavePatches;
        }

        long totalBad = 0L, totalErrors = 0L, firstOverall = firstInTime;
        // One shared failure-only patch scan covers cross-file month-boundary patches too.
        PatchScanResult sharedFailurePatches = null;
        if (!uncachedFileList.isEmpty() && (checkPatches || !pendingPatches.isEmpty())) {
            sharedFailurePatches = scanPatches(allFiles, allLengths, allModified, allRanges, pendingPatches,
                    Long.MIN_VALUE, Long.MAX_VALUE, null, checkPatches, true);
            if (sharedFailurePatches.overflowed) {
                counts.clear();
                return visitRowsWithState(from, through, true, r -> addHeat(counts, r, dayCache));
            }
        }
        final long archiveFreezeCutoff = through - 86_400_000L;
        for (int idx = 0; idx < uncachedFileList.size(); idx++) {
            File f = uncachedFileList.get(idx);
            long len = uncachedLenList.get(idx);
            long mod = uncachedModList.get(idx);
            LedgerRange rng = uncachedRangeList.get(idx);
            boolean isArchive = !f.equals(activeFile);
            File[] singleF = new File[]{f};
            long[] singleL = new long[]{len};
            long[] singleM = new long[]{mod};
            LedgerRange[] singleR = new LedgerRange[]{rng};
            long scanFrom = isArchive ? Long.MIN_VALUE : from;
            long scanThrough = isArchive ? Long.MAX_VALUE : through;
            PatchScanResult ps = sharedFailurePatches;
            final Map<String, HeatCounts> perFileDays = isArchive ? new LinkedHashMap<>() : null;
            final long[] fileFirstRef = {Long.MAX_VALUE};
            final long[] fileLastRef = {Long.MIN_VALUE};
            RowVisitor fileVisitor = r -> {
                if (isArchive) {
                    fileFirstRef[0] = Math.min(fileFirstRef[0], r.t);
                    fileLastRef[0] = Math.max(fileLastRef[0], r.t);
                    addHeat(perFileDays, r, dayCache);
                }
                if (r.t >= from && r.t <= through) addHeat(counts, r, dayCache);
            };
            long[] stats = visitFilesForBucket(singleF, singleL, singleM, singleR,
                    scanGeneration, scanFrom, scanThrough, fileVisitor, ps == null ? null : ps.patches,
                    null, true, new long[]{0L, 0L, Long.MAX_VALUE, Long.MAX_VALUE});
            totalBad += stats[0];
            totalErrors += stats[1];
            firstOverall = Math.min(firstOverall, stats[2]);
            if (stats[3] <= through) firstInTime = Math.min(firstInTime, stats[3]);
            if (isArchive && fileFirstRef[0] <= through) firstInTime = Math.min(firstInTime, fileFirstRef[0]);
            if (isArchive && stats[0] == 0L && stats[1] == 0L
                    && (fileLastRef[0] == Long.MIN_VALUE || fileLastRef[0] < archiveFreezeCutoff)) {
                synchronized (LOCK) {
                    if (generation == scanGeneration && heatPatchRevision == scanHeatPatchRevision
                            && !f.equals(currentFile) && f.length() == len && f.lastModified() == mod) {
                        String ck = f.getAbsolutePath() + "|" + zoneId;
                        if (fileHeatCache.size() >= MAX_FILE_RANGES && !fileHeatCache.containsKey(ck)) {
                            fileHeatCache.remove(fileHeatCache.keySet().iterator().next());
                        }
                        fileHeatCache.put(ck, new FileHeatSummary(len, mod,
                                fileFirstRef[0] == Long.MAX_VALUE ? stats[2] : fileFirstRef[0],
                                fileLastRef[0], perFileDays));
                    }
                }
            }
        }
        Map<String, DeliveryPatch> pendingPatchMap = null;
        if (!pendingPatches.isEmpty() && !pending.isEmpty()) {
            pendingPatchMap = new LinkedHashMap<>();
            for (DeliveryPatch p : pendingPatches) {
                if (p != null && !p.isBenignDeliveredOnly()) pendingPatchMap.put(p.key(), p);
            }
        }
        for (Row r : pending) {
            if (pendingPatchMap != null && r.requestId != null && !r.requestId.isEmpty()) {
                DeliveryPatch p = pendingPatchMap.get(r.requestId + "#" + r.attempt);
                if (p != null) p.apply(r);
            }
            firstOverall = Math.min(firstOverall, r.t);
            if (r.t <= through) firstInTime = Math.min(firstInTime, r.t);
            if (r.t >= from && r.t <= through) addHeat(counts, r, dayCache);
        }
        synchronized (LOCK) {
            if (generation == scanGeneration) {
                invalidLines = totalBad;
                readErrors = totalErrors;
                firstTimestamp = Math.min(firstTimestamp, firstOverall);
            }
        }
        return new VisitResult(firstInTime, false);
    }

    static boolean isInitialized() {
        synchronized (LOCK) {
            return baseDir != null;
        }
    }

    /** Cumulative all-time totals [requests, tokens, failed] across retained and lost ledger buckets. */
    public static long[] allTimeTotals() {
        return totalsSince(0L);
    }

    /**
     * Immutable point-in-time file prefix & in-memory baseline for live counter hydration.
     * Capturing this snapshot under LOCK takes <1ms and partitions historical rows [0..lengths[i])
     * cleanly from any live rows appended after startup so async hydration never double-counts or loses rows.
     */
    static final class LiveTotalsSnapshot {
        final File[] files;
        final long[] lengths;
        final long totalBytes;
        final long baseRequests;
        final long baseTokens;

        LiveTotalsSnapshot(File[] files, long[] lengths, long totalBytes, long baseRequests, long baseTokens) {
            this.files = files;
            this.lengths = lengths;
            this.totalBytes = totalBytes;
            this.baseRequests = baseRequests;
            this.baseTokens = baseTokens;
        }
    }

    static LiveTotalsSnapshot captureLiveTotalsSnapshot() {
        final File[] files;
        final long[] lengths;
        long totalBytes = 0L;
        long baseRequests = 0L;
        long baseTokens = 0L;
        synchronized (LOCK) {
            files = sortLedgerFiles(baseDir == null ? null : baseDir.listFiles());
            lengths = new long[files.length];
            for (int i = 0; i < files.length; i++) {
                long len = files[i].length();
                lengths[i] = len;
                if (len > 0L) totalBytes += len;
            }
            for (LostBucket lost : lostHours.values()) {
                baseRequests += lost.totals.requests;
                baseTokens += lost.totals.tokens();
            }
            for (Row r : unpersisted) {
                if (r.isTerminal()) baseRequests++;
                if (r.countTokens()) baseTokens += r.countedTokens();
            }
        }
        return new LiveTotalsSnapshot(files, lengths, totalBytes, baseRequests, baseTokens);
    }

    /**
     * Single-pass O(N) scan of [requests, tokens] for a captured LiveTotalsSnapshot.
     * DeliveryPatch lines never alter isTerminal() or countedTokens() for requestId-bearing rows,
     * so skipping patch buckets avoids O(N^2) disk re-reads on large ledgers (>4096 patches).
     * Returns null if cancelled mid-scan.
     */
    static long[] scanLiveTotals(LiveTotalsSnapshot snap, java.util.function.BooleanSupplier cancelled) {
        if (snap == null) return new long[]{0L, 0L};
        long requests = snap.baseRequests;
        long tokens = snap.baseTokens;
        final int maxLineChars = 512 * 1024;
        char[] cbuf = new char[16384];
        StringBuilder lineBuf = new StringBuilder(1024);
        int lineCount = 0;
        for (int i = 0; i < snap.files.length; i++) {
            if (cancelled != null && cancelled.getAsBoolean()) return null;
            File f = snap.files[i];
            final long prefix = snap.lengths[i];
            if (prefix <= 0L || !f.getName().startsWith("ledger-") || !f.getName().endsWith(".jsonl")) continue;
            lineBuf.setLength(0);
            boolean skipLf = false;
            try (InputStream raw = new FileInputStream(f);
                 InputStream bounded = new java.io.FilterInputStream(raw) {
                     long left = prefix;
                     public int read() throws IOException {
                         if (left <= 0L) return -1;
                         int n = in.read();
                         if (n < 0) throw new EOFException("Ledger file shortened");
                         left--;
                         return n;
                     }
                     public int read(byte[] b, int off, int len) throws IOException {
                         if (len == 0) return 0;
                         if (left <= 0L) return -1;
                         int n = in.read(b, off, (int) Math.min(left, len));
                         if (n < 0) throw new EOFException("Ledger file shortened");
                         left -= n;
                         return n;
                     }
                 };
                 InputStreamReader reader = new InputStreamReader(new java.io.BufferedInputStream(bounded, 16384), "UTF-8")) {
                int n;
                while ((n = reader.read(cbuf, 0, cbuf.length)) != -1) {
                    for (int p = 0; p < n; p++) {
                        char ch = cbuf[p];
                        if (skipLf) {
                            skipLf = false;
                            if (ch == '\n') continue;
                        }
                        if (ch == '\r' || ch == '\n') {
                            if (ch == '\r') skipLf = true;
                            if (lineBuf.length() > 0) {
                                if ((++lineCount & 255) == 0 && cancelled != null && cancelled.getAsBoolean()) return null;
                                long[] delta = countLiveRowLine(lineBuf.toString());
                                requests += delta[0];
                                tokens += delta[1];
                                lineBuf.setLength(0);
                            }
                        } else {
                            if (lineBuf.length() >= maxLineChars) throw new IOException("Ledger line limit exceeded");
                            lineBuf.append(ch);
                        }
                    }
                }
                if (lineBuf.length() > 0) {
                    if (cancelled != null && cancelled.getAsBoolean()) return null;
                    long[] delta = countLiveRowLine(lineBuf.toString());
                    requests += delta[0];
                    tokens += delta[1];
                }
            } catch (Exception ignored) { }
        }
        return new long[]{requests, tokens};
    }

    private static long[] countLiveRowLine(String rawLine) {
        String trimmed = rawLine == null ? "" : rawLine.trim();
        if (trimmed.isEmpty() || !trimmed.startsWith("{") || trimmed.contains("\"_patch\"")) return new long[]{0L, 0L};
        Row r = parse(trimmed);
        if (r == null || r.t <= 0L) return new long[]{0L, 0L};
        long req = r.isTerminal() ? 1L : 0L;
        long tok = r.countTokens() ? r.countedTokens() : 0L;
        return new long[]{req, tok};
    }

    /** /api/quota 单次扫描快照：同一次账本遍历同时产出 totals / providers / hourly，避免重复全扫磁盘。 */
    public static final class QuotaSnapshot {
        public final long since;
        public final long[] totals;
        public final JSONArray providers;
        public final JSONArray hourly;

        QuotaSnapshot(long since, long[] totals, JSONArray providers, JSONArray hourly) {
            this.since = since;
            this.totals = totals;
            this.providers = providers;
            this.hourly = hourly;
        }
    }

    public static QuotaSnapshot quotaSnapshot(int days) {
        long from = System.currentTimeMillis() - (long) days * 86400000L;
        final long[] result = {0L, 0L, 0L};
        final Map<String, long[]> agg = new LinkedHashMap<String, long[]>();
        final long[] tok = new long[24];
        final long[] req = new long[24];
        visitRows(from, Long.MAX_VALUE, r -> {
            boolean terminal = r.isTerminal();
            boolean failed = terminal && r.failed();
            boolean countTok = r.countTokens();
            long countedTok = countTok ? r.countedTokens() : 0L;

            if (terminal) {
                result[0]++;
                if (failed) result[2]++;
            }
            if (countTok) result[1] += countedTok;

            String k = r.prov == null || r.prov.isEmpty() ? "未知" : r.prov;
            long[] a = agg.get(k);
            if (a == null) {
                a = new long[]{0L, 0L, 0L, 0L};
                agg.put(k, a);
            }
            if (terminal) {
                a[0]++;
                if (failed) a[2]++;
                if (r.ms > 0) a[3] += r.ms;
            }
            if (countTok) a[1] += countedTok;

            if (r.hour >= 0 && r.hour <= 23) {
                if (terminal) req[r.hour]++;
                if (countTok) tok[r.hour] += countedTok;
            }
        });
        synchronized (LOCK) {
            long[] gap = {0L, 0L, 0L, 0L};
            for (LostBucket lost : lostHours.values()) {
                if (lost.min >= from) {
                    long lReq = lost.totals.requests;
                    long lTok = lost.totals.tokens();
                    long lFail = lost.totals.failed;
                    result[0] += lReq;
                    result[1] += lTok;
                    result[2] += lFail;
                    gap[0] += lReq;
                    gap[1] += lTok;
                    gap[2] += lFail;
                    gap[3] += lost.totals.msSum;
                    Calendar c = Calendar.getInstance();
                    c.setTimeInMillis(lost.min);
                    int hour = c.get(Calendar.HOUR_OF_DAY);
                    tok[hour] += lTok;
                    req[hour] += lReq;
                }
            }
            if (gap[0] > 0 || gap[1] > 0) agg.put("（存储失败：明细未知）", gap);
        }
        JSONArray providersOut = new JSONArray();
        for (Map.Entry<String, long[]> e : agg.entrySet()) {
            long pReq = e.getValue()[0];
            long pFail = e.getValue()[2];
            long pOk = pReq - pFail;
            JSONObject o = new JSONObject();
            o.put("providerId", e.getKey());
            o.put("requests", pReq);
            o.put("tokens", e.getValue()[1]);
            o.put("failures", pFail);
            o.put("successRate", pReq == 0 ? 100 : Math.round(pOk * 1000.0 / pReq) / 10.0);
            o.put("avgLatencyMs", pReq == 0 ? 0 : Math.round((double) e.getValue()[3] / pReq));
            providersOut.put(o);
        }
        JSONArray hourlyOut = new JSONArray();
        for (int h = 0; h < 24; h++) {
            JSONObject o = new JSONObject();
            o.put("hour", h);
            o.put("tokens", tok[h]);
            o.put("requests", req[h]);
            hourlyOut.put(o);
        }
        return new QuotaSnapshot(from, result, providersOut, hourlyOut);
    }

    /** 导出 CSV（给「导出 CSV」用） */
    /** 窗口内总量：[请求数, token, 失败数]；给 /api/quota 的 totals 用（计数器重启会归零） */
    public static long[] windowTotals(int days) {
        return totalsSince(System.currentTimeMillis() - (long) days * 86400000L);
    }

    private static long[] totalsSince(long from) {
        final long[] result={0,0,0};visitRows(from,Long.MAX_VALUE,r->{if(r.isTerminal()){result[0]++;if(r.failed())result[2]++;}if(r.countTokens())result[1]+=r.countedTokens();});synchronized(LOCK){for(LostBucket lost:lostHours.values())if(lost.min>=from){result[0]+=lost.totals.requests;result[1]+=lost.totals.tokens();result[2]+=lost.totals.failed;}}return result;
    }

    /** /api/quota 的供应商维度：请求数、token、成功率、平均延迟（按天窗口聚合） */
    public static JSONArray providerStats(int days) {
        long from = System.currentTimeMillis() - (long) days * 86400000L;
        Map<String, long[]> agg = new LinkedHashMap<String, long[]>();
        visitRows(from,Long.MAX_VALUE,r -> {
                    String k = r.prov == null || r.prov.isEmpty() ? "未知" : r.prov;
                    long[] a = agg.get(k);
                    if (a == null) {
                        a = new long[]{0L, 0L, 0L, 0L};   // 请求 / token / 成功 / 累计耗时
                        agg.put(k, a);
                    }
                    if (r.isTerminal()) {
                        a[0]++; if (r.failed()) a[2]++;
                        if (r.ms > 0) a[3] += r.ms;
                    }
                    if (r.countTokens()) a[1] += r.countedTokens();
        });
        synchronized(LOCK){long[] gap={0,0,0,0};for(LostBucket lost:lostHours.values())if(lost.min>=from){gap[0]+=lost.totals.requests;gap[1]+=lost.totals.tokens();gap[2]+=lost.totals.failed;gap[3]+=lost.totals.msSum;}if(gap[0]>0||gap[1]>0)agg.put("（存储失败：明细未知）",gap);}
        JSONArray out = new JSONArray();
        for (Map.Entry<String, long[]> e : agg.entrySet()) {
            long req = e.getValue()[0];
            long fail = e.getValue()[2];
            long ok = req - fail;
            JSONObject o = new JSONObject();
            o.put("providerId", e.getKey());
            o.put("requests", req);
            o.put("tokens", e.getValue()[1]);
            o.put("failures", fail);
            o.put("successRate", req == 0 ? 100 : Math.round(ok * 1000.0 / req) / 10.0);
            o.put("avgLatencyMs", req == 0 ? 0 : Math.round((double) e.getValue()[3] / req));
            out.put(o);
        }
        return out;
    }

    /** /api/quota 的时段分布：0-23 点各自的 token 与请求数 */
    public static JSONArray hourlyStats(int days) {
        long from = System.currentTimeMillis() - (long) days * 86400000L;
        final long[] tok = new long[24];
        final long[] req = new long[24];
        visitRows(from,Long.MAX_VALUE,r -> {
                    if (r.hour < 0 || r.hour > 23) return;
                    if (r.isTerminal()) req[r.hour]++;
                    if (r.countTokens()) tok[r.hour] += r.countedTokens();
        });
        synchronized(LOCK){for(LostBucket lost:lostHours.values())if(lost.min>=from){Calendar c=Calendar.getInstance();c.setTimeInMillis(lost.min);int hour=c.get(Calendar.HOUR_OF_DAY);tok[hour]+=lost.totals.tokens();req[hour]+=lost.totals.requests;}}
        JSONArray out = new JSONArray();
        for (int h = 0; h < 24; h++) {
            JSONObject o = new JSONObject();
            o.put("hour", h);
            o.put("tokens", tok[h]);
            o.put("requests", req[h]);
            out.put(o);
        }
        return out;
    }

    private static void putFailureMetadata(JSONObject o, Row r) {
        o.put("failureKind", r.failureKind == null ? "" : r.failureKind);
        o.put("failurePhase", r.effectiveFailurePhase());
        o.put("transportKind", r.effectiveFailureCause());
        o.put("upstreamErrorCode", r.upstreamErrorCode == null ? "" : r.upstreamErrorCode);
        o.put("upstreamRetryAfter", r.upstreamRetryAfter == null ? "" : r.upstreamRetryAfter);
        o.put("requestedModel", r.req == null ? "" : r.req);
        o.put("upstreamStatus", r.effectiveUpstreamHttpStatus());
        o.put("lastSseEvent", r.effectiveLastSseEvent());
        o.put("terminalSeen", r.sseTerminal == null ? JSONObject.NULL : r.sseTerminal);
        o.put("failureReason", r.effectiveFailureReason());
        o.put("readTimeout", r.isReadTimeout());
        o.put("tlsError", r.isTlsError());
        o.put("prematureEof", r.isPrematureEof());
        o.put("upstreamExplicitError", r.isUpstreamExplicitError());
        o.put("conversionValidationFailed", r.isConversionValidationFailed());
        o.put("conversionStatus", r.bridgeStatus == null ? "" : r.bridgeStatus);
        o.put("deliveryStatus", r.deliveryStatus == null ? "" : r.deliveryStatus);
    }

    /** /api/sessions：最近 N 条请求（面板「请求诊断记录」用，支持按失败状态与供应商过滤） */
    public static JSONArray recentRequests(int limit) {
        return recentRequests(limit, false, null);
    }

    public static JSONArray recentRequests(int limit, boolean failedOnly, String providerFilter) {
        return recentRequestsWithStatus(limit, failedOnly, providerFilter).rows;
    }

    static QueryRows recentRequestsWithStatus(int limit, boolean failedOnly, String providerFilter) {
        int cap = Math.max(1, Math.min(1000, limit));
        FilteredRowsResult res = newestFilteredWithState(Long.MIN_VALUE, Long.MAX_VALUE, cap, failedOnly, providerFilter);
        List<Row> all = res.rows;
        JSONArray out = new JSONArray();
        for (int i = 0; i < all.size() && i < limit; i++) {
            Row r = all.get(i);
            JSONObject o = new JSONObject();
            o.put("timestamp", r.t);
            o.put("diagnostics",RequestDiagnostics.json(r));
            if(r.callEvidence!=null)o.put("callEvidence",r.callEvidence.json());
            if(r.workBuddyFailure!=null)o.put("workBuddyFailure",r.workBuddyFailure.json());
            o.put("statusCode", r.status);
            o.put("model", r.model == null || r.model.isEmpty() ? r.req : r.model);
            o.put("provider", r.prov);
            o.put("accountId", r.accountId);
            o.put("credentialId", r.credentialId);
            o.put("totalTokens", r.countedTokens());
            o.put("requestId", r.requestId); o.put("attempt", r.attempt); o.put("terminal", r.isTerminal());
            o.put("tries", r.tries);
            o.put("usageSource", r.effectiveUsageSource());
            o.put("durationMs", r.ms);
            if (r.ttft >= 0) o.put("ttft", r.ttft);
            putFailureMetadata(o, r);
            if (r.err != null && !r.err.isEmpty()) o.put("error", r.err);
            out.put(o);
        }
        return new QueryRows(out, res.patchBucketOverflow);
    }

    static final int MAX_CSV_EXPORT_ROWS = 5000;
    static final int MAX_CSV_EXPORT_BYTES = 6 * 1024 * 1024;
    private static final String UTF8_BOM = "\uFEFF";

    public static final class CsvQuery {
        public final String range;
        public final int days;
        public final String day;
        public final String scope;
        public final String group;
        public final String provider;

        private CsvQuery(String range, int days, String day, String scope, String group, String provider) {
            this.range = range;
            this.days = days;
            this.day = day;
            this.scope = scope;
            this.group = group;
            this.provider = provider;
        }

        public static CsvQuery of(String range, int days, String day, String scope, String group, String provider) {
            String r = range == null ? "" : range.trim().toLowerCase(Locale.US);
            if (!r.isEmpty() && !"today".equals(r) && !"1d".equals(r) && !"7d".equals(r)
                    && !"30d".equals(r) && !"day".equals(r) && !"all".equals(r)) {
                throw new IllegalArgumentException("invalid range");
            }
            int d = days;
            if (d < 1) d = 1;
            if (d > 365) d = 365;
            String dd = day == null ? "" : day.trim();
            if ("day".equals(r)) {
                if (!dd.matches("\\d{4}-\\d{2}-\\d{2}")) throw new IllegalArgumentException("invalid day");
                SimpleDateFormat strict = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
                strict.setLenient(false);
                try {
                    Date parsed = strict.parse(dd);
                    if (parsed == null || !dd.equals(strict.format(parsed))) {
                        throw new IllegalArgumentException("invalid day");
                    }
                } catch (Exception e) {
                    throw new IllegalArgumentException("invalid day");
                }
            } else {
                dd = "";
            }
            String sc = scope == null ? "" : scope.trim().toLowerCase(Locale.US);
            if (sc.isEmpty()) sc = "all";
            if (!"all".equals(sc) && !"failed".equals(sc) && !"summary".equals(sc)) {
                throw new IllegalArgumentException("invalid scope");
            }
            String gp = group == null ? "" : group.trim().toLowerCase(Locale.US);
            if (!"provider".equals(gp)) gp = "model";
            String pv = provider == null ? "" : provider.trim();
            if (!pv.isEmpty() && !pv.matches("[a-zA-Z0-9_.-]{1,64}")) {
                throw new IllegalArgumentException("invalid provider");
            }
            return new CsvQuery(r, d, dd, sc, gp, pv);
        }

        public static CsvQuery fromParameters(Map<String, List<String>> params) {
            String range = firstParam(params, "range");
            String day = firstParam(params, "day");
            String scope = firstParam(params, "scope");
            String group = firstParam(params, "group");
            String provider = firstParam(params, "provider");
            int days = 7;
            String daysStr = firstParam(params, "days");
            if (!daysStr.isEmpty()) {
                try { days = Integer.parseInt(daysStr); } catch (Exception ignored) { }
            }
            if (range.isEmpty() && !day.isEmpty()) range = "day";
            return of(range, days, day, scope, group, provider);
        }

        private static String firstParam(Map<String, List<String>> params, String key) {
            if (params == null) return "";
            List<String> list = params.get(key);
            return (list == null || list.isEmpty() || list.get(0) == null) ? "" : list.get(0).trim();
        }
    }

    public static final class CsvResult {
        public final String content;
        public final String suggestedFileName;
        public final int rows;
        public final boolean truncated;

        CsvResult(String content, String suggestedFileName, int rows, boolean truncated) {
            this.content = content;
            this.suggestedFileName = suggestedFileName;
            this.rows = rows;
            this.truncated = truncated;
        }
    }

    public static String suggestedCsvFileName(CsvQuery query) {
        CsvQuery q = query == null ? CsvQuery.of("7d", 7, "", "all", "model", "") : query;
        return buildCsvFileName(q, System.currentTimeMillis(), TimeZone.getDefault());
    }

    public static CsvResult exportCsv(CsvQuery query) {
        return exportCsv(query, System.currentTimeMillis(), TimeZone.getDefault());
    }

    static CsvResult exportCsv(CsvQuery query, long now, TimeZone zone) {
        CsvQuery q = query == null ? CsvQuery.of("7d", 7, "", "all", "model", "") : query;
        long[] window = resolveExportWindow(q, now, zone);
        long from = window[0], through = window[1];
        String fileName = buildCsvFileName(q, now, zone);
        if ("summary".equals(q.scope)) {
            return exportSummaryCsv(q, from, through, fileName);
        }
        return exportDetailCsv(q, from, through, fileName, zone);
    }

    private static long[] resolveExportWindow(CsvQuery q, long now, TimeZone zone) {
        if ("all".equals(q.range)) return new long[]{0L, Long.MAX_VALUE};
        if ("1d".equals(q.range)) return new long[]{Math.max(0L, now - 86400000L), now};
        if ("today".equals(q.range)) {
            Calendar start = Calendar.getInstance(zone, Locale.US);
            start.setTimeInMillis(now);
            start.set(Calendar.HOUR_OF_DAY, 0); start.set(Calendar.MINUTE, 0);
            start.set(Calendar.SECOND, 0); start.set(Calendar.MILLISECOND, 0);
            return new long[]{start.getTimeInMillis(), now};
        }
        if ("7d".equals(q.range) || "30d".equals(q.range)) {
            int span = "30d".equals(q.range) ? 30 : 7;
            Calendar start = Calendar.getInstance(zone, Locale.US);
            start.setTimeInMillis(now);
            start.set(Calendar.HOUR_OF_DAY, 0); start.set(Calendar.MINUTE, 0);
            start.set(Calendar.SECOND, 0); start.set(Calendar.MILLISECOND, 0);
            start.add(Calendar.DAY_OF_MONTH, 1 - span);
            return new long[]{start.getTimeInMillis(), now};
        }
        if ("day".equals(q.range)) {
            SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            df.setTimeZone(zone);
            df.setLenient(false);
            try {
                Date parsed = df.parse(q.day);
                if (parsed == null || !q.day.equals(df.format(parsed))) throw new IllegalArgumentException("invalid day");
                Calendar c = Calendar.getInstance(zone, Locale.US);
                c.setTime(parsed);
                c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0);
                c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0);
                long start = c.getTimeInMillis();
                c.add(Calendar.DAY_OF_MONTH, 1);
                long end = c.getTimeInMillis() - 1L;
                return new long[]{start, end};
            } catch (Exception e) {
                throw new IllegalArgumentException("invalid day");
            }
        }
        return new long[]{Math.max(0L, now - (long) q.days * 86400000L), now};
    }

    private static String buildCsvFileName(CsvQuery q, long now, TimeZone zone) {
        String today = dayKey(now, zone);
        String prefix = "failed".equals(q.scope) ? "allin-failed"
                : "summary".equals(q.scope) ? ("allin-summary-" + q.group)
                : "allin-usage";
        String rangePart;
        if ("day".equals(q.range)) rangePart = "day-" + q.day;
        else if (!q.range.isEmpty()) rangePart = q.range + "-" + today;
        else rangePart = q.days + "d-" + today;
        String provPart = q.provider.isEmpty() ? "" : ("-" + q.provider.replaceAll("[^a-zA-Z0-9_-]", "_"));
        return prefix + provPart + "-" + rangePart + ".csv";
    }

    private static CsvResult exportSummaryCsv(CsvQuery q, long from, long through, String fileName) {
        final String providerFilter = q.provider.isEmpty() ? null : q.provider;
        final Totals grand = new Totals();
        final Map<String, Totals> by = new LinkedHashMap<String, Totals>();
        VisitResult visit = visitRowsWithState(from, through, true, r -> {
            if (providerFilter != null && !providerFilter.equals(r.prov)) return;
            grand.add(r);
            String key = "provider".equals(q.group)
                    ? (r.prov == null || r.prov.isEmpty() ? "未知" : r.prov)
                    : (r.model == null || r.model.isEmpty() ? "未知" : r.model);
            key = limitedKey(by, key);
            Totals t = by.get(key);
            if (t == null) { t = new Totals(); by.put(key, t); }
            t.add(r);
        });
        if (providerFilter == null) {
            synchronized (LOCK) {
                for (LostBucket lost : lostHours.values()) {
                    if (lost.min >= from && lost.max <= through) grand.merge(lost.totals);
                }
            }
        }
        List<Map.Entry<String, Totals>> entries = new ArrayList<Map.Entry<String, Totals>>(by.entrySet());
        entries.sort((a, b) -> {
            int cmp = Long.compare(b.getValue().tokens(), a.getValue().tokens());
            if (cmp != 0) return cmp;
            cmp = Long.compare(b.getValue().requests, a.getValue().requests);
            if (cmp != 0) return cmp;
            return a.getKey().compareTo(b.getKey());
        });
        StringBuilder sb = new StringBuilder(UTF8_BOM);
        sb.append("dimension,name,requests,failed,attempts,attempt_failed,input_tokens,output_tokens,cache_read_tokens,cache_write_tokens,reasoning_tokens,total_tokens,cache_hit_rate_pct,avg_ttft_ms,avg_ms,decode_tok_per_sec\n");
        for (Map.Entry<String, Totals> e : entries) {
            appendSummaryCsvRow(sb, q.group, e.getKey(), e.getValue());
        }
        if (!entries.isEmpty() || grand.requests > 0 || grand.attempts > 0) {
            appendSummaryCsvRow(sb, "total", "TOTAL", grand);
        }
        synchronized (LOCK) {
            if (droppedPendingRows > 0) {
                sb.append("# Missing details after storage failure: ").append(droppedPendingRows)
                        .append("; aggregates retained within bounded coverage.\n");
            }
        }
        if (visit.patchBucketOverflow) {
            sb.append("# Incomplete patch resolution: patch bucket depth limit exceeded.\n");
        }
        return new CsvResult(sb.toString(), fileName, entries.size(), false);
    }

    private static void appendSummaryCsvRow(StringBuilder sb, String dimension, String name, Totals t) {
        double[] hr = t.hitRate();
        String hitPct = hr[1] > 0 ? String.format(Locale.US, "%.1f", hr[0] * 100.0) : "";
        long avgMs = t.requests == 0 ? 0 : t.msSum / t.requests;
        String speed = t.decodeMs > 0 ? String.format(Locale.US, "%.1f", t.speed()) : "";
        sb.append(csvSafeEsc(dimension)).append(',')
                .append(csvSafeEsc(name)).append(',')
                .append(t.requests).append(',')
                .append(t.failed).append(',')
                .append(t.attempts).append(',')
                .append(t.attemptFailed).append(',')
                .append(t.input).append(',')
                .append(t.output).append(',')
                .append(t.cacheRead).append(',')
                .append(t.cacheWrite).append(',')
                .append(t.reasoning).append(',')
                .append(t.tokens()).append(',')
                .append(hitPct).append(',')
                .append(t.timed > 0 ? String.valueOf(t.meanTtft()) : "").append(',')
                .append(avgMs).append(',')
                .append(speed).append('\n');
    }

    private static CsvResult exportDetailCsv(CsvQuery q, long from, long through, String fileName, TimeZone zone) {
        boolean failedOnly = "failed".equals(q.scope);
        String providerFilter = q.provider.isEmpty() ? null : q.provider;
        FilteredRowsResult res = newestFilteredWithState(from, through, MAX_CSV_EXPORT_ROWS + 1, failedOnly, providerFilter);
        boolean rowTruncated = res.rows.size() > MAX_CSV_EXPORT_ROWS;
        List<Row> all = rowTruncated ? new ArrayList<Row>(res.rows.subList(0, MAX_CSV_EXPORT_ROWS)) : res.rows;
        all.sort(Comparator.comparingLong(r -> r.t));
        StringBuilder sb = new StringBuilder(UTF8_BOM);
        sb.append("time,provider,model,requested,input,output,cache_read,cache_write,reasoning,ttft_ms,decode_ms,ms,status,tries,error,request_id,credential_id,attempt,terminal,usage_source,cache_source,reasoning_source,counted_input,counted_output,request_count,attempt_count,attempt_failed,failure_phase,failure_cause,failure_kind,upstream_error_code,upstream_status,last_sse_event,terminal_seen,failure_reason,read_timeout,tls_error,premature_eof,upstream_explicit_error,conversion_validation_failed,conversion_status,delivery_status\n");
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        f.setTimeZone(zone);
        boolean byteTruncated = false;
        int written = 0;
        for (Row r : all) {
            if (sb.length() >= MAX_CSV_EXPORT_BYTES) { byteTruncated = true; break; }
            appendDetailCsvRow(sb, f, r, true);
            written++;
        }
        boolean truncated = rowTruncated || byteTruncated;
        if (truncated) {
            sb.append("# Export limited to ").append(written).append(" rows (mobile safety bound: ")
                    .append(MAX_CSV_EXPORT_ROWS).append(" rows / 6 MiB); narrow the date range or provider filter for full details.\n");
        }
        synchronized (LOCK) {
            if (droppedPendingRows > 0) {
                sb.append("# Missing details after storage failure: ").append(droppedPendingRows)
                        .append("; aggregates retained within bounded coverage.\n");
            }
        }
        if (res.patchBucketOverflow) {
            sb.append("# Incomplete patch resolution: patch bucket depth limit exceeded; delivery/conversion status on affected rows may be incomplete.\n");
        }
        return new CsvResult(sb.toString(), fileName, written, truncated);
    }

    public static String csv(int days) {
        long from = System.currentTimeMillis() - (long) days * 86400000L;
        StringBuilder sb = new StringBuilder();
        sb.append("time,provider,model,requested,input,output,cache_read,cache_write,reasoning,ttft_ms,decode_ms,ms,status,tries,error,request_id,credential_id,attempt,terminal,usage_source,cache_source,reasoning_source,counted_input,counted_output,request_count,attempt_count,attempt_failed,failure_phase,failure_cause,failure_kind,upstream_error_code,upstream_status,last_sse_event,terminal_seen,failure_reason,read_timeout,tls_error,premature_eof,upstream_explicit_error,conversion_validation_failed,conversion_status,delivery_status\n");
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        FilteredRowsResult res = newestFilteredWithState(from, Long.MAX_VALUE, 1000, false, null);
        List<Row> all = res.rows;
        all.sort(Comparator.comparingLong(r->r.t));
        for (Row r : all) {
            appendDetailCsvRow(sb, f, r, false);
        }
        if(all.size()==1000)sb.append("# Export limited to the latest 1000 rows; use paged history for older rows.").append((char)10);
        synchronized(LOCK){if(droppedPendingRows>0)sb.append("# Missing details after storage failure: ").append(droppedPendingRows).append("; aggregates retained within bounded coverage.").append((char)10);}
        if(res.patchBucketOverflow)sb.append("# Incomplete patch resolution: patch bucket depth limit exceeded; delivery/conversion status on affected rows may be incomplete.").append((char)10);
        return sb.toString();
    }

    private static void appendDetailCsvRow(StringBuilder sb, SimpleDateFormat f, Row r, boolean formulaSafe) {
        int upStatus = r.effectiveUpstreamHttpStatus();
        sb.append(f.format(new Date(r.t))).append(',')
                .append(formulaSafe ? csvSafeEsc(r.prov) : csvEsc(r.prov)).append(',')
                .append(formulaSafe ? csvSafeEsc(r.model) : csvEsc(r.model)).append(',')
                .append(formulaSafe ? csvSafeEsc(r.req) : csvEsc(r.req)).append(',')
                .append(!r.effectiveInputKnown() ? "" : String.valueOf(r.in)).append(',')
                .append(!r.effectiveOutputKnown() ? "" : String.valueOf(r.out)).append(',')
                .append(!r.isLegacy() && !"known".equals(r.cacheSource) && !"estimated".equals(r.cacheSource) && !"partial".equals(r.cacheSource) ? "" : String.valueOf(r.cacheRead)).append(',')
                .append(!r.isLegacy() && !"known".equals(r.cacheSource) && !"estimated".equals(r.cacheSource) && !"partial".equals(r.cacheSource) ? "" : String.valueOf(r.cacheWrite)).append(',')
                .append(!r.isLegacy() && !"known".equals(r.reasoningSource) && !"estimated".equals(r.reasoningSource) && !"partial".equals(r.reasoningSource) ? "" : String.valueOf(r.reasoning)).append(',')
                .append(r.ttft < 0 ? "" : r.ttft).append(',')
                .append(r.decMs < 0 ? "" : r.decMs).append(',')
                .append(r.ms).append(',')
                .append(r.status).append(',')
                .append(r.tries).append(',')
                .append(formulaSafe ? csvSafeEsc(r.err) : csvEsc(r.err)).append(',')
                .append(formulaSafe ? csvSafeEsc(r.requestId) : csvEsc(r.requestId)).append(',')
                .append(formulaSafe ? csvSafeEsc(r.credentialId) : csvEsc(r.credentialId)).append(',')
                .append(r.attempt).append(',').append(r.isTerminal()).append(',')
                .append(formulaSafe ? csvSafeEsc(r.effectiveUsageSource()) : csvEsc(r.effectiveUsageSource())).append(',')
                .append(formulaSafe ? csvSafeEsc("unknown".equals(r.cacheSource)?"":r.cacheSource) : csvEsc("unknown".equals(r.cacheSource)?"":r.cacheSource)).append(',')
                .append(formulaSafe ? csvSafeEsc("unknown".equals(r.reasoningSource)?"":r.reasoningSource) : csvEsc("unknown".equals(r.reasoningSource)?"":r.reasoningSource)).append(',')
                .append(!r.effectiveInputKnown() ? "" : String.valueOf(r.countedInput())).append(',')
                .append(!r.effectiveOutputKnown() ? "" : String.valueOf(r.countedOutput())).append(',')
                .append(r.isTerminal() ? 1 : 0).append(',').append(r.isAttempt() ? 1 : 0).append(',').append(r.isAttempt() && r.failed() ? 1 : 0).append(',')
                .append(formulaSafe ? csvSafeEsc(r.effectiveFailurePhase()) : csvEsc(r.effectiveFailurePhase())).append(',')
                .append(formulaSafe ? csvSafeEsc(r.effectiveFailureCause()) : csvEsc(r.effectiveFailureCause())).append(',')
                .append(formulaSafe ? csvSafeEsc(r.failureKind) : csvEsc(r.failureKind)).append(',')
                .append(formulaSafe ? csvSafeEsc(r.upstreamErrorCode) : csvEsc(r.upstreamErrorCode)).append(',')
                .append(upStatus > 0 ? String.valueOf(upStatus) : "").append(',')
                .append(formulaSafe ? csvSafeEsc(r.effectiveLastSseEvent()) : csvEsc(r.effectiveLastSseEvent())).append(',')
                .append(r.sseTerminal == null ? "" : String.valueOf(r.sseTerminal)).append(',')
                .append(formulaSafe ? csvSafeEsc(r.effectiveFailureReason()) : csvEsc(r.effectiveFailureReason())).append(',')
                .append(r.isReadTimeout()).append(',')
                .append(r.isTlsError()).append(',')
                .append(r.isPrematureEof()).append(',')
                .append(r.isUpstreamExplicitError()).append(',')
                .append(r.isConversionValidationFailed()).append(',')
                .append(formulaSafe ? csvSafeEsc(r.bridgeStatus) : csvEsc(r.bridgeStatus)).append(',')
                .append(formulaSafe ? csvSafeEsc(r.deliveryStatus) : csvEsc(r.deliveryStatus)).append('\n');
    }

    private static String csvSafeEsc(String s) {
        if (s == null || s.isEmpty()) return "";
        char c0 = s.charAt(0);
        String v = s;
        if (c0 == '=' || c0 == '+' || c0 == '@' || c0 == '\t' || c0 == '\r'
                || (c0 == '-' && !s.matches("-[0-9]+(\\.[0-9]+)?"))) {
            v = "'" + s;
        }
        return csvEsc(v);
    }

    private static String csvEsc(String s) {
        if (s == null) return "";
        String t = s.replace("\"", "\"\"");
        if (t.indexOf(',') >= 0 || t.indexOf('"') >= 0 || t.indexOf('\n') >= 0 || t.indexOf('\r') >= 0) {
            return "\"" + t + "\"";
        }
        return t;
    }
}
