package io.jgw.batch;

import io.jgw.core.AllowRule;
import io.jgw.core.Allowlist;
import io.jgw.core.GatewayException;
import io.jgw.core.JobName;
import io.jgw.core.Permission;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Proposals of "Grant access" (decision H11): the allowlist rules that would give the agent the rights it lacks on
 * some jobs. Pure; the caller confirms one option with the master password ({@code VaultAdminService.addRules}).
 *
 * <p>Two options at most:
 * <ul>
 *   <li><b>exact</b>: one exact rule per job. A job that already has its own exact rule gets the missing rights added to
 *       it; otherwise the new rule copies the rights, parameter constraints and note of the rule that decides about the
 *       job today, so a grant never drops a constraint;</li>
 *   <li><b>prefix</b>: one {@code folder/**} rule for the deepest folder that holds every job, offered only when it
 *       gives every job the needed rights (deeper rules keep deciding about their own items). It copies the
 *       constraints and note of the prefix rule it takes over from; the number of other indexed items it would decide
 *       about is shown.</li>
 * </ul>
 * Rights are never merged between rules: what is shown is exactly what will be stored.
 *
 * <p>A grant of trigger includes stop (decision H25): every rule an option adds or widens for a trigger need gets read,
 * trigger and stop, so that the agent can stop what it starts. A read-only need never adds trigger or stop. What counts
 * as missing is unchanged: read, and trigger when needed; a job that the agent can already trigger but not stop is not
 * missing.
 */
public final class AccessGrants {

    /** Option id of one exact rule per job. */
    public static final String EXACT = "exact";
    /** Option id of one folder prefix rule. */
    public static final String PREFIX = "prefix";

    private AccessGrants() {
    }

    /**
     * Rights the agent needs on one job.
     *
     * @param job     the job
     * @param trigger {@code true} if it needs to trigger it (read is always needed)
     */
    public record Need(JobName job, boolean trigger) {
        public Need {
            Objects.requireNonNull(job, "job");
        }

        /**
         * The rights a grant gives for this need: "read", or "read + trigger + stop" (stop is granted with trigger,
         * decision H25; only read and trigger count as missing).
         */
        public String rights() {
            return trigger ? "read + trigger + stop" : "read";
        }
    }

    /**
     * One proposal.
     *
     * @param id         {@link #EXACT} or {@link #PREFIX}
     * @param add        rules to add
     * @param replace    existing rules (same pattern) to replace with more rights
     * @param otherItems for {@link #PREFIX}: number of other indexed items the new rule decides about, {@code null}
     *                   when unknown
     * @param atLeast    {@code true} if the index was incomplete ({@code otherItems} may be too low)
     * @param warnings   things the administrator must know (an exclusion rule is overridden)
     * @param key        fingerprint of the rules, posted back to detect a proposal that changed meanwhile
     */
    public record Option(String id, List<AllowRule> add, List<AllowRule> replace, Integer otherItems, boolean atLeast,
                         List<String> warnings, String key) {
        public Option {
            add = List.copyOf(add);
            replace = List.copyOf(replace);
            warnings = List.copyOf(warnings);
        }

        /** Every rule of the option, replaced ones first. */
        public List<AllowRule> rules() {
            List<AllowRule> all = new ArrayList<>(replace);
            all.addAll(add);
            return all;
        }

        /** {@code true} if the option replaces {@code rule}'s pattern instead of adding a rule. */
        public boolean replaces(AllowRule rule) {
            return replace.stream().anyMatch(r -> r.pattern().equals(rule.pattern()));
        }
    }

    /**
     * The proposal.
     *
     * @param missing the needs that the current allowlist does not satisfy, once per job, in order
     * @param options the options (empty when nothing is missing)
     */
    public record Proposal(List<Need> missing, List<Option> options) {
        public Proposal {
            missing = List.copyOf(missing);
            options = List.copyOf(options);
        }

        /** The option with that id. */
        public Optional<Option> option(String id) {
            return options.stream().filter(o -> o.id().equals(id)).findFirst();
        }
    }

    /**
     * Builds the proposal.
     *
     * @param allowlist the current allowlist
     * @param needs     what the agent needs (duplicates are merged; a trigger need includes read)
     * @param index     every item of the Jenkins tree, or {@code null} when unknown
     * @param truncated {@code true} if {@code index} is incomplete
     */
    public static Proposal propose(Allowlist allowlist, List<Need> needs, List<JobName> index, boolean truncated) {
        Map<JobName, Boolean> merged = new LinkedHashMap<>();
        for (Need n : needs) {
            merged.merge(n.job(), n.trigger(), Boolean::logicalOr);
        }
        List<Need> missing = new ArrayList<>();
        merged.forEach((job, trigger) -> {
            if (!allowlist.allows(job, Permission.READ) || (trigger && !allowlist.allows(job, Permission.TRIGGER))) {
                missing.add(new Need(job, trigger));
            }
        });
        if (missing.isEmpty()) {
            return new Proposal(List.of(), List.of());
        }
        List<Option> options = new ArrayList<>();
        options.add(exact(allowlist, missing));
        prefix(allowlist, missing, index, truncated).ifPresent(options::add);
        return new Proposal(missing, options);
    }

    private static Option exact(Allowlist allowlist, List<Need> missing) {
        List<AllowRule> add = new ArrayList<>();
        List<AllowRule> replace = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        for (Need n : missing) {
            String pattern = n.job().fullName();
            Optional<AllowRule> own = allowlist.rules().stream().filter(r -> r.pattern().equals(pattern)).findFirst();
            if (own.isPresent()) {
                own.filter(r -> !r.read()).ifPresent(r -> warnings.add(overrides(r)));
                replace.add(widen(own.get(), n.trigger()));
                continue;
            }
            Optional<AllowRule> decides = allowlist.match(n.job());
            decides.filter(r -> !r.read()).ifPresent(r -> warnings.add(overrides(r)));
            add.add(rule(pattern, n.trigger(), decides.filter(AllowRule::read)));
        }
        return new Option(EXACT, add, replace, null, false, warnings, key(EXACT, add, replace));
    }

    private static Optional<Option> prefix(Allowlist allowlist, List<Need> missing, List<JobName> index,
                                           boolean truncated) {
        Optional<JobName> folder = commonFolder(missing);
        if (folder.isEmpty()) {
            return Optional.empty();
        }
        String pattern = folder.get().fullName() + AllowRule.PREFIX_SUFFIX;
        boolean trigger = missing.stream().anyMatch(Need::trigger);
        List<AllowRule> add = new ArrayList<>();
        List<AllowRule> replace = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Optional<AllowRule> own = allowlist.rules().stream().filter(r -> r.pattern().equals(pattern)).findFirst();
        AllowRule rule;
        if (own.isPresent()) {
            own.filter(r -> !r.read()).ifPresent(r -> warnings.add(overrides(r)));
            rule = widen(own.get(), trigger);
            replace.add(rule);
        } else {
            AllowRule probe = AllowRule.of(pattern, true, trigger, false);
            Optional<AllowRule> superseded = allowlist.ruleSupersededBy(probe);
            superseded.filter(r -> !r.read()).ifPresent(r -> warnings.add(overrides(r)));
            rule = rule(pattern, trigger, superseded.filter(AllowRule::read));
            add.add(rule);
        }
        Allowlist after;
        try {
            after = apply(allowlist, add, replace);
        } catch (GatewayException e) {
            return Optional.empty(); // too many rules
        }
        for (Need n : missing) {
            if (!after.allows(n.job(), Permission.READ) || (n.trigger() && !after.allows(n.job(), Permission.TRIGGER))) {
                return Optional.empty(); // deeper rules keep deciding about this job: only exact rules help
            }
        }
        Integer others = null;
        if (index != null) {
            Set<JobName> jobs = new LinkedHashSet<>();
            missing.forEach(n -> jobs.add(n.job()));
            int count = 0;
            for (JobName item : index) {
                if (!jobs.contains(item) && after.match(item).map(r -> r.pattern().equals(pattern)).orElse(false)) {
                    count++;
                }
            }
            others = count;
        }
        return Optional.of(new Option(PREFIX, add, replace, others, index != null && truncated, warnings,
                key(PREFIX, add, replace)));
    }

    /** The allowlist with the option's rules applied (replacements in place, additions at the end). */
    public static Allowlist apply(Allowlist allowlist, List<AllowRule> add, List<AllowRule> replace) {
        List<AllowRule> rules = new ArrayList<>(allowlist.rules());
        for (AllowRule r : replace) {
            for (int i = 0; i < rules.size(); i++) {
                if (rules.get(i).pattern().equals(r.pattern())) {
                    rules.set(i, r);
                }
            }
        }
        rules.addAll(add);
        return Allowlist.of(rules);
    }

    /** The deepest folder that contains every job, if any (top-level jobs have none). */
    static Optional<JobName> commonFolder(List<Need> missing) {
        List<String> common = null;
        for (Need n : missing) {
            Optional<JobName> parent = n.job().parent();
            if (parent.isEmpty()) {
                return Optional.empty();
            }
            List<String> segments = parent.get().segments();
            if (common == null) {
                common = new ArrayList<>(segments);
            } else {
                int i = 0;
                while (i < common.size() && i < segments.size() && common.get(i).equals(segments.get(i))) {
                    i++;
                }
                common = new ArrayList<>(common.subList(0, i));
            }
            if (common.isEmpty()) {
                return Optional.empty();
            }
        }
        return common == null ? Optional.empty() : Optional.of(JobName.of(common));
    }

    private static AllowRule rule(String pattern, boolean trigger, Optional<AllowRule> from) {
        if (from.isEmpty()) {
            return new AllowRule(pattern, true, trigger, trigger, Map.of(), "");
        }
        AllowRule f = from.get();
        // stop is granted with trigger (decision H25)
        return new AllowRule(pattern, true, trigger || f.trigger(), f.stop() || trigger, f.parameterConstraints(),
                f.note());
    }

    private static AllowRule widen(AllowRule r, boolean trigger) {
        // stop is granted with trigger (decision H25)
        return new AllowRule(r.pattern(), true, r.trigger() || trigger, r.stop() || trigger, r.parameterConstraints(),
                r.note());
    }

    private static String overrides(AllowRule exclusion) {
        return "Overrides the exclusion rule " + exclusion.pattern() + ": the agent will see items it hides today.";
    }

    /** Fingerprint of an option's rules (patterns, rights, constraints, notes). */
    static String key(String id, List<AllowRule> add, List<AllowRule> replace) {
        StringBuilder b = new StringBuilder(id);
        for (List<AllowRule> rules : List.of(replace, add)) {
            b.append('\u0001');
            for (AllowRule r : rules) {
                b.append(r.pattern()).append('\u0000').append(r.read()).append(r.trigger()).append(r.stop())
                        .append('\u0000').append(r.parameterConstraints()).append('\u0000').append(r.note())
                        .append('\u0002');
            }
        }
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(b.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
