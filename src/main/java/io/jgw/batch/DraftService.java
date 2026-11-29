package io.jgw.batch;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JobName;
import io.jgw.core.TriggerParameters;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Drafts: batches the agent saved because it lacks the right to trigger some of their jobs. A draft is launched only
 * from the admin UI. Its stored values are never sent blindly: they are checked against the jobs' current definitions
 * (the same checks as every launch) and, if one fails, the administrator gets the launch form pre-filled with them.
 */
@Component
public class DraftService {

    private final BatchStore store;
    private final LaunchForms forms;
    private final LaunchService launches;

    public DraftService(BatchStore store, LaunchForms forms, LaunchService launches) {
        this.store = store;
        this.forms = forms;
        this.launches = launches;
    }

    /** What "Launch once" did. */
    public sealed interface Outcome {
    }

    /** The draft was launched as batch {@code number} (the draft's own number). */
    public record Launched(long number) implements Outcome {
    }

    /**
     * Nothing was launched: a stored value does not fit the current definition; the form must be used.
     *
     * @param problems one line per failing run, naming the job, the run and the parameter (never a value)
     */
    public record NeedsForm(List<String> problems) implements Outcome {
        public NeedsForm {
            problems = List.copyOf(problems);
        }
    }

    /**
     * The draft with its runs and stored values.
     *
     * @param batch  the draft
     * @param jobs   its jobs in position order
     * @param values stored values by position
     */
    public record Draft(BatchRecord batch, List<JobName> jobs, Map<Integer, Map<String, String>> values) {
        public Draft {
            jobs = List.copyOf(jobs);
            values = Map.copyOf(values);
        }
    }

    /**
     * Reads a draft.
     *
     * @throws GatewayException NOT_FOUND (unknown batch); INVALID_ARGUMENT (not a draft, or stored data damaged)
     */
    public Draft draft(long number) {
        // one read: the jobs and values of the draft are authenticated together and come only from it
        BatchStore.AuthenticatedBatch a = (number > 0 ? store.authenticatedBatch(number)
                : Optional.<BatchStore.AuthenticatedBatch>empty())
                .orElseThrow(() -> new GatewayException(ErrorCode.NOT_FOUND, RerunService.UNKNOWN_BATCH, "batch",
                        "Check the batch number."));
        BatchRecord b = a.batch();
        if (!b.isDraft()) {
            throw GatewayException.invalidArgument("batch", "Batch #" + number + " is not a draft (anymore).");
        }
        if (!a.intact() || a.runs().isEmpty()) {
            throw damaged(number);
        }
        List<JobName> jobs = new ArrayList<>();
        Map<Integer, Map<String, String>> values = new LinkedHashMap<>();
        for (RunRecord r : a.runs()) {
            jobs.add(r.job());
            values.put(r.position(), a.values().get(r.position()).values());
        }
        return new Draft(b, jobs, values);
    }

    /**
     * "Launch once": reads the current definitions, checks every stored value and launches the draft when all pass.
     * The confirmation (master password or launch window) is the caller's.
     *
     * @throws GatewayException the errors of {@link #draft}, of {@link LaunchForms#prepare} and of
     *                          {@link LaunchService#launchDraftFromUi}
     */
    public Outcome launchOnce(long number, Actor.Ui actor) {
        return launchOnce(number, actor, false, null);
    }

    /**
     * {@link #launchOnce(long, Actor.Ui)} with the delay between runs chosen at launch ({@code null}: none); it replaces
     * the delay the draft was saved with. {@link #launchOnce(long, Actor.Ui)} keeps the draft's own delay (the draft is
     * launched as it is).
     *
     * @throws GatewayException also INVALID_ARGUMENT (field {@code delaySeconds}) for a delay out of range
     */
    public Outcome launchOnce(long number, Actor.Ui actor, Integer delaySeconds) {
        return launchOnce(number, actor, true, delaySeconds);
    }

    private Outcome launchOnce(long number, Actor.Ui actor, boolean chosen, Integer delaySeconds) {
        Draft d = draft(number);
        Integer delay = chosen ? delaySeconds : d.batch().delaySeconds();
        LaunchPlan.checkDelay(delay); // before anything is read from Jenkins
        LaunchForms.Prepared prepared = forms.prepare(d.jobs());
        List<String> problems = problems(prepared, d);
        if (!problems.isEmpty()) {
            return new NeedsForm(problems);
        }
        List<LaunchPlan.Run> runs = new ArrayList<>();
        for (LaunchForms.PreparedRun r : prepared.runs()) {
            Map<String, String> values = r.skip() != null ? Map.of() : TriggerParameters.check(r.defs(),
                    d.values().getOrDefault(r.position(), Map.of()), null, TriggerParameters.Mode.ALL_SUPPORTED, "");
            runs.add(new LaunchPlan.Run(r.job(), r.kind(), values, r.defs(), null));
        }
        return new Launched(launches.launchDraftFromUi(number, LaunchPlan.of(d.batch().name(), runs).withDelay(delay),
                actor));
    }

    /**
     * One line per run whose stored values fail the checks against the prepared (current) definitions; empty when
     * every run can be launched with them.
     */
    public static List<String> problems(LaunchForms.Prepared prepared, Draft d) {
        List<String> problems = new ArrayList<>();
        for (LaunchForms.PreparedRun r : prepared.runs()) {
            if (r.skip() != null) {
                continue;
            }
            try {
                TriggerParameters.check(r.defs(), d.values().getOrDefault(r.position(), Map.of()), null,
                        TriggerParameters.Mode.ALL_SUPPORTED, "");
            } catch (GatewayException e) {
                problems.add(r.job().fullName() + " (run " + r.position() + "): " + e.getMessage());
            }
        }
        return problems;
    }

    /**
     * Values for the launch form: per run, the stored value of every current parameter, else the value the form
     * starts with for it (its Jenkins default). Stored values of parameters the job no longer has are dropped.
     */
    public static Map<Integer, Map<String, String>> formValues(LaunchForms.Prepared prepared, Draft d) {
        Map<Integer, Map<String, String>> out = new LinkedHashMap<>();
        for (LaunchForms.PreparedRun r : prepared.runs()) {
            Map<String, String> stored = d.values().getOrDefault(r.position(), Map.of());
            Map<String, String> v = new LinkedHashMap<>();
            for (io.jgw.core.ParamDefinition def : r.defs()) {
                v.putIfAbsent(def.name(), stored.getOrDefault(def.name(), ParameterMerge.initialValue(def)));
            }
            out.put(r.position(), v);
        }
        return out;
    }

    private static GatewayException damaged(long number) {
        return GatewayException.invalidArgument("batch", "Stored data of draft #" + number
                + " failed the integrity check; it cannot be launched.");
    }
}
