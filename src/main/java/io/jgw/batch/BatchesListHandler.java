package io.jgw.batch;

import io.jgw.core.OperationContext;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import io.jgw.core.Pagination;
import io.jgw.core.ValidatedParams;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * {@code batches.list}: the batches the agent may see, newest first. Visibility is decided per batch with the
 * request's allowlist (never from stored data), so the history is scanned newest first in chunks and filtered; the
 * scan stops after {@value #MAX_SCANNED} batches ({@code truncated: true}, no next page).
 */
@Component
public class BatchesListHandler extends BatchOperationHandler {

    static final String ID = "batches.list";
    static final int CHUNK = 200;
    static final int MAX_SCANNED = 20_000;

    public BatchesListHandler(BatchStore store) {
        super(ID, store);
    }

    @Override
    OperationResult run(OperationRequest request, OperationContext context) {
        ValidatedParams p = request.params();
        int limit = (int) Math.min(p.integer("limit").orElse((long) context.limits().pageSize()),
                context.limits().pageSize());
        int offset = p.integer("offset").orElse(0L).intValue();
        BatchStatus status = p.string("status").map(BatchStatus::valueOf).orElse(null);
        List<BatchStore.AuthenticatedBatch> page = new ArrayList<>();
        int matched = 0;
        int scanned = 0;
        boolean more = false;
        boolean truncated = false;
        long before = Long.MAX_VALUE;
        scan:
        while (true) {
            context.checkActive();
            List<BatchRecord> chunk = store.scanNewestFirst(before, CHUNK);
            if (chunk.isEmpty()) {
                break;
            }
            for (BatchRecord b : chunk) {
                before = b.number();
                if (++scanned > MAX_SCANNED) {
                    truncated = true;
                    break scan;
                }
                if (status != null && b.status() != status) {
                    continue;
                }
                // listed only from its own read: what is shown below comes from the read that was checked
                Optional<BatchStore.AuthenticatedBatch> a = visible(b.number(), context.allowlist());
                if (a.isEmpty() || (status != null && a.get().batch().status() != status)) {
                    continue;
                }
                if (matched >= offset + limit) {
                    more = true;
                    break scan;
                }
                if (matched >= offset) {
                    page.add(a.get());
                }
                matched++;
            }
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (BatchStore.AuthenticatedBatch a : page) {
            BatchRecord b = a.batch();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("batch", b.number());
            m.put("name", b.name());
            m.put("status", b.status().name());
            m.put("source", source(b));
            m.put("createdAt", time(b.created()));
            m.put("finishedAt", time(b.finished()));
            Map<String, Object> runs = new LinkedHashMap<>();
            Map<RunStatus, Integer> c = new EnumMap<>(RunStatus.class);
            a.runs().forEach(r -> c.merge(r.status(), 1, Integer::sum));
            runs.put("total", c.values().stream().mapToInt(Integer::intValue).sum());
            for (RunStatus s : RunStatus.values()) {
                if (c.getOrDefault(s, 0) > 0) {
                    runs.put(s.name(), c.get(s));
                }
            }
            m.put("runs", runs);
            m.put("delaySeconds", b.delaySeconds());
            m.put("waitingToBeSent", a.runs().stream().filter(r -> waitingToBeSent(b, r)).count());
            items.add(m);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("batches", items);
        Integer next = more && !truncated ? offset + limit : null;
        return new OperationResult.JsonResult(result, truncated, new Pagination(offset, limit, null, next));
    }
}
