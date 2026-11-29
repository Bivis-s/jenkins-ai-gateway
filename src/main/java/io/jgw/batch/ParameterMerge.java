package io.jgw.batch;

import io.jgw.core.JobName;
import io.jgw.core.ParamDefinition;
import io.jgw.core.ParamKind;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Merges the parameters of the runs of one launch form (decision H6). The key of a parameter is its name, type,
 * choices (in order) and default:
 * <ul>
 *   <li>a name with one key in at least two runs is a <b>shared field</b> ("used by payments/main ×2,
 *       billing/api"); two runs of the same job count as two runs (they have the same definition);</li>
 *   <li>a name used by one run only is a field in that job's section;</li>
 *   <li>a name with two or more keys becomes one field per job, in the job sections, marked {@code differs}
 *       ("differs from other jobs"): the gateway never guesses which value fits which definition.</li>
 * </ul>
 * A field used by two or more runs offers per-run overrides; an empty override means "use the field value", so an
 * empty string cannot be set for a single run. Pure: no I/O.
 */
public final class ParameterMerge {

    /** Prefix of a shared field id. */
    public static final String SHARED_PREFIX = "s:";
    /** Prefix of a job-section field id. */
    public static final String JOB_PREFIX = "j:";

    private ParameterMerge() {
    }

    /**
     * One run that takes part in the form.
     *
     * @param position 1-based position in the batch
     * @param job      the job
     * @param defs     its parameter definitions (every one of a supported type; runs that will be skipped are not
     *                 passed in)
     */
    public record RunInput(int position, JobName job, List<ParamDefinition> defs) {
        public RunInput {
            Objects.requireNonNull(job, "job");
            defs = List.copyOf(defs);
        }
    }

    /** A run that a field applies to. */
    public record RunRef(int position, JobName job) {
    }

    /**
     * One form field.
     *
     * @param id      stable id: {@code s:<name>} or {@code j:<job>:<name>}
     * @param def     the definition (of the first run that has it)
     * @param runs    the runs that receive the value, in position order
     * @param differs {@code true} if other jobs of the form have a parameter with this name but another definition
     */
    public record Field(String id, ParamDefinition def, List<RunRef> runs, boolean differs) {
        public Field {
            runs = List.copyOf(runs);
        }

        /** {@code true} if per-run overrides are offered (two or more runs). */
        public boolean overridable() {
            return runs.size() >= 2;
        }

        /** "used by payments/main ×2, billing/api". */
        public String usedBy() {
            return "used by " + jobsText(runs);
        }

        /** The value shown first: the Jenkins default (see {@link #initialValue}). */
        public String initial() {
            return initialValue(def);
        }
    }

    /** The fields of the runs of one job. */
    public record JobSection(JobName job, List<Integer> positions, List<Field> fields) {
        public JobSection {
            positions = List.copyOf(positions);
            fields = List.copyOf(fields);
        }

        /** "×2" for a job with several runs, else empty. */
        public String times() {
            return positions.size() > 1 ? "×" + positions.size() : "";
        }
    }

    /** The merged form: shared fields first, then one section per job (in order of first appearance). */
    public record MergedForm(List<Field> shared, List<JobSection> sections) {
        public MergedForm {
            shared = List.copyOf(shared);
            sections = List.copyOf(sections);
        }

        /** Every field, shared ones first. */
        public List<Field> fields() {
            List<Field> all = new ArrayList<>(shared);
            sections.forEach(s -> all.addAll(s.fields()));
            return all;
        }
    }

    /**
     * Values posted by the form.
     *
     * @param fields    value per field id; a missing id makes the form incomplete
     * @param overrides per field id: value per run position; empty values mean "use the field value"
     */
    public record FormValues(Map<String, String> fields, Map<String, Map<Integer, String>> overrides) {
        public FormValues {
            fields = fields == null ? Map.of() : Map.copyOf(fields);
            overrides = overrides == null ? Map.of() : Map.copyOf(overrides);
        }
    }

    /** The form could not be resolved (a value is missing or an override names a run the field does not cover). */
    public static final class IncompleteFormException extends RuntimeException {
        public IncompleteFormException(String message) {
            super(message);
        }
    }

    private record Key(String name, ParamKind type, List<String> choices, String defaultValue) {
        static Key of(ParamDefinition d) {
            return new Key(d.name(), d.type(), d.choices(), d.defaultValue());
        }
    }

    /** Merges the runs as described in the class comment. */
    public static MergedForm merge(List<RunInput> runs) {
        // name -> key -> job -> runs
        Map<String, Map<Key, Map<JobName, List<RunInput>>>> byName = new LinkedHashMap<>();
        Map<String, ParamDefinition> firstDef = new HashMap<>();
        Map<JobName, List<Integer>> positions = new LinkedHashMap<>();
        for (RunInput r : runs) {
            positions.computeIfAbsent(r.job(), j -> new ArrayList<>()).add(r.position());
            Set<String> seen = new LinkedHashSet<>();
            for (ParamDefinition d : r.defs()) {
                if (!seen.add(d.name()) || (d.type() == ParamKind.CHOICE && d.choices().isEmpty())) {
                    continue; // duplicate names: Jenkins uses the first; a choice without choices cannot be set
                }
                byName.computeIfAbsent(d.name(), n -> new LinkedHashMap<>())
                        .computeIfAbsent(Key.of(d), k -> new LinkedHashMap<>())
                        .computeIfAbsent(r.job(), j -> new ArrayList<>()).add(r);
                firstDef.putIfAbsent(d.name() + "\u0000" + r.job().fullName(), d);
            }
        }
        List<Field> shared = new ArrayList<>();
        Map<JobName, List<Field>> sectionFields = new LinkedHashMap<>();
        positions.keySet().forEach(j -> sectionFields.put(j, new ArrayList<>()));
        for (Map.Entry<String, Map<Key, Map<JobName, List<RunInput>>>> e : byName.entrySet()) {
            String name = e.getKey();
            Map<Key, Map<JobName, List<RunInput>>> keys = e.getValue();
            if (keys.size() == 1) {
                Map<JobName, List<RunInput>> jobs = keys.values().iterator().next();
                List<RunRef> refs = refs(jobs.values().stream().flatMap(List::stream).toList());
                if (refs.size() >= 2) {
                    JobName first = jobs.keySet().iterator().next();
                    shared.add(new Field(SHARED_PREFIX + name, firstDef.get(name + "\u0000" + first.fullName()), refs,
                            false));
                    continue;
                }
            }
            boolean differs = keys.size() >= 2;
            for (Map<JobName, List<RunInput>> jobs : keys.values()) {
                for (Map.Entry<JobName, List<RunInput>> j : jobs.entrySet()) {
                    sectionFields.get(j.getKey()).add(new Field(JOB_PREFIX + j.getKey().fullName() + ":" + name,
                            firstDef.get(name + "\u0000" + j.getKey().fullName()), refs(j.getValue()), differs));
                }
            }
        }
        List<JobSection> sections = new ArrayList<>();
        for (Map.Entry<JobName, List<Integer>> p : positions.entrySet()) {
            sections.add(new JobSection(p.getKey(), p.getValue(), sectionFields.get(p.getKey())));
        }
        return new MergedForm(shared, sections);
    }

    private static List<RunRef> refs(List<RunInput> runs) {
        return runs.stream().map(r -> new RunRef(r.position(), r.job()))
                .sorted((a, b) -> Integer.compare(a.position(), b.position())).toList();
    }

    /**
     * Full values per run position: every field's value (or the run's override) under the parameter name. Values
     * are not checked here (see {@code TriggerParameters.check}).
     *
     * @throws IncompleteFormException if a field has no value, or an override names a run the field does not cover
     */
    public static Map<Integer, Map<String, String>> resolve(MergedForm form, FormValues values) {
        Map<Integer, Map<String, String>> out = new LinkedHashMap<>();
        for (Field f : form.fields()) {
            String value = values.fields().get(f.id());
            if (value == null) {
                throw new IncompleteFormException("The form is incomplete: parameter '" + f.def().name()
                        + "' has no value.");
            }
            Map<Integer, String> overrides = values.overrides().getOrDefault(f.id(), Map.of());
            Set<Integer> covered = new LinkedHashSet<>();
            for (RunRef r : f.runs()) {
                covered.add(r.position());
                String override = f.overridable() ? overrides.get(r.position()) : null;
                out.computeIfAbsent(r.position(), p -> new LinkedHashMap<>())
                        .put(f.def().name(), override == null || override.isEmpty() ? value : override);
            }
            for (Map.Entry<Integer, String> o : overrides.entrySet()) {
                if (!o.getValue().isEmpty() && (!f.overridable() || !covered.contains(o.getKey()))) {
                    throw new IncompleteFormException("The form does not match the batch: a per-run value of '"
                            + f.def().name() + "' names another run.");
                }
            }
        }
        return out;
    }

    /** The initial values of every field (the Jenkins defaults). */
    public static FormValues initialValues(MergedForm form) {
        Map<String, String> fields = new LinkedHashMap<>();
        form.fields().forEach(f -> fields.put(f.id(), f.initial()));
        return new FormValues(fields, Map.of());
    }

    /**
     * The value a field starts with: the Jenkins default; for a choice a default that is one of the choices, else the
     * first choice; for a boolean {@code true} only if the default is {@code true}; otherwise empty.
     */
    public static String initialValue(ParamDefinition d) {
        String def = d.defaultValue();
        return switch (d.type()) {
            case BOOLEAN -> "true".equals(def) ? "true" : "false";
            case CHOICE -> def != null && d.choices().contains(def) ? def : d.choices().isEmpty() ? "" : d.choices().getFirst();
            default -> def == null ? "" : def;
        };
    }

    /**
     * "2 identical runs of payments/main — Jenkins may merge them into one build", one per job that has several runs
     * with the same values.
     */
    public static List<String> identicalRunWarnings(List<RunRef> runs, Map<Integer, Map<String, String>> values) {
        Map<JobName, Map<Map<String, String>, Integer>> counts = new LinkedHashMap<>();
        for (RunRef r : runs) {
            counts.computeIfAbsent(r.job(), j -> new LinkedHashMap<>())
                    .merge(values.getOrDefault(r.position(), Map.of()), 1, Integer::sum);
        }
        List<String> out = new ArrayList<>();
        for (Map.Entry<JobName, Map<Map<String, String>, Integer>> e : counts.entrySet()) {
            for (int n : e.getValue().values()) {
                if (n >= 2) {
                    out.add(n + " identical runs of " + e.getKey().fullName()
                            + " — Jenkins may merge them into one build");
                }
            }
        }
        return out;
    }

    /**
     * A fingerprint of the form structure: positions, jobs, why a run is skipped, and every definition. A launch is
     * refused when the structure changed between showing the form and submitting it.
     *
     * @param runs one entry per run: position, job, skip text ({@code null} when launched) and definitions
     */
    public static String fingerprint(List<FingerprintRun> runs) {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        for (FingerprintRun r : runs) {
            put(md, Integer.toString(r.position()));
            put(md, r.job().fullName());
            put(md, r.skip());
            put(md, Integer.toString(r.defs().size()));
            for (ParamDefinition d : r.defs()) {
                put(md, d.name());
                put(md, d.type().name());
                put(md, d.defaultValue());
                put(md, Integer.toString(d.choices().size()));
                d.choices().forEach(c -> put(md, c));
            }
        }
        return HexFormat.of().formatHex(md.digest(), 0, 16);
    }

    /** Input of {@link #fingerprint}. */
    public record FingerprintRun(int position, JobName job, String skip, List<ParamDefinition> defs) {
    }

    private static void put(MessageDigest md, String s) {
        if (s == null) {
            md.update((byte) 0);
            return;
        }
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        md.update((byte) 1);
        md.update(new byte[] {(byte) (b.length >>> 24), (byte) (b.length >>> 16), (byte) (b.length >>> 8), (byte) b.length});
        md.update(b);
    }

    /** "payments/main ×2, billing/api" (jobs in order of first appearance). */
    static String jobsText(List<RunRef> runs) {
        Map<JobName, Integer> n = new LinkedHashMap<>();
        runs.forEach(r -> n.merge(r.job(), 1, Integer::sum));
        List<String> parts = new ArrayList<>();
        n.forEach((j, c) -> parts.add(j.fullName() + (c > 1 ? " ×" + c : "")));
        return String.join(", ", parts);
    }
}
