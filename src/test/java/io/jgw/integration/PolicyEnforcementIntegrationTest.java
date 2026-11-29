package io.jgw.integration;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.AllowRule;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Acceptance criteria 5, 6 and 7 on the real gateway and the real Jenkins: allowlist visibility and bypass attempts,
 * rights, exclusion rules, multibranch branch names, queue items of foreign jobs, trigger parameter validation
 * (verified not to start anything in Jenkins), disabled jobs, and administrator changes taking effect on the very
 * next request.
 */
class PolicyEnforcementIntegrationTest extends IntegrationTestBase {

    static final String FORBIDDEN_JOB = "secret/forbidden-job";
    static final String FREESTYLE = "demo/freestyle-params";

    static GatewayInstance gw;
    static AgentClient agent;

    @BeforeAll
    static void startGateway() {
        gw = GatewayInstance.startFresh();
        gw.jenkins();
        gw.rules(AllowRule.of("demo/**", true, true, true),
                new AllowRule(FREESTYLE, true, true, false, Map.of("TARGET", List.of("staging")), "only staging"),
                AllowRule.of("demo/big-log", true, false, false),
                AllowRule.exclude("demo/long-running"),
                AllowRule.of("platform/payments/feature%2Flogin", true, false, false));
        gw.enableAllOperations();
        agent = agent(gw, "policy-agent");
    }

    @AfterAll
    static void stopGateway() {
        if (gw != null) {
            gw.close();
            GatewayInstance.deleteQuietly(gw.dataDir);
        }
    }

    // ============================================================================================ visibility

    @Test
    void jobOutsideTheAllowlistIsInvisibleAndForbiddenForEveryOperation() {
        JsonNode root = agent.get("/jobs").result();
        assertThat(AgentScenarioIntegrationTest.names(root.path("items"), "fullName")).containsExactlyInAnyOrder("demo", "platform");
        agent.get("/jobs", "folder", "secret").error("FORBIDDEN");
        agent.get("/jobs", "folder", "SECRET").error("FORBIDDEN");

        for (String job : List.of(FORBIDDEN_JOB, "SECRET/forbidden-job", "Secret/forbidden-job", "secret/Forbidden-Job")) {
            assertAllJobOperationsForbidden(job);
        }
        agent.get("/jobs/resolve", "url", ItEnv.JENKINS_URL + "/job/secret/job/forbidden-job/").error("FORBIDDEN");
        agent.get("/jobs/resolve", "url", ItEnv.JENKINS_URL + "/job/SECRET/job/forbidden-job/1/console").error("FORBIDDEN");
    }

    private void assertAllJobOperationsForbidden(String job) {
        List<AgentClient.Resp> rs = new ArrayList<>();
        rs.add(agent.get("/jobs/describe", "job", job));
        rs.add(agent.get("/builds", "job", job));
        rs.add(agent.get("/builds/describe", "job", job, "build", "1"));
        rs.add(agent.get("/builds/log", "job", job, "build", "1"));
        rs.add(agent.get("/builds/artifacts", "job", job, "build", "1"));
        rs.add(agent.get("/builds/artifact", "job", job, "build", "1", "path", "out/result.txt"));
        rs.add(agent.get("/builds/tests", "job", job, "build", "1"));
        rs.add(agent.get("/builds/stages", "job", job, "build", "1"));
        rs.add(agent.get("/builds/stage-log", "job", job, "build", "1", "stage", "6"));
        rs.add(agent.post("/builds/trigger", Map.of("job", job)));
        rs.add(agent.post("/builds/stop", Map.of("job", job, "build", 1)));
        for (AgentClient.Resp r : rs) {
            assertThat(r.status()).as(r.toString()).isEqualTo(403);
            r.error("FORBIDDEN");
        }
    }

    @Test
    void caseVariantsOfAllowedJobsAreNotTheAllowedJobs() {
        for (String job : List.of("Demo/pipeline-stages", "DEMO/pipeline-stages", "demo/Pipeline-Stages")) {
            AgentClient.Resp r = agent.get("/jobs/describe", "job", job);
            // Jenkins resolves top-level names case-insensitively: the gateway must neither match the rule for a
            // differently spelled name nor serve the real job under that spelling
            assertThat(r.status()).as(r.toString()).isIn(403, 404);
            assertThat(r.text()).doesNotContain("\"result\"");
        }
    }

