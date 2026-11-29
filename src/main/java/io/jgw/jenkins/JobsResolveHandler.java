package io.jgw.jenkins;

import io.jgw.core.GatewayException;
import io.jgw.core.JenkinsUrls;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import io.jgw.core.Permission;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * {@code jobs.resolve}: pure parsing with {@link JenkinsUrls#resolve}; no request to Jenkins is made. The
 * resolved job must be readable under the allowlist, else {@code FORBIDDEN} (same as an unknown job).
 */
@Component
public class JobsResolveHandler extends JenkinsOperationHandler {

    public JobsResolveHandler(JenkinsClientFactory clients) {
        super("jobs.resolve", clients);
    }

    @Override
    OperationResult run(OperationRequest request, OperationContext context, JenkinsSession s) {
        String url = request.params().string("url").orElseThrow();
        JenkinsUrls.Resolved resolved = JenkinsUrls.resolve(context.endpoint(), url, "url");
        if (!context.allowlist().allows(resolved.job(), Permission.READ)) {
            throw GatewayException.jobForbidden("url", Permission.READ);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("job", resolved.job().fullName());
        r.put("build", resolved.build().map(b -> b.pathSegment()).orElse(null));
        return OperationResult.JsonResult.of(r);
    }
}
