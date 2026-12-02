package io.jgw.core;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Complete description of one agent operation: the single source of truth for routing, policy checks,
 * parameter validation, the admin UI toggle and the agent help (AGENTS.md §3).
 *
 * @param id                 stable operation id, e.g. {@code builds.trigger}
 * @param method             {@link HttpMethod#GET} (query parameters) or {@link HttpMethod#POST} (JSON body,
 *                           {@code Content-Type: application/json} only); decides where the parameters travel and
 *                           which input limits apply, independently of the risk class, except that a MUTATE operation
 *                           is always POST (decision C26)
 * @param path               route relative to {@code /api/v1}, starting with {@code /}, without query, e.g.
 *                           {@code /builds/log}
 * @param riskClass          READ or MUTATE
 * @param summary            short English line for the help index and the UI toggle (no trailing period)
 * @param description        full English explanation for {@code GET /api/v1/help/{id}} (may span lines)
 * @param params             parameter schema; for GET the query parameters, for POST the JSON body fields
 * @param response           English description of the success response shape
 * @param errors             error codes this operation can return (beyond the generic
 *                           UNAUTHORIZED/VAULT_LOCKED/RATE_LIMITED/TIMEOUT that every operation can return)
 * @param examples           2..3 ready-to-run curl commands using {@code $JENKINS_GATEWAY_TOKEN} and
 *                           {@value OperationCatalog#BASE_URL}
 * @param tips               short English usage tips for efficient use
 * @param responseKind       how the success response is delivered
 * @param jobParam           name of the JOB parameter that the <b>caller (web layer) must check against the
 *                           allowlist</b> with {@code requiredPermission} before invoking the handler; {@code null}
 *                           when the handler performs job visibility checks itself ({@code jobs.list},
 *                           {@code jobs.resolve}, {@code queue.get})
 * @param requiredPermission permission required on the job in {@code jobParam}
 * @param waitParam          name of the INT parameter (seconds) that extends the time budget
 *                           ({@code waitSeconds}, {@code waitForStartSeconds}), or {@code null}
 * @param check              cross-parameter validation (e.g. mutually exclusive modes)
 */
public record OperationDescriptor(
        String id,
        HttpMethod method,
        String path,
        RiskClass riskClass,
        String summary,
        String description,
        List<ParamSpec> params,
        String response,
        List<ErrorCode> errors,
        List<String> examples,
        List<String> tips,
        ResponseKind responseKind,
        String jobParam,
        Permission requiredPermission,
        String waitParam,
        ParamsCheck check) {

    /** How the success response body is delivered. */
    public enum ResponseKind {
        /** JSON envelope {@code {"requestId","result","truncated","pagination"}}; handler returns {@link OperationResult.JsonResult}. */
        JSON,
        /** {@code text/plain; charset=utf-8} body with {@code X-Gateway-*} metadata headers; {@link OperationResult.StreamResult}. */
        TEXT,
        /** {@code application/octet-stream} attachment; {@link OperationResult.StreamResult}. */
        BINARY,
        /** {@code application/zip} attachment built by the gateway; {@link OperationResult.StreamResult}. */
        ARCHIVE
    }

    public OperationDescriptor {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(riskClass, "riskClass");
        Objects.requireNonNull(summary, "summary");
        Objects.requireNonNull(description, "description");
        Objects.requireNonNull(response, "response");
        Objects.requireNonNull(responseKind, "responseKind");
        Objects.requireNonNull(requiredPermission, "requiredPermission");
        params = List.copyOf(params);
        errors = List.copyOf(errors);
        examples = List.copyOf(examples);
        tips = List.copyOf(tips);
        check = check == null ? ParamsCheck.NONE : check;
        if (!path.startsWith("/") || path.contains("?")) {
            throw new IllegalArgumentException(id + ": path must start with '/' and contain no query");
        }
        if (riskClass == RiskClass.MUTATE && method != HttpMethod.POST) {
            throw new IllegalArgumentException(id + ": MUTATE operations use POST");
        }
        Set<String> names = new HashSet<>();
        for (ParamSpec p : params) {
            if (!names.add(p.name())) {
                throw new IllegalArgumentException(id + ": duplicate parameter " + p.name());
            }
            if (method == HttpMethod.GET && (p.type() == ParamType.OBJECT || p.type() == ParamType.RUN_LIST)) {
                throw new IllegalArgumentException(id + ": OBJECT and RUN_LIST parameters are only allowed in JSON bodies");
            }
            if (p.repeatable() > 0 && method != HttpMethod.GET) {
                throw new IllegalArgumentException(id + ": repeatable parameters are only allowed in GET queries");
            }
        }
        if (jobParam != null && (!names.contains(jobParam) || paramOf(params, jobParam).type() != ParamType.JOB
                || !paramOf(params, jobParam).required())) {
            throw new IllegalArgumentException(id + ": jobParam must name a required JOB parameter");
        }
        if (waitParam != null && (!names.contains(waitParam) || paramOf(params, waitParam).type() != ParamType.INT)) {
            throw new IllegalArgumentException(id + ": waitParam must name an INT parameter");
        }
    }

    private static ParamSpec paramOf(List<ParamSpec> params, String name) {
        return params.stream().filter(p -> p.name().equals(name)).findFirst().orElseThrow();
    }

    /** Full route including the API prefix, e.g. {@code /api/v1/builds/log}. */
    public String fullPath() {
        return OperationCatalog.API_PREFIX + path;
    }

    /** Parameter spec by name. */
    public Optional<ParamSpec> param(String name) {
        return params.stream().filter(p -> p.name().equals(name)).findFirst();
    }

    /** {@code true} for operations that change Jenkins state. */
    public boolean isMutating() {
        return riskClass == RiskClass.MUTATE;
    }

    /**
     * {@code true} for operations whose parameters are a JSON body ({@code POST}, with the body size, nesting depth,
     * duplicate-key and unknown-field rules); {@code false} for query-string operations ({@code GET}). Follows the
     * method, never the risk class (decision C26).
     */
    public boolean takesJsonBody() {
        return method == HttpMethod.POST;
    }

    /** {@code true} for operations that stream a download ({@link ResponseKind#BINARY} or {@link ResponseKind#ARCHIVE}). */
    public boolean isDownload() {
        return responseKind == ResponseKind.BINARY || responseKind == ResponseKind.ARCHIVE;
    }

    /**
     * Total time budget of one call, used by the caller to compute {@link OperationContext#deadline()}:
     * <ul>
     *   <li>{@code artifacts.download} and {@code logs.download} ({@link ResponseKind#BINARY}):
     *       {@link Limits#artifactDownloadTimeout()};</li>
     *   <li>{@code batches.download} ({@link ResponseKind#ARCHIVE}): {@link Limits#archiveDownloadTimeout()};</li>
     *   <li>otherwise {@link Limits#operationTimeout()} plus the requested wait ({@code waitParam}) seconds,
     *       so a long-poll {@code builds.get?waitSeconds=90} is not cut by the 30 s operation timeout.</li>
     * </ul>
     */
    public Duration timeBudget(ValidatedParams validated, Limits limits) {
        if (responseKind == ResponseKind.BINARY) {
            return limits.artifactDownloadTimeout();
        }
        if (responseKind == ResponseKind.ARCHIVE) {
            return limits.archiveDownloadTimeout();
        }
        long wait = waitParam == null ? 0 : validated.integer(waitParam).orElse(0L);
        return limits.operationTimeout().plusSeconds(wait);
    }
}
