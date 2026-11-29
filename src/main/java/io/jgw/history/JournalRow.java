package io.jgw.history;

import java.time.Instant;

/**
 * One journal record as shown in the admin UI. Contains no sensitive details (see
 * {@link JournalQueryService#details}). Every text field is untrusted data (job names and error texts come from
 * requests and Jenkins, and the database file itself may have been edited): the UI must escape it, and nothing
 * here may ever be used for an authorization decision.
 *
 * @param id        row id, used for {@link JournalQueryService#details(long)}
 * @param requestId may be {@code null}
 * @param job       may be {@code null}
 * @param build     may be {@code null}
 * @param status    {@code OK} or the error code name
 * @param error     safe error text, may be {@code null}
 * @param details   whether encrypted details exist for this row
 * @param batch     number of the batch a batch event belongs to, or {@code null}
 */
public record JournalRow(long id, Instant time, String requestId, String source, String operation, String job,
                         String build, String status, long durationMs, String error, DetailsState details,
                         Long batch) {

    /** A row without a batch number. */
    public JournalRow(long id, Instant time, String requestId, String source, String operation, String job,
                      String build, String status, long durationMs, String error, DetailsState details) {
        this(id, time, requestId, source, operation, job, build, status, durationMs, error, details, null);
    }

    /** What the row holds in its encrypted details column. */
    public enum DetailsState {
        /** The event had no sensitive details. */
        NONE,
        /** Encrypted details are stored; read them with {@link JournalQueryService#details(long)}. */
        ENCRYPTED,
        /** The event had details but the vault was locked (no key): they were dropped, never stored in clear. */
        NOT_STORED_VAULT_LOCKED,
        /** The stored marker is not one this gateway writes (the file was edited). */
        UNKNOWN
    }
}
