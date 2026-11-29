package io.jgw.core;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * One journal record. Denials are journaled too (bad token, disabled operation, job outside the
 * allowlist), as are admin events such as failed unlock attempts.
 *
 * <p>Never put tokens, passwords, log or artifact contents into any field. Only {@link #sensitive()} may hold
 * trigger parameter values; {@code history} stores it encrypted with the key from {@link JournalKeyProvider}
 * and drops it when no key is available.
 *
 * @param time       event time
 * @param requestId  request id, or {@code null} for events without one
 * @param source     {@link #SOURCE_UI}, {@code "agent:<token name>"} (see {@link #agentSource}), or
 *                   {@link #SOURCE_ANONYMOUS} for unauthenticated API calls
 * @param operation  operation id (e.g. {@code builds.trigger}) or admin event (e.g. {@code admin.unlock})
 * @param job        job full name, or {@code null}
 * @param build      build reference as text, or {@code null}
 * @param status     {@code null} for success, otherwise the error code
 * @param durationMs processing time in milliseconds
 * @param error      safe error text (the agent-facing message), or {@code null}
 * @param sensitive  encrypted-at-rest details, or {@code null}
 * @param batch      number of the batch the record belongs to, or {@code null}
 */
public record JournalEntry(Instant time, String requestId, String source, String operation, String job,
                           String build, ErrorCode status, long durationMs, String error, Sensitive sensitive,
                           Long batch) {

    public static final String SOURCE_UI = "ui";
    public static final String SOURCE_ANONYMOUS = "anonymous";
    /** Source of records the gateway writes on its own, e.g. when a batch finishes ({@code batch.finished}). */
    public static final String SOURCE_GATEWAY = "gateway";

    public JournalEntry {
        Objects.requireNonNull(time, "time");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(operation, "operation");
    }

    /** A record that belongs to no batch. */
    public JournalEntry(Instant time, String requestId, String source, String operation, String job, String build,
                        ErrorCode status, long durationMs, String error, Sensitive sensitive) {
        this(time, requestId, source, operation, job, build, status, durationMs, error, sensitive, null);
    }

    /** Journal source for an agent token. */
    public static String agentSource(AgentPrincipal principal) {
        return "agent:" + principal.name();
    }

    /** {@code true} if the request succeeded. */
    public boolean success() {
        return status == null;
    }

    /** Status text as stored and displayed: {@code OK} or the error code name. */
    public String statusText() {
        return status == null ? "OK" : status.name();
    }

    /**
     * Details stored only encrypted: trigger parameter names and values, the queue id and, for batch
     * events, a JSON document built from explicit fields (batch, runs, values, outcomes).
     *
     * @param parameters trigger parameters as sent to Jenkins (never password/credential types: unsupported)
     * @param queueId    Jenkins queue id, or {@code null}
     * @param document   JSON text of a batch event (at most {@link #MAX_DOCUMENT_BYTES} UTF-8 bytes), or {@code null}
     */
    public record Sensitive(Map<String, String> parameters, Long queueId, String document) {

        /** Longest document the journal stores; a longer one is replaced by {@code {"truncated":true}}. */
        public static final int MAX_DOCUMENT_BYTES = 1024 * 1024;

        public Sensitive {
            parameters = parameters == null ? Map.of() : Map.copyOf(parameters);
        }

        /** Details without a document. */
        public Sensitive(Map<String, String> parameters, Long queueId) {
            this(parameters, queueId, null);
        }

        /** Never prints values. */
        @Override
        public String toString() {
            return "Sensitive[" + parameters.size() + " parameters, queueId=" + (queueId == null ? "none" : "set")
                    + ", document=" + (document == null ? "none" : "set") + "]";
        }
    }
}
