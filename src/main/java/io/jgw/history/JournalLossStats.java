package io.jgw.history;

/**
 * How many journal records were lost, for the History screen (display only, never a policy input). Counted since
 * the journal file was created and persisted in it (counts not yet written, e.g. while the journal is unavailable,
 * are included).
 *
 * @param available        {@code false} if the persisted part could not be read (then only this process's
 *                         not-yet-persisted counts are included)
 * @param dropped          records never written (queue full, journal unavailable, write error)
 * @param droppedImportant of {@code dropped}: important records ({@link JournalImportance})
 * @param evicted          rows deleted early by the size limit (not counting deletion by the configured age limit)
 * @param evictedImportant of {@code evicted}: important rows
 */
public record JournalLossStats(boolean available, long dropped, long droppedImportant, long evicted,
                               long evictedImportant) {

    /** {@code true} if anything was lost. */
    public boolean any() {
        return dropped > 0 || evicted > 0;
    }
}
