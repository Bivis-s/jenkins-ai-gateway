package io.jgw.web.api;

import io.jgw.core.AllowRule;
import io.jgw.core.CancellationToken;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.JenkinsEndpointProvider;
import io.jgw.core.JournalEntry;
import io.jgw.core.JournalNotes;
import io.jgw.core.Limits;
import io.jgw.core.MutationTracker;
import io.jgw.core.OperationCatalog;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationDescriptor;
import io.jgw.core.OperationHandler;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import io.jgw.core.ParamType;
import io.jgw.core.ParamValidator;
import io.jgw.core.PolicyProvider;
import io.jgw.core.PolicySnapshot;
import io.jgw.core.SecretLeakDetector;
import io.jgw.core.SecretScanner;
import io.jgw.core.ValidatedParams;
import io.jgw.core.VaultState;
import io.jgw.core.VaultStateProvider;
import io.jgw.web.api.ApiRoutes.HelpDetailRoute;
import io.jgw.web.api.ApiRoutes.HelpIndexRoute;
import io.jgw.web.api.ApiRoutes.OperationRoute;
import io.jgw.web.api.ApiRoutes.Route;
import io.jgw.web.api.ApiRoutes.StatusRoute;
import io.jgw.web.api.ApiRoutes.UnknownRoute;
import io.jgw.web.help.AgentHelp;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/**
 * The agent API request pipeline after authentication (AGENTS.md §2, order of checks, steps 3-7), the invocation of the
 * {@link OperationHandler} and the rendering of the result. Steps 0-2 (Host, vault, token) ran
 * before, in {@code HostFilter} and {@link ApiAuthenticator}. The first failing step ends processing; nothing
 * reaches a handler (and therefore Jenkins) unless every step passed:
 *
 * <ol start="3">
 *   <li>operation enabled in the current {@link PolicySnapshot} ({@code FORBIDDEN});</li>
 *   <li>HTTP method of the operation ({@code 405}); parameters: GET - strict query string, no body; POST -
 *       {@code Content-Type: application/json} only, no query string, strict JSON ({@link StrictJsonReader}). The
 *       method decides this, not the risk class: a READ operation with a JSON body is checked like a mutating one
 *       (decision C26);
 *       then {@link ParamValidator} ({@code INVALID_ARGUMENT}, {@code LIMIT_EXCEEDED} for the body size);</li>
 *   <li>job (already normalized by {@code JobName}) against the allowlist with the descriptor's permission
 *       ({@code FORBIDDEN}); the matched rule goes into the {@link OperationContext};</li>
 *   <li>(trigger parameter checks against the job definition: inside the handler);</li>
 *   <li>rate and concurrency limits ({@code RATE_LIMITED}, {@link OperationLimiter}). Checked before the handler
 *       runs, so step 6 happens inside the handler after step 7 has reserved budget; a trigger/stop whose handler
 *       sent no POST ({@link MutationTracker}) gets its hourly entry back.</li>
 * </ol>
 * One snapshot is read per request, so administrator changes apply to the next request. Every call is
 * journaled once ({@link ApiJournal}). Handler results are rendered synchronously on the request thread
 * (streams are copied without buffering), so there is no async request timeout to align: the operation
 * deadline - for downloads the download time limit - is enforced by the {@link InFlightRegistry} watchdog
 * and by {@link GuardedOutputStream}.
 */
public final class ApiPipeline {

    private static final Logger log = LoggerFactory.getLogger(ApiPipeline.class);
    static final String TEXT_PLAIN = "text/plain; charset=utf-8";
    static final String OCTET_STREAM = "application/octet-stream";
    static final String ZIP = "application/zip";
    /** Room for ZIP headers and the manifest above {@link Limits#archiveMaxBytes()}. */
    static final long ARCHIVE_OVERHEAD_BYTES = 16L * 1024 * 1024;

    private final Supplier<VaultStateProvider> vaultState;
    private final Supplier<PolicyProvider> policy;
    private final Supplier<JenkinsEndpointProvider> endpoints;
    private final Supplier<SecretLeakDetector> leakDetector;
    private final OperationHandlers handlers;
    private final OperationLimiter limiter;
    private final InFlightRegistry inFlight;
    private final StrictJsonReader json;
    private final ApiResponseWriter writer;
    private final ApiJournal journal;
    private final String apiBaseUrl;
    private final SecretHitLimiter secretHits;
    private final AgentSelfService self;

