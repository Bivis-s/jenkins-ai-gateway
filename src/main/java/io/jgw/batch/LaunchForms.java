package io.jgw.batch;

import io.jgw.core.ConcurrencyGate;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JenkinsCall;
import io.jgw.core.JenkinsPort;
import io.jgw.core.JobDefinition;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.ParamDefinition;
import io.jgw.core.PolicySnapshot;
import io.jgw.core.TriggerParameters;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The launch form of the admin UI: reads the current definition of every job of the batch from Jenkins, decides which
 * runs will be skipped, merges the parameters ({@link ParameterMerge}) and, on submit, resolves and checks the values
 * and builds the {@link LaunchPlan}. The definitions are read again on submit; a form whose structure changed meanwhile
 * is refused (its {@link Prepared#formKey()} differs) so that nothing is launched with values the administrator did not
 * see. The admin UI is not limited by the agent policy: no allowlist, no constraints (decision H4).
 */
@Component
public class LaunchForms {

    static final int GATE_WAIT_SECONDS = 10;
    /** Warning for a job Jenkins does not know. */
    public static final String NOT_FOUND_TEXT = "Not found in Jenkins — will be skipped";
    /** Warning for a folder or multibranch project. */
    public static final String CONTAINER_TEXT = "A folder or multibranch project cannot be launched — will be skipped";

    private final JenkinsPort port;
    private final Supplier<PolicySnapshot> snapshots;
    private final Function<PolicySnapshot, JenkinsCall> calls;
    private final Supplier<ConcurrencyGate> gate;

    @Autowired
    public LaunchForms(JenkinsPort port, JenkinsCalls calls, ObjectProvider<ConcurrencyGate> gate) {
        this(port, calls::snapshot, calls::forUi, () -> {
            ConcurrencyGate g = gate.getIfAvailable();
            if (g == null) {
                throw new IllegalStateException("no concurrency gate");
            }
            return g;
        });
    }

    LaunchForms(JenkinsPort port, Supplier<PolicySnapshot> snapshots, Function<PolicySnapshot, JenkinsCall> calls,
                Supplier<ConcurrencyGate> gate) {
        this.port = port;
        this.snapshots = snapshots;
        this.calls = calls;
        this.gate = gate;
    }

    /**
     * One run of the form.
     *
     * @param position 1-based position
     * @param job      the job
     * @param kind     its kind, or {@code null} when Jenkins does not know it
     * @param defs     its parameter definitions (empty when unknown)
     * @param skip     why it will be skipped before any request ({@code null} when it is launched)
     * @param disabled {@code true} if the job is disabled in Jenkins (Jenkins will refuse it: skipped)
     */
    public record PreparedRun(int position, JobName job, JobKind kind, List<ParamDefinition> defs, String skip,
                              boolean disabled) {
        public PreparedRun {
            defs = List.copyOf(defs);
        }

        /** The warning shown for the run, or {@code null}. */
        public String warning() {
            return skip != null ? skip : disabled ? RunAbility.DISABLED_TEXT : null;
        }

        /** {@code true} if the run will be skipped without a build. */
        public boolean willBeSkipped() {
            return skip != null || disabled;
        }

        /** The definition the form was built from, or empty when Jenkins does not know the job. */
        public Optional<JobDefinition> definition() {
            return kind == null ? Optional.empty() : Optional.of(new JobDefinition(job, kind, !disabled, defs));
        }
    }

    /**
     * The prepared form.
     *
     * @param runs            the runs in position order
     * @param form            merged fields of the runs that are not skipped before any request
     * @param formKey         fingerprint of the structure (see the class comment)
     * @param hiddenFromAgent jobs the agent cannot read (it will not see the batch), in order
     * @param distinctJobs    number of different jobs
     * @param maxRuns         the vault's {@code maxBatchRuns}
     */
    public record Prepared(List<PreparedRun> runs, ParameterMerge.MergedForm form, String formKey,
                           List<JobName> hiddenFromAgent, int distinctJobs, int maxRuns) {
        public Prepared {
            runs = List.copyOf(runs);
            hiddenFromAgent = List.copyOf(hiddenFromAgent);
        }

        /** "5 runs · 1 will be skipped". */
        public String summary() {
            long skipped = runs.stream().filter(PreparedRun::willBeSkipped).count();
            return runs.size() + (runs.size() == 1 ? " run" : " runs") + (skipped > 0 ? " · " + skipped + " will be skipped" : "");
        }

        /** "Hidden from agent: 2 of 5 jobs", or {@code null}. */
        public String hiddenText() {
            return hiddenFromAgent.isEmpty() ? null
                    : "Hidden from agent: " + hiddenFromAgent.size() + " of " + distinctJobs + (distinctJobs == 1 ? " job" : " jobs");
        }

        /** The runs that take part in the parameter form. */
        public List<ParameterMerge.RunRef> formRuns() {
            return runs.stream().filter(r -> r.skip() == null).map(r -> new ParameterMerge.RunRef(r.position(), r.job()))
                    .toList();
        }
    }

    /** A value of the form failed the parameter checks; nothing was launched. */
    public static final class InvalidValuesException extends RuntimeException {
        private final String field;

        public InvalidValuesException(String field, String message) {
            super(message);
            this.field = field;
        }

        /** The field id of the form, or {@code null}. */
        public String field() {
            return field;
        }
    }

    /**
     * Reads the definitions and prepares the form.
     *
     * @throws GatewayException {@code LIMIT_EXCEEDED} for more than {@code maxBatchRuns} jobs; {@code VAULT_LOCKED};
     *                          Jenkins errors ({@code UPSTREAM_ERROR}, {@code RATE_LIMITED} when the gateway is busy)
     */
    public Prepared prepare(List<JobName> jobs) {
        if (jobs.isEmpty()) {
            throw GatewayException.invalidArgument("job", "Choose at least one job.");
        }
        PolicySnapshot snapshot = snapshots.get();
        int max = snapshot.limits().maxBatchRuns();
        if (jobs.size() > max) {
            throw new GatewayException(ErrorCode.LIMIT_EXCEEDED, tooManyRuns(max), "job", null);
        }
        Map<JobName, Optional<JobDefinition>> defs = definitions(snapshot, jobs);
        List<PreparedRun> runs = new ArrayList<>();
        int position = 0;
        for (JobName j : jobs) {
            position++;
            Optional<JobDefinition> d = defs.get(j);
            if (d.isEmpty()) {
                runs.add(new PreparedRun(position, j, null, List.of(), NOT_FOUND_TEXT, false));
                continue;
            }
            JobDefinition def = d.get();
            String skip = null;
            if (def.kind().isContainer()) {
                skip = CONTAINER_TEXT;
            } else if (!TriggerParameters.batchBlockers(def.params()).isEmpty()) {
                skip = RunAbility.blockedText(def.params()) + " — will be skipped";
            }
            runs.add(new PreparedRun(position, j, def.kind(), def.params(), skip,
                    skip == null && !def.buildable()));
        }
        List<ParameterMerge.RunInput> inputs = runs.stream().filter(r -> r.skip() == null)
                .map(r -> new ParameterMerge.RunInput(r.position(), r.job(), r.defs())).toList();
        String key = ParameterMerge.fingerprint(runs.stream()
                .map(r -> new ParameterMerge.FingerprintRun(r.position(), r.job(), r.skip(), r.defs())).toList());
        List<JobName> hidden = new ArrayList<>();
        if (AgentAccess.batchVisibility(snapshot.allowlist(), jobs) instanceof AgentAccess.Hidden h) {
            h.jobs().forEach(x -> hidden.add(x.job()));
        }
        return new Prepared(runs, ParameterMerge.merge(inputs), key, hidden, defs.size(), max);
    }

    /**
     * The current definition of every distinct job, read from Jenkins while holding one slot of the concurrency limit.
     *
     * @throws GatewayException {@code VAULT_LOCKED}; Jenkins errors ({@code UPSTREAM_ERROR}, {@code RATE_LIMITED} when
     *                          the gateway is busy)
     */
    public Map<JobName, Optional<JobDefinition>> definitions(List<JobName> jobs) {
        return definitions(snapshots.get(), jobs);
    }

    private Map<JobName, Optional<JobDefinition>> definitions(PolicySnapshot snapshot, List<JobName> jobs) {
        Map<JobName, Optional<JobDefinition>> defs = new LinkedHashMap<>();
        try (ConcurrencyGate.Slot _ = gate.get().acquire(false, snapshot.limits(), Duration.ofSeconds(GATE_WAIT_SECONDS))) {
            for (JobName j : new LinkedHashSet<>(jobs)) {
                defs.put(j, port.definition(calls.apply(snapshot), j));
            }
        }
        return defs;
    }

    /**
     * Form values that reproduce the given values per run position: a field gets the value its runs share; when they
     * differ, the field gets the empty value if one run has it (an empty value cannot be set per run), else the first
     * run's value, and the other runs get per-run overrides. A {@code null} or missing value counts as empty (for a
     * choice: nothing chosen yet).
     */
    public static ParameterMerge.FormValues prefill(ParameterMerge.MergedForm form,
                                                    Map<Integer, Map<String, String>> values) {
        Map<String, String> fields = new LinkedHashMap<>();
        Map<String, Map<Integer, String>> overrides = new LinkedHashMap<>();
        for (ParameterMerge.Field f : form.fields()) {
            List<String> vs = new ArrayList<>();
            for (ParameterMerge.RunRef r : f.runs()) {
                String v = values.getOrDefault(r.position(), Map.of()).get(f.def().name());
                vs.add(v == null ? "" : v);
            }
            String value = vs.contains("") ? "" : vs.isEmpty() ? f.initial() : vs.getFirst();
            fields.put(f.id(), value);
            if (f.overridable()) {
                for (int i = 0; i < vs.size(); i++) {
                    if (!vs.get(i).equals(value)) {
                        overrides.computeIfAbsent(f.id(), x -> new LinkedHashMap<>()).put(f.runs().get(i).position(), vs.get(i));
                    }
                }
            } else if (vs.size() == 1) {
                fields.put(f.id(), vs.getFirst());
            }
        }
        return new ParameterMerge.FormValues(fields, overrides);
    }

    /**
     * Resolves the posted values and checks them against the definitions of every launched run (the same checks as the
     * trigger request), then builds the plan. Skipped runs get no values.
     *
     * @throws ParameterMerge.IncompleteFormException if the form misses values
     * @throws InvalidValuesException                 if a value fails a check
     */
    public LaunchPlan plan(Prepared prepared, ParameterMerge.FormValues values, String name) {
        Map<Integer, Map<String, String>> resolved = ParameterMerge.resolve(prepared.form(), values);
        List<LaunchPlan.Run> runs = new ArrayList<>();
        for (PreparedRun r : prepared.runs()) {
            Map<String, String> v = r.skip() == null ? resolved.getOrDefault(r.position(), Map.of()) : Map.of();
            if (r.skip() == null) {
                try {
                    TriggerParameters.check(r.defs(), v, null, TriggerParameters.Mode.ALL_SUPPORTED, "");
                } catch (GatewayException e) {
                    throw new InvalidValuesException(fieldId(prepared.form(), r.position(), e.field()),
                            r.job().fullName() + " (run " + r.position() + "): " + e.getMessage());
                }
            }
            runs.add(new LaunchPlan.Run(r.job(), r.kind(), v, r.defs(), null));
        }
        return LaunchPlan.of(name, runs);
    }

    private static String fieldId(ParameterMerge.MergedForm form, int position, String parameter) {
        if (parameter == null) {
            return null;
        }
        for (ParameterMerge.Field f : form.fields()) {
            if (f.def().name().equals(parameter) && f.runs().stream().anyMatch(r -> r.position() == position)) {
                return f.id();
            }
        }
        return null;
    }

    /** "A batch can have at most 15 runs (Settings)." */
    public static String tooManyRuns(int max) {
        return "A batch can have at most " + max + " runs (Settings).";
    }

    /** The vault's {@code maxBatchRuns}. */
    public int maxRuns() {
        return snapshots.get().limits().maxBatchRuns();
    }
}
