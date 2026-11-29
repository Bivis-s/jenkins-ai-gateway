package io.jgw.batch;

import io.jgw.core.JobDefinition;
import io.jgw.core.JobItem;
import io.jgw.core.ParamDefinition;
import io.jgw.core.TriggerParameters;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Whether the admin UI offers Run and Add to batch for an item of the job browser.
 *
 * @param kind   the decision
 * @param reason text for the button tooltip or the warning ({@code null} for {@link Kind#RUNNABLE} and
 *               {@link Kind#NOT_A_JOB})
 */
public record RunAbility(Kind kind, String reason) {

    /** Warning shown for a job that is disabled in Jenkins. */
    public static final String DISABLED_TEXT = "Disabled in Jenkins — will be skipped";
    /** Reason shown when the job's definition could not be read. */
    public static final String UNREADABLE_TEXT =
            "Could not check this job's parameters in Jenkins. Open its folder to run it.";
    /** Reason shown when Jenkins no longer knows the job. */
    public static final String NOT_FOUND_TEXT = "Not found in Jenkins.";

    /** The decisions. */
    public enum Kind {
        /** Run and Add to batch are offered. */
        RUNNABLE,
        /** Disabled in Jenkins: Add to batch is allowed, Run opens the form with the warning; the run is skipped. */
        DISABLED_WARN,
        /** Parameters the gateway cannot send: Run and Add to batch are shown disabled with the reason. */
        BLOCKED,
        /** A folder or multibranch project: no launch buttons at all. */
        NOT_A_JOB,
        /**
         * Whether the job can be launched was not established (definition not read, unreadable or gone): Run and Add
         * to batch are shown disabled with a neutral reason, never enabled.
         */
        UNCHECKED
    }

    public RunAbility {
        Objects.requireNonNull(kind, "kind");
    }

    /** {@code true} if Run and Add to batch are enabled. */
    public boolean launchable() {
        return kind == Kind.RUNNABLE || kind == Kind.DISABLED_WARN;
    }

    /** The ability of a listed item. Unsupported parameters win over "disabled". */
    public static RunAbility of(JobItem item) {
        if (item.kind().isContainer()) {
            return new RunAbility(Kind.NOT_A_JOB, null);
        }
        if (!TriggerParameters.batchBlockers(item.params()).isEmpty()) {
            return new RunAbility(Kind.BLOCKED, blockedText(item.params()));
        }
        if (item.disabled()) {
            return new RunAbility(Kind.DISABLED_WARN, DISABLED_TEXT);
        }
        return new RunAbility(Kind.RUNNABLE, null);
    }

    /**
     * The ability of a job from its current definition (search results, where the index carries no parameters).
     * Unsupported parameters win over "disabled"; an unknown job is {@link Kind#UNCHECKED}.
     */
    public static RunAbility of(Optional<JobDefinition> definition) {
        if (definition.isEmpty()) {
            return unchecked(NOT_FOUND_TEXT);
        }
        JobDefinition d = definition.get();
        if (d.kind().isContainer()) {
            return new RunAbility(Kind.NOT_A_JOB, null);
        }
        if (!TriggerParameters.batchBlockers(d.params()).isEmpty()) {
            return new RunAbility(Kind.BLOCKED, blockedText(d.params()));
        }
        if (!d.buildable()) {
            return new RunAbility(Kind.DISABLED_WARN, DISABLED_TEXT);
        }
        return new RunAbility(Kind.RUNNABLE, null);
    }

    /** Run and Add to batch shown disabled with {@code reason}. */
    public static RunAbility unchecked(String reason) {
        return new RunAbility(Kind.UNCHECKED, Objects.requireNonNull(reason, "reason"));
    }

    /** {@code true} if Run and Add to batch are shown, but disabled. */
    public boolean shownDisabled() {
        return kind == Kind.BLOCKED || kind == Kind.UNCHECKED;
    }

    /**
     * "Can't run from the gateway: DEPLOY_CREDENTIALS (credentials) and UPLOAD (file) are not supported. The gateway
     * never handles Jenkins credentials and cannot upload files, and Jenkins would silently use defaults for them."
     */
    static String blockedText(List<ParamDefinition> definitions) {
        List<String> blockers = TriggerParameters.batchBlockers(definitions);
        boolean secrets = false;
        boolean passwords = false;
        boolean files = false;
        boolean other = false;
        boolean reserved = false;
        for (ParamDefinition d : definitions) {
            if (!d.type().supported()) {
                switch (d.type()) {
                    case CREDENTIALS -> secrets = true;
                    case PASSWORD -> passwords = true;
                    case FILE -> files = true;
                    default -> other = true;
                }
            } else if (TriggerParameters.REQUEST_CONTROL_NAMES.contains(d.name())) {
                reserved = true;
            }
        }
        List<String> why = new ArrayList<>();
        if (secrets || passwords) {
            why.add("never handles Jenkins " + (secrets && passwords ? "credentials or passwords"
                    : secrets ? "credentials" : "passwords"));
        }
        if (files) {
            why.add("cannot upload files");
        }
        if (other) {
            why.add("cannot set parameters of other types");
        }
        if (reserved) {
            why.add("cannot send parameters whose names Jenkins uses to control the build request");
        }
        return "Can't run from the gateway: " + joinAnd(blockers) + (blockers.size() == 1 ? " is" : " are")
                + " not supported. The gateway " + joinAnd(why) + ", and Jenkins would silently use defaults for "
                + (blockers.size() == 1 ? "it." : "them.");
    }

    /** {@code a}, {@code a and b}, {@code a, b and c}. */
    static String joinAnd(List<String> parts) {
        if (parts.size() <= 1) {
            return parts.isEmpty() ? "" : parts.getFirst();
        }
        return String.join(", ", parts.subList(0, parts.size() - 1)) + " and " + parts.getLast();
    }
}
