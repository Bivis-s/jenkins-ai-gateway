package io.jgw.jenkins;

import io.jgw.core.BuildRef;
import io.jgw.core.JobName;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/** {@code stages.list}: stages of a Pipeline run from {@code wfapi/describe}. */
@Component
public class StagesListHandler extends JenkinsOperationHandler {

    static final Set<String> STATUSES = Set.of("SUCCESS", "FAILED", "UNSTABLE", "ABORTED", "IN_PROGRESS", "NOT_EXECUTED",
            "PAUSED_PENDING_INPUT");
    static final int MAX_STAGES = 500;

    public StagesListHandler(JenkinsClientFactory clients) {
        super("stages.list", clients);
    }

    @Override
    OperationResult run(OperationRequest request, OperationContext context, JenkinsSession s) {
        JobName job = request.job().orElseThrow();
        BuildRef ref = request.build().orElse(BuildRef.ofAlias(BuildRef.Alias.lastBuild));
        Stages.Run run = Stages.describe(s, job, ref);
        List<Map<String, Object>> stages = new ArrayList<>();
        boolean truncated = false;
        boolean[] capped = new boolean[1];
        for (JsonNode st : Json.array(run.describe(), "stages")) {
            if (stages.size() >= MAX_STAGES) {
                truncated = true;
                break;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            String id = Json.text(st, "id");
            m.put("id", id != null && Stages.NODE_ID.matcher(id).matches() ? id : null); // only ids stages.log accepts
            m.put("name", Json.cap(LogText.cleanMultiline(Json.text(st, "name")), 500, capped));
            m.put("status", status(Json.text(st, "status")));
            m.put("startedAt", Json.iso(Json.integer(st, "startTimeMillis")));
            m.put("durationMs", Stages.duration(st));
            stages.add(m);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("job", job.fullName());
        r.put("build", run.number());
        r.put("status", status(Json.text(run.describe(), "status")));
        r.put("stages", stages);
        return new OperationResult.JsonResult(r, truncated || capped[0], null);
    }

    static String status(String s) {
        return s != null && STATUSES.contains(s) ? s : null;
    }
}