    /** Pipeline whose help texts show the documented default base {@link OperationCatalog#BASE_URL}. */
    public ApiPipeline(Supplier<VaultStateProvider> vaultState, Supplier<PolicyProvider> policy,
                       Supplier<JenkinsEndpointProvider> endpoints, Supplier<SecretLeakDetector> leakDetector,
                       OperationHandlers handlers, OperationLimiter limiter, InFlightRegistry inFlight,
                       StrictJsonReader json, ApiResponseWriter writer, ApiJournal journal) {
        this(vaultState, policy, endpoints, leakDetector, handlers, limiter, inFlight, json, writer, journal,
                OperationCatalog.BASE_URL);
    }

    /**
     * @param apiBaseUrl agent API base shown in the help texts ({@code GatewayProperties#apiBaseUrl()}, validated at
     *                   startup); informational only
     */
    public ApiPipeline(Supplier<VaultStateProvider> vaultState, Supplier<PolicyProvider> policy,
                       Supplier<JenkinsEndpointProvider> endpoints, Supplier<SecretLeakDetector> leakDetector,
                       OperationHandlers handlers, OperationLimiter limiter, InFlightRegistry inFlight,
                       StrictJsonReader json, ApiResponseWriter writer, ApiJournal journal, String apiBaseUrl) {
        this(vaultState, policy, endpoints, leakDetector, handlers, limiter, inFlight, json, writer, journal, apiBaseUrl,
                new SecretHitLimiter());
    }

    /** {@code secretHits} is shared with the vault lock listeners (cleared on lock); {@code me.journal} sees no journal. */
    public ApiPipeline(Supplier<VaultStateProvider> vaultState, Supplier<PolicyProvider> policy,
                       Supplier<JenkinsEndpointProvider> endpoints, Supplier<SecretLeakDetector> leakDetector,
                       OperationHandlers handlers, OperationLimiter limiter, InFlightRegistry inFlight,
                       StrictJsonReader json, ApiResponseWriter writer, ApiJournal journal, String apiBaseUrl,
                       SecretHitLimiter secretHits) {
        this(vaultState, policy, endpoints, leakDetector, handlers, limiter, inFlight, json, writer, journal, apiBaseUrl,
                secretHits, new AgentSelfService(() -> null, limiter));
    }

    /** Full constructor; {@code self} answers {@code me.get} and {@code me.journal}. */
    public ApiPipeline(Supplier<VaultStateProvider> vaultState, Supplier<PolicyProvider> policy,
                       Supplier<JenkinsEndpointProvider> endpoints, Supplier<SecretLeakDetector> leakDetector,
                       OperationHandlers handlers, OperationLimiter limiter, InFlightRegistry inFlight,
                       StrictJsonReader json, ApiResponseWriter writer, ApiJournal journal, String apiBaseUrl,
                       SecretHitLimiter secretHits, AgentSelfService self) {
        this.self = Objects.requireNonNull(self, "self");
        this.secretHits = Objects.requireNonNull(secretHits, "secretHits");
        this.apiBaseUrl = Objects.requireNonNull(apiBaseUrl, "apiBaseUrl");
        this.vaultState = vaultState;
        this.policy = policy;
        this.endpoints = endpoints;
        this.leakDetector = leakDetector;
        this.handlers = handlers;
        this.limiter = limiter;
        this.inFlight = inFlight;
        this.json = json;
        this.writer = writer;
        this.journal = journal;
    }

    /** What the journal entry of this call will say; filled while the pipeline progresses. */
    private static final class Trace {
        final String operation;
        String job;
        String build;
        Map<String, String> triggerParameters;
        Long queueId;
        /** Always journaled individually: a mutating call that passed the allowlist, or a withheld secret. */
        boolean important;
        /** Facts added by the handler (batch number, event details); read when the call is journaled. */
        JournalNotes notes;

        Trace(String operation) {
            this.operation = operation;
        }

        ApiJournal.Outcome outcome(ErrorCode status, String error) {
            JournalEntry.Sensitive sensitive = triggerParameters == null ? null
                    : new JournalEntry.Sensitive(triggerParameters, queueId);
            Long batch = null;
            if (notes != null) {
                if (notes.details().isPresent()) {
                    sensitive = notes.details().get();
                }
                if (notes.batch().isPresent()) {
                    batch = notes.batch().getAsLong();
                    important = true; // a record of a batch is never summarised
                }
            }
            return new ApiJournal.Outcome(operation, job, build, status, error, sensitive, important, batch);
        }
    }

