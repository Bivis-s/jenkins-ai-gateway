package io.jgw.history;

import java.io.IOException;
import java.io.OutputStream;

/**
 * Read side of the journal for the admin UI. Implemented by {@link SqliteJournal}.
 *
 * <p><b>Never a source of policy (AGENTS.md §2 invariant 3, acceptance criterion 10).</b> The journal file is not authenticated as a
 * whole and may be edited, replaced or deleted by anyone with access to the data volume. Results are for display
 * only; no authorization, rate limit or policy decision may read them. The methods never throw: when the journal
 * cannot be used they report a {@link JournalAvailability} other than {@code AVAILABLE} instead.
 */
public interface JournalQueryService {

    /** Default page size for the UI. */
    int DEFAULT_LIMIT = 50;
    /** Largest accepted page size; larger limits are clamped. */
    int MAX_LIMIT = 500;

    /**
     * Rows matching {@code filter}, newest first (by event time, then id).
     *
     * @param filter {@code null} = {@link JournalFilter#all()}
     * @param limit  clamped to [1, {@link #MAX_LIMIT}]
     * @param offset clamped to [0, 10_000_000]
     */
    JournalPage search(JournalFilter filter, int limit, int offset);

    /**
     * Decrypts the details of row {@code id} on demand. Needs the vault unlocked; returns a non-available status
     * (never throws) when locked, missing, or when authentication fails.
     */
    JournalDetails details(long id);

    /** Distinct operations, statuses and sources for filter dropdowns. */
    JournalFacets facets();

    /** Current state of the journal, for an "unavailable" banner. */
    JournalAvailability availability();

    /** Records dropped and rows evicted early by the size limit, for a warning on the History screen. */
    JournalLossStats lossStats();

    /** Disk use and the retention rules in effect, for the size warning (display only). */
    JournalUsage usage();

    /**
     * Writes every row matching {@code filter} to {@code out}, oldest first, with decrypted details (see
     * {@link JournalExportFormat}). Streams in pages; never loads the whole journal into memory. For the admin UI only;
     * the agent API has no export.
     *
     * @return the number of rows written and whether the export is complete
     * @throws JournalExportRefusedException before anything was written: another export is running, or the journal
     *                                       is unavailable
     * @throws IOException                   writing to {@code out} failed
     */
    JournalExportResult export(JournalFilter filter, JournalExportFormat format, OutputStream out) throws IOException;

    /** The administrator changed the retention settings: apply them soon (asynchronously). Never throws. */
    void retentionSettingsChanged();
}
