package io.jgw.web.ui;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;

/** Small global sliding-window counter for admin UI actions that need no master password. Thread-safe. */
final class SlidingWindowLimiter {

    private final int max;
    private final Duration window;
    private final Deque<Instant> events = new ArrayDeque<>();
    private volatile Clock clock;

    SlidingWindowLimiter(int max, Duration window, Clock clock) {
        this.max = max;
        this.window = window;
        this.clock = clock;
    }

    /** Records an event and returns {@code true} if the window had room; otherwise records nothing. */
    synchronized boolean tryAcquire() {
        Instant now = clock.instant();
        Instant cutoff = now.minus(window);
        while (!events.isEmpty() && !events.peekFirst().isAfter(cutoff)) {
            events.removeFirst();
        }
        if (events.size() >= max) {
            return false;
        }
        events.addLast(now);
        return true;
    }

    /** Tests only. */
    synchronized void reset() {
        events.clear();
    }

    /** Tests only. */
    void clock(Clock clock) {
        this.clock = clock;
    }
}
