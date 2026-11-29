package io.jgw.web.api;

import io.jgw.batch.DelayDefaults;
import io.jgw.core.AgentPrincipal;
import io.jgw.core.AllowRule;
import io.jgw.core.JournalEntry;
import io.jgw.core.Limits;
import io.jgw.core.OperationCatalog;
import io.jgw.core.OperationResult;
import io.jgw.core.Pagination;
import io.jgw.core.PolicySnapshot;
import io.jgw.core.ValidatedParams;
import io.jgw.history.JournalFilter;
import io.jgw.history.JournalPage;
import io.jgw.history.JournalQueryService;
import io.jgw.history.JournalRow;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The two catalog operations about the calling agent itself, answered by the gateway without contacting Jenkins
 * (decision C18): {@code me.get} (token, policy, limits) and {@code me.journal} (the token's own journal entries).
 * Like every operation they are disabled until the administrator enables them, and {@link ApiPipeline} runs them
 * through the same steps (enabled check, parameter schema, limits) before calling this class.
 *
 * <p>Everything is read from the one {@link PolicySnapshot} of the request. The journal is display data only: it is
 * never used for any decision here, it is filtered by the caller's own journal source and token creation time, so
 * one token never sees another token's or the administrator's entries, and trigger parameter values (stored
 * encrypted) are never read.
 */
public final class AgentSelfService {

    public static final String ME = "me.get";
    public static final String JOURNAL = "me.journal";
    /** Operations implemented here instead of by an {@code OperationHandler} bean. */
    public static final Set<String> OPERATIONS = OperationCatalog.LOCAL_OPERATION_IDS;

    private final Supplier<JournalQueryService> journal;
    private final OperationLimiter limiter;
    private final Supplier<DelayDefaults> delays;

    /** Without batch settings: {@code me.get} shows the built-in delay recommendation ({@link DelayDefaults#DEFAULT}). */
    public AgentSelfService(Supplier<JournalQueryService> journal, OperationLimiter limiter) {
        this(journal, limiter, () -> DelayDefaults.DEFAULT);
    }

    /**
     * @param delays the administrator's delay recommendation (Settings, Batches; stored in {@code batches.db}, not in
     *               the vault). Display data only: it grants nothing and is never used for a decision. A supplier that
     *               returns {@code null} or fails gives {@link DelayDefaults#DEFAULT}.
     */
    public AgentSelfService(Supplier<JournalQueryService> journal, OperationLimiter limiter,
                            Supplier<DelayDefaults> delays) {
        this.journal = journal;
        this.limiter = limiter;
        this.delays = delays;
    }

    /** {@code true} if {@code operationId} is answered by this class. */
    public static boolean handles(String operationId) {
        return OPERATIONS.contains(operationId);
    }

    /** Runs one of {@link #OPERATIONS}. */
    public OperationResult.JsonResult execute(String operationId, ValidatedParams params, PolicySnapshot snapshot,
                                              AgentPrincipal principal) {
        return switch (operationId) {
            case ME -> OperationResult.JsonResult.of(me(snapshot, principal));
            case JOURNAL -> journal(params, snapshot.limits(), principal);
            default -> throw new IllegalArgumentException("Not a self operation: " + operationId);
        };
    }

    Map<String, Object> me(PolicySnapshot snapshot, AgentPrincipal principal) {
        Map<String, Object> token = new LinkedHashMap<>();
        token.put("name", principal.name());
        token.put("createdAt", iso(principal.createdAt()));
        token.put("expiresAt", iso(principal.expiresAt()));

        List<Map<String, Object>> jobs = new ArrayList<>();
        for (AllowRule r : snapshot.allowlist().rules()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("pattern", r.pattern());
            m.put("read", r.read());
            m.put("trigger", r.trigger());
            m.put("stop", r.stop());
            m.put("parameterConstraints", r.parameterConstraints()); // never the administrator's note
            jobs.add(m);
        }

        Limits l = snapshot.limits();
        Map<String, Object> limits = new LinkedHashMap<>();
        limits.put("operationTimeoutSeconds", l.operationTimeoutSeconds());
        limits.put("triggersPerHour", l.triggersPerHour());
        limits.put("stopsPerHour", l.stopsPerHour());
        limits.put("maxConcurrentOperations", l.maxConcurrentOperations());
        limits.put("maxConcurrentDownloads", l.maxConcurrentDownloads());
        limits.put("logChunkBytes", l.logChunkBytes());
        limits.put("logScanBytes", l.logScanBytes());
        limits.put("artifactMaxBytes", l.artifactMaxBytes());
        limits.put("artifactDownloadTimeoutSeconds", l.artifactDownloadTimeoutSeconds());
        limits.put("pageSize", l.pageSize());
        limits.put("maxBatchRuns", l.maxBatchRuns());
        limits.put("draftsPerToken", l.draftsPerToken());
        limits.put("archiveMaxBytes", l.archiveMaxBytes());
        limits.put("archiveDownloadTimeoutSeconds", l.archiveDownloadTimeoutSeconds());
        limits.put("jsonBodyMaxBytes", Limits.JSON_BODY_MAX_BYTES);
        limits.put("jsonMaxDepth", Limits.JSON_MAX_DEPTH);

        OperationLimiter.HourlyUsage u = limiter.hourlyUsage();
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("triggersLastHour", u.triggers());
        usage.put("stopsLastHour", u.stops());

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("token", token);
        r.put("enabledOperations", OperationCatalog.ids().stream().filter(snapshot::isEnabled).toList());
        r.put("disabledOperations", OperationCatalog.ids().stream().filter(id -> !snapshot.isEnabled(id)).toList());
        r.put("jobs", jobs);
        r.put("limits", limits);
        r.put("usage", usage);

        DelayDefaults d = delayDefaults();
        Map<String, Object> batchDelay = new LinkedHashMap<>();
        batchDelay.put("recommendedFromRuns", d.thresholdRuns());
        batchDelay.put("recommendedSeconds", d.delaySeconds());
        r.put("batchDelay", batchDelay);
        return r;
    }

    /** The delay recommendation; {@link DelayDefaults#DEFAULT} when it cannot be read, so the call never fails. */
    private DelayDefaults delayDefaults() {
        try {
            DelayDefaults d = delays.get();
            return d == null ? DelayDefaults.DEFAULT : d;
        } catch (RuntimeException e) {
            return DelayDefaults.DEFAULT;
        }
    }

    OperationResult.JsonResult journal(ValidatedParams params, Limits limits, AgentPrincipal principal) {
        int limit = (int) Math.min(params.integer("limit").orElse((long) Limits.DEFAULT_PAGE_SIZE), limits.pageSize());
        int offset = (int) (long) params.integer("offset").orElse(0L);
        JournalQueryService q = journal.get();
        Map<String, Object> r = new LinkedHashMap<>();
        if (q == null) {
            r.put("available", false);
            r.put("entries", List.of());
            return new OperationResult.JsonResult(r, false, new Pagination(offset, limit, null, null));
        }
        JournalFilter filter = JournalFilter.all()
                .withSource(JournalEntry.agentSource(principal))
                .withOperation(params.string("operation").orElse(null))
                .withStatus(params.string("status").orElse(null))
                // a revoked token's name may be reused: its entries predate the new token and are not shown
                .withTimeRange(principal.createdAt(), null);
        JournalPage page = q.search(filter, limit, offset);
        List<Map<String, Object>> entries = new ArrayList<>();
        for (JournalRow row : page.rows()) {
            if (!JournalEntry.agentSource(principal).equals(row.source())) {
                continue; // defense in depth: never another source's row
            }
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("time", iso(row.time()));
            e.put("requestId", row.requestId());
            e.put("operation", row.operation());
            e.put("job", row.job());
            e.put("build", row.build());
            e.put("status", row.status());
            e.put("durationMs", row.durationMs());
            e.put("error", row.error());
            entries.add(e);
        }
        r.put("available", page.available());
        r.put("entries", entries);
        Integer next = page.available() && page.hasMore() ? page.offset() + page.limit() : null;
        return new OperationResult.JsonResult(r, false, new Pagination(page.offset(), page.limit(), null, next));
    }

    private static String iso(Instant t) {
        return t == null ? null : t.toString();
    }
}
