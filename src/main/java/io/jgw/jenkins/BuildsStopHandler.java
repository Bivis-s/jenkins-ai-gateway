package io.jgw.jenkins;

import io.jgw.core.BuildRef;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JobName;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * {@code builds.stop}: numeric build only (the catalog check rejects aliases). The build must exist
 * ({@code NOT_FOUND}); a build that is not running is reported as {@code not_running} without any POST. Jenkins
 * answers the stop POST with a 302 to the build page, which is treated as success and not followed.
 */
@Component
public class BuildsStopHandler extends JenkinsOperationHandler {

    public BuildsStopHandler(JenkinsClientFactory clients) {
        super("builds.stop", clients);
    }

    @Override
    OperationResult run(OperationRequest request, OperationContext context, JenkinsSession s) {
        JobName job = request.job().orElseThrow();
        BuildRef ref = request.build().orElseThrow();
        if (ref.isAlias()) {
            throw GatewayException.invalidArgument("build", "builds.stop needs a build number, not an alias.");
        }
        JsonNode item = Jobs.fetchJob(s, job, Jobs.CONTAINER_PROBE_TREE);
        if (Jobs.isContainer(item)) {
            throw new GatewayException(ErrorCode.UNSUPPORTED_OBJECT, "The item is a folder or multibranch project, not a job "
                    + "with builds.", "job", "Stop a build of a job inside it instead.");
        }
        JsonNode b = Jobs.fetchBuild(s, job, ref, "building");
        int number = Jobs.number(b);
        String outcome;
        if (!Json.bool(b, "building")) {
            outcome = "not_running";
        } else {
            sendStop(s, job, number);
            outcome = "stop_requested";
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("job", job.fullName());
        r.put("build", number);
        r.put("outcome", outcome);
        return OperationResult.JsonResult.of(r);
    }

    /**
     * Sends the one stop POST of a running build (never retried, invariant 7). Jenkins answers with a 302 to the build
     * page, which is success and not followed; 404 is {@code NOT_FOUND}; any other non-2xx status is an error. Shared
     * by {@code builds.stop} and batch stops ({@link JenkinsPortImpl#stopBuild}).
     */
    static void sendStop(JenkinsSession s, JobName job, int number) {
        JenkinsSession.PostResult post = s.post(Jobs.buildPath(job, number) + "/stop", null);
        int st = post.status();
        if (st == 404) {
            throw JenkinsSession.notFound(Jobs.BUILD_NOT_FOUND);
        }
        if (!(st >= 200 && st < 300) && st != 302 && st != 303) {
            throw JenkinsSession.statusError(st);
        }
    }
}
