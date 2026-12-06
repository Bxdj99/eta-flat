package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** In-memory observations for the current gateway instance. Only provider IDs and typed outcomes are retained. */
final class ProviderDiagnostics {
    enum Renewal { COMMITTED, MEMORY_ONLY, FAILED, SKIPPED, OUTCOME_UNKNOWN, PERSIST_FAILED }
    enum Schedule { STARTED, COMPLETED, DEFERRED, SKIPPED, NO_CANDIDATE, FAILED }

    private static final int MAX_PROVIDERS = 256;
    private static final Pattern PROVIDER_ID = Pattern.compile("[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,63}");

    private static final class Observation {
        final String outcome;
        final FailureLayers.Kind failure;
        final FailureLayers.Kind transportFailure;
        final int upstreamStatus;
        final long at;

        Observation(String outcome, FailureLayers.Kind failure, long at) {
            this(outcome, failure, FailureLayers.Kind.NONE, 0, at);
        }

        Observation(String outcome, FailureLayers.Kind failure, FailureLayers.Kind transportFailure, int upstreamStatus, long at) {
            this.outcome = outcome;
            this.failure = failure;
            this.transportFailure = transportFailure == null ? FailureLayers.Kind.NONE : transportFailure;
            this.upstreamStatus = upstreamStatus > 0 ? upstreamStatus : 0;
            this.at = at;
        }

        JSONObject json() {
            JSONObject obj = new JSONObject().put("outcome", outcome).put("observedAt", at)
                    .put("failureKind", FailureLayers.name(failure))
                    .put("failureLayer", FailureLayers.name(FailureLayers.layer(failure)));
            if (upstreamStatus >= 400) obj.put("upstreamStatus", upstreamStatus);
            if (transportFailure != FailureLayers.Kind.NONE) {
                obj.put("transportFailureKind", FailureLayers.name(transportFailure))
                        .put("transportFailureLayer", FailureLayers.name(FailureLayers.layer(transportFailure)));
            }
            return obj;
        }
    }

    private static final class Provider {
        Observation request, quota, renewal, renewalCommit, schedule;
        int requestSuccessCount;
        int requestTotalFailureCount;
        int requestUpstreamFailureCount;
        int requestTransportFailureCount;
        int requestCombinedFailureCount;
    }

    private final Map<String, Provider> providers = new LinkedHashMap<>(16, 0.75f, true);
    private Observation routing;

    private Provider touch(String provider) {
        if (!validProvider(provider)) return null;
        Provider state = providers.get(provider);
        if (state == null) {
            if (providers.size() >= MAX_PROVIDERS) providers.remove(providers.keySet().iterator().next());
            state = new Provider();
            providers.put(provider, state);
        }
        return state;
    }

    private static boolean validProvider(String provider) {
        return provider != null && PROVIDER_ID.matcher(provider).matches();
    }

    private static Observation result(FailureLayers.Kind failure, long at) {
        return new Observation(failure == FailureLayers.Kind.NONE ? "success" : "failed", failure, at);
    }

