package io.jgw.batch;

import java.util.List;
import java.util.Objects;

/** Status of a batch, always derived from the batch row and its runs ({@link #derive}). */
public enum BatchStatus {
    DRAFT, RUNNING, SUCCESS, PARTIAL, FAILED, ABORTED;

    /**
     * Derives the status, in this order:
     * <ol>
     *   <li>never launched ({@code started} is {@code null}) - {@link #DRAFT};</li>
     *   <li>a stop was requested - {@link #ABORTED} (at once and final; runs are still tracked until they end);</li>
     *   <li>any run PENDING, QUEUED or RUNNING - {@link #RUNNING};</li>
     *   <li>all runs SUCCESS - {@link #SUCCESS}; at least one SUCCESS - {@link #PARTIAL}; otherwise (also with no
     *       runs at all) - {@link #FAILED}.</li>
     * </ol>
     */
    public static BatchStatus derive(BatchRecord batch, List<RunStatus> runs) {
        Objects.requireNonNull(batch, "batch");
        Objects.requireNonNull(runs, "runs");
        if (batch.started() == null) {
            return DRAFT;
        }
        if (batch.stopRequested() != null) {
            return ABORTED;
        }
        if (runs.stream().anyMatch(r -> !r.terminal())) {
            return RUNNING;
        }
        long success = runs.stream().filter(r -> r == RunStatus.SUCCESS).count();
        if (!runs.isEmpty() && success == runs.size()) {
            return SUCCESS;
        }
        return success > 0 ? PARTIAL : FAILED;
    }
}