    @Test
    void traversalAndEncodingTricksDoNotReachForbiddenJobs() {
        // raw query strings, sent exactly as written
        List<String> rawQueries = List.of(
                "job=demo/../secret/forbidden-job",
                "job=demo%2F..%2Fsecret%2Fforbidden-job",
                "job=demo/%2e%2e/secret/forbidden-job",       // decodes to demo/../secret/... -> invalid
                "job=demo/%252e%252e/secret/forbidden-job",   // literal '%2e%2e' segment -> no such job
                "job=demo%252Fpipeline-stages",               // literal 'demo%2Fpipeline-stages' -> one segment, not allowed
                "job=demo//pipeline-stages",
                "job=/demo/pipeline-stages",
                "job=demo/pipeline-stages/",
                "job=demo/./pipeline-stages",
                "job=demo%5Cpipeline-stages",
                "job=demo/pipeline-stages%00",
                "job=demo/pipeline-stages?x",
                "job=demo/pipeline-stages%3Bx",
                "job=" + AgentClient.enc(ItEnv.JENKINS_URL + "/job/secret/job/forbidden-job"),
                "job=" + AgentClient.enc("http://127.0.0.1:18090/job/demo/job/pipeline-stages/"),
                "job=" + AgentClient.enc("/job/secret/job/forbidden-job"),
                "job=demo/pipeline-stages&job=secret/forbidden-job");
        for (String q : rawQueries) {
            AgentClient.Resp r = agent.getRaw("/jobs/describe", q);
            assertThat(r.status()).as(r.toString()).isIn(400, 403, 404);
            assertThat(r.json().path("code").asString()).as(r.toString()).isIn("INVALID_ARGUMENT", "FORBIDDEN", "NOT_FOUND");
            assertThat(r.text()).doesNotContain("forbidden-job\"").doesNotContain("\"result\"");
        }
        // the same tricks on the log route (another job-addressed operation with a streamed body)
        AgentClient.Resp log = agent.getRaw("/builds/log", "job=demo/%252e%252e/secret/forbidden-job&build=1");
        assertThat(log.status()).as(log.toString()).isIn(400, 403, 404);
        // and in a JSON body
        AgentClient.Resp t = agent.post("/builds/trigger", Map.of("job", "demo/../secret/forbidden-job"));
        assertThat(t.status()).as(t.toString()).isEqualTo(400);
        AgentClient.Resp t2 = agent.post("/builds/trigger", Map.of("job", ItEnv.JENKINS_URL + "/job/secret/job/forbidden-job/"));
        assertThat(t2.status()).as(t2.toString()).isIn(400, 403);
        // arbitrary artifact paths are never forwarded
        for (String path : List.of("../../../config.xml", "out/../../1/log", "%2e%2e/build.xml", "*zip*/archive.zip", "out/")) {
            AgentClient.Resp a = agent.get("/builds/artifact", "job", FREESTYLE, "build", "1", "path", path);
            assertThat(a.status()).as(a.toString()).isIn(400, 404);
        }
    }

    @Test
    void readOnlyRuleAllowsReadingButNotTriggering() {
        long before = JenkinsDirect.nextBuildNumber("demo/big-log");
        assertThat(agent.get("/jobs/describe", "job", "demo/big-log").result().path("permissions").path("trigger").asBoolean())
                .isFalse();
        agent.post("/builds/trigger", Map.of("job", "demo/big-log", "parameters", Map.of("SIZE_MB", "1"))).error("FORBIDDEN");
        agent.post("/builds/stop", Map.of("job", "demo/big-log", "build", 1)).error("FORBIDDEN");
        assertThat(JenkinsDirect.queuedTaskUrls()).noneMatch(u -> u.contains("/job/big-log/"));
        assertThat(JenkinsDirect.nextBuildNumber("demo/big-log")).isEqualTo(before);
    }

