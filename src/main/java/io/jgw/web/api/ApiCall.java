package io.jgw.web.api;

import io.jgw.core.AgentPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Per-request state of one agent API call, created by {@link ApiAuthenticator} (before any check) and stored as a
 * request attribute. Holds the request id, the start time (journal duration) and, once the token was verified,
 * the calling agent. Never holds the token itself.
 */
public final class ApiCall {

    /** Request attribute holding the {@link ApiCall}. */
    public static final String ATTRIBUTE = ApiCall.class.getName();

    private final String requestId;
    private final Instant startedAt;
    private final long startNanos;
    private volatile AgentPrincipal principal;
    private volatile boolean journaled;

    ApiCall() {
        this.requestId = UUID.randomUUID().toString();
        this.startedAt = Instant.now();
        this.startNanos = System.nanoTime();
    }

    /** Returns the call stored on the request, or creates and stores a new one. */
    public static ApiCall begin(HttpServletRequest request) {
        ApiCall existing = current(request);
        if (existing != null) {
            return existing;
        }
        ApiCall call = new ApiCall();
        request.setAttribute(ATTRIBUTE, call);
        return call;
    }

    /** The call stored on the request, or {@code null}. */
    public static ApiCall current(HttpServletRequest request) {
        return request.getAttribute(ATTRIBUTE) instanceof ApiCall c ? c : null;
    }

    public String requestId() {
        return requestId;
    }

    public Instant startedAt() {
        return startedAt;
    }

    public long elapsedMillis() {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    /** The authenticated agent, or {@code null} before/without successful authentication. */
    public AgentPrincipal principal() {
        return principal;
    }

    void authenticated(AgentPrincipal principal) {
        this.principal = Objects.requireNonNull(principal, "principal");
    }

    /** Marks the call as journaled; returns {@code false} if it already was (one entry per call). */
    boolean markJournaled() {
        synchronized (this) {
            if (journaled) {
                return false;
            }
            journaled = true;
            return true;
        }
    }
}
