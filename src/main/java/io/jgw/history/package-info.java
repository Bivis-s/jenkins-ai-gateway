/**
 * Journal on SQLite via plain JDBC (one table plus a schema version). Sensitive details (trigger
 * parameters, queue id) are stored encrypted with the key from {@code core.JournalKeyProvider}.
 *
 * <p><b>Boundary rules (enforced by {@code ArchitectureTest}):</b> depends only on {@code io.jgw.core}; never on
 * {@code vault}, {@code jenkins} or {@code web}. Implements {@code core.JournalRecorder}. Nothing stored here can
 * widen access rights.
 */
package io.jgw.history;