    /**
     * Counts what the secret scanner withheld inside a response that was otherwise delivered (files left out of an
     * archive, decision C16): each counts like a withheld response, also when the transfer was cut afterwards.
     */
    private void countNotedSecretHits(ApiCall call, Trace trace) {
        if (trace.notes == null || call.principal() == null) {
            return;
        }
        int hits = trace.notes.takeSecretHits();
        for (int i = 0; i < Math.min(hits, SecretHitLimiter.MAX_HITS); i++) {
            secretHits.record(call.principal().tokenId());
        }
        if (hits > 0) {
            trace.important = true;
        }
    }

    /** A streamed body failed after the response was committed: the connection must be aborted. */
    static final class StreamAbortedException extends RuntimeException {
        final ErrorCode code;
        /** The body was cut because the secret scanner found a gateway secret in it. */
        final boolean secretWithheld;

        StreamAbortedException(ErrorCode code) {
            this(code, false);
        }

        StreamAbortedException(ErrorCode code, boolean secretWithheld) {
            super("Streamed response aborted (" + code + ")", null, false, false);
            this.code = code;
            this.secretWithheld = secretWithheld;
        }
    }

    /** Handles one authenticated API request. */
    public void handle(HttpServletRequest request, HttpServletResponse response) throws IOException {
        ApiCall call = ApiCall.current(request);
        if (call == null || call.principal() == null) {
            // Defense in depth: the API security chain never lets an unauthenticated request get here.
            ApiCall anonymous = ApiCall.begin(request);
            GatewayException e = GatewayException.unauthorized();
            journal.anonymous(anonymous, ApiRoutes.JOURNAL_UNKNOWN, e.code(), e.getMessage());
            writer.writeError(response, anonymous.requestId(), e);
            return;
        }
        Route route = ApiRoutes.resolve(ApiAuthenticator.rawPath(request));
        Trace trace = new Trace(route.journalName());
        try (InFlightRegistry.Registration registration = inFlight.register(call.requestId())) {
            // Re-check after registering: a lock that happened after step 1 is not missed.
            requireUnlocked();
            switch (route) {
                case OperationRoute r -> runOperation(r.descriptor(), request, response, call, trace, registration);
                case HelpIndexRoute _ -> {
                    requirePlainGet(request, ApiRoutes.HELP);
                    PolicySnapshot snapshot = snapshot();
                    writer.writeMarkdown(response, call.requestId(), AgentHelp.index(snapshot.enabledOperations(), apiBaseUrl));
                }
                case HelpDetailRoute r -> {
                    requirePlainGet(request, ApiRoutes.HELP_DETAIL_PREFIX + "{id}");
                    OperationDescriptor d = r.descriptor().orElseThrow(() -> new GatewayException(ErrorCode.NOT_FOUND,
                            "Unknown operation id.", "id", "GET /api/v1/help lists the operation ids."));
                    PolicySnapshot snapshot = snapshot();
                    writer.writeMarkdown(response, call.requestId(), AgentHelp.operation(d, snapshot.isEnabled(d.id()), apiBaseUrl));
                }
                case StatusRoute _ -> {
                    requirePlainGet(request, ApiRoutes.STATUS);
                    writer.writeJson(response, call.requestId(), OperationResult.JsonResult.of(status(snapshot())));
                }
                case UnknownRoute _ -> throw new GatewayException(ErrorCode.NOT_FOUND, "Unknown API route.", null,
                        "GET /api/v1/help lists the available routes.");
            }
            countNotedSecretHits(call, trace);
            journal.agent(call, trace.outcome(null, null));
        } catch (StreamAbortedException e) {
            countNotedSecretHits(call, trace);
            if (e.secretWithheld) {
                secretHits.record(call.principal().tokenId());
                trace.important = true;
            }
            journal.agent(call, trace.outcome(e.code, e.secretWithheld
                    ? "The streamed response was aborted: " + GatewayException.SECRET_WITHHELD_JOURNAL_TEXT
                    : "The streamed response was aborted."));
            throw e;
        } catch (GatewayException e) {
            countNotedSecretHits(call, trace);
            if (e.secretWithheld()) {
                secretHits.record(call.principal().tokenId());
                trace.important = true;
            }
            journal.agent(call, trace.outcome(e.code(), e.journalMessage()));
            if (!writer.writeError(response, call.requestId(), e)) {
                throw new StreamAbortedException(e.code());
            }
        } catch (IOException e) {
            // Writing a (small, already serialized) response failed: the client went away.
            journal.agent(call, trace.outcome(ErrorCode.UPSTREAM_ERROR, "The response could not be delivered."));
            throw e;
        } catch (RuntimeException e) {
            log.warn("Unexpected failure in API request {} ({})", call.requestId(), e.getClass().getName());
            log.debug("Unexpected failure in API request {}", call.requestId(), e);
            GatewayException internal = ApiResponseWriter.internalError();
            journal.agent(call, trace.outcome(internal.code(), internal.getMessage()));
            if (!writer.writeError(response, call.requestId(), internal)) {
                throw new StreamAbortedException(internal.code());
            }
        }
    }

