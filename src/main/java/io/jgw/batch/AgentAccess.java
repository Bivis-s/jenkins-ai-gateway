package io.jgw.batch;

import io.jgw.core.AllowRule;
import io.jgw.core.Allowlist;
import io.jgw.core.JobName;
import io.jgw.core.Permission;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * What the agent may do with jobs, as the admin UI shows it (decision H2). Every answer comes from the same
 * {@link Allowlist} code that checks the agent's requests, evaluated on the current policy snapshot, so the UI and
 * the agent's real rights cannot differ. Nothing here grants or changes anything.
 */
public final class AgentAccess {

    /** Badge text when the agent cannot read the job. */
    public static final String NO_ACCESS = "—";
    /** Tooltip of a badge when no allowlist rule covers the job. */
    public static final String NO_RULE = "no rule";
    /** The agent operation that launches batches and templates. */
    public static final String BATCH_CREATE_OPERATION = "batches.create";

    private AgentAccess() {
    }

    /**
     * The agent's rights on one job: {@code R}, {@code RT}, {@code RS}, {@code RTS} or {@code —}.
     *
     * @param text rights text
     * @param rule pattern of the rule that decides (it may be an exclusion rule), or {@code null} when no rule covers
     *             the job
     */
    public record Badge(String text, String rule) {

        public Badge {
            Objects.requireNonNull(text, "text");
        }

        /** The deciding rule's pattern, or {@value #NO_RULE}. */
        public String tooltip() {
            return rule == null ? NO_RULE : rule;
        }

        /** {@code true} if the agent can read the job. */
        public boolean readable() {
            return !text.equals(NO_ACCESS);
        }
    }

    /** The badge of {@code job} under {@code allowlist}. */
    public static Badge badge(Allowlist allowlist, JobName job) {
        String rule = allowlist.match(job).map(AllowRule::pattern).orElse(null);
        if (!allowlist.allows(job, Permission.READ)) {
            return new Badge(NO_ACCESS, rule);
        }
        return new Badge("R" + (allowlist.allows(job, Permission.TRIGGER) ? "T" : "")
                + (allowlist.allows(job, Permission.STOP) ? "S" : ""), rule);
    }

    /** {@code true} if "View as agent" shows the item: the agent sees it as a job or as a navigation folder. */
    public static boolean visibleToAgent(Allowlist allowlist, JobName item) {
        return allowlist.visibility(item) != Allowlist.Visibility.HIDDEN;
    }

    // ================================================================================================ batches

    /** Whether the agent can see a batch: it needs read on every job of it. */
    public sealed interface BatchVisibility {
    }

    /** The agent can see the batch. */
    public record Visible() implements BatchVisibility {
    }

    /** The agent cannot see the batch, because of these jobs (each with the reason, e.g. {@code no read}). */
    public record Hidden(List<HiddenJob> jobs) implements BatchVisibility {
        public Hidden {
            jobs = List.copyOf(jobs);
        }
    }

    /** One job that hides a batch from the agent. */
    public record HiddenJob(JobName job, String reason) {
    }

    /** Visibility of a batch of {@code jobs} (duplicates are reported once, in order). */
    public static BatchVisibility batchVisibility(Allowlist allowlist, List<JobName> jobs) {
        List<HiddenJob> hidden = new ArrayList<>();
        for (JobName j : new LinkedHashSet<>(jobs)) {
            if (!allowlist.allows(j, Permission.READ)) {
                hidden.add(new HiddenJob(j, "no read"));
            }
        }
        return hidden.isEmpty() ? new Visible() : new Hidden(hidden);
    }

    /** Whether the agent could launch a template. */
    public sealed interface TemplateLaunchability {
    }

    /** The agent can launch it. */
    public record CanLaunch() implements TemplateLaunchability {
    }

    /**
     * The agent cannot launch it.
     *
     * @param noTrigger          jobs without read and trigger right, in order, once each
     * @param operationDisabled  the batch launch operation is disabled
     */
    public record CannotLaunch(List<JobName> noTrigger, boolean operationDisabled) implements TemplateLaunchability {
        public CannotLaunch {
            noTrigger = List.copyOf(noTrigger);
        }
    }

    /** Whether the agent could launch a template of {@code jobs} with the operations {@code enabledOperations}. */
    public static TemplateLaunchability templateLaunchability(Allowlist allowlist, List<JobName> jobs,
                                                              Set<String> enabledOperations) {
        List<JobName> missing = new ArrayList<>();
        for (JobName j : new LinkedHashSet<>(jobs)) {
            if (!allowlist.allows(j, Permission.READ) || !allowlist.allows(j, Permission.TRIGGER)) {
                missing.add(j);
            }
        }
        boolean disabled = !enabledOperations.contains(BATCH_CREATE_OPERATION);
        return missing.isEmpty() && !disabled ? new CanLaunch() : new CannotLaunch(missing, disabled);
    }
}
