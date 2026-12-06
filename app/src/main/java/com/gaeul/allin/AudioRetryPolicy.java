package com.gaeul.allin;

/**
 * Bounded exponential backoff policy for experimental silent-audio keep-alive restarts.
 *
 * <p>Allows transient audio focus interruptions to recover (2s -> 4s -> 8s -> 16s -> 32s, max 5
 * retries) while capping retry loops on permanently failing devices. External refreshes and
 * confirmed playback reset the budget; scheduled timer retries consume the budget without resetting.
 */
final class AudioRetryPolicy {
    static final long[] DELAYS_MS = { 2_000L, 4_000L, 8_000L, 16_000L, 32_000L };
    static final long CALL_RESUME_DELAY_MS = 15_000L;
    static final long EXTENDED_RECOVERY_DELAY_MS = 60_000L;

    private int attempts;

    long nextDelayMs() {
        if (attempts >= DELAYS_MS.length) return -1L;
        return DELAYS_MS[attempts++];
    }

    /** After exhausting fast exponential retries, allow slow background re-check rather than dying forever. */
    long nextDelayWithExtendedMs() {
        long fast = nextDelayMs();
        return fast > 0L ? fast : EXTENDED_RECOVERY_DELAY_MS;
    }

    void onPlaying() {
        attempts = 0;
    }

    void onExternalRefresh() {
        attempts = 0;
    }

    void onCallOrFocusResumed() {
        attempts = 0;
    }

    void reset() {
        attempts = 0;
    }

    int attemptsUsed() {
        return attempts;
    }
}
