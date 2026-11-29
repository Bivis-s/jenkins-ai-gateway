package io.jgw.batch;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JobDefinition;
import io.jgw.core.JobName;
import io.jgw.core.TriggerParameters;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Function;
import org.springframework.stereotype.Component;

/**
 * Reruns (decision H11). A rerun always creates a <b>new</b> batch linked to its source ("Rerun of #41", kind
 * {@code all}, {@code failed}, {@code run} or {@code changes}); the source batch is never modified. The runs are taken
 * from the source batch with their stored values and compared with the jobs' current definitions in Jenkins
 * ({@link DriftCheck}). Without any change the rerun can be launched as it is ({@link #rerunUnchanged}); otherwise the
 * administrator reviews the launch form pre-filled with the proposed values.
 *
 * <p>The source batch may still be running: its runs go on, and their values were stored before the launch, so they
 * do not depend on the progress. Only the choice of the failed runs does: a run that has not ended has not failed.
 *
 * <p>Refused before anything is read from Jenkins: an unknown batch, a draft (it was never launched: launch it
 * instead), and a batch whose stored data fails the integrity check (H10: a damaged run is never rerun, whatever was
 * edited in {@code batches.db}).
 *
 * <p>Callers apply their own authorization first: the admin UI needs the master password or the launch window; an
 * agent call additionally needs the batch to be visible and the rights on its jobs. This class only knows the batch.
 */
@Component
public class RerunService {

    /** Text of the refusal for an unknown batch (identical for the agent's invisible batches). */
    public static final String UNKNOWN_BATCH = "Unknown batch.";

    private final BatchStore store;
    private final LaunchForms forms;
    private final LaunchService launches;

    public RerunService(BatchStore store, LaunchForms forms, LaunchService launches) {
        this.store = store;
        this.forms = forms;
        this.launches = launches;
    }

    /**
     * One run taken from the source batch.
     *
     * @param sourcePosition its position in the source batch
     * @param job            the job
     * @param status         its status in the source batch when selected (not final while that batch runs)
     * @param values         its stored values and definition snapshot (authenticated)
     */
    public record SelectedRun(int sourcePosition, JobName job, RunStatus status, RunValues values) {
        public SelectedRun {
            Objects.requireNonNull(job, "job");
            Objects.requireNonNull(values, "values");
        }
    }

    /**
     * The runs a rerun takes from its source batch, in source order.
     *
     * @param source the source batch
     * @param kind   the kind of rerun
     * @param runs   the selected runs (at least one)
     */
    public record RerunSelection(BatchRecord source, RerunKind kind, List<SelectedRun> runs) {
        public RerunSelection {
            Objects.requireNonNull(source, "source");
            Objects.requireNonNull(kind, "kind");
            runs = List.copyOf(runs);
        }

        /** The jobs of the selected runs, in order. */
        public List<JobName> jobs() {
            return runs.stream().map(SelectedRun::job).toList();
        }

        /** The source positions of the selected runs, in order. */
        public List<Integer> positions() {
            return runs.stream().map(SelectedRun::sourcePosition).toList();
        }

        /**
         * The selection without the runs at {@code dropped} source positions (a rerun with changes lets the
         * administrator remove runs).
         *
         * @throws GatewayException INVALID_ARGUMENT if no run would be left
         */
        public RerunSelection without(Set<Integer> dropped) {
            List<SelectedRun> left = runs.stream().filter(r -> !dropped.contains(r.sourcePosition())).toList();
            if (left.isEmpty()) {
                throw GatewayException.invalidArgument("run", "Keep at least one run.");
            }
            return new RerunSelection(source, kind, left);
        }
    }

    /**
     * Selects the runs of a rerun: {@link RerunKind#ALL} and {@link RerunKind#CHANGES} every run, {@link RerunKind#FAILED}
     * every run that has ended without success (also skipped, cancelled, failed to launch and unknown ones; never a
     * waiting, queued or running one), {@link RerunKind#RUN} the run at {@code position}, whatever its status.
     *
     * @param position the source position for {@link RerunKind#RUN}; ignored otherwise
     * @throws GatewayException               NOT_FOUND ({@value #UNKNOWN_BATCH}, field {@code batch}); INVALID_ARGUMENT
     *                                        (a draft, damaged data, nothing failed, an unknown run); VAULT_LOCKED
     * @throws BatchStoreUnavailableException when the batch store is unavailable
     */
    public RerunSelection select(long batch, RerunKind kind, Integer position) {
        Objects.requireNonNull(kind, "kind");
        BatchStore.AuthenticatedBatch a = (batch > 0 ? store.authenticatedBatch(batch)
                : Optional.<BatchStore.AuthenticatedBatch>empty())
                .orElseThrow(() -> new GatewayException(ErrorCode.NOT_FOUND, UNKNOWN_BATCH, "batch",
                        "Check the batch number."));
        return select(a, kind, position);
    }

