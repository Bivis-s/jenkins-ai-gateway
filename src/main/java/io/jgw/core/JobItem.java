package io.jgw.core;

import java.util.List;
import java.util.Objects;

/**
 * One item of a Jenkins folder level, as the admin UI's job browser shows it.
 *
 * @param fullName  the item's full name (verified against the folder it was listed in)
 * @param name      last segment of the full name
 * @param kind      item kind; containers are never launched
 * @param disabled  the job is disabled in Jenkins (always {@code false} for containers)
 * @param lastBuild last build, or {@code null} if there is none (or the item is a container)
 * @param params    parameter definitions in Jenkins order (empty for containers)
 */
public record JobItem(JobName fullName, String name, JobKind kind, boolean disabled, LastBuild lastBuild,
                      List<ParamDefinition> params) {

    public JobItem {
        Objects.requireNonNull(fullName, "fullName");
        Objects.requireNonNull(kind, "kind");
        name = name == null ? fullName.name() : name;
        params = params == null ? List.of() : List.copyOf(params);
    }
}
