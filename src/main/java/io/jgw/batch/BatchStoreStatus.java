package io.jgw.batch;

/** State of {@code batches.db}, decided when the process starts (decision H10). */
public enum BatchStoreStatus {
    /** Opened and valid; batch features are available. */
    OK,
    /** Corrupt, foreign or edited file: left untouched, batch features off. */
    CORRUPT,
    /** Written by a pre-release build in a format this version does not read: left untouched, batch features off. */
    OLDER_SCHEMA,
    /** Written by a newer gateway version: left untouched, batch features off. */
    NEWER_SCHEMA,
    /** Could not be opened (I/O error): batch features off. */
    UNAVAILABLE
}