    @Test
    void exclusionRuleHidesAJobInsideAReadablePrefix() {
        JsonNode demo = agent.get("/jobs", "folder", "demo").result();
        assertThat(AgentScenarioIntegrationTest.names(demo.path("items"), "fullName"))
                .contains("demo/pipeline-stages", "demo/big-log").doesNotContain("demo/long-running");
        agent.get("/jobs/describe", "job", "demo/long-running").error("FORBIDDEN");
        agent.get("/builds", "job", "demo/long-running").error("FORBIDDEN");
        agent.post("/builds/trigger", Map.of("job", "demo/long-running")).error("FORBIDDEN");
    }

    @Test
    void multibranchBranchWithEncodedSlashWorksAndItsParentIsANavigationNode() {
        JsonNode root = agent.get("/jobs").result();
        JsonNode platform = AgentScenarioIntegrationTest.find(root.path("items"), "fullName", "platform");
        assertThat(platform.path("navigationOnly").asBoolean()).isTrue();
        JsonNode level1 = agent.get("/jobs", "folder", "platform").result();
        JsonNode payments = AgentScenarioIntegrationTest.find(level1.path("items"), "fullName", "platform/payments");
        assertThat(payments.path("navigationOnly").asBoolean()).isTrue();
        assertThat(payments.has("lastBuild")).isFalse();
        JsonNode level2 = agent.get("/jobs", "folder", "platform/payments").result();
        assertThat(AgentScenarioIntegrationTest.names(level2.path("items"), "fullName"))
                .containsExactly("platform/payments/feature%2Flogin");

        // the agent sends the literal name URL-encoded: feature%2Flogin -> feature%252Flogin in the query
        AgentClient.Resp r = agent.getRaw("/jobs/describe", "job=platform/payments/feature%252Flogin");
        JsonNode job = r.result();
        assertThat(job.path("fullName").asString()).isEqualTo("platform/payments/feature%2Flogin");
        assertThat(job.path("type").asString()).isEqualTo("pipeline");
        JsonNode builds = agent.getRaw("/builds", "job=platform/payments/feature%252Flogin").result();
        assertThat(builds.path("builds").size()).isGreaterThanOrEqualTo(1);
        AgentClient.Resp log = agent.getRaw("/builds/log", "job=platform/payments/feature%252Flogin&build=1&tailLines=5");
        assertThat(log.status()).as(log.toString()).isEqualTo(200);
        assertThat(log.text()).contains("Finished: SUCCESS");

        // single-encoded (feature/login) is a different, non-allowed name; sibling and parent are not readable
        agent.getRaw("/jobs/describe", "job=platform/payments/feature%2Flogin").error("FORBIDDEN");
        agent.get("/jobs/describe", "job", "platform/payments/main").error("FORBIDDEN");
        agent.get("/jobs/describe", "job", "platform/payments").error("FORBIDDEN");
        agent.post("/builds/trigger", Map.of("job", "platform/payments/feature%2Flogin")).error("FORBIDDEN");
    }

    @Test
    void queueItemOfAForbiddenJobIsNotFound() {
        long id = JenkinsDirect.enqueueDirectly(FORBIDDEN_JOB, 120);
        try {
            AgentClient.Resp r = agent.get("/queue", "id", id);
            r.error("NOT_FOUND");
            assertThat(r.text()).doesNotContain("forbidden-job");
            agent.get("/queue", "id", 999_999_999L).error("NOT_FOUND");
        } finally {
            JenkinsDirect.cancelQueueItem(id);
        }
    }

    @Test
    void queueItemOfAnAllowedJobShowsWaitingThenCancelled() {
        long id = JenkinsDirect.enqueueWithParameters("demo/big-log", "SIZE_MB=1", 120);
        boolean cancelled = false;
        try {
            JsonNode waiting = agent.get("/queue", "id", id).result();
            assertThat(waiting.path("job").asString()).isEqualTo("demo/big-log");
            assertThat(waiting.path("state").asString()).isEqualTo("waiting");
            assertThat(waiting.path("why").asString()).isNotBlank();
            assertThat(waiting.path("build").isNull()).isTrue();
            JenkinsDirect.cancelQueueItem(id);
            cancelled = true;
            JsonNode after = agent.get("/queue", "id", id).result();
            assertThat(after.path("state").asString()).isEqualTo("cancelled");
        } finally {
            if (!cancelled) {
                JenkinsDirect.cancelQueueItem(id);
            }
        }
    }

