package io.jgw.jenkins;

import io.jgw.core.AllowRule;
import io.jgw.core.JobName;
import io.jgw.core.Limits;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import io.jgw.core.ParamDefinition;
import io.jgw.core.ParamKind;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/** {@code jobs.get}: job description, parameter definitions (no password/credentials defaults), build numbers, rights. */
@Component
public class JobsGetHandler extends JenkinsOperationHandler {

    static final int MAX_DESCRIPTION = 2000;
    static final int MAX_PARAM_DESCRIPTION = 500;
    /** At most this many choices are listed per choice parameter. */
    static final int MAX_CHOICES = 500;

    public JobsGetHandler(JenkinsClientFactory clients) {
        super("jobs.get", clients);
    }

    @Override
    OperationResult run(OperationRequest request, OperationContext context, JenkinsSession s) {
        JobName job = request.job().orElseThrow();
        JsonNode n = Jobs.fetchJob(s, job, "name,description,buildable,inQueue," + ParameterDefinitions.TREE
                + ",lastBuild[number],lastCompletedBuild[number],lastSuccessfulBuild[number],lastFailedBuild[number]");
        boolean truncated = false;
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("fullName", job.fullName());
        r.put("name", job.name());
        r.put("type", Jobs.itemType(Json.text(n, "_class")));
        String description = Json.text(n, "description");
        if (description != null && description.length() > MAX_DESCRIPTION) {
            description = Json.cut(description, MAX_DESCRIPTION);
            truncated = true;
        }
        r.put("description", description);
        r.put("buildable", Json.bool(n, "buildable"));
        r.put("inQueue", Json.bool(n, "inQueue"));
        List<Map<String, Object>> params = new ArrayList<>();
        boolean[] capped = new boolean[1];
        for (ParamDefinition d : ParameterDefinitions.parse(n).values()) {
            Map<String, Object> p = new LinkedHashMap<>();
            // names and choices are kept whole up to the trigger value limit (an agent must be able to send them
            // back exactly); anything longer cannot be triggered anyway and is capped
            p.put("name", Json.cap(d.name(), Limits.TRIGGER_PARAMETER_MAX_LENGTH, capped));
            p.put("type", d.type().label());
            if (d.type() != ParamKind.PASSWORD && d.type() != ParamKind.CREDENTIALS) {
                p.put("default", Json.cap(d.defaultValue(), Limits.TRIGGER_PARAMETER_MAX_LENGTH, capped));
            }
            if (d.type() == ParamKind.CHOICE) {
                List<String> choices = new ArrayList<>();
                for (String c : d.choices()) {
                    if (choices.size() >= MAX_CHOICES) {
                        capped[0] = true;
                        break;
                    }
                    choices.add(Json.cap(c, Limits.TRIGGER_PARAMETER_MAX_LENGTH, capped));
                }
                p.put("choices", choices);
            }
            String pd = d.description();
            if (pd != null && pd.length() > MAX_PARAM_DESCRIPTION) {
                pd = Json.cut(pd, MAX_PARAM_DESCRIPTION);
                truncated = true;
            }
            p.put("description", pd);
            p.put("triggerSupported", d.type().supported());
            params.add(p);
        }
        r.put("parameters", params);
        Map<String, Object> builds = new LinkedHashMap<>();
        for (String k : List.of("lastBuild", "lastCompletedBuild", "lastSuccessfulBuild", "lastFailedBuild")) {
            builds.put(k, Json.integer(Json.object(n, k), "number"));
        }
        r.put("builds", builds);
        AllowRule rule = context.matchedRule();
        Map<String, Object> perms = new LinkedHashMap<>();
        perms.put("read", true);
        perms.put("trigger", rule != null && rule.trigger());
        perms.put("stop", rule != null && rule.stop());
        r.put("permissions", perms);
        r.put("parameterConstraints", rule == null ? Map.of() : rule.parameterConstraints());
        return new OperationResult.JsonResult(r, truncated || capped[0], null);
    }
}
