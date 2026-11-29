package io.jgw.batch;

import java.util.EnumSet;
import java.util.Set;

/**
 * Status of one run of a batch. The allowed transitions are exactly these ({@link #canBecome}); anything else is
 * refused by {@link BatchStore#updateRun}:
 * <pre>
 * PENDING  -> CANCELLED | SKIPPED | ERROR | QUEUED (POST sent) | UNKNOWN (POST may have been sent)
 * QUEUED   -> RUNNING | SUCCESS | UNSTABLE | FAILURE | ABORTED | NOT_BUILT | CANCELLED | UNKNOWN | ERROR
 * RUNNING  -> SUCCESS | UNSTABLE | FAILURE | ABORTED | NOT_BUILT | UNKNOWN
 * terminal -> nothing
 * </pre>
 * A status may always be written again unchanged (to update the other fields of the run).
 */
public enum RunStatus {
    PENDING, SKIPPED, QUEUED, RUNNING, SUCCESS, UNSTABLE, FAILURE, ABORTED, NOT_BUILT, CANCELLED, UNKNOWN, ERROR;

    private static final Set<RunStatus> BUILD_RESULTS = EnumSet.of(SUCCESS, UNSTABLE, FAILURE, ABORTED, NOT_BUILT);

    /** Everything except {@link #PENDING}, {@link #QUEUED} and {@link #RUNNING}. */
    public boolean terminal() {
        return this != PENDING && this != QUEUED && this != RUNNING;
    }

    /** Whether the run has ended without success (a run that has not ended yet has not failed). */
    public boolean failed() {
        return terminal() && this != SUCCESS;
    }

    /** Whether this is a Jenkins build result. */
    public boolean isBuildResult() {
        return BUILD_RESULTS.contains(this);
    }

    /** Whether a run in this status may move to {@code next} (see the class comment). */
    public boolean canBecome(RunStatus next) {
        if (next == this) {
            return true;
        }
        return switch (this) {
            case PENDING -> next == CANCELLED || next == SKIPPED || next == ERROR || next == QUEUED || next == UNKNOWN;
            case QUEUED -> next == RUNNING || next.isBuildResult() || next == CANCELLED || next == UNKNOWN
                    || next == ERROR;
            case RUNNING -> next.isBuildResult() || next == UNKNOWN;
            default -> false;
        };
    }
}
