package io.jgw.jenkins;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.AllowRule;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.OperationResult;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** jobs.list / jobs.get / jobs.resolve / builds.list / builds.get / builds.stop / queue.get. */
class JobsAndBuildsTest {

    private FakeJenkins jenkins;
    private Harness h;

    private static final String ROOT = """
            {"_class":"hudson.model.Hudson","jobs":[
             {"_class":"com.cloudbees.hudson.plugins.folder.Folder","name":"demo"},
             {"_class":"com.cloudbees.hudson.plugins.folder.Folder","name":"platform"},
             {"_class":"com.cloudbees.hudson.plugins.folder.Folder","name":"secret"},
             {"_class":"hudson.model.FreeStyleProject","name":"top-level","lastBuild":{"number":1,"result":"SUCCESS","building":false}}]}""";
    private static final String DEMO = """
            {"_class":"com.cloudbees.hudson.plugins.folder.Folder","fullName":"demo","jobs":[
             {"_class":"hudson.model.FreeStyleProject","name":"freestyle-params","lastBuild":{"number":2,"result":"SUCCESS","building":false}},
             {"_class":"org.jenkinsci.plugins.workflow.job.WorkflowJob","name":"pipeline-stages","lastBuild":{"number":3,"result":null,"building":true}},
             {"_class":"hudson.model.FreeStyleProject","name":"hidden-job"},
             {"_class":"hudson.model.FreeStyleProject","name":"bad;name"}]}""";

    @BeforeEach
    void setUp() throws Exception {
        jenkins = Fixtures.freestyle(FakeJenkins.http());
        jenkins.json("/api/json", ROOT);
        jenkins.json("/job/demo/api/json", DEMO);
        jenkins.json("/job/platform/api/json", """
                {"_class":"com.cloudbees.hudson.plugins.folder.Folder","fullName":"platform","jobs":[
                 {"_class":"org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject","name":"payments"},
                 {"_class":"com.cloudbees.hudson.plugins.folder.Folder","name":"other"}]}""");
        h = new Harness(jenkins.baseUrl());
        h.rules(AllowRule.of("demo/**", true, true, false), AllowRule.exclude("demo/hidden-job"),
                AllowRule.of("platform/payments/main", true, false, false));
    }

    @AfterEach
    void tearDown() {
        h.close();
        jenkins.close();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> r) {
        return (List<Map<String, Object>>) r.get("items");
    }

    @Test
    void rootListingShowsOnlyNavigationNodes() {
        OperationResult.JsonResult jr = h.jsonResult("jobs.list", Map.of());
        @SuppressWarnings("unchecked") Map<String, Object> r = (Map<String, Object>) jr.result();
        assertThat(items(r)).extracting(m -> m.get("fullName")).containsExactly("demo", "platform");
        assertThat(items(r)).allSatisfy(m -> assertThat(m).containsOnlyKeys("name", "fullName", "type", "navigationOnly")
                .containsEntry("navigationOnly", true).containsEntry("type", "folder"));
        assertThat(jr.pagination().total()).isEqualTo(2);
    }

    @Test
    void folderListingFiltersHiddenAndShowsDetails() {
        Map<String, Object> r = h.json("jobs.list", Map.of("folder", "demo"));
        assertThat(items(r)).extracting(m -> m.get("name")).containsExactly("freestyle-params", "pipeline-stages");
        Map<String, Object> fs = items(r).getFirst();
        assertThat(fs).containsEntry("type", "freestyle").containsEntry("canTrigger", true).containsEntry("canStop", false)
                .containsEntry("navigationOnly", false);
        assertThat(fs.get("lastBuild")).isEqualTo(Map.of("number", 2L, "result", "SUCCESS", "building", false));
        assertThat(items(r).get(1)).containsEntry("type", "pipeline");
        assertThat(new String(Json.toBytes(r))).doesNotContain("hidden-job").doesNotContain("bad;name");
    }

    @Test
    void navigationFolderChildrenAreFiltered() {
        Map<String, Object> r = h.json("jobs.list", Map.of("folder", "platform"));
        assertThat(items(r)).extracting(m -> m.get("fullName")).containsExactly("platform/payments");
        assertThat(items(r).getFirst()).containsEntry("navigationOnly", true);
    }

    @Test
    void hiddenFolderIsForbiddenWithoutUpstreamRequest() {
        GatewayException e = h.fail("jobs.list", Map.of("folder", "secret"));
        assertThat(e.code()).isEqualTo(ErrorCode.FORBIDDEN);
        assertThat(jenkins.requests()).isEmpty();
    }

