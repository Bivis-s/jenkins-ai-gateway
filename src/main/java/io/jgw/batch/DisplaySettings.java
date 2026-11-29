package io.jgw.batch;

import io.jgw.core.JobName;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Job display settings of the admin UI (what the job browser shows; nothing to do with agent access).
 *
 * @param hidden     explicit entries by job or folder full name: {@code true} = hidden, {@code false} = shown
 * @param homeFolder folder the job browser opens at, or empty for the Jenkins root
 */
public record DisplaySettings(Map<String, Boolean> hidden, Optional<JobName> homeFolder) {

    public DisplaySettings {
        hidden = Collections.unmodifiableMap(new TreeMap<>(hidden));
    }
}