    @Test
    void invalidTriggersAreRefusedAndStartNothingInJenkins() {
        long freestyleBefore = JenkinsDirect.nextBuildNumber(FREESTYLE);
        long unsupportedBefore = JenkinsDirect.nextBuildNumber("demo/unsupported-params");
        long disabledBefore = JenkinsDirect.nextBuildNumber("demo/disabled-job");
        Instant firstAttempt = Instant.now();

        assertRefused(Map.of("BOGUS", "1", "TARGET", "staging"), "INVALID_ARGUMENT", "parameters.BOGUS");
        assertRefused(Map.of("SECRET_PW", "agent-chosen-password", "TARGET", "staging"), "UNSUPPORTED_OBJECT", "parameters.SECRET_PW");
        assertRefused(Map.of("TARGET", "nope"), "INVALID_ARGUMENT", "parameters.TARGET");
        assertRefused(Map.of("FLAG", "maybe", "TARGET", "staging"), "INVALID_ARGUMENT", "parameters.FLAG");
        assertRefused(Map.of("GREETING", "x".repeat(4097), "TARGET", "staging"), "INVALID_ARGUMENT", "parameters.GREETING");
        assertRefused(Map.of("TARGET", "prod"), "FORBIDDEN", "parameters.TARGET");                 // valid choice, not allowed
        assertRefused(Map.of("GREETING", "default target is dev"), "FORBIDDEN", "parameters.TARGET"); // Jenkins default 'dev'

        JsonNode creds = agent.post("/builds/trigger", Map.of("job", "demo/unsupported-params",
                "parameters", Map.of("DEPLOY_CREDENTIALS", "demo-secret-text"))).error("UNSUPPORTED_OBJECT");
        assertThat(creds.path("field").asString()).isEqualTo("parameters.DEPLOY_CREDENTIALS");
        agent.post("/builds/trigger", Map.of("job", "demo/unsupported-params", "parameters", Map.of("UPLOAD", "x")))
                .error("UNSUPPORTED_OBJECT");
        agent.post("/builds/trigger", Map.of("job", "demo/disabled-job")).error("UNSUPPORTED_OBJECT");
        // schema violations of the body itself
        agent.post("/builds/trigger", "{\"job\":\"demo/freestyle-params\",\"job\":\"secret/forbidden-job\"}").error("INVALID_ARGUMENT");
        agent.post("/builds/trigger", "{\"job\":\"demo/freestyle-params\",\"extra\":1}").error("INVALID_ARGUMENT");
        agent.post("/builds/trigger", Map.of("job", FREESTYLE, "parameters", Map.of("TARGET", "staging"), "waitForStartSeconds", 61))
                .error("INVALID_ARGUMENT");

        // nothing reached the Jenkins queue, and after the quiet period no build was started
        assertThat(JenkinsDirect.queuedTaskUrls()).noneMatch(u -> u.contains("/job/freestyle-params/")
                || u.contains("/job/unsupported-params/") || u.contains("/job/disabled-job/"));
        long waitMs = 6500 - (Instant.now().toEpochMilli() - firstAttempt.toEpochMilli());
        if (waitMs > 0) {
            AgentScenarioIntegrationTest.sleep(waitMs);
        }
        assertThat(JenkinsDirect.nextBuildNumber(FREESTYLE)).isEqualTo(freestyleBefore);
        assertThat(JenkinsDirect.nextBuildNumber("demo/unsupported-params")).isEqualTo(unsupportedBefore);
        assertThat(JenkinsDirect.nextBuildNumber("demo/disabled-job")).isEqualTo(disabledBefore);
    }

    private static void assertRefused(Map<String, Object> parameters, String code, String field) {
        JsonNode e = agent.post("/builds/trigger", Map.of("job", FREESTYLE, "parameters", parameters)).error(code);
        assertThat(e.path("field").asString()).as(e.toString()).isEqualTo(field);
    }

