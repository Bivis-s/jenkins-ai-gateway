package io.jgw.jenkins;

import io.jgw.core.Allowlist;
import io.jgw.core.GatewayException;
import io.jgw.core.JobName;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import io.jgw.core.Pagination;
import io.jgw.core.Permission;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * {@code jobs.list}: one folder level, filtered by the allowlist in this handler (the web layer does not check
 * the {@code folder} parameter). A folder that is {@link Allowlist.Visibility#HIDDEN} is rejected with
 * {@code FORBIDDEN} before any Jenkins request; children are READABLE (details), NAVIGATION (name/type only) or
 * omitted. Pagination applies to the visible children.
 */
@Component
public class JobsListHandler extends JenkinsOperationHandler {

    private static final String CHILD_TREE = "jobs[name,lastBuild[number,result,building]]";

    public JobsListHandler(JenkinsClientFactory clients) {
        super("jobs.list", clients);
    }

    @Override
    OperationResult run(OperationRequest request, OperationContext context, JenkinsSession s) {
        Optional<JobName> folder = request.params().job("folder");
        Allowlist allowlist = context.allowlist();
        if (!allowlist.canList(folder)) {
            throw GatewayException.jobForbidden("folder", Permission.READ);
        }
        JsonNode node;
        if (folder.isPresent()) {
            node = Jobs.fetchJob(s, folder.get(), CHILD_TREE);
            if (!Jobs.isContainer(Json.text(node, "_class")) && node.get("jobs") == null) {
                throw GatewayException.invalidArgument("folder", "The item is not a folder.");
            }
        } else {
            node = s.getJson("/api/json" + Json.tree(CHILD_TREE), "Jenkins root not found.");
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (JsonNode child : Json.array(node, "jobs")) {
            String name = Json.text(child, "name");
            JobName full;
            try {
                full = folder.map(f -> f.child(name)).orElseGet(() -> JobName.topLevel(name));
            } catch (RuntimeException e) {
                continue; // a name the gateway cannot address is never shown
            }
            String clazz = Json.text(child, "_class");
            switch (allowlist.visibility(full)) {
                case HIDDEN -> {
                }
                case NAVIGATION -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("name", full.name());
                    m.put("fullName", full.fullName());
                    m.put("type", "folder");
                    m.put("navigationOnly", true);
                    items.add(m);
                }
                case READABLE -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("name", full.name());
                    m.put("fullName", full.fullName());
                    m.put("type", Jobs.itemType(clazz));
                    m.put("navigationOnly", false);
                    JsonNode lb = Json.object(child, "lastBuild");
                    if (lb != null && Json.integer(lb, "number") != null) {
                        Map<String, Object> b = new LinkedHashMap<>();
                        b.put("number", Json.integer(lb, "number"));
                        b.put("result", Jobs.result(lb));
                        b.put("building", Json.bool(lb, "building"));
                        m.put("lastBuild", b);
                    } else {
                        m.put("lastBuild", null);
                    }
                    m.put("canTrigger", allowlist.allows(full, Permission.TRIGGER));
                    m.put("canStop", allowlist.allows(full, Permission.STOP));
                    items.add(m);
                }
            }
        }
        int limit = context.limits().clampPageSize(request.params().integer("limit").orElse((long) context.limits().pageSize()));
        int offset = (int) Math.min(Integer.MAX_VALUE, request.params().integer("offset").orElse(0L));
        int total = items.size();
        List<Map<String, Object>> page = offset >= total ? List.of() : items.subList(offset, Math.min(total, offset + limit));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("folder", folder.map(JobName::fullName).orElse(null));
        result.put("items", new ArrayList<>(page));
        return new OperationResult.JsonResult(result, false, Pagination.of(offset, limit, total));
    }
}
