package io.jgw.web.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.AgentPrincipal;
import io.jgw.core.AllowRule;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.OperationHandler;
import io.jgw.jenkins.BuildsStopHandler;
import io.jgw.jenkins.BuildsTriggerHandler;
import io.jgw.jenkins.FakeJenkins;
import io.jgw.jenkins.JenkinsClientFactory;
import io.jgw.jenkins.JobsGetHandler;
import io.jgw.jenkins.JobsListHandler;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * The rule {@code **} (decision B8) through the real {@link ApiPipeline} and the real Jenkins handlers in front of a
 * {@link FakeJenkins}: the agent reads and lists top-level and nested jobs, while a job or folder under a more specific
 * "Hide" rule is still refused without any request to Jenkins (AGENTS.md section 4).
 */
class AllJobsRulePipelineTest {

    private static final String ROOT_JSON = """
            {"jobs":[{"_class":"hudson.model.FreeStyleProject","name":"top"},
            {"_class":"com.cloudbees.hudson.plugins.folder.Folder","name":"team"},
            {"_class":"com.cloudbees.hudson.plugins.folder.Folder","name":"vault-admin"}]}""";
    private static final String TEAM_JSON = """
            {"_class":"com.cloudbees.hudson.plugins.folder.Folder","fullName":"team","jobs":[
            {"_class":"hudson.model.FreeStyleProject","name":"app"},
            {"_class":"com.cloudbees.hudson.plugins.folder.Folder","name":"secret"},
            {"_class":"hudson.model.FreeStyleProject","name":"hidden-job"}]}""";

    private FakeJenkins jenkins;
    private JenkinsClientFactory clients;
    private FakeGateway fake;
    private ApiPipeline pipeline;

    private static String job(String fullName, String name) {
        return "{\"_class\":\"hudson.model.FreeStyleProject\",\"fullName\":\"" + fullName + "\",\"name\":\"" + name
                + "\",\"buildable\":true,\"property\":[{}]}";
    }

    @BeforeEach
    void setUp() throws Exception {
        jenkins = FakeJenkins.http();
        jenkins.json("/api/json", ROOT_JSON);
        jenkins.json("/job/team/api/json", TEAM_JSON);
        jenkins.json("/job/top/api/json", job("top", "top"));
        jenkins.json("/job/team/job/app/api/json", job("team/app", "app"));
        jenkins.json("/job/a/job/b/job/c/job/d/api/json", job("a/b/c/d", "d"));
        clients = new JenkinsClientFactory();
        fake = new FakeGateway();
        fake.rules(AllowRule.of("**", true, false, false),
                AllowRule.exclude("team/secret/**"),
                AllowRule.exclude("team/hidden-job"),
                AllowRule.exclude("vault-admin/**"));
        List<OperationHandler> handlers = List.of(new JobsListHandler(clients), new JobsGetHandler(clients),
                new BuildsTriggerHandler(clients), new BuildsStopHandler(clients));
        pipeline = new ApiPipeline(() -> fake, () -> fake, () -> this::endpoint, () -> fake, new OperationHandlers(handlers),
                new OperationLimiter(), new InFlightRegistry(), new StrictJsonReader(), new ApiResponseWriter(),
                new ApiJournal(() -> e -> { }));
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

    private static void assertForbidden(MockHttpServletResponse r) throws Exception {
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(403);
        assertThat(r.getContentAsString()).contains("\"code\":\"FORBIDDEN\"");
    }

    @Test
    void topLevelAndNestedJobsAreReadable() throws Exception {
        for (String job : List.of("top", "team/app", "a/b/c/d")) {
            MockHttpServletResponse r = get("/api/v1/jobs/describe", "job=" + job);
            assertThat(r.getStatus()).as(job + ": " + r.getContentAsString()).isEqualTo(200);
            assertThat(r.getContentAsString()).contains("\"fullName\":\"" + job + "\"");
        }
        assertThat(jenkins.requests()).extracting(FakeJenkins.Recorded::path).containsExactly("/job/top/api/json",
                "/job/team/job/app/api/json", "/job/a/job/b/job/c/job/d/api/json");
    }

    @Test
    void listingTheRootAndAFolderShowsEverythingButTheHiddenItems() throws Exception {
        MockHttpServletResponse root = get("/api/v1/jobs", null);
        assertThat(root.getStatus()).as(root.getContentAsString()).isEqualTo(200);
        assertThat(root.getContentAsString()).contains("\"fullName\":\"top\"").contains("\"fullName\":\"team\"")
                .doesNotContain("vault-admin");
        MockHttpServletResponse team = get("/api/v1/jobs", "folder=team");
        assertThat(team.getStatus()).as(team.getContentAsString()).isEqualTo(200);
        assertThat(team.getContentAsString()).contains("\"fullName\":\"team/app\"")
                .doesNotContain("team/secret").doesNotContain("hidden-job");
        // read only: "**" without trigger
        assertThat(team.getContentAsString()).contains("\"canTrigger\":false");
    }

    @Test
    void hiddenJobsAndFoldersNeverReachJenkins() throws Exception {
        assertForbidden(get("/api/v1/jobs/describe", "job=team/secret/x"));
        assertForbidden(get("/api/v1/jobs/describe", "job=team/secret/x/y"));
        assertForbidden(get("/api/v1/jobs/describe", "job=team/secret")); // the folder item itself (B1 refinement)
        assertForbidden(get("/api/v1/jobs/describe", "job=team/hidden-job"));
        assertForbidden(get("/api/v1/jobs", "folder=team/secret"));
        assertForbidden(get("/api/v1/jobs", "folder=vault-admin"));
        assertForbidden(get("/api/v1/jobs/describe", "job=vault-admin/rotate"));
        // "**" grants read only here: trigger and stop are refused before Jenkins too
        assertForbidden(post("/api/v1/builds/trigger", "{\"job\":\"top\"}"));
        assertForbidden(post("/api/v1/builds/stop", "{\"job\":\"team/app\",\"build\":3}"));
        assertThat(jenkins.requests()).isEmpty();
    }

    @Test
    void aMoreSpecificRuleWithFewerRightsWinsOverDoubleStar() throws Exception {
        fake.rules(AllowRule.of("**", true, true, true), AllowRule.of("team/**", true, false, false));
        assertForbidden(post("/api/v1/builds/trigger", "{\"job\":\"team/app\"}"));
        assertForbidden(post("/api/v1/builds/stop", "{\"job\":\"team/app\",\"build\":3}"));
        assertThat(jenkins.requests()).isEmpty();
    }
}
