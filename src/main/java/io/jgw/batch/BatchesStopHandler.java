package io.jgw.batch;

import io.jgw.core.JobName;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import io.jgw.core.Permission;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * {@code batches.stop}: the stop of the admin UI ({@link StopService}) for a batch the agent may see, within the hourly
 * stop budget. Every job of the batch needs the 'stop' right as well; otherwise the call is refused (FORBIDDEN, field
 * {@code batch}) before anything changes.
 */
@Component
public class BatchesStopHandler extends BatchOperationHandler {

    static final String ID = "batches.stop";

    private final StopService stops;

    public BatchesStopHandler(BatchStore store, StopService stops) {
        super(ID, store);
        this.stops = stops;
    }

    @Override
    OperationResult run(OperationRequest request, OperationContext context) {
        long number = request.params().integer("batch").orElseThrow();
        // the stop right is checked on the jobs of the read that passed the visibility check; the stop itself sends
        // each request only for the job the run authenticates at that moment (BatchTracker)
        BatchStore.AuthenticatedBatch read = requireVisible(number, context.allowlist());
        for (JobName job : new LinkedHashSet<>(read.jobs())) {
            context.allowlist().require(job, Permission.STOP, "batch");
        }
        StopReport report = stops.stopForAgent(number, agent(context), context.limits());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("batch", number);
        out.put("cancelled", report.cancelled().size());
        out.put("stopRequested", report.stopRequested().size());
        out.put("alreadyFinished", report.alreadyFinished().size());
        out.put("stillTracked", report.stillTracked().size());
        return OperationResult.JsonResult.of(out);
    }
}
