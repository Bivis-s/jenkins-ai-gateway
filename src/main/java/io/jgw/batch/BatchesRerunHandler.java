package io.jgw.batch;

import io.jgw.core.AllowRule;
import io.jgw.core.Allowlist;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.HourlyBudget;
import io.jgw.core.JenkinsCall;
import io.jgw.core.JenkinsPort;
import io.jgw.core.JobDefinition;
import io.jgw.core.JobName;
import io.jgw.core.Limits;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import io.jgw.core.Permission;
import io.jgw.core.RunSpec;
import io.jgw.core.TriggerParameters;
import io.jgw.core.ValidatedParams;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import org.springframework.stereotype.Component;

/**
 * {@code batches.rerun} (decisions H11, C21): a new batch with the runs of a launched batch, finished or still
 * running. Order: the batch must be visible (else NOT_FOUND, like an unknown batch) and not a draft; the runs are selected; then the steps of
 * {@code batches.create}: count, hourly budget, rights (a refused rerun is saved as a draft linked to its source);
 * then the runs are compared with the current job definitions. Changes without {@code acceptChanges} fail with
 * {@code PARAMETERS_CHANGED}, whose hint lists them without any value. With {@code acceptChanges} the proposed values
 * are used, the agent's values in {@code parameters} replace them, a change that blocks the launch needs such a value,
 * and runs whose job is gone, disabled or cannot be launched become SKIPPED. Then the values are checked and the
 * batch is launched as in {@code batches.create}.
 *
 * <p>Error fields about values name the element of the request's {@code parameters} array by its 0-based index, as
 * {@code runs[i]} does for {@code batches.create}: {@code parameters[i].run} for a run that is not part of the rerun,
 * {@code parameters[i].NAME} for a value the agent passed in element {@code i}. A value the agent did not pass (a
 * stored value that no longer fits, or a change that needs a value) is reported with the field {@code parameters} and
 * the run's position in the message.
 */
@Component
public class BatchesRerunHandler extends BatchOperationHandler {

    static final String ID = "batches.rerun";
    /** At most this many change lines in the hint of {@code PARAMETERS_CHANGED}. */
    static final int MAX_CHANGE_LINES = 30;
    static final String ACCEPT_LINE = "Repeat with acceptChanges: true and pass values for blocked parameters in "
            + "'parameters'.";
    private static final int MAX_JOB_TEXT = 80;

    private final JenkinsPort port;
    private final RerunService reruns;
    private final AgentLaunches launches;

    public BatchesRerunHandler(BatchStore store, JenkinsPort port, RerunService reruns, AgentLaunches launches) {
        super(ID, store);
        this.port = port;
        this.reruns = reruns;
        this.launches = launches;
    }

    @Override
    OperationResult run(OperationRequest request, OperationContext context) {
        ValidatedParams p = request.params();
        Limits limits = context.limits();
        Allowlist allowlist = context.allowlist();
        long number = p.integer("batch").orElseThrow();
        // one read: the jobs checked for visibility are the jobs compared, triggered and named below
        BatchStore.AuthenticatedBatch read = requireVisible(number, allowlist);
        BatchRecord source = read.batch();
        if (source.isDraft()) {
            throw new GatewayException(ErrorCode.INVALID_ARGUMENT, "Batch #" + number + " is a draft that was never "
                    + "launched.", "batch", "Drafts cannot be rerun; ask the user to launch drafts in the UI.");
        }
        RerunKind kind = RerunKind.valueOf(p.string("scope").orElseThrow().toUpperCase(Locale.ROOT));
        Integer position = p.integer("run").map(Long::intValue).orElse(null);
        RerunService.RerunSelection selection = reruns.select(read, kind, position);
        Overrides overrides = overrides(p.runs("parameters"), selection);

        AgentLaunches.checkCount(selection.runs().size(), limits, "batch");
        Integer delay = delaySeconds(p);
        Actor.Agent agent = agent(context);
        HourlyBudget.Reservation reserved = context.hourly().reserve(HourlyBudget.Kind.TRIGGER,
                selection.runs().size(), limits);
        LaunchPlan plan;
        DriftReport drift;
        try {
            OptionalInt refused = AgentLaunches.firstRefused(selection.jobs(), allowlist);
            if (refused.isPresent()) {
                reserved.refund(reserved.held());
                List<LaunchPlan.Run> draft = selection.runs().stream()
                        .map(r -> new LaunchPlan.Run(r.job(), null, r.values().values(), List.of(), null)).toList();
                throw launches.saveDraft(new LaunchPlan("", draft, number, kind, null, null, delay), agent, "batch");
            }
            drift = currentDrift(selection, context);
            if (!drift.isEmpty() && !p.bool("acceptChanges")) {
                throw changed(drift, number);
            }
            plan = plan(selection, drift, overrides, allowlist).withDelay(delay);
        } catch (RuntimeException e) {
            reserved.refund(reserved.held());
            throw e;
        }
        LaunchNote note = LaunchNote.rerun(RerunService.note(selection, drift, plan));
        long launched = launches.launchAndWait(plan, agent, reserved, note, context,
                p.integer("waitForStartSeconds").orElse(0L));
        return OperationResult.JsonResult.of(launchResult(launched, allowlist));
    }

    /**
     * The agent's values by source position, and for each value the index of the {@code parameters} element that
     * passed it (a later element wins).
     */
    record Overrides(Map<Integer, Map<String, String>> values, Map<Integer, Map<String, Integer>> index) {

