package io.jgw.batch;

import io.jgw.core.JobName;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * A template to insert with {@link BatchStore#insertTemplate}.
 *
 * @param name           1..120 characters after cleaning
 * @param description    up to 1000 characters, or {@code null}
 * @param jobs           1..{@link io.jgw.core.Limits#MAX_MAX_BATCH_RUNS} jobs
 * @param clonedFrom     source template id of a clone, or {@code null}
 * @param clonedFromName source template name of a clone, or {@code null}
 * @param created        creation time
 */
public record NewTemplate(String name, String description, List<JobName> jobs, Long clonedFrom,
                          String clonedFromName, Instant created) {

    public NewTemplate {
        jobs = List.copyOf(jobs);
        Objects.requireNonNull(created, "created");
    }
}