    // =====================================================================================================
    // Operations
    // =====================================================================================================

    private void runOperation(OperationDescriptor d, HttpServletRequest request, HttpServletResponse response,
                              ApiCall call, Trace trace, InFlightRegistry.Registration registration) throws IOException {
        PolicyRead policyRead = readPolicy();
        PolicySnapshot snapshot = policyRead.snapshot();

        // Journal only: the raw, unvalidated job of a GET, so a refusal before the parameters are validated (operation
        // disabled, bad parameters) still shows what was attempted. Cut to 128 characters, replaced by the normalized
        // name once validated; sanitized by the journal like any other text; never used for any decision.
        trace.job = ApiJournal.boundRaw(rawJobForJournal(d, request));

        // Step 3: operation enabled.
        snapshot.requireEnabled(d.id());

        // Step 4: method, content type, schema.
        if (!request.getMethod().equals(d.method().name())) {
            throw ApiRefusal.methodNotAllowed(d.method().name(), d.fullPath());
        }
        // where the parameters travel follows the method, never the risk class (decision C26): every JSON body gets the
        // same size, depth, duplicate-key and unknown-field checks, also that of a READ operation such as batches.draft
        ValidatedParams params = d.takesJsonBody() ? readBody(d, request) : readQuery(d, request);
        String jobKey = d.jobParam() == null ? "job" : d.jobParam();
        if (d.param(jobKey).filter(s -> s.type() == ParamType.JOB && s.repeatable() == 0).isPresent()) {
            params.job(jobKey).ifPresent(j -> trace.job = j.fullName()); // a repeated job keeps its first raw value
        }
        params.build("build").ifPresent(b -> trace.build = b.pathSegment());

        // Step 5: allowlist with the required permission.
        AllowRule rule = null;
        if (d.jobParam() != null) {
            rule = snapshot.allowlist().require(params.job(d.jobParam()).orElseThrow(), d.requiredPermission(), d.jobParam());
        }
        if (d.isMutating()) {
            // From here on a trigger/stop is an attempted mutation: always journaled individually, never summarised.
            trace.important = true;
        }
        if (d.id().equals(OperationLimiter.TRIGGER)) {
            // Only now (after the allowlist check) are the parameters worth keeping: a refused call stores none.
            trace.triggerParameters = params.object("parameters");
        }

        if (AgentSelfService.handles(d.id())) {
            runSelfOperation(d, params, snapshot, response, call, trace);
            return;
        }

        OperationHandler handler = handlers.find(d.id()).orElseThrow(() -> new GatewayException(ErrorCode.UPSTREAM_ERROR,
                "Operation '" + d.id() + "' is not available in this gateway build.", null,
                "Ask the administrator to update the gateway."));
        JenkinsEndpoint endpoint = policyRead.endpoint();
        SecretLeakDetector leaks = detectorFor(endpoint);
        Limits limits = snapshot.limits();

        // Step 7: rate and concurrency limits. Checked here, before the handler, so an over-budget call never reaches
        // Jenkins; the hourly trigger/stop entry is given back below if the handler sent no POST (its step-6 checks
        // and lookups failed, or there was nothing to stop). A token whose responses were withheld too often by the
        // secret scanner is paused first.
        secretHits.check(call.principal().tokenId());
        try (OperationLimiter.Permit permit = limiter.acquire(d, limits)) {
            Instant deadline = Instant.now().plus(d.timeBudget(params, limits));
            registration.armDeadline(deadline);
            CancellationToken cancellation = registration.token();
            MutationTracker mutations = new MutationTracker();
            JournalNotes notes = new JournalNotes();
            trace.notes = notes;
            OperationContext context = new OperationContext(endpoint, limits, snapshot.allowlist(), rule, leaks,
                    call.principal(), call.requestId(), deadline, cancellation, mutations, limiter, notes,
                    snapshot.enabledOperations());
            OperationResult result;
            try {
                result = handler.execute(new OperationRequest(d, params), context);
            } catch (GatewayException e) {
                throw afterDraftStored(d, notes, afterMutation(d, mutations, screen(e, leaks, params)));
            } finally {
                if (!mutations.sent()) {
                    permit.refundHourly();
                }
            }
            // A vault lock during the call wins over a late result. A result returned despite the deadline watchdog
            // is still delivered (e.g. builds.trigger reporting outcome "unknown" after the POST was sent).
            try {
                cancellation.throwIfCancelled();
            } catch (GatewayException e) {
                if (e.code() != ErrorCode.TIMEOUT) {
                    throw afterDraftStored(d, notes, afterMutation(d, mutations, e));
                }
            }
            render(d, result, response, call, trace, cancellation, limits);
        }
    }

