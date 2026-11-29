package io.jgw.core;

import java.util.Objects;

/**
 * One item of the whole-tree {@link JobIndex}.
 *
 * @param fullName the item's full name
 * @param kind     item kind
 */
public record IndexedJob(JobName fullName, JobKind kind) {

    public IndexedJob {
        Objects.requireNonNull(fullName, "fullName");
        Objects.requireNonNull(kind, "kind");
    }
}
