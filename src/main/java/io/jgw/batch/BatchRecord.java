package io.jgw.batch;

import java.time.Instant;

/**
 * One batch as stored (plain columns only; the run values are encrypted, see {@link BatchStore#values}).
 *
 * @param number        batch number, never reused ({@code #42})
 * @param name          1..120 characters, control characters removed
 * @param source        {@code ui} or {@code agent:<token name>}
 * @param sourceTokenId agent token id for agent batches (draft limit per token), {@code null} for the UI
 * @param status        stored status ({@link BatchStatus#derive} decides it)
 * @param created       creation time
 * @param started       launch time, {@code null} while {@link BatchStatus#DRAFT}
 * @param finished      when every run reached a terminal status, else {@code null}
 * @param stopRequested when a stop was requested, else {@code null}
 * @param rerunOf       source batch number of a rerun (the source may since have been deleted), else {@code null}
 * @param rerunKind     kind of rerun, else {@code null}
 * @param templateId    template the batch was launched from (it may since have been deleted), else {@code null}
 * @param templateName  that template's name at launch time, else {@code null}
 * @param confirmedBy   how the launch was confirmed: {@code password}, {@code window} or {@code agent}; for an
 *                      unlaunched draft {@code null} (saved because the agent lacked rights, decision C23) or
 *                      {@value LaunchService#FOR_REVIEW} (sent for review with {@code batches.draft}, decision C26);
 *                      display only, never an authority
 * @param delaySeconds  delay between the runs in whole seconds ({@link NewBatch#MIN_DELAY_SECONDS} to
 *                      {@link NewBatch#MAX_DELAY_SECONDS}), or {@code null} for no delay (also every batch stored
 *                      before {@code batches.db} version 4)
 */
public record BatchRecord(long number, String name, String source, String sourceTokenId, BatchStatus status,
                          Instant created, Instant started, Instant finished, Instant stopRequested, Long rerunOf,
                          RerunKind rerunKind, Long templateId, String templateName, String confirmedBy,
                          Integer delaySeconds) {

    /** A batch without a delay between its runs. */
    public BatchRecord(long number, String name, String source, String sourceTokenId, BatchStatus status,
                       Instant created, Instant started, Instant finished, Instant stopRequested, Long rerunOf,
                       RerunKind rerunKind, Long templateId, String templateName, String confirmedBy) {
        this(number, name, source, sourceTokenId, status, created, started, finished, stopRequested, rerunOf,
                rerunKind, templateId, templateName, confirmedBy, null);
    }

    /** {@code true} while never launched. */
    public boolean isDraft() {
        return started == null;
    }

    /**
     * {@code true} for an unlaunched draft that the agent sent for review on purpose ({@code batches.draft}, decision
     * C26); {@code false} for a draft saved because the agent lacked rights (C23) and for every launched batch. Read
     * from the sealed {@code confirmed_by} column.
     */
    public boolean isForReview() {
        return isDraft() && fromAgent() && LaunchService.FOR_REVIEW.equals(confirmedBy);
    }

    /**
     * How the launch was confirmed ({@code password}, {@code window} or {@code agent}) for display, or {@code null}
     * for an unlaunched draft: a draft was never confirmed, and its {@value LaunchService#FOR_REVIEW} marker is not a
     * confirmation.
     */
    public String launchConfirmation() {
        return isDraft() ? null : confirmedBy;
    }

    /** {@code true} for batches created through the agent API. */
    public boolean fromAgent() {
        return source.startsWith(BatchStore.AGENT_SOURCE_PREFIX);
    }
}