    @Test
    void paginationOfVisibleItems() {
        OperationResult.JsonResult jr = h.jsonResult("jobs.list", Map.of("folder", "demo", "limit", 1, "offset", 1));
        @SuppressWarnings("unchecked") Map<String, Object> r = (Map<String, Object>) jr.result();
        assertThat(items(r)).extracting(m -> m.get("name")).containsExactly("pipeline-stages");
        assertThat(jr.pagination().total()).isEqualTo(2);
        assertThat(jr.pagination().nextOffset()).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void jobsGetNeverExposesSecretDefaults() {
        h.rules(new AllowRule("demo/**", true, true, false, Map.of("TARGET", List.of("dev")), ""));
        Map<String, Object> r = h.json("jobs.get", Map.of("job", "demo/freestyle-params"));
        String serialized = new String(Json.toBytes(r));
        assertThat(serialized).doesNotContain("default-secret-pw").doesNotContain("demo-secret-text");
        List<Map<String, Object>> params = (List<Map<String, Object>>) r.get("parameters");
        assertThat(params).extracting(p -> p.get("type"))
                .containsExactly("string", "text", "boolean", "choice", "password", "credentials");
        assertThat(params.get(4)).doesNotContainKey("default").containsEntry("triggerSupported", false);
        assertThat(params.get(3)).containsEntry("default", "dev").containsEntry("choices", List.of("dev", "staging", "prod"));
        assertThat(params.get(2)).containsEntry("default", "false");
        assertThat(r.get("permissions")).isEqualTo(Map.of("read", true, "trigger", true, "stop", false));
        assertThat(r.get("parameterConstraints")).isEqualTo(Map.of("TARGET", List.of("dev")));
        assertThat((Map<String, Object>) r.get("builds")).containsEntry("lastBuild", 2L).containsEntry("lastFailedBuild", null);
        assertThat(jenkins.requests().getFirst().query()).contains("tree=fullName");
    }

    @Test
    @SuppressWarnings("unchecked")
    void buildsGetNeverExposesPasswordOrCredentialValues() {
        Map<String, Object> r = h.json("builds.get", Map.of("job", "demo/freestyle-params", "build", "2"));
        assertThat(new String(Json.toBytes(r))).doesNotContain("leaked-password-value").doesNotContain("demo-secret-text");
        List<Map<String, Object>> params = (List<Map<String, Object>>) r.get("parameters");
        assertThat(params).extracting(p -> p.get("name")).containsExactly("GREETING", "FLAG", "SECRET_PW", "DEPLOY_CREDENTIALS");
        assertThat(params.get(0).get("value")).isEqualTo("hi there");
        assertThat(params.get(1).get("value")).isEqualTo("true");
        assertThat(params.get(2).get("value")).isNull();
        assertThat(params.get(3).get("value")).isNull();
        assertThat(r).containsEntry("number", 2).containsEntry("result", "SUCCESS").containsEntry("artifactCount", 2)
                .containsEntry("causes", List.of("Started by user gateway-test"));
        assertThat((List<Map<String, Object>>) r.get("changes")).singleElement()
                .isEqualTo(Map.of("commit", "0123456789ab", "author", "Dev One", "message", "Fix the thing"));
    }

    @Test
    void buildsGetWaitsUntilTheBuildFinishes() {
        AtomicInteger polls = new AtomicInteger();
        String running = "{\"number\":3,\"building\":true,\"result\":null}";
        String done = "{\"number\":3,\"building\":false,\"result\":\"FAILURE\"}";
        jenkins.on("GET", Fixtures.FREESTYLE_PATH + "/lastBuild/api/json", ex -> FakeJenkins.respond(ex, 200, "application/json", running));
        jenkins.on("GET", Fixtures.FREESTYLE_PATH + "/3/api/json", ex -> FakeJenkins.respond(ex, 200, "application/json",
                polls.incrementAndGet() < 2 ? running : done));
        Map<String, Object> r = h.json("builds.get", Map.of("job", "demo/freestyle-params", "waitSeconds", 20));
        assertThat(r).containsEntry("building", false).containsEntry("result", "FAILURE").containsEntry("number", 3);
        assertThat((Long) r.get("waitedSeconds")).isBetween(1L, 10L);
        // polling used the resolved number, never the alias again
        assertThat(jenkins.requests()).filteredOn(rq -> rq.path().contains("lastBuild")).hasSize(1);
    }

    @Test
    void buildsListAsksForLimitPlusOne() {
        jenkins.json(Fixtures.FREESTYLE_PATH + "/api/json", Fixtures.freestyle("demo/freestyle-params", """
                "builds":[{"number":3,"result":null,"building":true,"timestamp":1794869552879,"duration":0,"estimatedDuration":93},
                          {"number":2,"result":"SUCCESS","building":false,"timestamp":1794869552879,"duration":115,"estimatedDuration":93},
                          {"number":1,"result":"FAILURE","building":false,"timestamp":1794869552879,"duration":115,"estimatedDuration":93}]"""));
        OperationResult.JsonResult jr = h.jsonResult("builds.list", Map.of("job", "demo/freestyle-params", "limit", 2));
        assertThat(jr.truncated()).isTrue();
        @SuppressWarnings("unchecked") List<Map<String, Object>> builds = (List<Map<String, Object>>) ((Map<String, Object>) jr.result()).get("builds");
        assertThat(builds).extracting(b -> b.get("number")).containsExactly(3L, 2L);
        assertThat(builds.getFirst()).containsEntry("startedAt", java.time.Instant.ofEpochMilli(1794869552879L).toString());
        assertThat(java.net.URLDecoder.decode(jenkins.requests().getFirst().query(), java.nio.charset.StandardCharsets.UTF_8))
                .contains("{0,3}");
    }

    @Test
    void jobsResolveMakesNoUpstreamRequest() {
        Map<String, Object> r = h.json("jobs.resolve", Map.of("url", jenkins.baseUrl() + "/view/all/job/demo/job/freestyle-params/42/console"));
        assertThat(r).containsEntry("job", "demo/freestyle-params").containsEntry("build", "42");
        assertThat(h.fail("jobs.resolve", Map.of("url", jenkins.baseUrl() + "/job/secret/job/forbidden-job/")).code())
                .isEqualTo(ErrorCode.FORBIDDEN);
        assertThat(h.fail("jobs.resolve", Map.of("url", "http://127.0.0.1:1/job/demo/job/x/")).code())
                .isEqualTo(ErrorCode.INVALID_ARGUMENT);
        assertThat(jenkins.requests()).isEmpty();
    }

    @Test
    void queueGetHidesItemsOfHiddenJobs() {
        jenkins.json("/queue/item/15/api/json", """
                {"_class":"hudson.model.Queue$LeftItem","id":15,"cancelled":false,"why":null,
                 "task":{"_class":"hudson.model.FreeStyleProject","name":"freestyle-params","url":"http://evil:1/job/demo/job/freestyle-params/"},
                 "executable":{"number":2}}""");
        jenkins.json("/queue/item/16/api/json", """
                {"id":16,"why":"In the quiet period","task":{"name":"forbidden-job","url":"http://h/job/secret/job/forbidden-job/"}}""");
        jenkins.json("/queue/item/17/api/json", """
                {"id":17,"why":"x","task":{"name":"hidden-job","url":"http://h/job/demo/job/hidden-job/"}}""");
        jenkins.json("/queue/item/18/api/json", "{\"id\":18,\"why\":\"x\",\"task\":{\"name\":\"weird\"}}");
        assertThat(h.json("queue.get", Map.of("id", 15))).containsEntry("state", "started").containsEntry("build", 2L)
                .containsEntry("job", "demo/freestyle-params");
        for (int id : new int[]{16, 17, 18, 99}) {
            GatewayException e = h.fail("queue.get", Map.of("id", id));
            assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
            assertThat(e.getMessage()).doesNotContain("forbidden").doesNotContain("hidden");
        }
    }

    @Test
    void stopOnlyRunningBuilds() {
        h.rules(AllowRule.of("demo/**", true, false, true));
        jenkins.json(Fixtures.FREESTYLE_PATH + "/5/api/json", "{\"number\":5,\"building\":true}");
        jenkins.on("POST", Fixtures.FREESTYLE_PATH + "/5/stop", FakeJenkins.redirect(302, "/job/demo/job/freestyle-params/5/"));
        assertThat(h.json("builds.stop", Map.of("job", "demo/freestyle-params", "build", 5))).containsEntry("outcome", "stop_requested");
        assertThat(h.lastMutations.sent()).as("a sent stop is charged").isTrue();
        assertThat(h.json("builds.stop", Map.of("job", "demo/freestyle-params", "build", 2))).containsEntry("outcome", "not_running");
        assertThat(h.lastMutations.sent()).as("not_running sends no POST and is not charged").isFalse();
        assertThat(h.fail("builds.stop", Map.of("job", "demo/freestyle-params", "build", 77)).code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(h.lastMutations.sent()).isFalse();
        assertThat(jenkins.requests("POST")).extracting(FakeJenkins.Recorded::path).containsExactly(Fixtures.FREESTYLE_PATH + "/5/stop");
        // the 302 after stop is not followed
        assertThat(jenkins.requests()).noneMatch(r -> r.path().equals("/job/demo/job/freestyle-params/5/"));
    }
}
