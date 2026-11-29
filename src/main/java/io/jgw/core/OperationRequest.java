package io.jgw.core;

import java.util.Objects;
import java.util.Optional;

/**
 * A schema-validated request for one operation.
 *
 * @param operation the descriptor
 * @param params    validated, typed parameters (defaults applied) from {@link ParamValidator}
 */
public record OperationRequest(OperationDescriptor operation, ValidatedParams params) {

    public OperationRequest {
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(params, "params");
    }

    /** The job named by {@link OperationDescriptor#jobParam()} (already allowlist-checked), if the operation has one. */
    public Optional<JobName> job() {
        return operation.jobParam() == null ? Optional.empty() : params.job(operation.jobParam());
    }

    /** The {@code build} parameter (default {@code lastBuild} where the catalog says so), if present. */
    public Optional<BuildRef> build() {
        return params.build("build");
    }
}
