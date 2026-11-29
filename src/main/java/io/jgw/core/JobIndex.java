package io.jgw.core;

import java.util.List;

/**
 * Every item of the Jenkins tree that the gateway could read in one bounded request (folders and jobs), in Jenkins
 * order, parents before their children.
 *
 * @param items     the items
 * @param truncated {@code true} when the tree was larger than the bounds (depth, items per level, total items), so
 *                  items may be missing
 */
public record JobIndex(List<IndexedJob> items, boolean truncated) {

    public JobIndex {
        items = List.copyOf(items);
    }
}
