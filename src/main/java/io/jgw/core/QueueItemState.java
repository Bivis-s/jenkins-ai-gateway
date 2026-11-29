package io.jgw.core;

import java.util.Objects;
import java.util.Optional;

/**
 * State of one Jenkins queue item.
 *
 * @param state state
 * @param why   the reason Jenkins gives for waiting (untrusted text, cut to 1000 characters), or {@code null}
 * @param build build number once started, else {@code null}
 * @param job   the job of the item, from its {@code task.url}, if it could be resolved
 */
public record QueueItemState(State state, String why, Integer build, Optional<JobName> job) {

    /**
     * Queue item states. {@code LEFT}: the item has left the queue (Jenkins reports a {@code LeftItem}, neither
     * cancelled nor with a build number yet) because an executor took it and has not created the build yet; it lasted
     * a few milliseconds when measured (integration/jenkins/API-NOTES.md, summary item 17).
     */
    public enum State { WAITING, LEFT, STARTED, CANCELLED, GONE }

    public QueueItemState {
        Objects.requireNonNull(state, "state");
        job = job == null ? Optional.empty() : job;
    }
}