        Map<String, String> of(int position) {
            return values.getOrDefault(position, Map.of());
        }

        /** {@code parameters[i].NAME} when element {@code i} passed the value, else {@code null}. */
        String field(int position, String name) {
            Integer i = index.getOrDefault(position, Map.of()).get(name);
            return i == null ? null : "parameters[" + i + "]." + name;
        }
    }

    /** The agent's values by source position; every position must be one of the selected runs. */
    private static Overrides overrides(List<RunSpec> specs, RerunService.RerunSelection selection) {
        Map<Integer, Map<String, String>> out = new HashMap<>();
        Map<Integer, Map<String, Integer>> index = new HashMap<>();
        for (int i = 0; i < specs.size(); i++) {
            int run = specs.get(i).run().orElseThrow();
            if (!selection.positions().contains(run)) {
                throw GatewayException.invalidArgument("parameters[" + i + "].run",
                        "Run " + run + " is not part of this rerun.");
            }
            out.computeIfAbsent(run, k -> new LinkedHashMap<>()).putAll(specs.get(i).parameters());
            for (String name : specs.get(i).parameters().keySet()) {
                index.computeIfAbsent(run, k -> new HashMap<>()).put(name, i);
            }
        }
        return new Overrides(out, index);
    }

    private DriftReport currentDrift(RerunService.RerunSelection selection, OperationContext context) {
        JenkinsCall call = call(context);
        Map<JobName, Optional<JobDefinition>> defs = new HashMap<>();
        for (JobName j : selection.jobs()) {
            if (!defs.containsKey(j)) {
                context.checkActive();
                defs.put(j, port.definition(call, j));
            }
        }
        return RerunService.drift(selection, j -> defs.getOrDefault(j, Optional.empty()));
    }

    /** {@code PARAMETERS_CHANGED}: the changes, one line each, without values, defaults or choices. */
    static GatewayException changed(DriftReport drift, long number) {
        List<String> lines = new ArrayList<>();
        for (DriftCheck.RunDrift r : drift.runs()) {
            String prefix = "run " + r.position() + " (" + cut(r.job().fullName()) + "): ";
            switch (r.fate()) {
                case OK -> { }
                case SKIP_MISSING -> lines.add(prefix + "job no longer exists in Jenkins, would be skipped");
                case SKIP_DISABLED -> lines.add(prefix + "job is disabled in Jenkins, would be skipped");
                case SKIP_UNSUPPORTED -> lines.add(prefix + "job can no longer be launched by the gateway, would be "
                        + "skipped");
            }
            for (DriftCheck.ParamChange c : r.changes()) {
                lines.add(prefix + c.describe());
            }
        }
        List<String> hint = new ArrayList<>(lines.subList(0, Math.min(lines.size(), MAX_CHANGE_LINES)));
        if (lines.size() > MAX_CHANGE_LINES) {
            hint.add("... and " + (lines.size() - MAX_CHANGE_LINES) + " more.");
        }
        hint.add(ACCEPT_LINE);
        int n = drift.changeCount();
        return new GatewayException(ErrorCode.PARAMETERS_CHANGED, n + (n == 1 ? " change" : " changes")
                + " in Jenkins since batch #" + number + ".", "batch", String.join("\n", hint));
    }

    private static String cut(String s) {
        return s.length() > MAX_JOB_TEXT ? s.substring(0, MAX_JOB_TEXT) + "…" : s;
    }

    /** The runs to launch: proposals, then the agent's values, then the same checks as every launch. */
    private static LaunchPlan plan(RerunService.RerunSelection selection, DriftReport drift, Overrides overrides,
                                   Allowlist allowlist) {
        List<LaunchPlan.Run> runs = new ArrayList<>();
        for (DriftCheck.RunDrift d : drift.runs()) {
            JobDefinition current = d.current();
            if (d.fate().skipped()) {
                runs.add(new LaunchPlan.Run(d.job(), current == null ? null : current.kind(), Map.of(),
                        current == null ? List.of() : current.params(), null));
                continue;
            }
            Map<String, String> values = new LinkedHashMap<>(d.proposed());
            Map<String, String> given = overrides.of(d.position());
            values.putAll(given);
            for (DriftCheck.ParamChange c : d.changes()) {
                if (c.blocksLaunch() && !given.containsKey(c.name())) {
                    throw GatewayException.invalidArgument("parameters", "Run " + d.position() + " needs a value for "
                            + c.name() + ": " + c.describe() + ". Pass it as {\"run\": " + d.position()
                            + ", \"parameters\": {\"" + c.name() + "\": ...}}.");
                }
            }
            AllowRule rule = allowlist.require(d.job(), Permission.TRIGGER, "batch");
            Map<String, List<String>> constraints = constraintsOf(rule);
            Map<String, String> checked;
            try {
                checked = TriggerParameters.check(current.params(), values, constraints,
                        TriggerParameters.Mode.ALL_SUPPORTED, "");
            } catch (GatewayException e) {
                String name = e.field();
                String field = name == null ? null : overrides.field(d.position(), name);
                throw new GatewayException(e.code(), field != null ? e.getMessage()
                        : "Run " + d.position() + ", stored value of " + name + ": " + e.getMessage(),
                        field != null ? field : "parameters", e.hint());
            }
            runs.add(new LaunchPlan.Run(d.job(), current.kind(), checked, current.params(), constraints));
        }
        return new LaunchPlan("", runs, selection.source().number(), selection.kind(), null, null);
    }
}
