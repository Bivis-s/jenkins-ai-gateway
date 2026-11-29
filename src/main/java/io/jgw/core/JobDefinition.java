package io.jgw.core;

import java.util.List;
import java.util.Objects;

/**
 * The definition of one Jenkins item, as needed to launch it.
 *
 * @param fullName  the item's full name (verified to be exactly the requested one)
 * @param kind      item kind
 * @param buildable whether Jenkins can build it now ({@code false} for disabled jobs and for containers)
 * @param params    parameter definitions in Jenkins order
 */
public record JobDefinition(JobName fullName, JobKind kind, boolean buildable, List<ParamDefinition> params) {

    public JobDefinition {
        Objects.requireNonNull(fullName, "fullName");
        Objects.requireNonNull(kind, "kind");
        params = params == null ? List.of() : List.copyOf(params);
    }
}
