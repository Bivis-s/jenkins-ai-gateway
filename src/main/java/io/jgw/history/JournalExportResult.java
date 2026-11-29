package io.jgw.history;

/**
 * Outcome of a journal export.
 *
 * @param rows     records written to the output
 * @param complete {@code false} if the journal became unavailable before every matching record was written (the
 *                 output then ends early and must not be treated as complete)
 */
public record JournalExportResult(long rows, boolean complete) {
}
