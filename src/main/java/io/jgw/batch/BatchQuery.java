package io.jgw.batch;

/**
 * Filter of {@link BatchStore#search}. Every component is optional ({@code null} = no filter).
 *
 * @param status batch status
 * @param source {@code ui} (UI batches), {@code agent} (any agent token) or an exact source such as
 *               {@code agent:ci-bot}
 * @param text   case-insensitive substring of the batch name or of a run's job full name
 */
public record BatchQuery(BatchStatus status, String source, String text) {

    public static final BatchQuery ALL = new BatchQuery(null, null, null);
}
