package io.jgw.core;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The job allowlist: at most {@value #MAX_RULES} {@link AllowRule}s with unique patterns.
 * Immutable and thread-safe.
 *
 * <h2>Matching semantics</h2>
 * <ol>
 *   <li>Candidate rules for a job are the exact rule with the same name, every prefix rule
 *       {@code F/**} where the job is a strict descendant of {@code F}, and the rule {@code **} (all jobs, rooted at
 *       the Jenkins root, decision B8).</li>
 *   <li>The <b>most specific</b> candidate wins: an exact rule beats any prefix; among prefixes the one
 *       with more segments wins; {@code **} is the least specific rule. (Patterns are unique, so there are never
 *       ties.) See {@link AllowRule#specificity()}.</li>
 *   <li>Rights are <b>not merged</b>: only the winning rule's rights count.</li>
 *   <li>A winning rule without {@code read} excludes the job, even if a broader prefix would allow it.</li>
 *   <li>An exclusion prefix {@code F/**} (no {@code read}) also excludes the item {@code F} itself when {@code F}
 *       would otherwise be governed by a broader prefix rule: then {@link #match} returns the exclusion rule. Only
 *       an exact rule for {@code F} still decides about {@code F}. A <i>readable</i> prefix {@code F/**} still does
 *       not cover {@code F} (decision B1): {@code F} is then governed by a broader rule, or is a navigation node.</li>
 *   <li>A job without any candidate is not accessible and not visible.</li>
 * </ol>
 *
 * <h2>Visibility for {@code jobs.list}</h2>
 * See {@link #visibility(JobName)}: an item is {@link Visibility#READABLE} (full details), a
 * {@link Visibility#NAVIGATION} node (folder above readable rules; name and "folder" type only, no details),
 * or {@link Visibility#HIDDEN} (must not appear in any response).
 */
public final class Allowlist {

    public static final int MAX_RULES = 200;

    /** How an item may appear to the agent. */
    public enum Visibility {
        /** Not visible at all: omit from listings, treat as forbidden everywhere. */
        HIDDEN,
        /** A folder on the path to readable jobs; show only its name and that it is a folder. */
        NAVIGATION,
        /** Readable: full details according to the operation. */
        READABLE
    }

    private static final Allowlist EMPTY = new Allowlist(List.of());

    private final List<AllowRule> rules;

    private Allowlist(List<AllowRule> rules) {
        this.rules = rules;
    }

    /**
     * @throws GatewayException {@link ErrorCode#INVALID_ARGUMENT} (field {@code rules} / {@code pattern})
     *                          if there are too many rules or duplicate patterns
     */
    public static Allowlist of(List<AllowRule> rules) {
        Objects.requireNonNull(rules, "rules");
        if (rules.size() > MAX_RULES) {
            throw GatewayException.invalidArgument("rules", "At most " + MAX_RULES + " allowlist rules are allowed.");
        }
        Set<String> patterns = new HashSet<>();
        for (AllowRule r : rules) {
            Objects.requireNonNull(r, "rule");
            if (!patterns.add(r.pattern())) {
                throw GatewayException.invalidArgument("pattern", "Duplicate allowlist pattern: " + r.pattern());
            }
        }
        return new Allowlist(List.copyOf(rules));
    }

    /** An allowlist without rules: nothing is visible. */
    public static Allowlist empty() {
        return EMPTY;
    }

    /** Rules in administrator order. */
    public List<AllowRule> rules() {
        return rules;
    }

    /**
     * The most specific rule covering the job, regardless of its rights (it may be an exclusion rule), or the
     * exclusion prefix rooted at the job itself when only a broader prefix covers it (see the class doc, item 5).
     * Use {@link #allows(JobName, Permission)} or {@link #effectiveRule(JobName)} for access decisions.
     */
    public Optional<AllowRule> match(JobName job) {
        AllowRule best = null;
        int bestScore = -1;
        AllowRule excludedSubtree = null;
        for (AllowRule r : rules) {
            if (r.isPrefix() && !r.isAllJobs() && !r.read() && r.base().equals(job)) {
                excludedSubtree = r; // "job/**" without read: the job is the root of an excluded subtree
            }
            if (!r.covers(job)) {
                continue;
            }
            // exact rules outrank every prefix; prefixes rank by depth of their base folder, "**" (depth 0) last
            int score = r.specificity();
            if (score > bestScore) {
                best = r;
                bestScore = score;
            }
        }
        if (excludedSubtree != null && best != null && !best.isExact()) {
            // An exclusion "a/secret/**" also excludes the item a/secret itself from a broader prefix such as "a/**"
            // (only an exact rule for the item can still grant it). Without this the folder item - its metadata, and
            // for a multibranch project its "build" (re-indexing) - would stay reachable through the broader rule.
            return Optional.of(excludedSubtree);
        }
        return Optional.ofNullable(best);
    }

    /** The winning rule if it grants {@code read}; empty if the job is not accessible. */
    public Optional<AllowRule> effectiveRule(JobName job) {
        return match(job).filter(AllowRule::read);
    }

    /** {@code true} if the most specific rule for the job grants the permission. */
    public boolean allows(JobName job, Permission permission) {
        return match(job).map(r -> r.grants(permission)).orElse(false);
    }

    /**
     * Returns the matched rule if it grants the permission, otherwise throws
     * {@link GatewayException#jobForbidden FORBIDDEN} (same message for "not allowed" and "unknown").
     */
    public AllowRule require(JobName job, Permission permission, String field) {
        return match(job).filter(r -> r.grants(permission))
                .orElseThrow(() -> GatewayException.jobForbidden(field, permission));
    }

    /**
     * {@code true} if {@code folder} is not itself readable but lies above a rule that grants read: it is a
     * strict ancestor of an exact readable rule's job, or an ancestor-or-self of a readable prefix rule's
     * base folder. Such folders are shown as navigation nodes only ({@code jobs.list}, decision C9). A readable
     * {@code **} makes no folder a navigation node: it covers the folders themselves (decision B8).
     */
    public boolean isNavigationFolder(JobName folder) {
        if (allows(folder, Permission.READ)) {
            return false;
        }
        for (AllowRule r : rules) {
            if (!r.read() || r.isAllJobs()) {
                continue;
            }
            JobName base = r.base();
            boolean above = r.isExact() ? folder.isAncestorOf(base) : (folder.equals(base) || folder.isAncestorOf(base));
            if (above) {
                return true;
            }
        }
        return false;
    }

    /**
     * The rule that decides today about the items {@code added} would decide about if it were added: for an exact rule
     * the rule that {@link #match matches} its job; for a prefix rule {@code F/**} the most specific existing prefix rule
     * that covers the descendants of {@code F}, {@code **} included (deeper existing rules keep deciding about their own
     * items, rights are not merged). Empty when no rule covers those items, and for {@code **} itself (no broader rule
     * exists). A grant uses this to make sure that a new rule only adds
     * rights: it must keep the parameter constraints of the rule it takes over from.
     */
    public Optional<AllowRule> ruleSupersededBy(AllowRule added) {
        Objects.requireNonNull(added, "added");
        if (added.isExact()) {
            return match(added.base());
        }
        if (added.isAllJobs()) {
            return Optional.empty();
        }
        JobName base = added.base();
        AllowRule best = null;
        for (AllowRule r : rules) {
            if (r.isPrefix() && (r.isAllJobs() || base.isDescendantOf(r.base()))
                    && (best == null || r.specificity() > best.specificity())) {
                best = r;
            }
        }
        return Optional.ofNullable(best);
    }

    /** Visibility of an item for listings. */
    public Visibility visibility(JobName item) {
        if (allows(item, Permission.READ)) {
            return Visibility.READABLE;
        }
        return isNavigationFolder(item) ? Visibility.NAVIGATION : Visibility.HIDDEN;
    }

    /**
     * Whether {@code jobs.list} may list the children of a folder. The root ({@code folder} empty) can
     * always be listed (children are filtered by {@link #visibility}); another folder can be listed if it is
     * readable or a navigation folder. Children of a navigation folder are still filtered by visibility.
     */
    public boolean canList(Optional<JobName> folder) {
        return folder.map(f -> visibility(f) != Visibility.HIDDEN).orElse(true);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Allowlist other && rules.equals(other.rules);
    }

    @Override
    public int hashCode() {
        return rules.hashCode();
    }

    @Override
    public String toString() {
        return "Allowlist[" + rules.size() + " rules]";
    }
}
