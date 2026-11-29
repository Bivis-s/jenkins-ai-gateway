package io.jgw.jenkins;

import io.jgw.core.AllowRule;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JobName;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import io.jgw.core.ParamDefinition;
import io.jgw.core.TriggerParameters;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * {@code builds.trigger}. Every check happens before the single POST:
 * <ol>
 *   <li>job definition fetched ({@code fullName} verified); it must be {@code buildable} and a job (not a folder or
 *       multibranch project, whose "build" would mean re-indexing) - else {@code UNSUPPORTED_OBJECT};</li>
 *   <li>every passed parameter must exist ({@code INVALID_ARGUMENT}, field {@code parameters.<NAME>}) and be of type
 *       string, text, boolean or choice ({@code UNSUPPORTED_OBJECT});</li>
 *   <li>choice values must be one of the choices, booleans {@code true}/{@code false}, values at most 4096 chars
 *       ({@code INVALID_ARGUMENT});</li>
 *   <li>for every parameter in the matched rule's {@code parameterConstraints} the effective value (passed, else
 *       the Jenkins default) must be allowed, else {@code FORBIDDEN} field {@code parameters.<NAME>}. Decision: a
 *       constrained parameter that does not exist in the job, or has no readable default (password, credentials,
 *       file), is also rejected (fail closed). The checked default of a constrained parameter is sent explicitly,
 *       so a default changed by someone between the check and the POST cannot slip through.</li>
 * </ol>
 * POST {@code /build} when the job has no parameters, else {@code /buildWithParameters} (form-encoded). The POST
 * is never retried (except once after a CSRF-crumb 403, which Jenkins rejects before acting). A timeout or
 * connection loss after sending yields {@code outcome: "unknown"}. The queue id is parsed from the {@code Location}
 * path only (its host is untrusted and never contacted).
 *
 * <p>The parameter checks are {@link TriggerParameters#check} (mode {@code PASSED_AND_CONSTRAINED}) and the POST
 * is {@link TriggerCore}: the same code launches the runs of a batch.
 */
@Component
public class BuildsTriggerHandler extends JenkinsOperationHandler {

    static final String UNKNOWN_HINT = "Jenkins did not confirm the trigger in time; the build may or may not have been queued. "
            + "Check builds.list before triggering again.";

    public BuildsTriggerHandler(JenkinsClientFactory clients) {
        super("builds.trigger", clients);
    }

    @Override
    OperationResult run(OperationRequest request, OperationContext context, JenkinsSession s) {
        JobName job = request.job().orElseThrow();
        Map<String, String> passed = request.params().object("parameters");
        long waitForStart = request.params().integer("waitForStartSeconds").orElse(0L);
        Instant started = Instant.now();

        JsonNode def = Jobs.fetchJob(s, job, "buildable," + ParameterDefinitions.TREE + "," + Jobs.CONTAINER_PROBE_TREE);
        if (!TriggerCore.buildable(def)) {
            throw new GatewayException(ErrorCode.UNSUPPORTED_OBJECT, "The job cannot be built (it is disabled or not a buildable job).",
                    "job", "Check jobs.get: buildable must be true.");
        }
        List<ParamDefinition> defs = List.copyOf(ParameterDefinitions.parse(def).values());
        AllowRule rule = context.matchedRule();
        Map<String, String> form = TriggerParameters.check(defs, passed, rule == null ? null : rule.parameterConstraints(),
                TriggerParameters.Mode.PASSED_AND_CONSTRAINED, "parameters.");

        TriggerCore.Post post = TriggerCore.post(s, job, !defs.isEmpty(), form);
        if (!(post instanceof TriggerCore.Answered answered)) {
            return result(job, "unknown", null, null, UNKNOWN_HINT);
        }
        Optional<GatewayException> error = TriggerCore.error(answered.status());
        if (error.isPresent()) {
            throw error.get();
        }
        Optional<Long> queueId = queueId(answered.location());
        if (queueId.isEmpty()) {
            return result(job, "queued", null, null,
                    "Jenkins accepted the request but did not return a queue id; check builds.list.");
        }
        if (waitForStart <= 0) {
            return result(job, "queued", queueId.get(), null, null);
        }
        return waitForStart(s, job, queueId.get(), started.plusSeconds(waitForStart));
    }

    private OperationResult waitForStart(JenkinsSession s, JobName job, long queueId, Instant waitUntil) {
        Duration reserve = s.limits().operationTimeout().dividedBy(2);
        if (reserve.compareTo(Duration.ofSeconds(5)) > 0) {
            reserve = Duration.ofSeconds(5);
        }
        Instant latest = s.deadline().minus(reserve);
        if (latest.isBefore(waitUntil)) {
            waitUntil = latest;
        }
        while (Instant.now().isBefore(waitUntil)) {
            Duration left = Duration.between(Instant.now(), waitUntil);
            s.sleep(left.compareTo(Duration.ofSeconds(1)) < 0 ? left : Duration.ofSeconds(1));
            Optional<JsonNode> item;
            try {
                item = s.getJsonIfFound("/queue/item/" + queueId + "/api/json" + Json.tree(QueueGetHandler.TREE));
            } catch (UpstreamException e) {
                return result(job, "queued", queueId, null, "Could not read the queue item; use queue.get or builds.list.");
            }
            if (item.isEmpty()) {
                return result(job, "queued", queueId, null, "Jenkins no longer knows the queue item; check builds.list.");
            }
            QueueGetHandler.State st = QueueGetHandler.state(item.get());
            if (st.state().equals("started")) {
                return result(job, "started", queueId, st.build(), null);
            }
            if (st.state().equals("cancelled")) {
                return result(job, "queued", queueId, null, "The queue item was cancelled in Jenkins; no build was started.");
            }
        }
        return result(job, "queued", queueId, null, "The build has not started yet; poll queue.get with the queueId.");
    }

    private static OperationResult result(JobName job, String outcome, Long queueId, Long build, String hint) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("job", job.fullName());
        r.put("outcome", outcome);
        r.put("queueId", queueId);
        r.put("build", build);
        r.put("hint", hint);
        return OperationResult.JsonResult.of(r);
    }

    /** Extracts the queue id from the path of a (possibly absolute, possibly hostile) {@code Location}. */
    static Optional<Long> queueId(String location) {
        return TriggerCore.queueId(location);
    }
}