    /**
     * {@code me.get} / {@code me.journal}: answered from the request's snapshot (and the journal) without Jenkins, so
     * they need no Jenkins endpoint. Same step 7 (limits) as every operation; the JSON is scanned for gateway secrets
     * with the vault's detector (allowlist values and journal texts are administrator- or Jenkins-supplied text).
     */
    private void runSelfOperation(OperationDescriptor d, ValidatedParams params, PolicySnapshot snapshot,
                                  HttpServletResponse response, ApiCall call, Trace trace) throws IOException {
        secretHits.check(call.principal().tokenId());
        try (OperationLimiter.Permit _ = limiter.acquire(d, snapshot.limits())) {
            OperationResult.JsonResult result = self.execute(d.id(), params, snapshot, call.principal());
            SecretLeakDetector leaks = require(leakDetector);
            JsonNode tree = writer.toTree(result.result());
            if (leaks.containsSecret(tree == null ? "" : tree.toString())) {
                throw GatewayException.secretInResponse();
            }
            render(d, result, response, call, trace, null, snapshot.limits());
        }
    }

    /** The policy snapshot and the Jenkins endpoint of one request, read as consistently as the ports allow. */
    private record PolicyRead(PolicySnapshot snapshot, JenkinsEndpoint endpointOrNull, GatewayException endpointFailure) {
        /** The endpoint, or the failure of reading it (not configured, vault gone), raised only when it is needed. */
        JenkinsEndpoint endpoint() {
            if (endpointFailure != null) {
                throw endpointFailure;
            }
            return endpointOrNull;
        }
    }

    /**
     * Reads the snapshot and the endpoint together: both come from the same vault state when the policy revision is
     * unchanged around the endpoint read (every master-password-protected change, including the Jenkins connection,
     * increments it). On a concurrent change the pair is read again (at most three attempts; the last pair is used).
     */
    private PolicyRead readPolicy() {
        for (int attempt = 1; ; attempt++) {
            PolicySnapshot s = snapshot();
            JenkinsEndpoint e = null;
            GatewayException failure = null;
            try {
                e = require(endpoints).current();
            } catch (GatewayException x) {
                failure = x;
            }
            if (attempt >= 3 || snapshot().revision() == s.revision()) {
                return new PolicyRead(s, e, failure);
            }
        }
    }

    /**
     * The vault's detector plus the literals of this request's endpoint (the API token and the Basic credential
     * {@code base64(user:token)}), so a Jenkins page echoing the Authorization header is caught as well.
     */
    private SecretLeakDetector detectorFor(JenkinsEndpoint endpoint) {
        SecretLeakDetector vaultDetector = require(leakDetector);
        try {
            return SecretLeakDetector.anyOf(vaultDetector, SecretScanner.forEndpoint(endpoint, List.of()));
        } catch (IllegalStateException destroyed) {
            throw GatewayException.vaultLocked(); // the vault locked meanwhile and wiped the endpoint
        }
    }

    /**
     * Scans the agent-visible texts of a handler's error ({@code message}, {@code field}, {@code hint}) for gateway
     * secrets before they are rendered: handlers may build them from Jenkins data. A hit becomes the generic
     * upstream error (journaled as a withheld secret). Values the agent sent itself (at least
     * {@value JenkinsEndpoint#MIN_API_TOKEN_LENGTH} characters, the minimum secret length) are removed before the
     * scan, so an echo of the agent's own input is not turned into a secret oracle.
     */
    static GatewayException screen(GatewayException e, SecretLeakDetector leaks, ValidatedParams params) {
        if (e.secretWithheld() || e.code() == ErrorCode.VAULT_LOCKED) {
            return e;
        }
        List<String> echoes = agentInputs(params);
        try {
            for (String text : new String[]{e.getMessage(), e.field(), e.hint()}) {
                if (text != null && leaks.containsSecret(withoutEchoes(text, echoes))) {
                    return GatewayException.secretInResponse();
                }
            }
        } catch (GatewayException scanFailure) {
            return scanFailure; // e.g. the vault locked meanwhile: nothing is rendered from e
        }
        return e;
    }

