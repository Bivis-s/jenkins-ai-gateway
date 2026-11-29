package io.jgw.jenkins;

import io.jgw.core.JobName;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/** {@code builds.list}: newest builds first; asks Jenkins for {@code limit + 1} to detect truncation. */
@Component
public class BuildsListHandler extends JenkinsOperationHandler {

    public BuildsListHandler(JenkinsClientFactory clients) {
        super("builds.list", clients);
    }

    @Override
    OperationResult run(OperationRequest request, OperationContext context, JenkinsSession s) {
        JobName job = request.job().orElseThrow();
        int limit = context.limits().clampPageSize(request.params().integer("limit").orElse(20L));
        JsonNode n = Jobs.fetchJob(s, job,
                "builds[number,result,building,timestamp,duration,estimatedDuration]{0," + (limit + 1) + "}");
        List<Map<String, Object>> builds = new ArrayList<>();
        boolean truncated = false;
        for (JsonNode b : Json.array(n, "builds")) {
            if (builds.size() >= limit) {
                truncated = true;
                break;
            }
            Long number = Json.integer(b, "number");
            if (number == null) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("number", number);
            m.put("result", Jobs.result(b));
            m.put("building", Json.bool(b, "building"));
            m.put("startedAt", Json.iso(Json.integer(b, "timestamp")));
            m.put("durationMs", Json.integer(b, "duration"));
            m.put("estimatedDurationMs", Json.integer(b, "estimatedDuration"));
            builds.add(m);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("job", job.fullName());
        r.put("builds", builds);
        return new OperationResult.JsonResult(r, truncated, null);
    }
}
