package io.jgw.web.api;

import io.jgw.core.ConcurrencyGate;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.HourlyBudget;
import io.jgw.core.Limits;
import io.jgw.core.OperationDescriptor;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Rate and concurrency limits, step 7 of the order of checks (AGENTS.md §2). In memory, process-wide (there is one agent
 * principal class and one gateway process); the limit values are taken from the current policy snapshot on every
 * call, so administrator changes apply to the next request.
 *
 * <ul>
 *   <li>{@code builds.trigger} / {@code builds.stop}: sliding one-hour windows. The rate check runs before the
 *       handler (an over-budget call never reaches Jenkins) and reserves an entry for a call that passed every
 *       earlier check and got its concurrency slot. The pipeline gives the entry back
 *       ({@link Permit#refundHourly()}) when the handler did not start sending the mutating POST - parameter checks
 *       against the job definition (step 6), {@code NOT_FOUND}, {@code UNSUPPORTED_OBJECT}, a constraint
 *       {@code FORBIDDEN}, a stop of a build that is not running - so only calls that did (or may have) changed
 *       something in Jenkins consume the budget.</li>
 *   <li>Concurrent operations / concurrent downloads: counters, refused immediately with 429 (no queuing). A
 *       download ({@link OperationDescriptor#isDownload()}: an artifact, a complete build log or a batch archive) takes one operation slot
 *       and one download slot.</li>
 *   <li>Batch operations draw several trigger/stop entries at once through {@link HourlyBudget#reserve}.</li>
 *   <li>The same counters are the {@link ConcurrencyGate} for work that is not an agent call (admin UI reads of
 *       Jenkins, batch work): {@link #acquire(boolean, Limits, Duration)} waits for a free slot instead of refusing at
 *       once, so the UI, background work and the agent together never exceed the limits (decision H1).</li>
 * </ul>
 * Thread-safe.
 */
public final class OperationLimiter implements ConcurrencyGate, HourlyBudget {

    static final String TRIGGER = "builds.trigger";
    static final String STOP = "builds.stop";
    private static final long HOUR_MS = Duration.ofHours(1).toMillis();

    private final LongSupplier clockMillis;
    private final Deque<Long> triggers = new ArrayDeque<>();
    private final Deque<Long> stops = new ArrayDeque<>();
    private int activeOperations;
    private int activeDownloads;

    public OperationLimiter() {
        this(System::currentTimeMillis);
    }

    OperationLimiter(LongSupplier clockMillis) {
        this.clockMillis = clockMillis;
    }

    /**
     * Slots held by one call; {@link #close()} releases the concurrency slots (idempotent). The hourly-window entry
     * of a trigger/stop stays recorded unless {@link #refundHourly()} gives it back.
     */
    public final class Permit implements ConcurrencyGate.Slot {
        private final boolean download;
        private final Deque<Long> window;
        private final Long recorded;
        private boolean released;
        private boolean refunded;

        private Permit(boolean download, Deque<Long> window, Long recorded) {
            this.download = download;
            this.window = window;
            this.recorded = recorded;
        }

        /**
         * Removes this call's entry from the hourly window: used when the handler did not send (and therefore
         * cannot have sent) the mutating POST, so a refused trigger/stop does not consume the budget. Idempotent;
         * a no-op for operations without an hourly window. The entry was reserved in {@link #acquire} under the
         * same lock, so concurrent calls can never exceed the limit in between.
         */
        public void refundHourly() {
            synchronized (OperationLimiter.this) {
                if (window == null || refunded) {
                    return;
                }
                refunded = true;
                window.removeFirstOccurrence(recorded); // absent if already evicted by age or the size bound
            }
        }

        @Override
        public void close() {
            synchronized (OperationLimiter.this) {
                if (released) {
                    return;
                }
                released = true;
                activeOperations--;
                if (download) {
                    activeDownloads--;
                }
                OperationLimiter.this.notifyAll(); // wake work waiting in acquire(boolean, Limits, Duration)
            }
        }
    }

    /**
     * Acquires the slots for one call or throws {@link ApiRefusal#rateLimited RATE_LIMITED}.
     */
    public synchronized Permit acquire(OperationDescriptor op, Limits limits) {
        boolean download = op.isDownload();
        if (activeOperations >= limits.maxConcurrentOperations()) {
            throw ApiRefusal.rateLimited("Too many concurrent operations (limit " + limits.maxConcurrentOperations() + ").",
                    "Wait for your running requests to finish, then retry. Do not run calls in parallel.", 1);
        }
        if (download && activeDownloads >= limits.maxConcurrentDownloads()) {
            throw ApiRefusal.rateLimited("Too many concurrent downloads (limit " + limits.maxConcurrentDownloads() + ").",
                    "Wait for running downloads to finish, then retry.", 1);
        }
        long now = clockMillis.getAsLong();
        Long recorded = null;
        Deque<Long> window = switch (op.id()) {
            case TRIGGER -> triggers;
            case STOP -> stops;
            default -> null;
        };
        if (window != null) {
            int max = op.id().equals(TRIGGER) ? limits.triggersPerHour() : limits.stopsPerHour();
            while (!window.isEmpty() && now - window.peekFirst() >= HOUR_MS) {
                window.pollFirst();
            }
            if (window.size() >= max) {
                long retry = (HOUR_MS - (now - window.peekFirst()) + 999) / 1000;
                throw ApiRefusal.rateLimited("Hourly limit for " + op.id() + " reached (" + max + " per hour).",
                        "Do not retry in a loop. Wait, or ask the administrator to raise the limit (Settings screen).",
                        retry);
            }
            recorded = now;
            window.addLast(recorded);
            while (window.size() > Limits.MAX_TRIGGERS_PER_HOUR) {
                window.pollFirst(); // bound memory; never more than the highest possible limit is relevant
            }
        }
        activeOperations++;
        if (download) {
            activeDownloads++;
        }
        return new Permit(download, window, recorded);
    }

    /**
     * {@link ConcurrencyGate}: takes the same slots as an agent call (no hourly window), waiting up to {@code maxWait}
     * for them. Waiting work does not hold a slot, and an agent call never waits: it is still refused at once when
     * the slots are taken.
     *
     * @throws GatewayException {@link ErrorCode#RATE_LIMITED} when no slot became free within {@code maxWait}
     */
    @Override
    public synchronized Permit acquire(boolean download, Limits limits, Duration maxWait) {
        long deadline = System.nanoTime() + Math.max(0, maxWait.toNanos());
        while (activeOperations >= limits.maxConcurrentOperations()
                || (download && activeDownloads >= limits.maxConcurrentDownloads())) {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                throw ApiRefusal.rateLimited("Too many concurrent operations (limit " + limits.maxConcurrentOperations()
                        + (download ? ", downloads " + limits.maxConcurrentDownloads() : "") + ").",
                        "Wait for running requests to finish, then retry.", 1);
            }
            try {
                TimeUnit.NANOSECONDS.timedWait(this, left);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new GatewayException(ErrorCode.TIMEOUT, "The operation was interrupted.", null, null);
            }
        }
        activeOperations++;
        if (download) {
            activeDownloads++;
        }
        return new Permit(download, null, null);
    }

    /**
     * {@link HourlyBudget}: reserves {@code count} entries of the trigger or stop window at once, all or nothing, for
     * batch operations that send several POSTs. Uses the same windows as {@code builds.trigger}/{@code builds.stop}.
     */
    @Override
    public synchronized HourlyBudget.Reservation reserve(HourlyBudget.Kind kind, int count, Limits limits) {
        if (count <= 0) {
            return HourlyBudget.EMPTY;
        }
        Deque<Long> window = kind == HourlyBudget.Kind.TRIGGER ? triggers : stops;
        int max = kind == HourlyBudget.Kind.TRIGGER ? limits.triggersPerHour() : limits.stopsPerHour();
        long now = clockMillis.getAsLong();
        while (!window.isEmpty() && now - window.peekFirst() >= HOUR_MS) {
            window.pollFirst();
        }
        if (window.size() + count > max) {
            long retry = window.isEmpty() ? 3600 : (HOUR_MS - (now - window.peekFirst()) + 999) / 1000;
            String what = kind == HourlyBudget.Kind.TRIGGER ? "triggers" : "stops";
            throw ApiRefusal.rateLimited("Hourly limit for " + what + " reached: " + count + " needed, "
                            + Math.max(0, max - window.size()) + " of " + max + " left this hour.",
                    "Do not retry in a loop. Wait, use fewer runs, or ask the administrator to raise the limit "
                            + "(Settings screen).", retry);
        }
        for (int i = 0; i < count; i++) {
            window.addLast(now);
        }
        return new HourlyReservation(window, now, count);
    }

    private final class HourlyReservation implements HourlyBudget.Reservation {
        private final Deque<Long> window;
        private final long recorded;
        private int held;

        private HourlyReservation(Deque<Long> window, long recorded, int held) {
            this.window = window;
            this.recorded = recorded;
            this.held = held;
        }

        @Override
        public void refund(int count) {
            synchronized (OperationLimiter.this) {
                int n = Math.min(Math.max(0, count), held);
                held -= n;
                for (int i = 0; i < n; i++) {
                    window.removeFirstOccurrence(recorded); // absent if already evicted by age
                }
            }
        }

        @Override
        public int held() {
            synchronized (OperationLimiter.this) {
                return held;
            }
        }
    }

    /** Gateway-wide trigger and stop calls recorded in the last hour (for {@code me.get}); read-only. */
    public synchronized HourlyUsage hourlyUsage() {
        long now = clockMillis.getAsLong();
        return new HourlyUsage(countRecent(triggers, now), countRecent(stops, now));
    }

    /** Recorded trigger/stop calls of the last hour. */
    public record HourlyUsage(int triggers, int stops) {
    }

    private static int countRecent(Deque<Long> window, long now) {
        int n = 0;
        for (Long t : window) {
            if (now - t < HOUR_MS) {
                n++;
            }
        }
        return n;
    }

    /** Clears all windows and counters (tests). */
    public synchronized void reset() {
        triggers.clear();
        stops.clear();
        activeOperations = 0;
        activeDownloads = 0;
        notifyAll();
    }
}
