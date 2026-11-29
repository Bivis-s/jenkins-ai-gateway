package io.jgw.batch;

import io.jgw.core.Allowlist;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JenkinsCall;
import io.jgw.core.JobName;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationHandler;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import io.jgw.core.TestSummary;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Common frame of the agent's batch operations ({@code batches.*}, {@code templates.list}; decision C20). The web
 * layer has already checked the vault, the token, that the operation is enabled, the parameters and the limits; the
 * handler checks the jobs itself with the request's allowlist (as {@code jobs.list} does). This frame:
 * <ul>
 *   <li>refuses every call while {@code batches.db} is not usable ({@code UPSTREAM_ERROR});</li>
 *   <li>scans the serialized JSON result for gateway secrets (batch names, reasons and stage names may hold text
 *       from Jenkins or from other users);</li>
 *   <li>turns unexpected failures into a safe {@code UPSTREAM_ERROR}.</li>
 * </ul>
 * A batch the agent may not see (a job without read, or stored data that fails the integrity check) is answered
 * exactly like a batch that does not exist ({@link #unknownBatch()}).
 */
abstract class BatchOperationHandler implements OperationHandler {

    static final String STORE_MESSAGE = "Batch storage is unavailable.";
    static final String STORE_HINT = "Ask the administrator to check the gateway (batches.db).";
    static final String UNKNOWN_BATCH_HINT = "Check the batch number with batches.list.";

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    protected final BatchStore store;
    private final String operationId;
    /** The time used for the estimated send times of waiting runs ({@link DelaySchedule#estimate}). */
    final Clock clock;

    BatchOperationHandler(String operationId, BatchStore store) {
        this(operationId, store, Clock.systemUTC());
    }

    BatchOperationHandler(String operationId, BatchStore store, Clock clock) {
        this.operationId = Objects.requireNonNull(operationId);
        this.store = Objects.requireNonNull(store);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public final String operationId() {
        return operationId;
    }

    @Override
    public final OperationResult execute(OperationRequest request, OperationContext context) {
        if (!operationId.equals(request.operation().id())) {
            throw new IllegalArgumentException("handler " + operationId + " called for " + request.operation().id());
        }
        context.checkActive();
        if (store.status() != BatchStoreStatus.OK) {
            throw storeUnavailable();
        }
        try {
            OperationResult result = run(request, context);
            if (result instanceof OperationResult.JsonResult json
                    && context.leakDetector().containsSecret(MAPPER.writeValueAsString(json.result()))) {
                throw GatewayException.secretInResponse();
            }
            return result;
        } catch (GatewayException e) {
            throw e;
        } catch (BatchStoreUnavailableException e) {
            throw storeUnavailable();
        } catch (RuntimeException e) {
            throw GatewayException.unexpectedUpstream(e);
        }
    }

    /** Runs the operation. */
    abstract OperationResult run(OperationRequest request, OperationContext context);

    // ============================================================================================ shared helpers

    static GatewayException storeUnavailable() {
        return new GatewayException(ErrorCode.UPSTREAM_ERROR, STORE_MESSAGE, null, STORE_HINT);
    }

    /** The refusal for a batch that does not exist or that the agent may not see; byte-identical in every case. */
    static GatewayException unknownBatch() {
        return new GatewayException(ErrorCode.NOT_FOUND, RerunService.UNKNOWN_BATCH, "batch", UNKNOWN_BATCH_HINT);
    }

    /** The agent of this call. */
    static Actor.Agent agent(OperationContext c) {
        return new Actor.Agent(c.principal(), c.requestId(), c.allowlist(), c.hourly(), c.notes(), c.mutations());
    }

    /** A Jenkins call with the request's endpoint, limits, secret detector, deadline and cancellation. */
    static JenkinsCall call(OperationContext c) {
        return new JenkinsCall(c.endpoint(), c.limits(), c.leakDetector(), c.deadline(), c.cancellation(),
                c.mutations());
    }

    /**
     * The batch if the agent may see it, read once ({@link BatchStore#authenticatedBatch}): its stored data passes the
     * integrity check (so no run is left out) and the allowlist of this request grants read on every job of it.
     * Otherwise {@link #unknownBatch()}. The caller uses only the runs of the returned read, to the end of the call:
     * the job names checked here are the ones it shows and the ones it asks Jenkins about.
     */
    BatchStore.AuthenticatedBatch requireVisible(long number, Allowlist allowlist) {
        return visible(number, allowlist).orElseThrow(BatchOperationHandler::unknownBatch);
    }

    /**
     * {@link #requireVisible} as an optional. The allowlist is checked first on the job names of the rows, inside the
     * same read and before anything is decrypted, so that a batch the agent may not see costs about as little as one
     * that does not exist; the same names are then authenticated, and checked again from the result.
     */
    Optional<BatchStore.AuthenticatedBatch> visible(long number, Allowlist allowlist) {
        if (number < 1) {
            return Optional.empty();
        }
        return store.authenticatedBatch(number, jobs -> mayRead(allowlist, jobs))
                .filter(a -> a.intact() && mayRead(allowlist, a.jobs()));
    }

    private static boolean mayRead(Allowlist allowlist, List<JobName> jobs) {
        return !jobs.isEmpty() && AgentAccess.batchVisibility(allowlist, jobs) instanceof AgentAccess.Visible;
    }

    /** {@code ui} or {@code agent}; the token name of another agent is not shown. */
    static String source(BatchRecord b) {
        return b.fromAgent() ? "agent" : BatchStore.UI_SOURCE;
    }

    /** Name of the optional parameter of {@code batches.create} and {@code batches.rerun} for the delay between runs. */
    static final String DELAY_PARAM = "delaySeconds";

    /**
     * The delay between runs the agent asked for ({@value #DELAY_PARAM}), or {@code null} when the parameter is absent
     * (also while the operation's schema does not define it).
     *
     * @throws GatewayException INVALID_ARGUMENT (field {@value #DELAY_PARAM}) out of range
     */
    static Integer delaySeconds(io.jgw.core.ValidatedParams p) {
        Optional<Long> v = p.integer(DELAY_PARAM);
        if (v.isEmpty()) {
            return null;
        }
        long d = v.get();
        if (d < NewBatch.MIN_DELAY_SECONDS || d > NewBatch.MAX_DELAY_SECONDS) {
            throw GatewayException.invalidArgument(DELAY_PARAM, "The delay between runs is "
                    + NewBatch.MIN_DELAY_SECONDS + " to " + NewBatch.MAX_DELAY_SECONDS + " seconds.");
        }
        return (int) d;
    }

    /** The parameter constraints of a rule, or {@code null} when it has none. */
    static Map<String, List<String>> constraintsOf(io.jgw.core.AllowRule rule) {
        return rule.parameterConstraints() == null || rule.parameterConstraints().isEmpty() ? null
                : rule.parameterConstraints();
    }

    static String time(Instant t) {
        return t == null ? null : t.toString();
    }

    /**
     * {@code {"batch","name","status","runs":[{"position","job","status","queueId","build","waitingToBeSent",
     * "estimatedSendAt"}],"delaySeconds","schedule"}} of a launch, from one read of the new batch checked like every
     * other batch the agent reads ({@link #requireVisible}).
     */
    Map<String, Object> launchResult(long number, Allowlist allowlist) {
        BatchStore.AuthenticatedBatch a = requireVisible(number, allowlist);
        BatchRecord b = a.batch();
        Waiting waiting = waiting(b, a.runs());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("batch", b.number());
        out.put("name", b.name());
        out.put("status", b.status().name());
        List<Map<String, Object>> runs = new ArrayList<>();
        for (RunRecord r : a.runs()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("position", r.position());
            m.put("job", r.job().fullName());
            m.put("status", r.status().name());
            m.put("queueId", r.queueId());
            m.put("build", r.build());
            waiting.put(m, r);
            runs.add(m);
        }
        out.put("runs", runs);
        waiting.put(out);
        return out;
    }

    /**
     * {@code true} for a run of a launched, unfinished and not stopped batch that the gateway has not sent yet (PENDING,
     * trigger not marked as sent). The runs of a draft wait for the administrator, not to be sent: {@code false}.
     */
    static boolean waitingToBeSent(BatchRecord b, RunRecord r) {
        return !b.isDraft() && b.finished() == null && b.stopRequested() == null && r.status() == RunStatus.PENDING
                && !r.sent();
    }

    /** The waiting runs of a batch and, with a delay between runs, their estimated send times. */
    Waiting waiting(BatchRecord b, List<RunRecord> runs) {
        return new Waiting(b, DelaySchedule.estimate(b, runs, clock.instant()).orElse(null));
    }

    /**
     * The fields about waiting runs, built from the stored batch and runs only (no text from Jenkins, no parameter
     * values): per run {@code waitingToBeSent} and {@code estimatedSendAt}, per batch {@code delaySeconds} and
     * {@code schedule}.
     */
    static final class Waiting {
        private final BatchRecord batch;
        private final DelaySchedule.Estimate estimate;

        Waiting(BatchRecord batch, DelaySchedule.Estimate estimate) {
            this.batch = batch;
            this.estimate = estimate;
        }

        /** Adds {@code waitingToBeSent} and {@code estimatedSendAt} (ISO-8601, or {@code null}) to a run. */
        void put(Map<String, Object> run, RunRecord r) {
            boolean waiting = waitingToBeSent(batch, r);
            run.put("waitingToBeSent", waiting);
            run.put("estimatedSendAt", waiting && estimate != null ? time(estimate.sendTimes().get(r.position()))
                    : null);
        }

        /** Adds {@code delaySeconds} and {@code schedule} (the {@link DelaySchedule.State}, or {@code null}). */
        void put(Map<String, Object> out) {
            out.put("delaySeconds", batch.delaySeconds());
            out.put("schedule", estimate == null ? null : estimate.state().name());
        }
    }

    static Map<String, Object> tests(TestSummary t) {
        if (t == null) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", t.total());
        m.put("failed", t.failed());
        m.put("skipped", t.skipped());
        return m;
    }
}
