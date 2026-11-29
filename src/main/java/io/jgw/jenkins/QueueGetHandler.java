package io.jgw.jenkins;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JenkinsUrls;
import io.jgw.core.JobName;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import io.jgw.core.Permission;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * {@code queue.get}: the job of a queue item is derived from {@code task.url} (only its path is used; the
 * host part follows the request {@code Host} and is ignored) via {@link JenkinsUrls#resolvePath}; an item whose job
 * cannot be determined or is not readable is reported exactly like an unknown item ({@code NOT_FOUND}).
 */
@Component
public class QueueGetHandler extends JenkinsOperationHandler {

    static final String TREE = "id,why,cancelled,task[url],executable[number]";
    private static final String NOT_FOUND = "Jenkins does not know this queue item (or it belongs to a job you may not read).";

    public QueueGetHandler(JenkinsClientFactory clients) {
        super("queue.get", clients);
    }

    @Override
    OperationResult run(OperationRequest request, OperationContext context, JenkinsSession s) {
        long id = request.params().integer("id").orElseThrow();
        JsonNode n = s.getJson("/queue/item/" + id + "/api/json" + Json.tree(TREE), NOT_FOUND);
        JobName job = jobOf(s, n).orElseThrow(QueueGetHandler::hidden);
        if (!context.allowlist().allows(job, Permission.READ)) {
            throw hidden();
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", id);
        r.put("job", job.fullName());
        State st = state(n);
        r.put("state", st.state());
        r.put("why", st.state().equals("waiting") ? Json.cut(Json.text(n, "why"), 1000) : null);
        r.put("build", st.build());
        return OperationResult.JsonResult.of(r);
    }

    record State(String state, Long build) {
    }

    static State state(JsonNode item) {
        if (Json.bool(item, "cancelled")) {
            return new State("cancelled", null);
        }
        Long number = Json.integer(Json.object(item, "executable"), "number");
        if (number != null && number > 0) {
            return new State("started", number);
        }
        return new State("waiting", null);
    }

    private static GatewayException hidden() {
        return new GatewayException(ErrorCode.NOT_FOUND, NOT_FOUND, "id",
                "Use the queueId returned by builds.trigger; items are forgotten a few minutes after they leave the queue (then use builds.list).");
    }

    /** Job full name from {@code task.url}, relative to the configured base path. */
    static Optional<JobName> jobOf(JenkinsSession s, JsonNode item) {
        String url = Json.text(Json.object(item, "task"), "url");
        if (url == null) {
            return Optional.empty();
        }
        try {
            URI u = new URI(url);
            String path = u.getRawPath();
            if (path == null) {
                return Optional.empty();
            }
            String base = s.endpoint().basePath();
            if (!base.isEmpty()) {
                if (!path.startsWith(base + "/")) {
                    return Optional.empty();
                }
                path = path.substring(base.length());
            }
            return Optional.of(JenkinsUrls.resolvePath(path, "id").job());
        } catch (Exception e) {
            return Optional.empty();
        }
    }
}
