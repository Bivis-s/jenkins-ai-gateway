package io.jgw.core;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Cooperative cancellation of one in-flight operation, e.g. when the vault locks or the
 * client disconnects. Thread-safe. Handlers call {@link #throwIfCancelled()} between upstream calls and
 * register {@link #onCancel(Runnable)} callbacks to abort blocking I/O (cancel the {@code HttpClient}
 * future, close the upstream stream).
 */
public final class CancellationToken {

    private final List<Runnable> callbacks = new CopyOnWriteArrayList<>();
    private volatile ErrorCode reason;

    /** Cancels because the vault locked ({@link ErrorCode#VAULT_LOCKED}). */
    public void cancel() {
        cancel(ErrorCode.VAULT_LOCKED);
    }

    /** Cancels (the first reason wins) and runs the callbacks once. Callback exceptions are swallowed. */
    public void cancel(ErrorCode reason) {
        Objects.requireNonNull(reason, "reason");
        synchronized (this) {
            if (this.reason != null) {
                return;
            }
            this.reason = reason;
        }
        for (Runnable r : callbacks) {
            try {
                r.run();
            } catch (RuntimeException ignored) {
                // a failing callback must not prevent the others
            }
        }
        callbacks.clear();
    }

    public boolean isCancelled() {
        return reason != null;
    }

    /** Registers a callback run on cancellation; runs it immediately if already cancelled. */
    public void onCancel(Runnable callback) {
        Objects.requireNonNull(callback, "callback");
        boolean runNow;
        synchronized (this) {
            runNow = reason != null;
            if (!runNow) {
                callbacks.add(callback);
            }
        }
        if (runNow) {
            callback.run();
        }
    }

    /**
     * @throws GatewayException with the cancellation reason ({@link GatewayException#vaultLocked()} for a vault lock)
     */
    public void throwIfCancelled() {
        ErrorCode r = reason;
        if (r == ErrorCode.VAULT_LOCKED) {
            throw GatewayException.vaultLocked();
        }
        if (r != null) {
            throw new GatewayException(r, "The operation was cancelled.", null, null);
        }
    }
}
