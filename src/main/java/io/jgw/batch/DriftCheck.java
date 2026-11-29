package io.jgw.batch;

import io.jgw.core.GatewayException;
import io.jgw.core.JobDefinition;
import io.jgw.core.JobName;
import io.jgw.core.ParamDefinition;
import io.jgw.core.ParamKind;
import io.jgw.core.TriggerParameters;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Compares the parameter definitions a run was launched with (the snapshot stored with the run) with the job's current
 * definition in Jenkins, for a rerun (decision H11). Pure: no I/O. The result says what will happen to the run
 * ({@link Fate}) and, per parameter, what changed and which value the rerun proposes:
 * <table>
 *   <caption>Changes and proposed values</caption>
 *   <tr><th>change</th><th>proposed value</th><th>launch</th></tr>
 *   <tr><td>{@link Kind#ADDED}</td><td>current default</td><td>allowed</td></tr>
 *   <tr><td>{@link Kind#REMOVED}</td><td>none (not sent)</td><td>allowed</td></tr>
 *   <tr><td>{@link Kind#DEFAULT_CHANGED}</td><td>old value</td><td>allowed</td></tr>
 *   <tr><td>{@link Kind#CHOICES_CHANGED_KEPT}</td><td>old value</td><td>allowed</td></tr>
 *   <tr><td>{@link Kind#CHOICES_CHANGED_LOST}</td><td>none</td><td>blocked until a value is chosen</td></tr>
 *   <tr><td>{@link Kind#TYPE_CHANGED_KEPT}</td><td>old value</td><td>allowed</td></tr>
 *   <tr><td>{@link Kind#TYPE_CHANGED_REPLACED}</td><td>current default</td><td>allowed</td></tr>
 *   <tr><td>{@link Kind#UNSUPPORTED_ADDED}</td><td>-</td><td>the run is skipped</td></tr>
 * </table>
 * Whether an old value is still valid under the current definition is decided by the same rules as every launch
 * ({@link TriggerParameters#check}). A job that is missing, disabled, a folder or has parameters the gateway cannot
 * send gets a skip fate: its run is SKIPPED when launched.
 */
public final class DriftCheck {

    /** Longest value quoted in a caption; longer values are cut with an ellipsis. */
    static final int MAX_QUOTED_LENGTH = 80;

    private DriftCheck() {
    }

    /** What happens to the run when it is launched again. */
    public enum Fate {
        /** Launched with the proposed values. */
        OK,
        /** The job is disabled in Jenkins: SKIPPED. */
        SKIP_DISABLED,
        /** The job no longer exists in Jenkins: SKIPPED. */
        SKIP_MISSING,
        /** The job is a folder or has parameters the gateway cannot send: SKIPPED. */
        SKIP_UNSUPPORTED;

        /** {@code true} for every fate but {@link #OK}. */
        public boolean skipped() {
            return this != OK;
        }
    }

    /** Kind of a parameter change (see the class comment). */
    public enum Kind {
        ADDED, REMOVED, DEFAULT_CHANGED, CHOICES_CHANGED_KEPT, CHOICES_CHANGED_LOST, TYPE_CHANGED_KEPT,
        TYPE_CHANGED_REPLACED, UNSUPPORTED_ADDED;

        /** Text for journals and agent messages, e.g. {@code choicesChangedLost}. */
        public String label() {
            StringBuilder b = new StringBuilder();
            boolean upper = false;
            for (char ch : name().toLowerCase(java.util.Locale.ROOT).toCharArray()) {
                if (ch == '_') {
                    upper = true;
                } else {
                    b.append(upper ? Character.toUpperCase(ch) : ch);
                    upper = false;
                }
            }
            return b.toString();
        }
    }

    /**
     * One changed parameter of a run.
     *
     * @param name           parameter name
     * @param kind           what changed
     * @param oldValue       the value the run was launched with, or {@code null} (new parameter, or none stored)
     * @param proposedValue  the value the rerun proposes, or {@code null} when nothing is sent ({@link Kind#REMOVED},
     *                       {@link Kind#UNSUPPORTED_ADDED}) or a value must be chosen ({@link Kind#CHOICES_CHANGED_LOST})
     * @param oldDefault     the default in the stored definition, or {@code null}
     * @param newDefault     the value the form starts with for the current definition (its Jenkins default), or
     *                       {@code null} when the parameter no longer exists or cannot be sent
     * @param choicesAdded   choices added since the run (choice parameters), in Jenkins order
     * @param choicesRemoved choices removed since the run, in the old order
     * @param oldType        stored type, or {@code null} for a new parameter
     * @param newType        current type, or {@code null} for a removed parameter
     * @param blocksLaunch   {@code true} if the run cannot be launched until a valid value is given
     */
    public record ParamChange(String name, Kind kind, String oldValue, String proposedValue, String oldDefault,
                              String newDefault, List<String> choicesAdded, List<String> choicesRemoved,
                              ParamKind oldType, ParamKind newType, boolean blocksLaunch) {

        public ParamChange {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(kind, "kind");
            choicesAdded = List.copyOf(choicesAdded);
            choicesRemoved = List.copyOf(choicesRemoved);
        }

        /** The caption shown next to the field in the admin UI (values are quoted, cut to 80 characters). */
        public String caption() {
            return switch (kind) {
                case ADDED -> "New parameter";
                case REMOVED -> "Removed in Jenkins (was: " + quoteless(oldValue) + ")";
                case DEFAULT_CHANGED -> "Default is now " + quote(orEmpty(newDefault)) + " (was " + quote(orEmpty(oldDefault))
                        + ")";
                case CHOICES_CHANGED_KEPT, CHOICES_CHANGED_LOST -> choicesCaption();
                case TYPE_CHANGED_KEPT -> "Type changed: " + typeLabel(oldType) + " → " + typeLabel(newType);
                case TYPE_CHANGED_REPLACED -> "Type changed: " + typeLabel(oldType) + " → " + typeLabel(newType)
                        + (oldValue == null ? ", replaced by default" : ", old value " + quote(oldValue) + " replaced by default");
                case UNSUPPORTED_ADDED -> "Can't run: " + name + " (" + typeLabel(newType) + ") is not supported";
            };
        }

        private String choicesCaption() {
            if (kind == Kind.CHOICES_CHANGED_LOST) {
                return quote(oldValue == null ? "" : oldValue) + " is no longer a choice — pick a value";
            }
            List<String> parts = new ArrayList<>();
            choicesAdded.forEach(c -> parts.add("+" + cut(c)));
            choicesRemoved.forEach(c -> parts.add("−" + cut(c)));
            return "Choices changed: " + String.join(", ", parts);
        }

        /**
         * A line naming the parameter and the kind of change, without any value, default or choice (safe for the
         * agent, which must not learn Jenkins data through this path), e.g. {@code TARGET choices changed, old value
         * missing}.
         */
        public String describe() {
            String n = name.length() > MAX_QUOTED_LENGTH ? name.substring(0, MAX_QUOTED_LENGTH) + "…" : name;
            return n + switch (kind) {
                case ADDED -> " added";
                case REMOVED -> " removed";
                case DEFAULT_CHANGED -> " default changed";
                case CHOICES_CHANGED_KEPT -> " choices changed";
                case CHOICES_CHANGED_LOST -> " choices changed, old value missing";
                case TYPE_CHANGED_KEPT -> " type changed";
                case TYPE_CHANGED_REPLACED -> " type changed, old value replaced by the default";
                case UNSUPPORTED_ADDED -> " added with a type the gateway cannot send";
            };
        }

        private static String orEmpty(String s) {
            return s == null ? "" : s;
        }
    }

    /**
     * The comparison for one run.
     *
     * @param position the run's position in the source batch
     * @param job      the job
     * @param fate     what happens to the run
     * @param changes  changed parameters, in the order of the current definition, then removed ones
     * @param proposed values to send for a run that is launched: every supported parameter of the current definition
     *                 except those whose change {@link ParamChange#blocksLaunch() blocks the launch}; empty for a
     *                 skipped run
     * @param current  the current definition, or {@code null} when Jenkins does not know the job
     */
    public record RunDrift(int position, JobName job, Fate fate, List<ParamChange> changes,
                           Map<String, String> proposed, JobDefinition current) {

        public RunDrift {
            Objects.requireNonNull(job, "job");
            Objects.requireNonNull(fate, "fate");
            changes = List.copyOf(changes);
            proposed = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(proposed));
        }

        /** {@code true} if the run is launched with the stored values unchanged. */
        public boolean unchanged() {
            return fate == Fate.OK && changes.isEmpty();
        }

        /** {@code true} if a value must be given before the run can be launched. */
        public boolean blocksLaunch() {
            return fate == Fate.OK && changes.stream().anyMatch(ParamChange::blocksLaunch);
        }

        /** The changes of one parameter. */
        public List<ParamChange> changesOf(String parameter) {
            return changes.stream().filter(c -> c.name().equals(parameter)).toList();
        }

        /** The warning for a skipped run, or {@code null}. */
        public String fateText() {
            return switch (fate) {
                case OK -> null;
                case SKIP_DISABLED -> RunAbility.DISABLED_TEXT;
                case SKIP_MISSING -> LaunchForms.NOT_FOUND_TEXT;
                case SKIP_UNSUPPORTED -> "Can't run from the gateway — will be skipped";
            };
        }
    }

    /**
     * Compares one run.
     *
     * @param position the run's position in the source batch
     * @param job      the job
     * @param old      the stored values and definition snapshot of the run (a draft run has no snapshot: every
     *                 current parameter is then reported as {@link Kind#ADDED})
     * @param current  the job's current definition, or empty when Jenkins does not know it
     */
    public static RunDrift compare(int position, JobName job, RunValues old, Optional<JobDefinition> current) {
        Objects.requireNonNull(old, "old");
        Objects.requireNonNull(current, "current");
        Map<String, ParamDefinition> oldDefs = byName(old.definitions() == null ? List.of() : old.definitions());
        if (current.isEmpty()) {
            return new RunDrift(position, job, Fate.SKIP_MISSING, List.of(), Map.of(), null);
        }
        JobDefinition def = current.get();
        Map<String, ParamDefinition> newDefs = byName(def.params());
        List<ParamChange> unsupported = new ArrayList<>();
        for (ParamDefinition d : newDefs.values()) {
            if (blocks(d)) {
                ParamDefinition o = oldDefs.get(d.name());
                if (o == null || !blocks(o) || o.type() != d.type()) {
                    unsupported.add(new ParamChange(d.name(), Kind.UNSUPPORTED_ADDED, null, null, null, null, List.of(),
                            List.of(), o == null ? null : o.type(), d.type(), false));
                }
            }
        }
        if (def.kind().isContainer()) {
            return new RunDrift(position, job, Fate.SKIP_UNSUPPORTED, List.of(), Map.of(), def);
        }
        if (!TriggerParameters.batchBlockers(def.params()).isEmpty()) {
            return new RunDrift(position, job, Fate.SKIP_UNSUPPORTED, unsupported, Map.of(), def);
        }
        List<ParamChange> changes = new ArrayList<>();
        Map<String, String> proposed = new LinkedHashMap<>();
        for (ParamDefinition d : newDefs.values()) {
            if (d.type() == ParamKind.CHOICE && d.choices().isEmpty()) {
                continue; // no value can be sent; Jenkins decides (as on the launch form)
            }
            String fresh = ParameterMerge.initialValue(d);
            ParamDefinition o = oldDefs.get(d.name());
            String oldValue = old.values().get(d.name());
            if (o == null) {
                // a draft has no snapshot: the values it was saved with are kept where the definition accepts them
                String v = old.definitions() == null && oldValue != null && valid(d, oldValue) ? oldValue : fresh;
                changes.add(change(d.name(), Kind.ADDED, oldValue, v, null, fresh, null, d, false));
                proposed.put(d.name(), v);
                continue;
            }
            String keep = oldValue != null ? oldValue : fresh;
            if (o.type() != d.type()) {
                boolean valid = oldValue != null && valid(d, oldValue);
                Kind k = valid ? Kind.TYPE_CHANGED_KEPT : Kind.TYPE_CHANGED_REPLACED;
                String value = valid ? oldValue : fresh;
                changes.add(change(d.name(), k, oldValue, value, o.defaultValue(), fresh, o, d, false));
                proposed.put(d.name(), value);
                continue;
            }
            String value = keep;
            if (d.type() == ParamKind.CHOICE && !o.choices().equals(d.choices())) {
                boolean kept = valid(d, keep);
                if (kept) {
                    changes.add(change(d.name(), Kind.CHOICES_CHANGED_KEPT, oldValue, keep, o.defaultValue(), fresh, o, d,
                            false));
                } else {
                    changes.add(change(d.name(), Kind.CHOICES_CHANGED_LOST, oldValue, null, o.defaultValue(), fresh, o, d,
                            true));
                    value = null;
                }
            }
            String oldFresh = ParameterMerge.initialValue(o);
            if (!oldFresh.equals(fresh)) {
                changes.add(change(d.name(), Kind.DEFAULT_CHANGED, oldValue, value, oldFresh, fresh, o, d, false));
            }
            if (value != null) {
                if (!valid(d, value)) {
                    // the same definition no longer accepts the stored value (for example a value longer than the
                    // limit): propose the default and say so
                    changes.add(change(d.name(), Kind.TYPE_CHANGED_REPLACED, oldValue, fresh, o.defaultValue(), fresh, o,
                            d, false));
                    value = fresh;
                }
                proposed.put(d.name(), value);
            }
        }
        for (ParamDefinition o : oldDefs.values()) {
            if (!newDefs.containsKey(o.name())) {
                changes.add(new ParamChange(o.name(), Kind.REMOVED, old.values().get(o.name()), null, o.defaultValue(),
                        null, List.of(), List.of(), o.type(), null, false));
            }
        }
        Fate fate = def.buildable() ? Fate.OK : Fate.SKIP_DISABLED;
        return new RunDrift(position, job, fate, changes, proposed, def);
    }

    private static ParamChange change(String name, Kind kind, String oldValue, String proposed, String oldDefault,
                                      String newDefault, ParamDefinition o, ParamDefinition d, boolean blocks) {
        List<String> added = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        if (o != null && o.type() == ParamKind.CHOICE && d.type() == ParamKind.CHOICE) {
            Set<String> before = new LinkedHashSet<>(o.choices());
            Set<String> after = new LinkedHashSet<>(d.choices());
            d.choices().stream().filter(c -> !before.contains(c)).distinct().forEach(added::add);
            o.choices().stream().filter(c -> !after.contains(c)).distinct().forEach(removed::add);
        }
        return new ParamChange(name, kind, oldValue, proposed, oldDefault, newDefault, added, removed,
                o == null ? null : o.type(), d.type(), blocks);
    }

    /** {@code true} if the definition accepts the value (the launch rules of {@link TriggerParameters#check}). */
    static boolean valid(ParamDefinition d, String value) {
        try {
            TriggerParameters.check(List.of(d), Map.of(d.name(), value), null, TriggerParameters.Mode.PASSED_AND_CONSTRAINED,
                    "");
            return true;
        } catch (GatewayException e) {
            return false;
        }
    }

    private static boolean blocks(ParamDefinition d) {
        return !d.type().supported() || TriggerParameters.REQUEST_CONTROL_NAMES.contains(d.name());
    }

    /** First definition per name (Jenkins uses the first one). */
    private static Map<String, ParamDefinition> byName(List<ParamDefinition> defs) {
        Map<String, ParamDefinition> m = new LinkedHashMap<>();
        defs.forEach(d -> m.putIfAbsent(d.name(), d));
        return m;
    }

    static String typeLabel(ParamKind kind) {
        return kind == null ? "none" : kind.label();
    }

    static String quote(String value) {
        return "“" + cut(value) + "”";
    }

    private static String quoteless(String value) {
        return value == null ? "no value" : cut(value);
    }

    static String cut(String value) {
        if (value == null) {
            return "";
        }
        if (value.length() <= MAX_QUOTED_LENGTH) {
            return value;
        }
        int end = MAX_QUOTED_LENGTH;
        if (Character.isHighSurrogate(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(0, end) + "…";
    }
}
