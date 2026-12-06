package com.gaeul.allin;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Process-local, best-effort refresh scheduling for a single running gateway. */
final class TokenMaintenance implements AutoCloseable {
    static final int MAX_ATTEMPTS = 2;
    private static final long SIGNAL_DELAY_MS = 10_000L;
    private static final long MIN_SWEEP_INTERVAL_MS = 30_000L;
    private static final long INITIAL_BACKOFF_MS = 120_000L;
    private static final long MAX_BACKOFF_MS = 30 * 60_000L;

    static final class Candidate {
        final String provider, identity;
        final long revision, expires, dueAt;

        Candidate(String provider, String identity, long revision, long expires, long dueAt) {
            this.provider = provider;
            this.identity = identity;
            this.revision = revision;
            this.expires = expires;
            this.dueAt = dueAt;
        }
    }

    interface Source { List<Candidate> candidates(); }
    interface Exchange { boolean refresh(Candidate candidate, BooleanSupplier ready) throws Exception; }
    static final class Deferred extends Exception { }
    static final class AttemptFailure extends Exception {
        final FailureLayers.Kind failure;
        final boolean retryable, blocked;

        AttemptFailure(FailureLayers.Kind failure, boolean retryable, boolean blocked) {
            this.failure = failure;
            this.retryable = retryable;
            this.blocked = blocked;
        }
    }

    private static final class Retry {
        final long revision, nextAttempt;
        final int failures;
        Retry(long revision, long nextAttempt, int failures) {
            this.revision = revision;
            this.nextAttempt = nextAttempt;
            this.failures = failures;
        }
    }

    private final Source source;
    private final Exchange exchange;
    private final BooleanSupplier network;
    private final LongSupplier elapsed;
    private final LongSupplier wallClock;
    private final ProviderDiagnostics diagnostics;
    private final Map<String, Retry> retries = new HashMap<>();
    private volatile boolean closed;
    private ScheduledThreadPoolExecutor worker;
    private ScheduledFuture<?> wake;
    private long wakeGeneration;
    private long nextSweep;

    TokenMaintenance(Source source, Exchange exchange, BooleanSupplier network, LongSupplier elapsed,
                     LongSupplier wallClock, ProviderDiagnostics diagnostics) {
        this.source = source;
        this.exchange = exchange;
        this.network = network;
        this.elapsed = elapsed;
        this.wallClock = wallClock;
        this.diagnostics = diagnostics;
    }

    synchronized void start() {
        if (closed || worker != null) return;
        worker = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "token-maintenance");
            thread.setDaemon(true);
            return thread;
        });
        worker.setRemoveOnCancelPolicy(true);
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        signal();
    }

    void signal() { schedule(elapsed.getAsLong() + SIGNAL_DELAY_MS); }

    private synchronized void schedule(long at) {
        if (closed || worker == null || at == Long.MAX_VALUE) return;
        long delay = Math.max(0L, at - elapsed.getAsLong());
        // Compare the executor's remaining delay. Its clock can lag elapsed time after deep sleep.
        if (wake != null && wake.getDelay(TimeUnit.MILLISECONDS) <= delay) return;
        if (wake != null) wake.cancel(false);
        long generation = ++wakeGeneration;
        wake = worker.schedule(() -> runWake(generation), delay, TimeUnit.MILLISECONDS);
    }

    private void runWake(long generation) {
        synchronized (this) {
            if (closed || generation != wakeGeneration) return;
            wake = null;
        }
        schedule(sweep());
    }

    private boolean ready() { return !closed && network.getAsBoolean(); }

    // The executor is serial. Offline tests drive the same pass with a synthetic monotonic clock.
    long sweep() {
        if (closed) return Long.MAX_VALUE;
        long now = elapsed.getAsLong();
        boolean online = ready();
        if (online && now < nextSweep) return nextSweep;
        if (online) nextSweep = now + MIN_SWEEP_INTERVAL_MS;
        long wall = wallClock.getAsLong();
        List<Candidate> candidates = source.candidates();
        Set<String> current = new HashSet<>();
        for (Candidate candidate : candidates) current.add(key(candidate));
        retries.keySet().retainAll(current);
        long nextWake = Long.MAX_VALUE;
        int attempts = 0;
        for (Candidate candidate : candidates) {
            if (closed) return Long.MAX_VALUE;
            String key = key(candidate);
            Retry previous = retries.get(key);
            if (previous != null && previous.revision != candidate.revision) {
                retries.remove(key);
                previous = null;
            }
            long eligibleAt = now + Math.max(0L, candidate.dueAt - wall);
            if (previous != null) eligibleAt = Math.max(eligibleAt, previous.nextAttempt);
            if (eligibleAt > now || attempts == MAX_ATTEMPTS) {
                nextWake = Math.min(nextWake, eligibleAt);
                continue;
            }
            if (!ready()) {
                observe(candidate, ProviderDiagnostics.Schedule.DEFERRED, FailureLayers.Kind.NONE);
                continue;
            }
            attempts++;
            observe(candidate, ProviderDiagnostics.Schedule.STARTED, FailureLayers.Kind.NONE);
            long retryAt;
            try {
                boolean committed = exchange.refresh(candidate, this::ready);
                observe(candidate, committed ? ProviderDiagnostics.Schedule.COMPLETED : ProviderDiagnostics.Schedule.SKIPPED,
                        FailureLayers.Kind.NONE);
                retryAt = elapsed.getAsLong() + INITIAL_BACKOFF_MS;
                retries.put(key, new Retry(candidate.revision, retryAt, 0));
            } catch (Deferred deferred) {
                observe(candidate, ProviderDiagnostics.Schedule.DEFERRED, FailureLayers.Kind.NONE);
                retryAt = nextSweep;
            } catch (Exception failure) {
                AttemptFailure observed = failure instanceof AttemptFailure ? (AttemptFailure) failure : null;
                observe(candidate, observed != null && observed.blocked ? ProviderDiagnostics.Schedule.SKIPPED : ProviderDiagnostics.Schedule.FAILED,
                        observed == null ? FailureLayers.transport(failure) : observed.failure);
                int failures = previous == null ? 1 : Math.min(6, previous.failures + 1);
                long backoff = Math.min(MAX_BACKOFF_MS, INITIAL_BACKOFF_MS << (failures - 1));
                retryAt = observed != null && !observed.retryable ? Long.MAX_VALUE : elapsed.getAsLong() + backoff;
                retries.put(key, new Retry(candidate.revision, retryAt, failures));
            }
            nextWake = Math.min(nextWake, retryAt);
        }
        // A connectivity callback or resume will restart deadline evaluation after a pause.
        return ready() ? Math.max(nextSweep, nextWake) : Long.MAX_VALUE;
    }

    private void observe(Candidate candidate, ProviderDiagnostics.Schedule outcome, FailureLayers.Kind failure) {
        diagnostics.recordSchedule(candidate.provider, outcome, failure);
    }

    private static String key(Candidate candidate) { return candidate.provider + '/' + candidate.identity; }

    @Override public synchronized void close() {
        closed = true;
        // Let any exchange that already crossed the send boundary finish its provider cleanup.
        if (worker != null) worker.shutdown();
    }
}
