package io.jgw.history;

import java.util.List;

/**
 * One page of search results, newest first.
 *
 * @param availability {@link JournalAvailability#AVAILABLE}; otherwise {@code rows} is empty and the UI should
 *                     show "journal unavailable"
 * @param rows         at most {@code limit} rows
 * @param offset       the (clamped) offset used
 * @param limit        the (clamped) limit used
 * @param hasMore      {@code true} if more rows match after this page
 */
public record JournalPage(JournalAvailability availability, List<JournalRow> rows, int offset, int limit,
                          boolean hasMore) {

    public JournalPage {
        rows = List.copyOf(rows);
    }

    public boolean available() {
        return availability == JournalAvailability.AVAILABLE;
    }

    static JournalPage unavailable(JournalAvailability availability, int offset, int limit) {
        return new JournalPage(availability, List.of(), offset, limit, false);
    }
}
