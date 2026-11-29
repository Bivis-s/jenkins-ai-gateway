package io.jgw.jenkins;

import io.jgw.core.BuildRef;
import io.jgw.core.JobName;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import io.jgw.core.Pagination;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/** {@code artifacts.list}: {@code relativePath} and {@code fileName} of the build's archived artifacts, paginated. */
@Component
public class ArtifactsListHandler extends JenkinsOperationHandler {

    public ArtifactsListHandler(JenkinsClientFactory clients) {
        super("artifacts.list", clients);
    }

    static final int MAX_RELATIVE_PATH = 1024;
    static final int MAX_FILE_NAME = 255;

    /** One artifact as reported by Jenkins. */
    record Artifact(String relativePath, String fileName) {
    }

    /** Artifacts of a build JSON fetched with {@code artifacts[relativePath,fileName]}. */
    static List<Artifact> artifacts(JsonNode build) {
        List<Artifact> out = new ArrayList<>();
        for (JsonNode a : Json.array(build, "artifacts")) {
            String rel = Json.text(a, "relativePath");
            if (rel == null || rel.isEmpty() || rel.length() > MAX_RELATIVE_PATH) {
                // not addressable by artifacts.download (path is limited to 1024 characters): never listed
                continue;
            }
            String file = Json.text(a, "fileName");
            if (file == null) {
                file = rel.substring(rel.lastIndexOf('/') + 1);
            }
            out.add(new Artifact(rel, Json.cap(file, MAX_FILE_NAME, new boolean[1])));
        }
        return out;
    }

    @Override
    OperationResult run(OperationRequest request, OperationContext context, JenkinsSession s) {
        JobName job = request.job().orElseThrow();
        BuildRef ref = request.build().orElse(BuildRef.ofAlias(BuildRef.Alias.lastBuild));
        Jobs.ResolvedBuild rb = Jobs.resolve(s, job, ref, "artifacts[relativePath,fileName]");
        List<Artifact> all = artifacts(rb.build());
        int limit = context.limits().clampPageSize(request.params().integer("limit").orElse((long) context.limits().pageSize()));
        int offset = (int) Math.min(Integer.MAX_VALUE, request.params().integer("offset").orElse(0L));
        int total = all.size();
        List<Map<String, Object>> page = new ArrayList<>();
        for (int i = offset; i < total && i < offset + limit; i++) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("relativePath", all.get(i).relativePath());
            m.put("fileName", all.get(i).fileName());
            page.add(m);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("job", job.fullName());
        r.put("build", rb.number());
        r.put("artifacts", page);
        return new OperationResult.JsonResult(r, false, Pagination.of(offset, limit, total));
    }
}
