package io.jgw.web.api;

import io.jgw.core.CancellationToken;
import io.jgw.core.ErrorCode;
import io.jgw.core.VaultLockListener;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.DisposableBean;

/**
 * Registry of in-flight agent calls and their {@link CancellationToken}s.
 *
 * <ul>
 *   <li>{@link #onLock()}: cancels every in-flight call with {@link ErrorCode#VAULT_LOCKED}; handlers abort their
 *       upstream I/O through the token callbacks, and the caller's checks reject every new call.</li>
 *   <li>Deadline watchdog: {@link Registration#armDeadline(Instant)} schedules a cancellation with
 *       {@link ErrorCode#TIMEOUT} shortly after the operation deadline, so a handler blocked in I/O is interrupted even if it
 *       does not poll {@code checkActive()}. This also bounds artifact downloads by the download time limit.</li>
 * </ul>
 * Thread-safe.
 */
public final class InFlightRegistry implements VaultLockListener, DisposableBean {

    /** Delay after the operation deadline before the watchdog cancels a call that is still running. */
    public static final Duration WATCHDOG_GRACE = Duration.ofSeconds(2);

    private final Map<String, CancellationToken> inFlight = new ConcurrentHashMap<>();
    private final ScheduledThreadPoolExecutor watchdog = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "jgw-api-deadline-watchdog");
        t.setDaemon(true);
        return t;
    });

    public InFlightRegistry() {
        watchdog.setRemoveOnCancelPolicy(true);
    }

    /** One registered call; close it when the call (including a streamed body) is finished. */
    public final class Registration implements AutoCloseable {
        private final String requestId;
        private final CancellationToken token;
        private volatile ScheduledFuture<?> deadlineTask;

        private Registration(String requestId, CancellationToken token) {
            this.requestId = requestId;
            this.token = token;
        }

        public CancellationToken token() {
            return token;
        }

        /**
         * Schedules cancellation with {@link ErrorCode#TIMEOUT} at {@code deadline} plus {@link #WATCHDOG_GRACE}: the
         * watchdog is a backstop, handlers' own deadline handling (e.g. a trigger answering outcome "unknown")
         * comes first.
         */
        public void armDeadline(Instant deadline) {
            long delayMs = Math.max(0, Duration.between(Instant.now(), deadline.plus(WATCHDOG_GRACE)).toMillis());
            ScheduledFuture<?> previous = deadlineTask;
            if (previous != null) {
                previous.cancel(false);
            }
            deadlineTask = watchdog.schedule(() -> token.cancel(ErrorCode.TIMEOUT), delayMs, TimeUnit.MILLISECONDS);
        }

        @Override
        public void close() {
            ScheduledFuture<?> task = deadlineTask;
            if (task != null) {
                task.cancel(false);
            }
            inFlight.remove(requestId, token);
        }
    }

    /** Registers a new call. */
    public Registration register(String requestId) {
        CancellationToken token = new CancellationToken();
        inFlight.put(requestId, token);
        return new Registration(requestId, token);
    }

    /** Number of registered calls. */
    public int size() {
        return inFlight.size();
    }

    /** Cancels every in-flight call (vault locked). Fast, never throws. */
    @Override
    public void onLock() {
        for (CancellationToken token : inFlight.values()) {
            token.cancel(ErrorCode.VAULT_LOCKED);
        }
    }

    @Override
    public void destroy() {
        watchdog.shutdownNow();
    }
}
