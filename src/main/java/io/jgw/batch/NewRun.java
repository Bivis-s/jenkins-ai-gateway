package io.jgw.batch;

import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.ParamDefinition;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A run to insert with {@link BatchStore#insertBatch}; positions are assigned 1..n in list order.
 *
 * @param job         the job
 * @param kind        job kind, or {@code null} when not known (drafts)
 * @param values      parameter values to store (encrypted)
 * @param definitions definition snapshot to store (encrypted); {@code null} only for draft batches
 */
public record NewRun(JobName job, JobKind kind, Map<String, String> values, List<ParamDefinition> definitions) {

    public NewRun {
        Objects.requireNonNull(job, "job");
        values = values == null ? Map.of() : Map.copyOf(values);
        definitions = definitions == null ? null : List.copyOf(definitions);
    }

    @Override
    public String toString() {
        return "NewRun[" + job + ", " + values.size() + " values]";
    }
}