    /**
     * {@link #select(long, RerunKind, Integer)} from a read the caller already made (and checked): the selected runs,
     * their jobs and their values all come from {@code source}, never from another read.
     */
    public RerunSelection select(BatchStore.AuthenticatedBatch source, RerunKind kind, Integer position) {
        Objects.requireNonNull(kind, "kind");
        BatchRecord b = source.batch();
        long batch = b.number();
        if (b.isDraft()) {
            throw GatewayException.invalidArgument("batch", "Batch #" + batch + " is a draft that was never launched; "
                    + "launch it instead of rerunning it.");
        }
        if (!source.intact()) {
            throw GatewayException.invalidArgument("batch", "Stored data of batch #" + batch + " failed the integrity "
                    + "check; it cannot be rerun.");
        }
        List<RunRecord> runs = source.runs();
        List<RunRecord> chosen = switch (kind) {
            case ALL, CHANGES -> runs;
            case FAILED -> runs.stream().filter(r -> r.status().failed()).toList();
            case RUN -> runs.stream().filter(r -> position != null && r.position() == position).toList();
        };
        if (chosen.isEmpty()) {
            throw kind == RerunKind.RUN
                    ? GatewayException.invalidArgument("run", "Batch #" + batch + " has no run "
                    + (position == null ? "" : position + "") + ".")
                    : GatewayException.invalidArgument("batch", b.finished() == null
                    ? "No run of batch #" + batch + " has failed so far; there is nothing to rerun."
                    : "Every run of batch #" + batch + " succeeded; there is nothing to rerun.");
        }
        List<SelectedRun> selected = new ArrayList<>();
        for (RunRecord r : chosen) {
            RunValues v = source.values().get(r.position());
            if (v == null || v.definitions() == null) {
                throw GatewayException.invalidArgument("batch", "Stored data of batch #" + batch
                        + " failed the integrity check; it cannot be rerun.");
            }
            selected.add(new SelectedRun(r.position(), r.job(), r.status(), v));
        }
        return new RerunSelection(b, kind, selected);
    }

    /**
     * Compares the selected runs with the definitions given by {@code definitions} (pure; the caller reads Jenkins).
     *
     * @param definitions the current definition per job, empty when Jenkins does not know it
     */
    public static DriftReport drift(RerunSelection selection, Function<JobName, Optional<JobDefinition>> definitions) {
        List<DriftCheck.RunDrift> runs = new ArrayList<>();
        for (SelectedRun r : selection.runs()) {
            runs.add(DriftCheck.compare(r.sourcePosition(), r.job(), r.values(), definitions.apply(r.job())));
        }
        return new DriftReport(selection.source().number(), selection.source().started(), runs);
    }

    /**
     * Compares the selected runs with the current definitions, read from Jenkins now (one slot of the concurrency
     * limit).
     *
     * @throws GatewayException VAULT_LOCKED; Jenkins errors (UPSTREAM_ERROR, RATE_LIMITED when busy)
     */
    public DriftReport currentDrift(RerunSelection selection) {
        Map<JobName, Optional<JobDefinition>> defs = forms.definitions(selection.jobs());
        return drift(selection, j -> defs.getOrDefault(j, Optional.empty()));
    }

    /**
     * The plan of a rerun without any change: every selected run with its stored values, against the current
     * definitions, renumbered from 1.
     *
     * @throws GatewayException INVALID_ARGUMENT when {@code drift} is not empty (the form must be used)
     */
    public static LaunchPlan unchangedPlan(RerunSelection selection, DriftReport drift) {
        if (!drift.isEmpty() || drift.runs().size() != selection.runs().size()) {
            throw GatewayException.invalidArgument("batch", "The jobs changed in Jenkins since batch #"
                    + selection.source().number() + " ran; review the changes on the launch form.");
        }
        List<LaunchPlan.Run> runs = new ArrayList<>();
        for (DriftCheck.RunDrift d : drift.runs()) {
            JobDefinition def = d.current();
            // the same checks as every launch; the stored values passed them before and nothing changed since
            Map<String, String> values = TriggerParameters.check(def.params(), d.proposed(), null,
                    TriggerParameters.Mode.ALL_SUPPORTED, "");
            runs.add(new LaunchPlan.Run(d.job(), def.kind(), values, def.params(), null));
        }
        return new LaunchPlan("", runs, selection.source().number(), selection.kind(), null, null);
    }