    private static List<String> agentInputs(ValidatedParams params) {
        List<String> out = new ArrayList<>();
        for (Object v : params.asMap().values()) {
            if (v instanceof String s) {
                out.add(s);
            } else if (v instanceof io.jgw.core.JobName j) {
                out.add(j.fullName());
            } else if (v instanceof Map<?, ?> m) {
                m.forEach((k, val) -> {
                    out.add(String.valueOf(k));
                    out.add(String.valueOf(val));
                });
            }
        }
        out.removeIf(s -> s.length() < JenkinsEndpoint.MIN_API_TOKEN_LENGTH);
        out.sort((a, b) -> Integer.compare(b.length(), a.length()));
        return out;
    }

    private static String withoutEchoes(String text, List<String> echoes) {
        String t = text;
        for (String s : echoes) {
            t = t.replace(s, "\u0000");
        }
        return t;
    }

    /**
     * A vault lock that ends a trigger/stop after its POST was (or may have been) sent keeps {@code VAULT_LOCKED},
     * but tells the agent the truth - the POST may have reached Jenkins - and journals "possibly sent".
     */
    static GatewayException afterMutation(OperationDescriptor d, MutationTracker mutations, GatewayException e) {
        if (e.code() != ErrorCode.VAULT_LOCKED || !mutations.sent() || !d.isMutating()) {
            return e;
        }
        if (d.id().startsWith("batches.")) {
            String hint = "The gateway was locked while this call was in progress, after requests to start or stop "
                    + "builds may already have been sent to Jenkins. After the administrator unlocks the gateway, check "
                    + "batches.list and batches.get before retrying.";
            return GatewayException.withJournalMessage(e, hint,
                    "Vault locked during the call; POSTs to Jenkins were possibly sent.");
        }
        boolean trigger = d.id().equals(OperationLimiter.TRIGGER);
        String hint = "The gateway was locked while this call was in progress, after the " + (trigger ? "trigger" : "stop request")
                + " may already have been sent to Jenkins. After the administrator unlocks the gateway, check "
                + (trigger ? "builds.list" : "builds.get") + " before retrying.";
        return GatewayException.withJournalMessage(e, hint, "Vault locked during the call; the "
                + (trigger ? "trigger" : "stop") + " POST to Jenkins was possibly sent.");
    }

    /** The operation that stores a draft for review (decision C26). */
    static final String DRAFT = "batches.draft";

    /**
     * A {@code batches.draft} call that fails after its draft was stored (the batch number is in the call's notes: the
     * re-read for the answer failed, or the vault locked before the answer) keeps its code and message, but tells the
     * agent that the draft exists, so a retry does not store it twice. A response withheld by the secret scanner is
     * left as it is: it must stay identical to every other withheld response (decision C16).
     */
    static GatewayException afterDraftStored(OperationDescriptor d, JournalNotes notes, GatewayException e) {
        if (!d.id().equals(DRAFT) || notes.batch().isEmpty() || e.secretWithheld()) {
            return e;
        }
        long n = notes.batch().getAsLong();
        String hint = (e.code() == ErrorCode.VAULT_LOCKED ? "Ask the administrator to unlock the gateway. " : "")
                + "The draft was already saved as batch #" + n + " before this call failed: check batches.list "
                + "(status DRAFT) before sending the draft again.";
        return GatewayException.withJournalMessage(e, hint, e.journalMessage() + " The draft #" + n + " was saved.");
    }

    /**
     * Best-effort raw job value for the journal of an early refusal: the first value of the job parameter in the
     * query of a GET operation, or {@code null} (POST bodies are not read before they are validated; a malformed
     * query yields {@code null}). Purely informational.
     */
    static String rawJobForJournal(OperationDescriptor d, HttpServletRequest request) {
        if (d.takesJsonBody() || request.getQueryString() == null) {
            return null;
        }
        try {
            List<String> values = QueryStrings.parse(request.getQueryString()).get(d.jobParam() == null ? "job" : d.jobParam());
            return values == null || values.isEmpty() || values.getFirst().isEmpty() ? null : values.getFirst();
        } catch (GatewayException e) {
            return null;
        }
    }

