package io.jgw.history;

/**
 * Whether the journal can currently be read and written. The journal is an audit aid, never a source of policy:
 * when it is unavailable, agent requests and the admin UI keep working; the UI just shows this state.
 */
public enum JournalAvailability {
    /** The journal database is open and usable. */
    AVAILABLE,
    /**
     * {@code journal.db} carries a schema version newer than this gateway understands (e.g. after a downgrade).
     * The file is left untouched; nothing is recorded until it is moved away or the newer gateway is used.
     */
    NEWER_SCHEMA,
    /**
     * {@code journal.db} carries an older schema version of a pre-release build, which this version does not read
     * (decision E21). The file is left untouched; nothing is recorded until it is moved away (a new journal is then
     * started).
     */
    OLDER_SCHEMA,
    /** The database could not be opened or is failing (I/O error, disk full, shutting down...). Retried later. */
    UNAVAILABLE
}
