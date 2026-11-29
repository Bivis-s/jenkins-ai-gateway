package io.jgw.batch;

import io.jgw.core.JobName;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import io.jgw.core.Pagination;
import io.jgw.core.ValidatedParams;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** {@code templates.list}: the templates whose every job the agent may read. Templates are managed only in the UI. */
@Component
public class TemplatesListHandler extends BatchOperationHandler {

    static final String ID = "templates.list";

    private final TemplateService templates;

    public TemplatesListHandler(BatchStore store, TemplateService templates) {
        super(ID, store);
        this.templates = templates;
    }

    @Override
    OperationResult run(OperationRequest request, OperationContext context) {
        ValidatedParams p = request.params();
        int limit = (int) Math.min(p.integer("limit").orElse((long) context.limits().pageSize()),
                context.limits().pageSize());
        int offset = p.integer("offset").orElse(0L).intValue();
        List<TemplateRecord> visible = templates.visibleTo(context.allowlist());
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = offset; i < visible.size() && i < offset + limit; i++) {
            TemplateRecord t = visible.get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.id());
            m.put("name", t.name());
            m.put("description", t.description());
            m.put("jobs", t.jobs().stream().map(JobName::fullName).toList());
            m.put("createdAt", time(t.created()));
            items.add(m);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("templates", items);
        return new OperationResult.JsonResult(result, false, Pagination.of(offset, limit, visible.size()));
    }
}
