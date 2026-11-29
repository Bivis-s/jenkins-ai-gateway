package io.jgw.vault;

import java.time.Duration;

/**
 * Snapshot of one of the two global attempt limiters (decision E1: 10 per minute each): sign-in (setup, unlock,
 * sign-in while unlocked) or master-password re-entry on policy changes; see {@link AttemptLimiter}.
 *
 * @param attemptsInWindow counted attempts in the current sliding window
 * @param maxAttempts      maximum per window
 * @param window           window length
 * @param retryAfter       zero if another attempt is allowed now, otherwise the time until it is
 */
public record AttemptStatus(int attemptsInWindow, int maxAttempts, Duration window, Duration retryAfter) {

    public boolean limited() {
        return !retryAfter.isZero();
    }
}
