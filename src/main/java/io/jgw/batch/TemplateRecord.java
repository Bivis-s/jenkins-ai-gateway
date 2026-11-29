package io.jgw.batch;

import io.jgw.core.JobName;
import java.time.Instant;
import java.util.List;

/**
 * A batch template: a named list of jobs. Templates are never edited; a clone is a new template.
 *
 * @param id             template id, never reused
 * @param name           1..120 characters
 * @param description    up to 1000 characters, or {@code null}
 * @param jobs           jobs in order
 * @param clonedFrom     id of the template it was cloned from (it may since have been deleted), or {@code null}
 * @param clonedFromName that template's name, or {@code null}
 * @param created        creation time
 */
public record TemplateRecord(long id, String name, String description, List<JobName> jobs, Long clonedFrom,
                             String clonedFromName, Instant created) {

    public TemplateRecord {
        jobs = List.copyOf(jobs);
    }
}