    static FailureLayers.Kind requestFailure(UsageLedger.Row row) {
        if (row == null || !row.failed()) return FailureLayers.Kind.NONE;
        int upstreamStatus = row.effectiveUpstreamHttpStatus();
        int effectiveStatus = upstreamStatus > 0 ? upstreamStatus : row.status;
        FailureLayers.Kind http = FailureLayers.http(upstreamStatus);
        if (upstreamStatus == 429) return FailureLayers.Kind.RATE;
        String cause = row.effectiveFailureCause();
        if ("cancelled".equals(cause) || "downstream_cancelled".equals(cause)) return FailureLayers.Kind.CANCELLED;
        // 已明确收到上游错误状态码（如 401/402/403/404/4xx/5xx）时，不被读体阶段伴随的传输异常掩盖；
        // 仅在无上游错误码（如 0 未收到响应、或 200 SSE 流中途断开）时优先归类传输层故障。
        boolean hasUpstreamErrorStatus = upstreamStatus >= 400;
        if (!hasUpstreamErrorStatus) {
            if ("reset".equals(cause) || "eof".equals(cause) || "no_http_status".equals(cause)) return FailureLayers.Kind.NETWORK;
            if ("protocol".equals(cause)) return FailureLayers.Kind.SCHEMA;
            FailureLayers.Kind transport = FailureLayers.fromName(cause);
            if (transport != FailureLayers.Kind.NONE && transport != FailureLayers.Kind.OTHER) return transport;
        }
        FailureLayers.Kind detailed = FailureLayers.classifyErrorSignals(effectiveStatus, row.upstreamErrorCode, row.err);
        if (detailed != FailureLayers.Kind.NONE && detailed != FailureLayers.Kind.OTHER && detailed != FailureLayers.Kind.UPSTREAM_5XX) {
            return detailed;
        }
        if (http != FailureLayers.Kind.OTHER) return http;
        if (hasUpstreamErrorStatus) {
            if ("reset".equals(cause) || "eof".equals(cause) || "no_http_status".equals(cause)) return FailureLayers.Kind.NETWORK;
            if ("protocol".equals(cause)) return FailureLayers.Kind.SCHEMA;
            FailureLayers.Kind transport = FailureLayers.fromName(cause);
            if (transport != FailureLayers.Kind.NONE && transport != FailureLayers.Kind.OTHER) return transport;
        }
        FailureLayers.Kind recorded = FailureLayers.fromName(row.failureKind);
        if (recorded != FailureLayers.Kind.NONE && recorded != FailureLayers.Kind.OTHER) return recorded;
        switch (row.failureKind == null ? "" : row.failureKind) {
            case "account_throughput": return FailureLayers.fromUpstream(UpstreamFailure.Kind.ACCOUNT_THROUGHPUT);
            case "proxy": return FailureLayers.fromUpstream(UpstreamFailure.Kind.PROXY);
            case "request": return FailureLayers.Kind.BUSINESS;
            case "overload": return FailureLayers.Kind.RATE;
            case "admission": return FailureLayers.Kind.LOCAL_REJECTION;
            case "deadline": return FailureLayers.Kind.TIMEOUT;
            default:
                if (effectiveStatus >= 500) return FailureLayers.Kind.UPSTREAM_5XX;
                return FailureLayers.http(row.status);
        }
    }

    /** Independent transport/network failure source (whitelist transport/stream kinds only; never misclassifies local_rejection). */
    static FailureLayers.Kind requestTransportFailure(UsageLedger.Row row) {
        if (row == null || !row.failed()) return FailureLayers.Kind.NONE;
        String cause = row.effectiveFailureCause();
        if (cause == null || cause.isEmpty()) return FailureLayers.Kind.NONE;
        if ("cancelled".equals(cause) || "downstream_cancelled".equals(cause)) return FailureLayers.Kind.CANCELLED;
        if ("reset".equals(cause) || "eof".equals(cause) || "no_http_status".equals(cause)) return FailureLayers.Kind.NETWORK;
        if ("protocol".equals(cause)) return FailureLayers.Kind.SCHEMA;
        FailureLayers.Kind transport = FailureLayers.fromName(cause);
        switch (transport) {
            case DNS: case TLS: case TIMEOUT: case REFUSED: case NETWORK: case SCHEMA: case CANCELLED:
                return transport;
            default:
                return FailureLayers.Kind.NONE;
        }
    }

    synchronized void recordRequest(UsageLedger.Row row) {
        if (row == null || !row.isAttempt() || row.attempt == 0 || row.status <= 0) return;
        Provider state = touch(row.prov);
        if (state == null) return;
        FailureLayers.Kind primary = requestFailure(row);
        FailureLayers.Kind transport = requestTransportFailure(row);
        int upstreamStatus = row.effectiveUpstreamHttpStatus();
        if (primary == FailureLayers.Kind.NONE) {
            state.requestSuccessCount++;
        } else {
            state.requestTotalFailureCount++;
            boolean hasUpstream = upstreamStatus >= 400;
            boolean hasTransport = transport != FailureLayers.Kind.NONE;
            if (hasUpstream) state.requestUpstreamFailureCount++;
            if (hasTransport) state.requestTransportFailureCount++;
            if (hasUpstream && hasTransport) state.requestCombinedFailureCount++;
        }
        if (state.request == null || row.t >= state.request.at) {
            state.request = new Observation(primary == FailureLayers.Kind.NONE ? "success" : "failed",
                    primary, transport, upstreamStatus, row.t);
        }
    }

    synchronized void recordRoutingFailure(String provider, FailureLayers.Kind failure) {
        Observation observation = result(failure, System.currentTimeMillis());
        Provider state = touch(provider);
        if (state == null) routing = observation;
        else state.request = observation;
    }