    private ValidatedParams readQuery(OperationDescriptor d, HttpServletRequest request) {
        if (hasBody(request)) {
            throw GatewayException.invalidArgument("body", d.id() + " is a GET operation and takes no request body; "
                    + "send parameters in the query string.");
        }
        return ParamValidator.validateQuery(d, QueryStrings.parse(request.getQueryString()));
    }

    private ValidatedParams readBody(OperationDescriptor d, HttpServletRequest request) throws IOException {
        Map<String, List<String>> query = QueryStrings.parse(request.getQueryString());
        if (!query.isEmpty()) {
            throw GatewayException.invalidArgument(query.keySet().iterator().next(),
                    "Query parameters are not accepted for " + d.id() + "; send all fields in the JSON body.");
        }
        requireJsonContentType(request.getContentType());
        Map<String, Object> body = json.read(request.getInputStream(), request.getContentLengthLong());
        return ParamValidator.validateJson(d, body);
    }

    /**
     * Accepts exactly {@code application/json}, optionally with {@code charset=utf-8} (case-insensitive). Anything
     * else - including a missing header - is rejected with {@code 400 INVALID_ARGUMENT} (field {@code Content-Type}):
     * the error code set has no own code for an unsupported media type, and acceptance criterion 9 only requires
     * rejection (decision C2).
     */
    static void requireJsonContentType(String contentType) {
        boolean ok = false;
        if (contentType != null) {
            String[] parts = contentType.split(";", -1);
            ok = parts[0].strip().toLowerCase(Locale.ROOT).equals("application/json");
            for (int i = 1; ok && i < parts.length; i++) {
                String[] kv = parts[i].split("=", 2);
                String value = kv.length == 2 ? kv[1].strip().replace("\"", "").toLowerCase(Locale.ROOT) : "";
                ok = kv[0].strip().equalsIgnoreCase("charset") && value.equals("utf-8");
            }
        }
        if (!ok) {
            throw GatewayException.invalidArgument("Content-Type",
                    "Content-Type must be application/json (UTF-8) for this operation.");
        }
    }

    private static boolean hasBody(HttpServletRequest request) {
        return request.getContentLengthLong() > 0 || request.getHeader("Transfer-Encoding") != null;
    }

    private static void requirePlainGet(HttpServletRequest request, String route) {
        if (!request.getMethod().equals("GET")) {
            throw ApiRefusal.methodNotAllowed("GET", route);
        }
        Map<String, List<String>> query = QueryStrings.parse(request.getQueryString());
        if (!query.isEmpty()) {
            throw GatewayException.invalidArgument(query.keySet().iterator().next(),
                    "Unknown parameter; " + route + " takes no parameters.");
        }
        if (hasBody(request)) {
            throw GatewayException.invalidArgument("body", route + " takes no request body.");
        }
    }

    // =====================================================================================================
    // Rendering
    // =====================================================================================================

    private void render(OperationDescriptor d, OperationResult result, HttpServletResponse response, ApiCall call,
                        Trace trace, CancellationToken cancellation, Limits limits) throws IOException {
        switch (d.responseKind()) {
            case JSON -> {
                if (!(result instanceof OperationResult.JsonResult jsonResult)) {
                    throw new IllegalStateException(d.id() + " handler returned a non-JSON result");
                }
                if (d.id().equals(OperationLimiter.TRIGGER)) {
                    JsonNode tree = writer.toTree(jsonResult.result());
                    if (tree != null && tree.path("queueId").isIntegralNumber()) {
                        trace.queueId = tree.path("queueId").asLong();
                    }
                    if (tree != null && tree.path("build").isIntegralNumber()) {
                        trace.build = Long.toString(tree.path("build").asLong());
                    }
                }
                writer.writeJson(response, call.requestId(), jsonResult);
            }
            case TEXT, BINARY, ARCHIVE -> {
                if (!(result instanceof OperationResult.StreamResult stream)) {
                    throw new IllegalStateException(d.id() + " handler returned a non-stream result");
                }
                stream(d, stream, response, call, cancellation, limits);
            }
        }
    }

