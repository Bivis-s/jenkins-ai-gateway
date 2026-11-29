package io.jgw.history;

import java.util.List;

/**
 * Distinct values for the filter dropdowns of the admin UI (each list sorted, capped at {@value #MAX_VALUES}
 * entries). Untrusted data: escape when rendering.
 */
public record JournalFacets(JournalAvailability availability, List<String> operations, List<String> statuses,
                            List<String> sources) {

    public static final int MAX_VALUES = 200;

    public JournalFacets {
        operations = List.copyOf(operations);
        statuses = List.copyOf(statuses);
        sources = List.copyOf(sources);
    }

    static JournalFacets unavailable(JournalAvailability availability) {
        return new JournalFacets(availability, List.of(), List.of(), List.of());
    }
}