    /** One observation for an accepted billing response. A partial failure remains visible. */
    synchronized void recordQuota(String provider, JSONArray accounts, boolean noCandidate) {
        FailureLayers.Kind failure = noCandidate ? FailureLayers.Kind.NO_CANDIDATE : FailureLayers.Kind.NONE;
        if (!noCandidate && (accounts == null || accounts.length() == 0)) return;
        boolean sawAllowance = false;
        for (int i = 0; accounts != null && i < accounts.length(); i++) {
            JSONObject row = accounts.optJSONObject(i);
            if (row == null) continue;
            if (row.optJSONObject("allowance") != null) {
                sawAllowance = true;
                continue;
            }
            FailureLayers.Kind accountFailure = quotaFailure(row);
            if (quotaPriority(accountFailure) > quotaPriority(failure)) failure = accountFailure;
        }
        if (!sawAllowance && failure == FailureLayers.Kind.NONE) return;
        recordQuotaFailure(provider, failure);
    }

    private static FailureLayers.Kind quotaFailure(JSONObject row) {
        switch (row.optString("errorKind")) {
            case "sign_in_required": return FailureLayers.Kind.AUTH;
            case "forbidden": return FailureLayers.Kind.RESTRICTED;
            case "not_provided": case "key_not_supported": case "unsupported": return FailureLayers.Kind.UNREAD;
            default:
                FailureLayers.Kind failure = FailureLayers.fromName(row.optString("failureKind"));
                return failure == FailureLayers.Kind.NONE ? FailureLayers.Kind.OTHER : failure;
        }
    }

    private static int quotaPriority(FailureLayers.Kind failure) {
        switch (failure) {
            case AUTH: case RESTRICTED: return 5;
            case RATE: return 4;
            case TIMEOUT: case DNS: case TLS: case NETWORK: case REFUSED: return 3;
            case OTHER: return 2;
            case UNREAD: return 1;
            default: return 0;
        }
    }

    synchronized void recordQuotaFailure(String provider, FailureLayers.Kind failure) {
        Provider state = touch(provider);
        if (state != null) state.quota = result(failure, System.currentTimeMillis());
    }

    /** COMMITTED is for a successful durable credential write and publication. MEMORY_ONLY is a distinct outcome. */
    synchronized void recordRenewal(String provider, Renewal outcome, FailureLayers.Kind failure) {
        if (outcome == null) return;
        Provider state = touch(provider);
        if (state == null) return;
        state.renewal = new Observation(outcome.name().toLowerCase(Locale.ROOT),
                outcome == Renewal.COMMITTED ? FailureLayers.Kind.NONE : failure, System.currentTimeMillis());
        if (outcome == Renewal.COMMITTED) state.renewalCommit = state.renewal;
    }

    synchronized void recordSchedule(String provider, Schedule outcome, FailureLayers.Kind failure) {
        if (outcome == null) return;
        Provider state = touch(provider);
        if (state != null) state.schedule = new Observation(outcome.name().toLowerCase(Locale.ROOT), failure, System.currentTimeMillis());
    }

    private static JSONObject json(Observation observation) {
        return observation == null ? new JSONObject().put("outcome", "unobserved") : observation.json();
    }

    synchronized JSONObject snapshot(JSONArray configProviders) {
        JSONArray list = new JSONArray();
        for (int i = 0; configProviders != null && i < configProviders.length(); i++) {
            JSONObject configured = configProviders.optJSONObject(i);
            if (configured == null) continue;
            String id = configured.optString("id");
            if (!validProvider(id)) continue;
            Provider state = providers.get(id);
            list.put(new JSONObject().put("provider", id).put("enabled", configured.optBoolean("enabled", true))
                    .put("request", json(state == null ? null : state.request))
                    .put("requestCounts", new JSONObject()
                            .put("success", state == null ? 0 : state.requestSuccessCount)
                            .put("totalFailure", state == null ? 0 : state.requestTotalFailureCount)
                            .put("upstreamFailure", state == null ? 0 : state.requestUpstreamFailureCount)
                            .put("transportFailure", state == null ? 0 : state.requestTransportFailureCount)
                            .put("combinedFailure", state == null ? 0 : state.requestCombinedFailureCount))
                    .put("quota", json(state == null ? null : state.quota))
                    .put("renewal", json(state == null ? null : state.renewal))
                    .put("renewalCommit", json(state == null ? null : state.renewalCommit))
                    .put("schedule", json(state == null ? null : state.schedule)));
        }
        return new JSONObject().put("schemaVersion", 1).put("providers", list).put("routing", json(routing));
    }
}
