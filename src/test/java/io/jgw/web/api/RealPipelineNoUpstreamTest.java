package io.jgw.web.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.AgentPrincipal;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.JournalEntry;
import io.jgw.core.Limits;
import io.jgw.core.OperationCatalog;
import io.jgw.core.OperationHandler;
import io.jgw.core.VaultState;
import io.jgw.jenkins.ArtifactsDownloadHandler;
import io.jgw.jenkins.ArtifactsListHandler;
import io.jgw.jenkins.BuildsGetHandler;
import io.jgw.jenkins.BuildsListHandler;
import io.jgw.jenkins.BuildsStopHandler;
import io.jgw.jenkins.BuildsTriggerHandler;
import io.jgw.jenkins.FakeJenkins;
import io.jgw.jenkins.JenkinsClientFactory;
import io.jgw.jenkins.JobsGetHandler;
import io.jgw.jenkins.JobsListHandler;
import io.jgw.jenkins.JobsResolveHandler;
import io.jgw.jenkins.LogsDownloadHandler;
import io.jgw.jenkins.LogsGetHandler;
import io.jgw.jenkins.QueueGetHandler;
import io.jgw.jenkins.StagesListHandler;
import io.jgw.jenkins.StagesLogHandler;
import io.jgw.jenkins.TestsGetHandler;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * The real {@link ApiPipeline} with the real Jenkins handlers in front of a {@link FakeJenkins}: every refusal of the
 * pipeline (disabled operation, locked vault, job outside the allowlist, trigger over budget) must leave Jenkins with
 * zero requests. A positive control proves that the same wiring does reach Jenkins when everything passes.
 */
class RealPipelineNoUpstreamTest {

    private static final String JOB_JSON = "{\"_class\":\"hudson.model.FreeStyleProject\",\"fullName\":\"team/app\","
            + "\"name\":\"app\",\"buildable\":true,\"property\":[{}]}";

    private FakeJenkins jenkins;
    private JenkinsClientFactory clients;
    private FakeGateway fake;
    private OperationLimiter limiter;
    private ApiPipeline pipeline;
    private final List<JournalEntry> journaled = new ArrayList<>();

    static final java.util.function.Predicate<String> BATCH_OPERATION =
            id -> id.startsWith("batches.") || id.startsWith("templates.");

    @BeforeEach
    void setUp() throws Exception {
        jenkins = FakeJenkins.http();
        jenkins.json("/job/team/job/app/api/json", JOB_JSON);
        clients = new JenkinsClientFactory();
        fake = new FakeGateway();
        limiter = new OperationLimiter();
        List<OperationHandler> handlers = List.of(new JobsListHandler(clients), new JobsGetHandler(clients),
                new JobsResolveHandler(clients), new BuildsListHandler(clients), new BuildsGetHandler(clients),
                new BuildsTriggerHandler(clients), new BuildsStopHandler(clients), new QueueGetHandler(clients),
                new LogsGetHandler(clients), new LogsDownloadHandler(clients), new ArtifactsListHandler(clients),
                new ArtifactsDownloadHandler(clients), new TestsGetHandler(clients), new StagesListHandler(clients), new StagesLogHandler(clients));
        // the batch operations have their handlers in the batch package (decision C20); here: the Jenkins handlers
        assertThat(handlers).extracting(OperationHandler::operationId).containsExactlyInAnyOrderElementsOf(
                OperationCatalog.handlerOperationIds().stream().filter(id -> !BATCH_OPERATION.test(id)).toList());
        pipeline = new ApiPipeline(() -> fake, () -> fake, () -> this::endpoint, () -> fake, new OperationHandlers(handlers),
                limiter, new InFlightRegistry(), new StrictJsonReader(), new ApiResponseWriter(),
                new ApiJournal(() -> journaled::add));
    }

    private JenkinsEndpoint endpoint() {
        return new JenkinsEndpoint(URI.create(jenkins.baseUrl()), FakeGateway.JENKINS_USER,
                FakeGateway.JENKINS_TOKEN.toCharArray(), null, true);
    }

