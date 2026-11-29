package io.jgw.core;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * One element of a {@link ParamType#RUN_LIST} parameter, already validated by {@link ParamValidator}.
 *
 * @param job        job full name, when the element names one
 * @param run        1-based run position of an existing batch, when the element names one
 * @param parameters parameter values as strings (booleans already converted), never {@code null}
 */
public record RunSpec(Optional<JobName> job, OptionalInt run, Map<String, String> parameters) {

    public RunSpec {
        Objects.requireNonNull(job, "job");
        Objects.requireNonNull(run, "run");
        parameters = parameters == null ? Map.of() : java.util.Collections.unmodifiableMap(
                new java.util.LinkedHashMap<>(parameters));
    }

    @Override
    public String toString() {
        // Values may be sensitive: never print them.
        return "RunSpec[job=" + job.map(JobName::fullName).orElse("-") + ", run="
                + (run.isPresent() ? run.getAsInt() : "-") + ", parameters=" + parameters.keySet() + "]";
    }
}
