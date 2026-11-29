package io.jgw.history;

/** A journal export that was refused before anything was written. */
public final class JournalExportRefusedException extends RuntimeException {

    public enum Reason {
        /** Another export is running (one at a time). */
        BUSY,
        /** The journal is unavailable. */
        UNAVAILABLE
    }

    private final Reason reason;

    public JournalExportRefusedException(Reason reason) {
        super(reason == Reason.BUSY ? "Another journal export is running." : "The journal is unavailable.", null,
                false, false);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
