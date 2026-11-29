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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import org.springframework.stereotype.Component;

/**
 * {@code batches.create}. The checks, in order; the first failure ends the call:
 * <ol>
 *   <li>a template must exist and be visible (read on all its jobs), else NOT_FOUND; the number of runs must not
 *       exceed {@code maxBatchRuns} (LIMIT_EXCEEDED); nothing is stored;</li>
 *   <li>the hourly trigger budget must hold every run (RATE_LIMITED); nothing is stored;</li>
 *   <li>every job needs read and trigger; otherwise the batch is saved as a draft (no Jenkins request at all) and the
 *       call fails with FORBIDDEN naming the draft (decision C23);</li>
 *   <li>the definition of every job is read: an unknown or disabled job becomes a SKIPPED run, a folder or a job with
 *       parameters the gateway cannot send fails the call (UNSUPPORTED_OBJECT); the values of every run are checked
 *       like {@code builds.trigger} does, with the constraints of the rule that grants trigger;</li>
 *   <li>the batch is stored and launched; the call waits for the runs to be sent and, if asked, to start.</li>
 * </ol>
 * Any failure before the launch gives the hourly entries back and stores nothing (except the draft of step 3).
 */
@Component
public class BatchesCreateHandler extends BatchOperationHandler {

    static final String ID = "batches.create";

    private final JenkinsPort port;
    private final AgentLaunches launches;

    public BatchesCreateHandler(BatchStore store, JenkinsPort port, AgentLaunches launches) {
        super(ID, store);
        this.port = port;
        this.launches = launches;
    }

    /** One requested run before the Jenkins checks. */
    private record Wanted(JobName job, Map<String, String> values) {
    }

    @Override
    OperationResult run(OperationRequest request, OperationContext context) {
        ValidatedParams p = request.params();
        Limits limits = context.limits();
        Allowlist allowlist = context.allowlist();
        List<RunSpec> specs = p.runs("runs");
        TemplateRecord template = null;
        List<Wanted> wanted = new ArrayList<>();
        if (p.has("template")) {
            long id = p.integer("template").orElseThrow();
            template = store.template(id).filter(t -> TemplateService.visibleToAgent(allowlist, t))
                    .orElseThrow(() -> new GatewayException(ErrorCode.NOT_FOUND, TemplateService.UNKNOWN_TEMPLATE,
                            "template", "templates.list shows the templates you can use."));
            if (specs.size() > template.jobs().size()) {
                throw GatewayException.invalidArgument("runs", "The template has " + template.jobs().size()
                        + " runs; 'runs' has more entries.");
            }
            for (int i = 0; i < template.jobs().size(); i++) {
                wanted.add(new Wanted(template.jobs().get(i), i < specs.size() ? specs.get(i).parameters() : Map.of()));
            }
        } else {
            for (RunSpec s : specs) {
                wanted.add(new Wanted(s.job().orElseThrow(), s.parameters()));
            }
        }
        AgentLaunches.checkCount(wanted.size(), limits, "runs");
        Integer delay = delaySeconds(p);
        Actor.Agent agent = agent(context);
        String name = p.string("name").orElse("");
        Long templateId = template == null ? null : template.id();
        String templateName = template == null ? null : template.name();

        HourlyBudget.Reservation reserved = context.hourly().reserve(HourlyBudget.Kind.TRIGGER, wanted.size(), limits);
        List<LaunchPlan.Run> runs;
        try {
            List<JobName> jobs = wanted.stream().map(Wanted::job).toList();
            OptionalInt refused = AgentLaunches.firstRefused(jobs, allowlist);
            if (refused.isPresent()) {
                reserved.refund(reserved.held());
                List<LaunchPlan.Run> draft = wanted.stream()
                        .map(w -> new LaunchPlan.Run(w.job(), null, w.values(), List.of(), null)).toList();
                String field = template == null ? "runs[" + refused.getAsInt() + "].job" : "template";
                throw launches.saveDraft(new LaunchPlan(name, draft, null, null, templateId, templateName, delay), agent,
                        field);
            }
            runs = checkAgainstJenkins(wanted, context, allowlist);
        } catch (RuntimeException e) {
            reserved.refund(reserved.held());
            throw e;
        }
        LaunchPlan plan = new LaunchPlan(name, runs, null, null, templateId, templateName, delay);
        long number = launches.launchAndWait(plan, agent, reserved, LaunchNote.NONE, context,
                p.integer("waitForStartSeconds").orElse(0L));
        return OperationResult.JsonResult.of(launchResult(number, allowlist));
    }

    /** Step 4: definitions and values of every run; nothing is sent. */
    private List<LaunchPlan.Run> checkAgainstJenkins(List<Wanted> wanted, OperationContext context, Allowlist allowlist) {
        JenkinsCall call = call(context);
        Map<JobName, Optional<JobDefinition>> defs = new HashMap<>();
        List<LaunchPlan.Run> runs = new ArrayList<>();
        for (int i = 0; i < wanted.size(); i++) {
            Wanted w = wanted.get(i);
            String jobField = "runs[" + i + "].job";
            if (!defs.containsKey(w.job())) {
                context.checkActive();
                defs.put(w.job(), port.definition(call, w.job()));
            }
            Optional<JobDefinition> d = defs.get(w.job());
            if (d.isEmpty()) {
                runs.add(new LaunchPlan.Run(w.job(), null, Map.of(), List.of(), null));
                continue;
            }
            JobDefinition def = d.get();
            if (def.kind().isContainer()) {
                throw new GatewayException(ErrorCode.UNSUPPORTED_OBJECT,
                        "A folder or multibranch project cannot be part of a batch.", jobField,
                        "Use jobs.list to find the jobs inside it.");
            }
            List<String> blockers = TriggerParameters.batchBlockers(def.params());
            if (!blockers.isEmpty()) {
                throw new GatewayException(ErrorCode.UNSUPPORTED_OBJECT,
                        "The job has parameters the gateway cannot send: " + String.join(", ", blockers) + ".",
                        jobField, "Jobs with such parameters cannot be part of a batch; use builds.trigger if possible.");
            }
            if (!def.buildable()) {
                runs.add(new LaunchPlan.Run(w.job(), def.kind(), Map.of(), def.params(), null));
                continue;
            }
            AllowRule rule = allowlist.require(w.job(), Permission.TRIGGER, jobField);
            Map<String, List<String>> constraints = constraintsOf(rule);
            Map<String, String> values = TriggerParameters.check(def.params(), w.values(), constraints,
                    TriggerParameters.Mode.ALL_SUPPORTED, "runs[" + i + "].parameters.");
            runs.add(new LaunchPlan.Run(w.job(), def.kind(), values, def.params(), constraints));
        }
        return runs;
    }
}
