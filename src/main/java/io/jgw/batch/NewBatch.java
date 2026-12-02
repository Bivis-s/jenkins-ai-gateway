package io.jgw.batch;

import java.time.Instant;
import java.util.Objects;

/**
 * A batch to insert with {@link BatchStore#insertBatch}. A draft has {@code status} {@link BatchStatus#DRAFT} and
 * {@code started == null}; a launched batch has {@link BatchStatus#RUNNING} and a start time.
 *
 * @param name          batch name (cleaned and cut to 120 characters by the store; must not end up empty)
 * @param source        {@code ui} or {@code agent:<token name>}
 * @param sourceTokenId agent token id, {@code null} for the UI
 * @param status        {@link BatchStatus#DRAFT} or {@link BatchStatus#RUNNING}
 * @param created       creation time
 * @param started       launch time, {@code null} for a draft
 * @param rerunOf       source batch of a rerun, or {@code null}
 * @param rerunKind     kind of rerun, or {@code null}
 * @param templateId    template id, or {@code null}
 * @param templateName  template name, or {@code null}
 * @param confirmedBy   {@code password}, {@code window}, {@code agent}; for a draft {@code null}, or
 *                      {@value LaunchService#FOR_REVIEW} for a draft sent for review ({@code batches.draft})
 * @param delaySeconds  delay between the runs in whole seconds ({@value #MIN_DELAY_SECONDS} to
 *                      {@value #MAX_DELAY_SECONDS}), or {@code null} for no delay
 */
public record NewBatch(String name, String source, String sourceTokenId, BatchStatus status, Instant created,
                       Instant started, Long rerunOf, RerunKind rerunKind, Long templateId, String templateName,
                       String confirmedBy, Integer delaySeconds) {

    /** Smallest delay between runs, in seconds. */
    public static final int MIN_DELAY_SECONDS = 1;
    /** Largest delay between runs, in seconds. */
    public static final int MAX_DELAY_SECONDS = 3600;

    /** @throws IllegalArgumentException for a delay outside {@value #MIN_DELAY_SECONDS}..{@value #MAX_DELAY_SECONDS} */
    public NewBatch {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(created, "created");
        if (delaySeconds != null && (delaySeconds < MIN_DELAY_SECONDS || delaySeconds > MAX_DELAY_SECONDS)) {
            throw new IllegalArgumentException("the delay between runs is " + MIN_DELAY_SECONDS + " to "
                    + MAX_DELAY_SECONDS + " seconds");
        }
    }

    /** A batch without a delay between its runs. */
    public NewBatch(String name, String source, String sourceTokenId, BatchStatus status, Instant created,
                    Instant started, Long rerunOf, RerunKind rerunKind, Long templateId, String templateName,
                    String confirmedBy) {
        this(name, source, sourceTokenId, status, created, started, rerunOf, rerunKind, templateId, templateName,
                confirmedBy, null);
    }
}