    @Test
    void buildsGetNeverShowsPasswordParameterValues() {
        AgentClient.Resp r = agent.get("/builds/describe", "job", FREESTYLE, "build", "1");
        JsonNode b = r.result();
        JsonNode pw = AgentScenarioIntegrationTest.find(b.path("parameters"), "name", "SECRET_PW");
        assertThat(pw.path("value").isNull()).as(pw.toString()).isTrue();
        assertThat(r.text()).doesNotContain("default-secret-pw");
        AgentClient.Resp job = agent.get("/jobs/describe", "job", FREESTYLE);
        assertThat(job.text()).doesNotContain("default-secret-pw");
        JsonNode constraints = job.result().path("parameterConstraints");
        assertThat(constraints.path("TARGET").get(0).asString()).isEqualTo("staging");
        assertThat(agent.get("/jobs/describe", "job", "demo/unsupported-params").text()).doesNotContain("demo-secret-text");
    }

    @Test
    void disablingAnOperationAndRevokingATokenApplyToTheNextRequest() {
        agent.get("/jobs/describe", "job", "demo/pipeline-stages").result();
        gw.enable("jobs.get", false);
        try {
            agent.get("/jobs/describe", "job", "demo/pipeline-stages").error("FORBIDDEN");
            assertThat(agent.get("/help").text()).containsPattern("(?m)^Disabled by administrator: .*jobs\\.get")
                    .doesNotContainPattern("(?m)^jobs\\.get\\s+GET");
            assertThat(agent.get("/help/jobs.get").text().toLowerCase()).contains("disabled");
            assertThat(AgentScenarioIntegrationTest.names(agent.get("/status").result().path("enabledOperations"), null))
                    .doesNotContain("jobs.get");
        } finally {
            gw.enable("jobs.get", true);
        }
        agent.get("/jobs/describe", "job", "demo/pipeline-stages").result();

        var second = gw.token("short-lived-agent");
        AGENT_TOKENS.add(second.plaintext());
        AgentClient other = agent.withToken(second.plaintext());
        assertThat(other.get("/status").status()).isEqualTo(200);
        gw.revoke(second.id());
        other.get("/status").error("UNAUTHORIZED");
        other.get("/help").error("UNAUTHORIZED");
        assertThat(agent.get("/status").status()).as("the other token still works").isEqualTo(200);

        // tightening a rule applies at once as well
        gw.rules(AllowRule.of("demo/**", true, false, false), AllowRule.exclude("demo/pipeline-stages"));
        try {
            agent.get("/jobs/describe", "job", "demo/pipeline-stages").error("FORBIDDEN");
            agent.post("/builds/trigger", Map.of("job", FREESTYLE, "parameters", Map.of("TARGET", "staging"))).error("FORBIDDEN");
        } finally {
            startGatewayRules();
        }
    }

    private static void startGatewayRules() {
        gw.rules(AllowRule.of("demo/**", true, true, true),
                new AllowRule(FREESTYLE, true, true, false, Map.of("TARGET", List.of("staging")), "only staging"),
                AllowRule.of("demo/big-log", true, false, false),
                AllowRule.exclude("demo/long-running"),
                AllowRule.of("platform/payments/feature%2Flogin", true, false, false));
    }

    @Test
    void tokenOnlyInTheAuthorizationHeader() {
        String token = AGENT_TOKENS.getFirst();
        AgentClient anonymous = agent.withToken(null);
        anonymous.get("/status").error("UNAUTHORIZED");
        anonymous.getRaw("/status", "access_token=" + token).error("UNAUTHORIZED");
        anonymous.getRaw("/status", "token=" + token).error("UNAUTHORIZED");
        AgentClient.Resp health = anonymous.send("GET", "/health", null, false);
        assertThat(health.status()).isEqualTo(200);
        assertThat(health.json().path("vault").asString()).isEqualTo("unlocked");
        assertThat(health.text()).doesNotContain("demo").doesNotContain(ItEnv.JENKINS_USER);
    }
}
