package io.jgw.history;

import io.jgw.core.JournalRetention;

/**
 * Disk use of the journal and the retention rules in effect, for the Journal and Settings screens (display only).
 *
 * @param available     {@code false} if the journal is unavailable ({@link #bytes} is then 0)
 * @param bytes         database plus WAL on disk
 * @param maxBytes      size cap in effect
 * @param retention     retention in effect; {@code null} while the administrator's settings are unknown (the vault was
 *                      not unlocked since the gateway started): then nothing is deleted by age and the cap is the
 *                      largest allowed one
 */
public record JournalUsage(boolean available, long bytes, long maxBytes, JournalRetention retention) {

    /** Share of the cap from which the screens warn. */
    public static final int WARN_PERCENT = 80;

    /** {@code true} while the administrator's retention settings are known. */
    public boolean settingsKnown() {
        return retention != null;
    }

    /** Used share of the cap in percent (rounded down, at least 0). */
    public int percent() {
        return maxBytes <= 0 ? 0 : (int) Math.max(0, Math.min(1000, bytes * 100 / maxBytes));
    }

    /** {@code true} when the journal uses {@value #WARN_PERCENT} % of its cap or more. */
    public boolean nearCap() {
        return available && maxBytes > 0 && bytes * 100 >= (long) WARN_PERCENT * maxBytes;
    }
}
