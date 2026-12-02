package io.jgw.jenkins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.jgw.core.AgentPrincipal;
import io.jgw.core.AgentTokens;
import io.jgw.core.AllowRule;
import io.jgw.core.Allowlist;
import io.jgw.core.CancellationToken;
import io.jgw.core.GatewayException;
import io.jgw.core.HttpMethod;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.Limits;
import io.jgw.core.MutationTracker;
import io.jgw.core.OperationCatalog;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationDescriptor;
import io.jgw.core.OperationHandler;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import io.jgw.core.ParamValidator;
import io.jgw.core.SecretLeakDetector;
import io.jgw.core.SecretScanner;
import io.jgw.core.ValidatedParams;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Drives the handlers like the web layer would: validates parameters with {@link ParamValidator}, checks the job
 * parameter against the allowlist, builds the {@link OperationContext} and calls the handler directly.
 */
final class Harness implements AutoCloseable {

    static final String JENKINS_TOKEN = "11aabbccddeeff00112233445566778899";
    static final String AGENT_TOKEN = AgentTokens.generate().plaintext();

    final JenkinsClientFactory factory = new JenkinsClientFactory();
    final Map<String, OperationHandler> handlers = new LinkedHashMap<>();
    JenkinsEndpoint endpoint;
    Allowlist allowlist = Allowlist.of(List.of(AllowRule.of("demo/**", true, true, true)));
    Limits limits = Limits.defaults();
    CancellationToken cancellation = new CancellationToken();
    String caPem;
    /** Time budget of the next calls instead of the operation's own (to test deadlines), or {@code null}. */
    java.time.Duration budget;
    /** Tracker of the most recent {@link #call}: did the handler start sending a POST? */
    MutationTracker lastMutations;

    Harness(String baseUrl) {
        endpoint = endpoint(baseUrl, null);
        for (OperationHandler h : List.of(new JobsListHandler(factory), new JobsGetHandler(factory),
                new JobsResolveHandler(factory), new BuildsListHandler(factory), new BuildsGetHandler(factory),
                new BuildsTriggerHandler(factory), new BuildsStopHandler(factory), new QueueGetHandler(factory),
                new LogsGetHandler(factory), new LogsDownloadHandler(factory), new ArtifactsListHandler(factory), new ArtifactsDownloadHandler(factory),
                new TestsGetHandler(factory), new StagesListHandler(factory), new StagesLogHandler(factory))) {
            handlers.put(h.operationId(), h);
        }
        // the batch operations have their handlers in the batch package (decision C20)
        assertThat(handlers.keySet()).containsExactlyInAnyOrderElementsOf(OperationCatalog.handlerOperationIds().stream()
                .filter(id -> !id.startsWith("batches.") && !id.startsWith("templates.")).toList());
    }

    static JenkinsEndpoint endpoint(String baseUrl, String caPem) {
        return new JenkinsEndpoint(URI.create(baseUrl), "gateway-test", JENKINS_TOKEN.toCharArray(), caPem,
                baseUrl.startsWith("http:"));
    }

    static SecretScanner detector() {
        return new SecretScanner(List.of(JENKINS_TOKEN.toCharArray()), List.of(AgentTokens.digest(AGENT_TOKEN)));
    }

    Harness rules(AllowRule... rules) {
        allowlist = Allowlist.of(List.of(rules));
        return this;
    }

    OperationResult call(String opId, Map<String, ?> params) {
        OperationDescriptor op = OperationCatalog.get(opId);
        ValidatedParams vp;
        if (op.method() == HttpMethod.GET) {
            Map<String, List<String>> q = new LinkedHashMap<>();
            params.forEach((k, v) -> q.put(k, List.of(String.valueOf(v))));
            vp = ParamValidator.validateQuery(op, q);
        } else {
            vp = ParamValidator.validateJson(op, params);
        }
        OperationRequest req = new OperationRequest(op, vp);
        AllowRule rule = null;
        if (op.jobParam() != null) {
            rule = allowlist.require(req.job().orElseThrow(), op.requiredPermission(), op.jobParam());
        }
        SecretLeakDetector detector = callDetector();
        OperationContext ctx = new OperationContext(endpoint, limits, allowlist, rule, detector,
                new AgentPrincipal("test", "t1"), UUID.randomUUID().toString(),
                Instant.now().plus(budget != null ? budget : op.timeBudget(vp, limits)), cancellation,
                lastMutations = new MutationTracker());
        return handlers.get(opId).execute(req, ctx);
    }

    /**
     * The detector of a call, as the API pipeline builds it: the vault's (Jenkins token, agent tokens) plus the
     * endpoint's literals (the token and the Basic credential).
     */
    SecretLeakDetector callDetector() {
        try {
            char[] token = endpoint.apiTokenCopy();
            return SecretLeakDetector.anyOf(new SecretScanner(List.of(token), List.of(AgentTokens.digest(AGENT_TOKEN))),
                    SecretScanner.forEndpoint(endpoint, List.of()));
        } catch (IllegalStateException destroyed) {
            return new SecretScanner(List.of(), List.of(AgentTokens.digest(AGENT_TOKEN)));
        }
    }

    /** Bytes held back at the live end of a running build's log by a call's detector (decision D12). */
    int detectorHoldBack() {
        return callDetector().holdBackBytes();
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> json(String opId, Map<String, ?> params) {
        return (Map<String, Object>) jsonResult(opId, params).result();
    }

    OperationResult.JsonResult jsonResult(String opId, Map<String, ?> params) {
        OperationResult r = call(opId, params);
        assertThat(r).isInstanceOf(OperationResult.JsonResult.class);
        return (OperationResult.JsonResult) r;
    }

    /** Streamed result fully written to memory. */
    record Streamed(OperationResult.StreamResult result, byte[] body, IOException failure) {
        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }

        String header(String name) {
            return result.gatewayHeaders().get(name);
        }
    }

    Streamed stream(String opId, Map<String, ?> params) {
        OperationResult r = call(opId, params);
        assertThat(r).isInstanceOf(OperationResult.StreamResult.class);
        OperationResult.StreamResult sr = (OperationResult.StreamResult) r;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        IOException failure = null;
        try {
            sr.body().writeTo(out);
        } catch (IOException e) {
            failure = e;
        }
        return new Streamed(sr, out.toByteArray(), failure);
    }

    GatewayException fail(String opId, Map<String, ?> params) {
        GatewayException e = catchThrowableOfType(GatewayException.class, () -> call(opId, params));
        assertThat(e).as("expected a GatewayException from " + opId).isNotNull();
        // safety contract: never the Jenkins URL or credentials in agent-visible text
        String visible = e.getMessage() + " " + e.hint();
        assertThat(visible).doesNotContain(JENKINS_TOKEN).doesNotContain("127.0.0.1").doesNotContain("gateway-test:")
                .doesNotContain("Exception");
        return e;
    }

    static Limits limits(int operationTimeoutSeconds, int logChunkBytes, long logScanBytes, long artifactMaxBytes) {
        Limits d = Limits.defaults();
        return new Limits(d.connectTimeoutSeconds(), operationTimeoutSeconds, d.triggersPerHour(), d.stopsPerHour(),
                d.maxConcurrentOperations(), d.maxConcurrentDownloads(), logChunkBytes, logScanBytes, artifactMaxBytes,
                d.artifactDownloadTimeoutSeconds(), d.pageSize());
    }

    @Override
    public void close() {
        factory.close();
    }
}
