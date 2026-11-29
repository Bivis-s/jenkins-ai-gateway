package io.jgw.core;

import java.time.Duration;

/**
 * The gateway-wide concurrency limits ({@link Limits#maxConcurrentOperations()},
 * {@link Limits#maxConcurrentDownloads()}) for work that is not an agent call: admin UI reads of Jenkins, batch
 * launches and batch tracking. Implemented by {@code web} with the same counters as the agent API, so the
 * UI and background work can never exceed the limits together with the agent. Unlike an agent call, which is refused
 * at once, {@link #acquire} waits for a free slot up to {@code maxWait}. Implementations are thread-safe.
 */
public interface ConcurrencyGate {

    /**
     * Takes one operation slot (and one download slot when {@code download}), waiting up to {@code maxWait}.
     *
     * @throws GatewayException {@link ErrorCode#RATE_LIMITED} when no slot became free in time
     */
    Slot acquire(boolean download, Limits limits, Duration maxWait);

    /** Slots held by one piece of work; {@link #close()} releases them and is idempotent. */
    interface Slot extends AutoCloseable {
        @Override
        void close();
    }
}