    private void stream(OperationDescriptor d, OperationResult.StreamResult stream, HttpServletResponse response,
                        ApiCall call, CancellationToken cancellation, Limits limits) throws IOException {
        boolean archive = d.responseKind() == OperationDescriptor.ResponseKind.ARCHIVE;
        boolean binary = d.responseKind() == OperationDescriptor.ResponseKind.BINARY;
        writer.startStream(response, call.requestId(), archive ? ZIP : binary ? OCTET_STREAM : TEXT_PLAIN,
                stream.contentLength(), stream.gatewayHeaders());
        if (binary || archive) {
            response.setHeader("Content-Disposition", ContentDispositions.attachment(stream.attachmentName()));
            response.setHeader("X-Content-Type-Options", "nosniff");
        }
        // An archive enforces its own size limit per file and in total (the transfer is cut when it is reached); the
        // guard adds a hard ceiling above it for the ZIP structure (headers, manifest).
        long cap = archive ? Math.addExact(limits.archiveMaxBytes(), ARCHIVE_OVERHEAD_BYTES)
                : binary ? limits.artifactMaxBytes() : Long.MAX_VALUE;
        GuardedOutputStream out = new GuardedOutputStream(response.getOutputStream(), cancellation, cap);
        try {
            stream.body().writeTo(out);
            out.flush();
        } catch (IOException | RuntimeException e) {
            ErrorCode code = cancellationCode(cancellation, e);
            if (!response.isCommitted()) {
                // Nothing reached the client yet: a proper JSON error is still possible.
                if (e instanceof GatewayException g) {
                    throw g;
                }
                throw new GatewayException(code, code == ErrorCode.UPSTREAM_ERROR ? "The transfer failed." : null,
                        null, null, e);
            }
            throw new StreamAbortedException(code, e instanceof GatewayException g && g.secretWithheld());
        }
    }

    private static ErrorCode cancellationCode(CancellationToken cancellation, Exception e) {
        try {
            cancellation.throwIfCancelled();
        } catch (GatewayException g) {
            return g.code();
        }
        if (e instanceof GatewayException g) {
            return g.code();
        }
        if (e instanceof GuardedOutputStream.LimitExceeded) {
            return ErrorCode.LIMIT_EXCEEDED;
        }
        return ErrorCode.UPSTREAM_ERROR;
    }

    /**
     * Output stream of streamed bodies: fails with {@link IOException} as soon as the call is cancelled (vault
     * lock, deadline) or more than {@code maxBytes} would be written, so the connection is aborted.
     */
    static final class GuardedOutputStream extends FilterOutputStream {
        static final class LimitExceeded extends IOException {
            LimitExceeded() {
                super("size limit reached");
            }
        }

        private final CancellationToken cancellation;
        private final long maxBytes;
        private long written;

        GuardedOutputStream(OutputStream out, CancellationToken cancellation, long maxBytes) {
            super(out);
            this.cancellation = cancellation;
            this.maxBytes = maxBytes;
        }

        private void check(int len) throws IOException {
            if (cancellation.isCancelled()) {
                throw new IOException("operation cancelled");
            }
            if (written + len > maxBytes) {
                throw new LimitExceeded();
            }
            written += len;
        }

        @Override
        public void write(int b) throws IOException {
            check(1);
            out.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            check(len);
            out.write(b, off, len);
        }

        @Override
        public void close() throws IOException {
            flush(); // the container closes the response stream itself
        }
    }

    // =====================================================================================================
    // Ports and status
    // =====================================================================================================

    private void requireUnlocked() {
        VaultStateProvider states = vaultState.get();
        VaultState state = states == null ? VaultState.UNINITIALIZED : states.state();
        if (state != VaultState.UNLOCKED) {
            throw state == VaultState.UNINITIALIZED ? GatewayException.vaultUninitialized() : GatewayException.vaultLocked();
        }
    }

    private PolicySnapshot snapshot() {
        return require(policy).current();
    }

    private static <T> T require(Supplier<T> port) {
        T value = port.get();
        if (value == null) {
            // The vault implementation is not present: nothing can be authorized.
            throw GatewayException.vaultUninitialized();
        }
        return value;
    }

    /** {@code GET /api/v1/status}: vault state, enabled operations, effective limits. No Jenkins URL, user or allowlist. */
    private Map<String, Object> status(PolicySnapshot snapshot) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("vault", VaultState.UNLOCKED.wireName());
        result.put("enabledOperations", OperationCatalog.ids().stream().filter(snapshot::isEnabled).toList());
        Limits l = snapshot.limits();
        Map<String, Object> limits = new LinkedHashMap<>();
        limits.put("connectTimeoutSeconds", l.connectTimeoutSeconds());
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
        limits.put("jsonBodyMaxBytes", Limits.JSON_BODY_MAX_BYTES);
        limits.put("jsonMaxDepth", Limits.JSON_MAX_DEPTH);
        result.put("limits", limits);
        return result;
    }
}
