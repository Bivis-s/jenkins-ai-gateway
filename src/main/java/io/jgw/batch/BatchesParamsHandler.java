package io.jgw.batch;

import io.jgw.core.Allowlist;
import io.jgw.core.JenkinsCall;
import io.jgw.core.JenkinsPort;
import io.jgw.core.JobDefinition;
import io.jgw.core.JobName;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import io.jgw.core.ParamDefinition;
import io.jgw.core.Permission;
import io.jgw.core.TriggerParameters;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * {@code batches.params}: the parameter definitions of several jobs, merged as on the launch form of the admin UI
 * ({@link ParameterMerge}). Every job needs read; the first job without it fails the call before any Jenkins request,
 * with the same answer as a job that does not exist.
 */
@Component
public class BatchesParamsHandler extends BatchOperationHandler {

    static final String ID = "batches.params";

    private final JenkinsPort port;

    public BatchesParamsHandler(BatchStore store, JenkinsPort port) {
        super(ID, store);
        this.port = port;
    }

    @Override
    OperationResult run(OperationRequest request, OperationContext context) {
        List<JobName> jobs = request.params().list("job");
        Allowlist allowlist = context.allowlist();
        for (JobName j : jobs) {
            allowlist.require(j, Permission.READ, "job");
        }
        JenkinsCall call = call(context);
        Map<JobName, Optional<JobDefinition>> defs = new LinkedHashMap<>();
        for (JobName j : new LinkedHashSet<>(jobs)) {
            context.checkActive();
            defs.put(j, port.definition(call, j));
        }
        List<String> notFound = new ArrayList<>();
        List<String> disabled = new ArrayList<>();
        List<Map<String, Object>> unsupported = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Set<JobName> excluded = new HashSet<>();
        for (Map.Entry<JobName, Optional<JobDefinition>> e : defs.entrySet()) {
            String name = e.getKey().fullName();
            if (e.getValue().isEmpty()) {
                notFound.add(name);
                excluded.add(e.getKey());
                continue;
            }
            JobDefinition d = e.getValue().get();
            List<String> blockers = TriggerParameters.batchBlockers(d.params());
            if (d.kind().isContainer() || !blockers.isEmpty()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("job", name);
                m.put("parameters", blockers);
                unsupported.add(m);
                excluded.add(e.getKey());
                if (d.kind().isContainer()) {
                    warnings.add(name + " is a folder or multibranch project and cannot be part of a batch.");
                }
            } else if (!d.buildable()) {
                disabled.add(name);
                excluded.add(e.getKey());
            }
        }
        List<ParameterMerge.RunInput> inputs = new ArrayList<>();
        Map<JobName, Integer> times = new LinkedHashMap<>();
        for (int i = 0; i < jobs.size(); i++) {
            JobName j = jobs.get(i);
            times.merge(j, 1, Integer::sum);
            if (!excluded.contains(j)) {
                inputs.add(new ParameterMerge.RunInput(i + 1, j, defs.get(j).orElseThrow().params()));
            }
        }
        times.forEach((j, n) -> {
            if (n > 1 && !excluded.contains(j)) {
                warnings.add(j.fullName() + " is given " + n + " times; Jenkins may merge runs with identical "
                        + "values into one build.");
            }
        });
        ParameterMerge.MergedForm form = ParameterMerge.merge(inputs);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("shared", form.shared().stream().map(BatchesParamsHandler::field).toList());
        List<Map<String, Object>> sections = new ArrayList<>();
        for (ParameterMerge.JobSection s : form.sections()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("job", s.job().fullName());
            m.put("parameters", s.fields().stream().map(BatchesParamsHandler::field).toList());
            m.put("conflicts", s.fields().stream().filter(ParameterMerge.Field::differs).map(f -> f.def().name())
                    .toList());
            sections.add(m);
        }
        out.put("jobs", sections);
        out.put("unsupported", unsupported);
        out.put("disabled", disabled);
        out.put("notFound", notFound);
        out.put("warnings", warnings);
        return OperationResult.JsonResult.of(out);
    }

    private static Map<String, Object> field(ParameterMerge.Field f) {
        ParamDefinition d = f.def();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", d.name());
        m.put("type", d.type().label());
        m.put("default", d.defaultValue());
        m.put("choices", d.choices().isEmpty() ? null : d.choices());
        m.put("description", d.description());
        Map<String, Integer> byJob = new LinkedHashMap<>();
        f.runs().forEach(r -> byJob.merge(r.job().fullName(), 1, Integer::sum));
        List<String> usedBy = new ArrayList<>();
        byJob.forEach((job, n) -> usedBy.add(n > 1 ? job + " ×" + n : job));
        m.put("usedBy", usedBy);
        return m;
    }
}