    /**
     * Launches a rerun without changes from the admin UI: re-reads the definitions; when anything changed meanwhile
     * nothing is launched and the result is empty (the form must be used); otherwise stores and launches the new batch
     * and journals it as {@value BatchJournal#RERUN}. The delay between runs is the one the administrator chose for this
     * rerun ({@code delaySeconds}, {@code null}: none); it is never taken from the source batch.
     *
     * @return the new batch number, or empty when the jobs changed in Jenkins
     * @throws GatewayException the errors of {@link #currentDrift} and {@link LaunchService#launchFromUi}, and
     *                          INVALID_ARGUMENT for a delay out of range ({@link LaunchPlan#checkDelay})
     */
    public OptionalLong rerunUnchanged(RerunSelection selection, Actor.Ui actor, Integer delaySeconds) {
        LaunchPlan.checkDelay(delaySeconds);
        DriftReport drift = currentDrift(selection);
        if (!drift.isEmpty()) {
            return OptionalLong.empty();
        }
        LaunchPlan plan = unchangedPlan(selection, drift).withDelay(delaySeconds);
        return OptionalLong.of(launches.launchFromUi(plan, actor, LaunchNote.rerun(note(selection, drift, plan))));
    }

    /**
     * The journal note of a rerun launched with {@code plan}, whose runs are the runs of {@code selection} that the
     * administrator kept, in order.
     */
    public static RerunNote note(RerunSelection selection, DriftReport drift, LaunchPlan plan) {
        return note(drift, selection.kind(), selection.positions(), plan, List.of());
    }

    /**
     * The journal note of a rerun.
     *
     * @param drift     the comparison of every selected run (removed runs included)
     * @param kind      the kind of rerun
     * @param positions source position of each run of {@code plan}, in plan order
     * @param removed   the runs of the selection that were removed on the form
     */
    public static RerunNote note(DriftReport drift, RerunKind kind, List<Integer> positions, LaunchPlan plan,
                                 List<SelectedRun> removed) {
        Map<Integer, Integer> newPosition = new LinkedHashMap<>();
        Map<Integer, Map<String, String>> sent = new LinkedHashMap<>();
        for (int i = 0; i < positions.size() && i < plan.runs().size(); i++) {
            newPosition.put(positions.get(i), i + 1);
            sent.put(positions.get(i), plan.runs().get(i).values());
        }
        Map<Integer, String> gone = new LinkedHashMap<>();
        removed.forEach(r -> gone.put(r.sourcePosition(), r.job().fullName()));
        return RerunNote.of(drift, kind, newPosition, sent, gone);
    }

    /**
     * Checks that posted source positions are a valid subset of the selection, in order: exactly the selection for
     * every kind but {@link RerunKind#CHANGES}, which may leave runs out.
     *
     * @return the selection reduced to {@code positions}
     * @throws GatewayException INVALID_ARGUMENT (field {@code run}) otherwise
     */
    public static RerunSelection matchPosted(RerunSelection selection, List<Integer> positions, List<JobName> jobs) {
        List<Integer> all = selection.positions();
        boolean ordered = positions.size() == jobs.size() && !positions.isEmpty()
                && new LinkedHashSet<>(positions).size() == positions.size() && all.containsAll(positions);
        if (ordered) {
            int last = -1;
            for (int p : positions) {
                int i = all.indexOf(p);
                if (i <= last) {
                    ordered = false;
                    break;
                }
                last = i;
            }
        }
        if (!ordered || (selection.kind() != RerunKind.CHANGES && !positions.equals(all))) {
            throw GatewayException.invalidArgument("run", "The form does not match the batch. Reload the page and try "
                    + "again.");
        }
        Set<Integer> dropped = new LinkedHashSet<>(all);
        positions.forEach(dropped::remove);
        RerunSelection kept = selection.without(dropped);
        if (!kept.jobs().equals(jobs)) {
            throw GatewayException.invalidArgument("run", "The form does not match the batch. Reload the page and try "
                    + "again.");
        }
        return kept;
    }
}
