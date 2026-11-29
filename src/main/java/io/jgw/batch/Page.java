package io.jgw.batch;

import java.util.List;

/**
 * One page of results.
 *
 * @param items   the items
 * @param offset  offset of the first item
 * @param limit   requested page size
 * @param hasMore whether more items follow
 */
public record Page<T>(List<T> items, int offset, int limit, boolean hasMore) {

    public Page {
        items = List.copyOf(items);
    }
}
