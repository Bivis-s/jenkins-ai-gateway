package io.jgw.batch;

import io.jgw.core.AllowRule;
import io.jgw.core.Allowlist;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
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
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * {@code batches.draft} (decision C26): the agent saves a batch as a draft for the administrator to review and launch in
 * the admin UI. Nothing is sent to Jenkins: the only Jenkins requests are the reads of the job definitions, no hourly
 * trigger entry is reserved, and the call's {@code MutationTracker} is never marked. The checks, in order; the first
 * failure ends the call and nothing is stored:
 * <ol>
 *   <li>a template must exist, pass its integrity check and be visible (read on all its jobs), else NOT_FOUND exactly
 *       as for an unknown template; 'runs' must not have more entries than the template; the number of runs must not
 *       exceed {@code maxBatchRuns} (LIMIT_EXCEEDED);</li>
 *   <li>every job needs read: a job without it is refused with the allowlist's FORBIDDEN, the same answer for an
 *       existing and a non-existing job, before Jenkins is contacted. There is no fallback to the unchecked draft of
 *       decision C23;</li>
 *   <li>the token must have room for one more unlaunched draft ({@code draftsPerToken}, LIMIT_EXCEEDED), before
 *       Jenkins is contacted;</li>
 *   <li>the definition of every job is read, as {@code batches.create} does: a folder or a job with parameters the
 *       gateway cannot send fails the call (UNSUPPORTED_OBJECT); an unknown or disabled job becomes a run without values
 *       (it is skipped at launch if it is still unknown or disabled then); the values of every other run are checked
 *       like {@code builds.trigger} does, with the parameter constraints of the job's rule when that rule grants
 *       trigger (constraints belong to the trigger right; a rule with read only has none to apply);</li>
 *   <li>the draft is stored with the values as the agent passed them (the same format as a C23 draft; the per-token
 *       limit is checked again) and the answer is built from one read of the stored draft.</li>
 * </ol>
 */
@Component
public class BatchesDraftHandler extends BatchOperationHandler {

    static final String ID = "batches.draft";
    static final String HINT_FORMAT = "Nothing was sent to Jenkins. Tell the user that draft batch #%d waits for them: "
            + "they review and launch it in the gateway UI (Batches).";
    static final String UNKNOWN_JOB = "Jenkins does not know this job: it is saved without values and skipped at "
            + "launch unless it exists by then.";
    static final String DISABLED_JOB = "The job is disabled in Jenkins: it is saved without values and skipped at "
            + "launch unless it is enabled by then.";

    private final JenkinsPort port;
    private final AgentLaunches launches;
    private final LaunchService launchService;

    public BatchesDraftHandler(BatchStore store, JenkinsPort port, AgentLaunches launches, LaunchService launchService) {
        super(ID, store);
        this.port = port;
        this.launches = launches;
        this.launchService = launchService;
    }

    /** One requested run before the Jenkins checks. */
    private record Wanted(JobName job, Map<String, String> values, String jobField) {
    }

    /** One checked run: what is stored, and why it would be skipped at launch ({@code null}: it would not). */
    private record Checked(LaunchPlan.Run run, String skipReason) {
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
            // a damaged template is not returned by the store; one with a hidden job is answered the same way
            template = store.template(id).filter(t -> TemplateService.visibleToAgent(allowlist, t))
                    .orElseThrow(() -> new GatewayException(ErrorCode.NOT_FOUND, TemplateService.UNKNOWN_TEMPLATE,
                            "template", "templates.list shows the templates you can use."));
            if (specs.size() > template.jobs().size()) {
                throw GatewayException.invalidArgument("runs", "The template has " + template.jobs().size()
                        + " runs; 'runs' has more entries.");
            }
            for (int i = 0; i < template.jobs().size(); i++) {
                wanted.add(new Wanted(template.jobs().get(i), i < specs.size() ? specs.get(i).parameters() : Map.of(),
                        "template"));
            }
        } else {
            for (int i = 0; i < specs.size(); i++) {
                wanted.add(new Wanted(specs.get(i).job().orElseThrow(), specs.get(i).parameters(),
                        "runs[" + i + "].job"));
            }
        }
        AgentLaunches.checkCount(wanted.size(), limits, "runs");
        Integer delay = delaySeconds(p);
        // read on every job, before anything else is looked at: the refusal of the allowlist names no reason and is the
        // same for a job that does not exist (no oracle); there is no unchecked draft here (decision C23 is unchanged)
        for (Wanted w : wanted) {
            allowlist.require(w.job(), Permission.READ, w.jobField());
        }
        Actor.Agent agent = agent(context);
        launchService.requireDraftRoom(agent); // before Jenkins is asked; checked again when the draft is stored

