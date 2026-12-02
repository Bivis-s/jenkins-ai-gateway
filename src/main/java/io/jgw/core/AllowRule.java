package io.jgw.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * One allowlist rule. Immutable; validated on construction.
 *
 * <h2>Pattern</h2>
 * <ul>
 *   <li><b>Exact</b>: a job full name, e.g. {@code a/b/c}; matches only that item.</li>
 *   <li><b>Folder prefix</b>: {@code <folder>/**}, e.g. {@code a/b/**}; matches every <i>strict
 *       descendant</i> of folder {@code a/b} at any depth, but NOT the folder {@code a/b} itself
 *       (the folder is shown to the agent only as a navigation node, see {@link Allowlist#visibility}).</li>
 *   <li><b>All jobs</b>: a bare {@value #ALL_JOBS}; a prefix rule rooted at the Jenkins root that matches every job at
 *       any depth, including top-level jobs and jobs created later. It is the least specific rule: any other rule
 *       covering a job decides instead (decision B8). It has no {@link #base()}.</li>
 *   <li>No other wildcards: {@code *}, {@code **} in the middle ({@code a/**}{@code /b}), a leading
 *       {@code **}{@code /x}, {@code /**} without a folder, regular expressions are rejected. The base part must be a
 *       valid {@link JobName}.</li>
 * </ul>
 *
 * <h2>Rights</h2>
 * {@code trigger} and {@code stop} require {@code read}. A rule with {@code read=false} (and therefore no
 * rights at all) is an <i>exclusion</i> rule: being more specific, it hides jobs that a broader prefix would
 * allow.
 *
 * <h2>Parameter constraints</h2>
 * Optional map "Jenkins parameter name -> allowed values". On trigger, the <i>effective</i> value of each
 * constrained parameter (agent-supplied, or the Jenkins default when the agent omitted it) must be one of the
 * listed values (decisions B4, B5). Each list is non-empty, values are at most
 * {@value #MAX_VALUE_LENGTH} chars. Order is preserved for display.
 *
 * @param pattern              exact job name, {@code folder/**} or {@code **}
 * @param read                 read right
 * @param trigger              trigger right (requires read)
 * @param stop                 stop right (requires read)
 * @param parameterConstraints parameter name -> allowed values; never null (empty = no constraints)
 * @param note                 free-text administrator note, may be empty, never shown to the agent
 */
public record AllowRule(String pattern, boolean read, boolean trigger, boolean stop,
                        Map<String, List<String>> parameterConstraints, String note) {

    public static final String PREFIX_SUFFIX = "/**";
    /** The pattern of the rule that covers every job (decision B8). */
    public static final String ALL_JOBS = "**";
    public static final int MAX_CONSTRAINED_PARAMETERS = 50;
    public static final int MAX_VALUES_PER_PARAMETER = 100;
    public static final int MAX_VALUE_LENGTH = 4096;
    public static final int MAX_PARAMETER_NAME_LENGTH = 255;
    public static final int MAX_NOTE_LENGTH = 500;

    /**
     * @throws GatewayException {@link ErrorCode#INVALID_ARGUMENT} (field {@code pattern},
     *                          {@code rights}, {@code parameterConstraints} or {@code note}) if invalid
     */
    public AllowRule {
        Objects.requireNonNull(pattern, "pattern");
        base(pattern); // validates
        if ((trigger || stop) && !read) {
            throw GatewayException.invalidArgument("rights", "Rights 'trigger' and 'stop' require 'read'.");
        }
        note = note == null ? "" : note;
        if (note.length() > MAX_NOTE_LENGTH) {
            throw GatewayException.invalidArgument("note", "Note is longer than " + MAX_NOTE_LENGTH + " characters.");
        }
        parameterConstraints = copyConstraints(parameterConstraints);
    }

    /** Convenience factory without constraints and note. */
    public static AllowRule of(String pattern, boolean read, boolean trigger, boolean stop) {
        return new AllowRule(pattern, read, trigger, stop, Map.of(), "");
    }

    /** An exclusion rule (no rights). */
    public static AllowRule exclude(String pattern) {
        return of(pattern, false, false, false);
    }

    /** {@code true} for {@code folder/**} patterns and for {@value #ALL_JOBS}. */
    public boolean isPrefix() {
        return pattern.endsWith(PREFIX_SUFFIX) || isAllJobs();
    }

    /** {@code true} for the pattern {@value #ALL_JOBS}: a prefix rule rooted at the Jenkins root (decision B8). */
    public boolean isAllJobs() {
        return ALL_JOBS.equals(pattern);
    }

    /** {@code true} for exact-name patterns. */
    public boolean isExact() {
        return !isPrefix();
    }

    /**
     * For an exact rule the job name; for a prefix rule the folder whose descendants it covers.
     *
     * @throws IllegalStateException for {@value #ALL_JOBS}, whose base is the Jenkins root (check {@link #isAllJobs()})
     */
    public JobName base() {
        JobName base = base(pattern);
        if (base == null) {
            throw new IllegalStateException("The rule '**' has no base folder.");
        }
        return base;
    }

    /**
     * How specific the rule is: {@link Integer#MAX_VALUE} for an exact rule, the depth of the base folder for
     * {@code folder/**}, and 0 for {@value #ALL_JOBS}, the least specific rule.
     */
    public int specificity() {
        if (isAllJobs()) {
            return 0;
        }
        return isExact() ? Integer.MAX_VALUE : base().depth();
    }

    /** {@code true} if this rule's pattern covers {@code job} (ignoring rights). */
    public boolean covers(JobName job) {
        if (isAllJobs()) {
            return true;
        }
        JobName b = base();
        return isPrefix() ? job.isDescendantOf(b) : job.equals(b);
    }

    /** {@code true} if the rule grants the permission. */
    public boolean grants(Permission permission) {
        return switch (permission) {
            case READ -> read;
            case TRIGGER -> trigger;
            case STOP -> stop;
        };
    }

    /** The base of a valid pattern; {@code null} for {@value #ALL_JOBS} (the Jenkins root). */
    private static JobName base(String pattern) {
        if (pattern.isEmpty()) {
            throw GatewayException.invalidArgument("pattern", "Pattern must not be empty.");
        }
        if (pattern.equals(ALL_JOBS)) {
            return null;
        }
        String basePart = pattern;
        if (pattern.endsWith(PREFIX_SUFFIX)) {
            basePart = pattern.substring(0, pattern.length() - PREFIX_SUFFIX.length());
            if (basePart.isEmpty()) {
                throw GatewayException.invalidArgument("pattern",
                        "'/**' needs a folder in front, such as 'team/**'; write '**' alone for all jobs.");
            }
        }
        for (String segment : basePart.split("/", -1)) {
            if (segment.contains("*")) {
                throw GatewayException.invalidArgument("pattern", "Wildcards are only allowed as a trailing '/**' "
                        + "or as '**' alone (all jobs); regular expressions are not supported.");
            }
        }
        return JobName.parse(basePart, "pattern");
    }

    private static Map<String, List<String>> copyConstraints(Map<String, List<String>> in) {
        if (in == null || in.isEmpty()) {
            return Map.of();
        }
        if (in.size() > MAX_CONSTRAINED_PARAMETERS) {
            throw GatewayException.invalidArgument("parameterConstraints",
                    "At most " + MAX_CONSTRAINED_PARAMETERS + " constrained parameters per rule.");
        }
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : in.entrySet()) {
            String name = e.getKey();
            if (name == null || name.isBlank() || name.length() > MAX_PARAMETER_NAME_LENGTH) {
                throw GatewayException.invalidArgument("parameterConstraints",
                        "Constraint parameter names must be 1.." + MAX_PARAMETER_NAME_LENGTH + " non-blank characters.");
            }
            List<String> values = e.getValue();
            if (values == null || values.isEmpty()) {
                throw GatewayException.invalidArgument("parameterConstraints",
                        "Constraint for parameter '" + name + "' must list at least one allowed value.");
            }
            if (values.size() > MAX_VALUES_PER_PARAMETER) {
                throw GatewayException.invalidArgument("parameterConstraints",
                        "At most " + MAX_VALUES_PER_PARAMETER + " allowed values per parameter.");
            }
            LinkedHashSet<String> unique = new LinkedHashSet<>();
            for (String v : values) {
                if (v == null || v.length() > MAX_VALUE_LENGTH) {
                    throw GatewayException.invalidArgument("parameterConstraints",
                            "Allowed values must be non-null and at most " + MAX_VALUE_LENGTH + " characters.");
                }
                unique.add(v);
            }
            out.put(name, List.copyOf(new ArrayList<>(unique)));
        }
        return Collections.unmodifiableMap(out);
    }
}
