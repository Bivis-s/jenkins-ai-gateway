package io.jgw.vault;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Global, in-memory sliding-window limiter for master-password and setup-code attempts (decision E1).
 *
 * <p>{@link VaultManager} keeps two independent instances (decision E1): one for the unauthenticated entry
 * points (setup, unlock, sign-in while unlocked: every attempt counts, success or failure) and one for the
 * master-password re-entry on policy changes, which is reachable only with an admin session (only failures
 * count). Flooding the public unlock page therefore cannot block the signed-in administrator's policy changes.
 * When a window is full, the call is rejected with {@link ErrorCode#RATE_LIMITED} <i>before</i> any Argon2id
 * work (also protects against CPU exhaustion).
 */
final class AttemptLimiter {

    static final int DEFAULT_MAX = 10;
    static final Duration DEFAULT_WINDOW = Duration.ofMinutes(1);

    private final int max;
    private final Duration window;
    private final Clock clock;
    private final String message;
    private final Deque<Instant> attempts = new ArrayDeque<>();

    /** @param message the RATE_LIMITED message (shown in the UI; no secrets) */
    AttemptLimiter(int max, Duration window, Clock clock, String message) {
        this.max = max;
        this.window = window;
        this.clock = clock;
        this.message = message;
    }

    /** Throws RATE_LIMITED if the window is full; otherwise records an attempt. */
    synchronized void checkAndRecord() {
        check();
        attempts.addLast(clock.instant());
    }

    /** Throws RATE_LIMITED if the window is full; records nothing. */
    synchronized void check() {
        prune();
        if (attempts.size() >= max) {
            throw new GatewayException(ErrorCode.RATE_LIMITED, message, null, null);
        }
    }

    /** Records a (failed) attempt. */
    synchronized void record() {
        prune();
        attempts.addLast(clock.instant());
    }

    synchronized AttemptStatus status() {
        prune();
        Duration retry = Duration.ZERO;
        if (attempts.size() >= max) {
            Instant oldest = attempts.peekFirst();
            retry = Duration.between(clock.instant(), oldest.plus(window));
            if (retry.isNegative() || retry.isZero()) {
                retry = Duration.ofMillis(1);
            }
        }
        return new AttemptStatus(attempts.size(), max, window, retry);
    }

    private void prune() {
        Instant cutoff = clock.instant().minus(window);
        while (!attempts.isEmpty() && !attempts.peekFirst().isAfter(cutoff)) {
            attempts.removeFirst();
        }
    }
}