        List<Checked> checked = checkAgainstJenkins(wanted, context, allowlist);
        String name = p.string("name").orElse("");
        LaunchPlan plan = new LaunchPlan(name, checked.stream().map(Checked::run).toList(), null, null,
                template == null ? null : template.id(), template == null ? null : template.name(), delay);
        long number = launches.saveDraftForReview(plan, agent);
        return OperationResult.JsonResult.of(draftResult(number, allowlist, checked));
    }

    /** Step 4: definitions and values of every run; nothing is sent. */
    private List<Checked> checkAgainstJenkins(List<Wanted> wanted, OperationContext context, Allowlist allowlist) {
        JenkinsCall call = call(context);
        Map<JobName, Optional<JobDefinition>> defs = new HashMap<>();
        List<Checked> out = new ArrayList<>();
        for (int i = 0; i < wanted.size(); i++) {
            Wanted w = wanted.get(i);
            String jobField = "runs[" + i + "].job";
            if (!defs.containsKey(w.job())) {
                context.checkActive();
                defs.put(w.job(), port.definition(call, w.job()));
            }
            Optional<JobDefinition> d = defs.get(w.job());
            if (d.isEmpty()) {
                out.add(new Checked(new LaunchPlan.Run(w.job(), null, Map.of(), List.of(), null), UNKNOWN_JOB));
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
                        jobField, "Jobs with such parameters cannot be part of a batch.");
            }
            if (!def.buildable()) {
                out.add(new Checked(new LaunchPlan.Run(w.job(), def.kind(), Map.of(), def.params(), null),
                        DISABLED_JOB));
                continue;
            }
            // read was checked for every job; the constraints belong to the trigger right of the same rule
            AllowRule rule = allowlist.require(w.job(), Permission.READ, jobField);
            Map<String, List<String>> constraints = rule.grants(Permission.TRIGGER) ? constraintsOf(rule) : null;
            TriggerParameters.check(def.params(), w.values(), constraints, TriggerParameters.Mode.ALL_SUPPORTED,
                    "runs[" + i + "].parameters.");
            // stored as the agent passed them, like every draft: the administrator's launch adds the defaults of then
            out.add(new Checked(new LaunchPlan.Run(w.job(), def.kind(), w.values(), def.params(), constraints), null));
        }
        return out;
    }

    /**
     * {@code {"batch","name","status","runs":[{"position","job","status","skipReason"}],"delaySeconds","template",
     * "hint"}} from one read of the stored draft, checked like every other batch the agent reads ({@link #requireVisible});
     * never a parameter value.
     */
    private Map<String, Object> draftResult(long number, Allowlist allowlist, List<Checked> checked) {
        BatchStore.AuthenticatedBatch a = requireVisible(number, allowlist);
        BatchRecord b = a.batch();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("batch", b.number());
        out.put("name", b.name());
        out.put("status", b.status().name());
        List<Map<String, Object>> runs = new ArrayList<>();
        for (RunRecord r : a.runs()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("position", r.position());
            m.put("job", r.job().fullName());
            m.put("status", r.status().name());
            int index = r.position() - 1;
            m.put("skipReason", index >= 0 && index < checked.size() ? checked.get(index).skipReason() : null);
            runs.add(m);
        }
        out.put("runs", runs);
        out.put("delaySeconds", b.delaySeconds());
        out.put("template", b.templateName());
        out.put("hint", String.format(HINT_FORMAT, b.number()));
        return out;
    }
}
