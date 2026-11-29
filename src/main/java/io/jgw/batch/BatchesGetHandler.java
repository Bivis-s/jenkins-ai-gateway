package io.jgw.batch;

import io.jgw.core.OperationContext;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * {@code batches.get}: one batch the agent may see, with its runs, stages and test counts, never parameter values.
 * With {@code waitSeconds} it waits (within the request deadline) until the batch has finished. {@code rerunOf} names
 * the source batch only when the agent may see that batch too; otherwise it is {@code null}, as for a batch that is
 * no rerun.
 */
@Component
public class BatchesGetHandler extends BatchOperationHandler {

    static final String ID = "batches.get";
    private static final Duration POLL = Duration.ofSeconds(1);
    private static final Duration MARGIN = Duration.ofSeconds(1);

    @Autowired
    public BatchesGetHandler(BatchStore store) {
        super(ID, store);
    }

    /** With the clock of the estimated send times (tests). */
    BatchesGetHandler(BatchStore store, Clock clock) {
        super(ID, store, clock);
    }

    @Override
    OperationResult run(OperationRequest request, OperationContext context) {
        long number = request.params().integer("batch").orElseThrow();
        long waitSeconds = request.params().integer("waitSeconds").orElse(0L);
        // every answer is built from one read (requireVisible); each poll of the wait reads and checks the batch again
        BatchStore.AuthenticatedBatch a = requireVisible(number, context.allowlist());
        long start = System.nanoTime();
        long until = start + Duration.ofSeconds(waitSeconds).toNanos();
        while (a.batch().finished() == null && !a.batch().isDraft() && System.nanoTime() - until < 0) {
            Duration left = context.remaining().minus(MARGIN);
            if (left.compareTo(POLL) < 0) {
                break;
            }
            try {
                Thread.sleep(POLL.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            context.cancellation().throwIfCancelled();
            a = requireVisible(number, context.allowlist());
        }
        long waited = waitSeconds == 0 ? 0 : Duration.ofNanos(System.nanoTime() - start).toSeconds();
        return OperationResult.JsonResult.of(describe(a, waited, context.allowlist()));
    }

    private Map<String, Object> describe(BatchStore.AuthenticatedBatch a, long waited,
                                         io.jgw.core.Allowlist allowlist) {
        BatchRecord b = a.batch();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("batch", b.number());
        out.put("name", b.name());
        out.put("status", b.status().name());
        out.put("source", source(b));
        out.put("createdAt", time(b.created()));
        out.put("startedAt", time(b.started()));
        out.put("finishedAt", time(b.finished()));
        out.put("rerunOf", b.rerunOf() != null && visible(b.rerunOf(), allowlist).isPresent() ? b.rerunOf() : null);
        out.put("template", b.templateName());
        Waiting waiting = waiting(b, a.runs());
        waiting.put(out);
        List<Map<String, Object>> runs = new ArrayList<>();
        for (RunRecord r : a.runs()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("position", r.position());
            m.put("job", r.job().fullName());
            m.put("status", r.status().name());
            m.put("queueId", r.queueId());
            m.put("build", r.build());
            m.put("mergedWith", r.mergedWith());
            m.put("reason", r.reason());
            m.put("why", r.queueWhy());
            m.put("startedAt", time(r.started()));
            m.put("durationMs", r.started() == null || r.finished() == null ? null
                    : Math.max(0, r.finished().toEpochMilli() - r.started().toEpochMilli()));
            List<Map<String, Object>> stages = new ArrayList<>();
            for (StageCell s : r.stages()) {
                Map<String, Object> st = new LinkedHashMap<>();
                st.put("name", s.name());
                st.put("status", s.status());
                st.put("durationMs", s.durationMs());
                st.put("slow", s.slow());
                stages.add(st);
            }
            m.put("stages", stages);
            m.put("tests", tests(r.tests()));
            waiting.put(m, r);
            runs.add(m);
        }
        out.put("runs", runs);
        out.put("waitedSeconds", waited);
        return out;
    }
}
