package io.jgw.core;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Records whether an operation call began sending a state-changing request (a {@code POST}) to Jenkins. One
 * instance per call, created by {@code web} and carried in the {@link OperationContext}. The Jenkins client marks it
 * immediately before it sends a POST (including when the send then fails, since the request may have reached
 * Jenkins); {@code web} reads it after the handler returned or failed to decide whether the call consumed the
 * hourly budget of {@code builds.trigger} / {@code builds.stop}. Thread-safe; once set it stays set.
 */
public final class MutationTracker {

    private final AtomicBoolean sent = new AtomicBoolean();

    /** Called right before a mutating request is sent (it may or may not reach Jenkins). */
    public void markSent() {
        sent.set(true);
    }

    /** {@code true} if a mutating request was (or may have been) sent during this call. */
    public boolean sent() {
        return sent.get();
    }
}
