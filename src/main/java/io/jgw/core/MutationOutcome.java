package io.jgw.core;

/** Result of a queue cancellation or a build stop sent through {@link JenkinsPort}. */
public enum MutationOutcome {
    /** The POST was sent. */
    SENT,
    /** The build was not running; nothing was sent (decision C12). */
    NOT_RUNNING,
    /**
     * The queue item had already left the queue: either nothing was sent (the item was no longer waiting when it was
     * read), or the one cancel POST was answered with 404, 422 or 500, which normally means that the item left the
     * queue in between (decision H7). The caller reads the item again to learn its real state; the POST is never
     * re-sent.
     */
    ALREADY_LEFT_QUEUE,
    /** The queue item belongs to another job; nothing was sent. */
    JOB_MISMATCH
}
