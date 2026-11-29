package io.jgw.core;

/** Per-job rights granted by an {@link AllowRule}. {@code TRIGGER} and {@code STOP} require {@code READ}. */
public enum Permission {
    /** See the job, its builds, logs, artifacts, tests, stages and queue items. */
    READ,
    /** Start builds ({@code builds.trigger}). */
    TRIGGER,
    /** Stop running builds ({@code builds.stop}), including builds not started by the agent. */
    STOP
}
