package io.jgw.jenkins;

import io.jgw.core.BuildRef;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JobName;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/** Pipeline Stage View ({@code wfapi}) access shared by {@code stages.list} and {@code stages.log}. */
final class Stages {

    /** Flow node ids accepted in gateway-built paths (Jenkins uses decimal ids). */
    static final Pattern NODE_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private Stages() {
    }

    record Run(int number, JsonNode describe) {
    }

    /**
     * Verifies the job, resolves the build and fetches {@code wfapi/describe}. A 404 from wfapi for an existing
     * build means "not a pipeline or no Stage View plugin" ({@code UNSUPPORTED_OBJECT}).
     */
    static Run describe(JenkinsSession s, JobName job, BuildRef ref) {
        Jobs.ResolvedBuild rb = Jobs.resolve(s, job, ref, null);
        JsonNode d = s.getJsonIfFound(Jobs.buildPath(job, rb.number()) + "/wfapi/describe")
                .orElseThrow(Stages::unsupported);
        return new Run(rb.number(), d);
    }

    static GatewayException unsupported() {
        return new GatewayException(ErrorCode.UNSUPPORTED_OBJECT,
                "Stages are not available: the job is not a Pipeline or Jenkins lacks the Pipeline Stage View plugin (wfapi).",
                "job", "Use logs.get (grep or tail) instead.");
    }

    /** Statuses of a run, stage or flow node in {@code wfapi} after which it writes no more log. */
    static final Set<String> FINAL_STATUSES = Set.of("SUCCESS", "FAILED", "UNSTABLE", "ABORTED", "NOT_EXECUTED");

    /**
     * {@code true} only if {@code status} of a {@code wfapi} run, stage or flow node is one of
     * {@link #FINAL_STATUSES}; a missing or unknown status (for example {@code IN_PROGRESS},
     * {@code PAUSED_PENDING_INPUT}) counts as still running.
     */
    static boolean finished(JsonNode n) {
        String status = Json.text(n, "status");
        return status != null && FINAL_STATUSES.contains(status);
    }

    static String nodePath(JobName job, int number, String nodeId) {
        if (!NODE_ID.matcher(nodeId).matches()) {
            throw UpstreamException.of(UpstreamException.Kind.PROTOCOL, "Jenkins returned an unexpected stage node id.");
        }
        return Jobs.buildPath(job, number) + "/execution/node/" + nodeId;
    }

    static Long duration(JsonNode n) {
        return Json.integer(n, "durationMillis");
    }
}
