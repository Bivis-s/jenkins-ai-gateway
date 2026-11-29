package io.jgw.vault;

/**
 * Optimistic-locking failure: the form was built from an older vault revision (AGENTS.md §2 invariant 2). The UI maps it to
 * HTTP 409 and asks the administrator to reload. Nothing was changed.
 */
public class VaultConflictException extends RuntimeException {

    private final long expectedRevision;
    private final long currentRevision;

    public VaultConflictException(long expectedRevision, long currentRevision) {
        super("The configuration was changed meanwhile (form revision " + expectedRevision + ", current revision "
                + currentRevision + "). Reload the page and try again.");
        this.expectedRevision = expectedRevision;
        this.currentRevision = currentRevision;
    }

    public long expectedRevision() {
        return expectedRevision;
    }

    public long currentRevision() {
        return currentRevision;
    }
}