    @AfterEach
    void tearDown() {
        clients.close();
        jenkins.close();
    }

    private MockHttpServletResponse get(String path, String query) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        request.setQueryString(query);
        return run(request);
    }

    private MockHttpServletResponse post(String path, String json) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
        request.setContentType("application/json");
        request.setContent(json.getBytes(StandardCharsets.UTF_8));
        return run(request);
    }

    private MockHttpServletResponse run(MockHttpServletRequest request) throws Exception {
        ApiCall.begin(request).authenticated(new AgentPrincipal("ci-agent", "t1"));
        MockHttpServletResponse response = new MockHttpServletResponse();
        pipeline.handle(request, response);
        return response;
    }

    private static void assertCode(MockHttpServletResponse r, int status, String code) throws Exception {
        assertThat(r.getStatus()).isEqualTo(status);
        assertThat(r.getContentAsString()).contains("\"code\":\"" + code + "\"");
    }

    @Test
    void disabledOperationNeverReachesJenkins() throws Exception {
        fake.disable("jobs.get");
        fake.disable("builds.trigger");
        assertCode(get("/api/v1/jobs/describe", "job=team/app"), 403, "FORBIDDEN");
        assertCode(post("/api/v1/builds/trigger", "{\"job\":\"team/app\"}"), 403, "FORBIDDEN");
        assertThat(jenkins.requests()).isEmpty();
    }

    @Test
    void lockedVaultNeverReachesJenkins() throws Exception {
        fake.state(VaultState.LOCKED);
        assertCode(get("/api/v1/jobs/describe", "job=team/app"), 423, "VAULT_LOCKED");
        assertCode(post("/api/v1/builds/trigger", "{\"job\":\"team/app\"}"), 423, "VAULT_LOCKED");
        assertCode(post("/api/v1/builds/stop", "{\"job\":\"team/app\",\"build\":3}"), 423, "VAULT_LOCKED");
        assertThat(jenkins.requests()).isEmpty();
    }

    @Test
    void jobOutsideTheAllowlistNeverReachesJenkins() throws Exception {
        assertCode(get("/api/v1/jobs/describe", "job=other/secret"), 403, "FORBIDDEN");
        assertCode(get("/api/v1/jobs/describe", "job=team/secret"), 403, "FORBIDDEN"); // excluded
        assertCode(get("/api/v1/jobs/describe", "job=TEAM/app"), 403, "FORBIDDEN"); // case-sensitive rules
        assertCode(post("/api/v1/builds/trigger", "{\"job\":\"team/readonly\"}"), 403, "FORBIDDEN"); // no trigger right
        assertCode(post("/api/v1/builds/stop", "{\"job\":\"team/readonly\",\"build\":3}"), 403, "FORBIDDEN");
        assertCode(get("/api/v1/jobs/describe", "job=team/../app"), 400, "INVALID_ARGUMENT");
        assertThat(jenkins.requests()).isEmpty();
    }

    @Test
    void triggerOverBudgetNeverReachesJenkins() throws Exception {
        Limits limits = new Limits(5, 30, 1, 1, 4, 2, 65536, 20L << 20, 500L << 20, 600, 50);
        fake.limits(limits);
        limiter.acquire(OperationCatalog.get("builds.trigger"), limits).close(); // the hourly budget of 1 is used
        assertCode(post("/api/v1/builds/trigger", "{\"job\":\"team/app\"}"), 429, "RATE_LIMITED");
        assertThat(jenkins.requests()).isEmpty();
        assertThat(journaled.getLast().operation()).isEqualTo("builds.trigger");
    }

    @Test
    void positiveControlTheSameWiringDoesReachJenkins() throws Exception {
        MockHttpServletResponse r = get("/api/v1/jobs/describe", "job=team/app");
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        assertThat(r.getContentAsString()).contains("team/app").doesNotContain(FakeGateway.JENKINS_TOKEN);
        assertThat(jenkins.requests()).extracting(FakeJenkins.Recorded::path).containsExactly("/job/team/job/app/api/json");
    }
}
