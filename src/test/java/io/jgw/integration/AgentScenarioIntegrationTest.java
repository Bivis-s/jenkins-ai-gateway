package io.jgw.integration;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.AllowRule;
import io.jgw.core.GatewayHeaders;
import io.jgw.core.OperationCatalog;
import io.jgw.history.JournalDetails;
import io.jgw.history.JournalFilter;
import io.jgw.history.JournalPage;
import io.jgw.history.JournalQueryService;
import io.jgw.history.JournalRow;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;

/**
 * Acceptance criterion 11 end to end: an agent that knows only the base URL and its token follows the help texts
 * through the real gateway against the real test Jenkins - find the job, trigger it with parameters, wait, find the
 * cause of the failure in the log/tests/stages, download an artifact, resolve a Jenkins URL, stop a build - and then
 * the journal (criterion 10) is checked for what that run left behind.
 *
 * <p>The methods form one ordered story and share state (build numbers are discovered, never assumed).
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AgentScenarioIntegrationTest extends IntegrationTestBase {

    static final String TOKEN_NAME = "scenario-agent";
    static final String PIPELINE = "demo/pipeline-stages";
    static final String FREESTYLE = "demo/freestyle-params";
    static final String ASSERTION = "assertion failed: expected 42 but got 41";

    static GatewayInstance gw;
    static AgentClient agent;
    static String uniqueGreeting;
    static long failedBuild;
    static long freestyleBuild;

    @BeforeAll
    static void startGateway() {
        gw = GatewayInstance.startFresh();
        gw.jenkins();
        gw.rules(AllowRule.of("demo/**", true, true, true),
                AllowRule.of("platform/payments/feature%2Flogin", true, false, false));
        gw.enableAllOperations();
        gw.enable("builds.stop", false); // the agent must learn from the help that it is disabled
        agent = agent(gw, TOKEN_NAME);
        uniqueGreeting = "scenario-greeting-" + Instant.now().toEpochMilli();
    }

    @AfterAll
    static void stopGateway() {
        if (gw != null) {
            gw.close();
            GatewayInstance.deleteQuietly(gw.dataDir);
        }
    }

    @Test
    @Order(1)
    void helpIndexIsShortAndReflectsThePolicy() {
        AgentClient.Resp r = agent.get("/help");
        assertThat(r.status()).as(r.toString()).isEqualTo(200);
        assertThat(r.header("Content-Type")).startsWith("text/markdown");
        String index = r.text();
        assertThat(index.lines().count()).as(index).isLessThanOrEqualTo(60);
        for (String id : OperationCatalog.ids()) {
            if (!id.equals("builds.stop")) {
                assertThat(index).as(id).containsPattern("(?m)^" + id.replace(".", "\\.") + "\\s+(GET|POST)\\s+/");
            }
        }
        assertThat(index).doesNotContainPattern("(?m)^builds\\.stop\\s+POST")
                .containsPattern("(?m)^Disabled by administrator: .*builds\\.stop")
                .contains("untrusted");

        for (String id : List.of("jobs.list", "jobs.get", "builds.trigger", "queue.get", "builds.get", "logs.get",
                "tests.get", "stages.list", "stages.log", "artifacts.list", "artifacts.download", "builds.list",
                "jobs.resolve")) {
            AgentClient.Resp d = agent.get("/help/" + id);
            assertThat(d.status()).as(d.toString()).isEqualTo(200);
            assertThat(d.header("Content-Type")).startsWith("text/markdown");
            assertThat(d.text()).contains(id).contains("curl").doesNotContainIgnoringCase("disabled by the administrator");
        }
        AgentClient.Resp stop = agent.get("/help/builds.stop");
        assertThat(stop.status()).isEqualTo(200);
        assertThat(stop.text().toLowerCase()).contains("disabled");
        agent.get("/help/no.such.op").error("NOT_FOUND");
    }

    @Test
    @Order(2)
    void findTheJob() {
        JsonNode root = agent.get("/jobs").result();
        assertThat(names(root.path("items"), "fullName")).containsExactlyInAnyOrder("demo", "platform");
        JsonNode platform = find(root.path("items"), "fullName", "platform");
        assertThat(platform.path("navigationOnly").asBoolean()).isTrue();
        assertThat(platform.has("lastBuild")).isFalse();

        JsonNode demo = agent.get("/jobs", "folder", "demo").result();
        assertThat(names(demo.path("items"), "fullName")).contains(PIPELINE, FREESTYLE, "demo/long-running", "demo/big-log");
        AgentClient.Resp page = agent.get("/jobs", "folder", "demo", "limit", 2, "offset", 1);
        JsonNode pagination = page.json().path("pagination");
        assertThat(page.result().path("items").size()).isEqualTo(2);
        assertThat(pagination.path("total").asInt()).isEqualTo(demo.path("items").size());
        assertThat(pagination.path("nextOffset").asInt()).isEqualTo(3);
        JsonNode pipeline = find(demo.path("items"), "fullName", PIPELINE);
        assertThat(pipeline.path("type").asString()).isEqualTo("pipeline");
        assertThat(pipeline.path("canTrigger").asBoolean()).isTrue();

        JsonNode job = agent.get("/jobs/describe", "job", PIPELINE).result();
        assertThat(job.path("fullName").asString()).isEqualTo(PIPELINE);
        assertThat(job.path("buildable").asBoolean()).isTrue();
        assertThat(names(job.path("parameters"), "name")).containsExactly("FAIL", "SLEEP_SECONDS");
        assertThat(find(job.path("parameters"), "name", "FAIL").path("type").asString()).isEqualTo("boolean");
        assertThat(job.path("permissions").path("trigger").asBoolean()).isTrue();
    }

    @Test
    @Order(3)
    void triggerWaitAndFindTheCauseOfTheFailure() {
        JsonNode t = agent.post("/builds/trigger", Map.of("job", PIPELINE, "parameters", Map.of("FAIL", true),
                "waitForStartSeconds", 20)).result();
        assertThat(t.path("job").asString()).isEqualTo(PIPELINE);
        assertThat(t.path("outcome").asString()).as(t.toString()).isIn("started", "queued");
        long queueId = t.path("queueId").asLong();
        assertThat(queueId).isPositive();

        // queue.get until the item has a build number
        long number = t.path("build").isIntegralNumber() ? t.path("build").asLong() : -1;
        Instant until = Instant.now().plusSeconds(60);
        while (true) {
            JsonNode q = agent.get("/queue", "id", queueId).result();
            assertThat(q.path("job").asString()).isEqualTo(PIPELINE);
            if (q.path("state").asString().equals("started")) {
                number = q.path("build").asLong();
                break;
            }
            assertThat(q.path("state").asString()).isEqualTo("waiting");
            assertThat(Instant.now()).as("build did not start").isBefore(until);
            sleep(1000);
        }
        assertThat(number).isPositive();
        failedBuild = number;

        JsonNode b = waitForCompletion(PIPELINE, number);
        assertThat(b.path("result").asString()).isEqualTo("FAILURE");
        assertThat(b.path("number").asLong()).isEqualTo(number);
        assertThat(find(b.path("parameters"), "name", "FAIL").path("value").asString()).isEqualTo("true");
    }

    @Test
    @Order(4)
    void readTheLogInAllThreeModes() {
        String build = Long.toString(failedBuild);
        AgentClient.Resp tail = agent.get("/builds/log", "job", PIPELINE, "build", build);
        assertThat(tail.status()).as(tail.toString()).isEqualTo(200);
        assertThat(tail.header("Content-Type")).startsWith("text/plain");
        assertThat(tail.header(GatewayHeaders.LOG_MODE)).isEqualTo("tail");
        assertThat(tail.header(GatewayHeaders.LOG_MORE)).isEqualTo("false");
        assertThat(tail.text()).contains("Finished: FAILURE").doesNotContain("\u001B").doesNotContain("\r");
        long size = Long.parseLong(tail.header(GatewayHeaders.LOG_SIZE));

        AgentClient.Resp grep = agent.get("/builds/log", "job", PIPELINE, "build", build, "grep", "ERROR", "context", 2);
        assertThat(grep.status()).as(grep.toString()).isEqualTo(200);
        assertThat(grep.header(GatewayHeaders.LOG_MODE)).isEqualTo("grep");
        assertThat(Integer.parseInt(grep.header(GatewayHeaders.LOG_MATCHES))).isGreaterThanOrEqualTo(1);
        assertThat(grep.text()).containsPattern("(?m)^[0-9]+.ERROR: " + ASSERTION);

        // follow from the start with small chunks until the gateway says there is no more
        StringBuilder all = new StringBuilder();
        long start = 0;
        boolean more = true;
        for (int i = 0; i < 200 && (more || start < size); i++) {
            AgentClient.Resp r = agent.get("/builds/log", "job", PIPELINE, "build", build, "start", start, "maxBytes", 4096);
            assertThat(r.status()).as(r.toString()).isEqualTo(200);
            assertThat(r.header(GatewayHeaders.LOG_MODE)).isEqualTo("range");
            assertThat(r.body().length).isLessThanOrEqualTo(4096 + 4096); // CR/LF and marker normalisation only shrink
            all.append(r.text());
            long next = Long.parseLong(r.header(GatewayHeaders.LOG_NEXT_START));
            assertThat(next).isGreaterThanOrEqualTo(start);
            more = Boolean.parseBoolean(r.header(GatewayHeaders.LOG_MORE));
            if (next == start && !more) {
                break;
            }
            start = next;
        }
        assertThat(more).isFalse();
        assertThat(start).isEqualTo(size);
        assertThat(all.toString()).contains("ERROR: " + ASSERTION).endsWith("Finished: FAILURE\n");
    }

    @Test
    @Order(5)
    void testsAndStagesPointAtTheFailure() {
        String build = Long.toString(failedBuild);
        JsonNode tests = agent.get("/builds/tests", "job", PIPELINE, "build", build).result();
        assertThat(tests.path("summary").path("total").asInt()).isEqualTo(7);
        assertThat(tests.path("summary").path("failed").asInt()).isEqualTo(1);
        JsonNode failed = tests.path("cases").get(0);
        assertThat(tests.path("cases").size()).isEqualTo(1);
        assertThat(failed.path("name").asString()).isEqualTo("answerIs42");
        assertThat(failed.path("status").asString()).isIn("FAILED", "REGRESSION");
        assertThat(failed.path("errorDetails").asString()).contains("expected 42 but got 41");

        JsonNode detailed = agent.get("/builds/tests", "job", PIPELINE, "build", build, "details", "true").result();
        assertThat(detailed.path("cases").get(0).path("errorStackTrace").asString()).contains("CalculatorTest");

        JsonNode stages = agent.get("/builds/stages", "job", PIPELINE, "build", build).result();
        assertThat(names(stages.path("stages"), "name")).contains("Build", "Test", "Package");
        JsonNode test = find(stages.path("stages"), "name", "Test");
        assertThat(test.path("status").asString()).isEqualTo("FAILED");
        AgentClient.Resp stageLog = agent.get("/builds/stage-log", "job", PIPELINE, "build", build, "stage", test.path("id").asString());
        assertThat(stageLog.status()).as(stageLog.toString()).isEqualTo(200);
        assertThat(stageLog.header("Content-Type")).startsWith("text/plain");
        assertThat(stageLog.text()).contains("ERROR: " + ASSERTION);
        // the shortcut: no stages call needed, the chosen stage comes back in headers (decision C19)
        AgentClient.Resp firstFailed = agent.get("/builds/stage-log", "job", PIPELINE, "build", build, "stage", "firstFailed");
        assertThat(firstFailed.status()).as(firstFailed.toString()).isEqualTo(200);
        assertThat(firstFailed.header("X-Gateway-Stage-Id")).isEqualTo(test.path("id").asString());
        assertThat(firstFailed.header("X-Gateway-Stage-Name")).isEqualTo("Test");
        assertThat(firstFailed.header("X-Gateway-Stage-Status")).isEqualTo("FAILED");
        assertThat(firstFailed.text()).contains("ERROR: " + ASSERTION);
        AgentClient.Resp byName = agent.get("/builds/stage-log", "job", PIPELINE, "build", build, "stageName", "Test");
        assertThat(byName.header("X-Gateway-Stage-Id")).isEqualTo(test.path("id").asString());
        AgentClient.Resp noStage = agent.get("/builds/stage-log", "job", PIPELINE, "build", build, "stageName", "Deploy");
        assertThat(noStage.status()).isEqualTo(404);
        assertThat(noStage.json().path("hint").asString()).contains("name=\"Build\"").contains("name=\"Test\" status=FAILED");

        JsonNode artifacts = agent.get("/builds/artifacts", "job", PIPELINE, "build", build).result();
        assertThat(artifacts.path("build").asLong()).isEqualTo(failedBuild);
        // what the agent sees for objects that do not exist or do not support the operation
        agent.get("/builds/tests", "job", FREESTYLE, "build", "1").error("UNSUPPORTED_OBJECT");
        agent.get("/builds/stages", "job", FREESTYLE, "build", "1").error("UNSUPPORTED_OBJECT");
        agent.get("/builds/stage-log", "job", PIPELINE, "build", build, "stage", "999999").error("NOT_FOUND");
        agent.get("/builds/describe", "job", PIPELINE, "build", "999999").error("NOT_FOUND");
        agent.get("/builds/log", "job", PIPELINE, "build", "999999").error("NOT_FOUND");
        agent.get("/jobs/describe", "job", "demo/no-such-job").error("NOT_FOUND");
        agent.get("/jobs", "folder", "Demo").error("FORBIDDEN");

        // the failed build stops before 'Package': only the JUnit reports were archived
        assertThat(names(artifacts.path("artifacts"), "relativePath")).contains("reports/TEST-demo.CalculatorTest.xml");
    }

    @Test
    @Order(6)
    void triggerWithParametersAndDownloadAnArtifact() {
        JsonNode describe = agent.get("/jobs/describe", "job", FREESTYLE).result();
        assertThat(names(describe.path("parameters"), "name")).containsExactly("GREETING", "NOTES", "FLAG", "TARGET", "SECRET_PW");
        assertThat(find(describe.path("parameters"), "name", "SECRET_PW").path("triggerSupported").asBoolean()).isFalse();

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("GREETING", uniqueGreeting);
        params.put("NOTES", "first line\nsecond line");
        params.put("FLAG", true);
        params.put("TARGET", "staging");
        JsonNode t = agent.post("/builds/trigger", Map.of("job", FREESTYLE, "parameters", params, "waitForStartSeconds", 20)).result();
        long number = t.path("build").isIntegralNumber() ? t.path("build").asLong() : waitForStart(t.path("queueId").asLong());
        freestyleBuild = number;
        JsonNode b = waitForCompletion(FREESTYLE, number);
        assertThat(b.path("result").asString()).isEqualTo("SUCCESS");
        assertThat(b.path("artifactCount").asInt()).isEqualTo(2);
        assertThat(find(b.path("parameters"), "name", "GREETING").path("value").asString()).isEqualTo(uniqueGreeting);
        assertThat(find(b.path("parameters"), "name", "SECRET_PW").path("value").isNull()).isTrue();

        JsonNode list = agent.get("/builds/artifacts", "job", FREESTYLE, "build", "lastSuccessfulBuild").result();
        assertThat(list.path("build").asLong()).isEqualTo(number);
        assertThat(names(list.path("artifacts"), "relativePath")).containsExactlyInAnyOrder("out/nested/data.bin", "out/result.txt");

        AgentClient.Resp d = agent.get("/builds/artifact", "job", FREESTYLE, "build", number, "path", "out/nested/data.bin");
        assertThat(d.status()).as(d.toString()).isEqualTo(200);
        byte[] expected = new byte[4096];
        for (int i = 0; i < expected.length; i++) {
            expected[i] = (byte) i;
        }
        assertThat(d.body()).isEqualTo(expected);
        assertThat(d.header("Content-Type")).isEqualTo("application/octet-stream");
        assertThat(d.header("Content-Disposition")).startsWith("attachment").contains("data.bin");
        assertThat(d.header("X-Content-Type-Options")).isEqualTo("nosniff");

        AgentClient.Resp txt = agent.get("/builds/artifact", "job", FREESTYLE, "build", "lastSuccessfulBuild", "path", "out/result.txt");
        assertThat(txt.status()).as(txt.toString()).isEqualTo(200);
        assertThat(txt.header("Content-Type")).isEqualTo("application/octet-stream");
        assertThat(txt.text()).contains("greeting=" + uniqueGreeting).contains("target=staging");

        // a path that is not exactly in the list is never fetched
        agent.get("/builds/artifact", "job", FREESTYLE, "build", number, "path", "out/../out/result.txt").error("NOT_FOUND");
        agent.get("/builds/artifact", "job", FREESTYLE, "build", number, "path", "out/").error("NOT_FOUND");

        AgentClient.Resp one = agent.get("/builds", "job", FREESTYLE, "limit", 1);
        assertThat(one.result().path("builds").size()).isEqualTo(1);
        assertThat(one.json().path("truncated").asBoolean()).as("more builds exist than returned").isTrue();
        JsonNode builds = agent.get("/builds", "job", FREESTYLE, "limit", 5).result();
        assertThat(builds.path("builds").get(0).path("number").asLong()).isEqualTo(number);
        assertThat(builds.path("builds").get(0).path("result").asString()).isEqualTo("SUCCESS");
    }

    @Test
    @Order(7)
    void resolveAJenkinsUrl() {
        JsonNode r = agent.get("/jobs/resolve", "url", ItEnv.JENKINS_URL + "/job/demo/job/freestyle-params/" + freestyleBuild + "/console")
                .result();
        assertThat(r.path("job").asString()).isEqualTo(FREESTYLE);
        assertThat(r.path("build").asString()).isEqualTo(Long.toString(freestyleBuild));
        JsonNode branch = agent.get("/jobs/resolve", "url", ItEnv.JENKINS_URL + "/job/platform/job/payments/job/feature%252Flogin/")
                .result();
        assertThat(branch.path("job").asString()).isEqualTo("platform/payments/feature%2Flogin");
        JsonNode view = agent.get("/jobs/resolve", "url", ItEnv.JENKINS_URL
                + "/view/all/job/demo/job/pipeline-stages/lastFailedBuild/testReport/").result();
        assertThat(view.path("job").asString()).isEqualTo(PIPELINE);
        assertThat(view.path("build").asString()).isEqualTo("lastFailedBuild");
        agent.get("/jobs/resolve", "url", ItEnv.JENKINS_URL + "/job/secret/job/forbidden-job/1/").error("FORBIDDEN");
        agent.get("/jobs/resolve", "url", "http://evil.example:18090/job/demo/job/freestyle-params/").error("INVALID_ARGUMENT");
    }

    @Test
    @Order(8)
    void stopARunningBuildOnceTheAdministratorEnablesIt() {
        JsonNode t = agent.post("/builds/trigger", Map.of("job", "demo/long-running",
                "parameters", Map.of("SLEEP_SECONDS", "120"), "waitForStartSeconds", 20)).result();
        long number = t.path("build").isIntegralNumber() ? t.path("build").asLong() : waitForStart(t.path("queueId").asLong());

        // following the running log: X-Gateway-Log-More stays true while the build runs
        Instant until = Instant.now().plusSeconds(20);
        boolean more = false;
        while (!more && Instant.now().isBefore(until)) {
            AgentClient.Resp r = agent.get("/builds/log", "job", "demo/long-running", "build", number, "start", 0);
            assertThat(r.status()).as(r.toString()).isEqualTo(200);
            more = "true".equals(r.header(GatewayHeaders.LOG_MORE));
        }
        assertThat(more).isTrue();

        agent.post("/builds/stop", Map.of("job", "demo/long-running", "build", number)).error("FORBIDDEN");
        gw.enable("builds.stop", true);
        assertThat(agent.get("/help").text()).containsPattern("(?m)^builds\\.stop\\s+POST");
        JsonNode stop = agent.post("/builds/stop", Map.of("job", "demo/long-running", "build", number)).result();
        assertThat(stop.path("outcome").asString()).isEqualTo("stop_requested");
        JsonNode b = waitForCompletion("demo/long-running", number);
        assertThat(b.path("result").asString()).isEqualTo("ABORTED");
        assertThat(agent.post("/builds/stop", Map.of("job", "demo/long-running", "build", number)).result()
                .path("outcome").asString()).isEqualTo("not_running");
    }

    @Test
    @Order(9)
    void statusShowsStateOpsAndLimitsButNoConfiguration() {
        AgentClient.Resp r = agent.get("/status");
        JsonNode s = r.result();
        assertThat(s.path("vault").asString()).isEqualTo("unlocked");
        assertThat(names(s.path("enabledOperations"), null)).containsExactlyInAnyOrderElementsOf(OperationCatalog.ids());
        assertThat(s.path("limits").path("logChunkBytes").asInt()).isEqualTo(65536);
        assertThat(r.text()).doesNotContain(ItEnv.JENKINS_USER).doesNotContain("demo/**").doesNotContain("feature");
    }

    @Test
    @Order(10)
    void journalRecordsSuccessesAndRefusalsWithEncryptedTriggerDetails() throws IOException {
        JournalQueryService journal = gw.bean(JournalQueryService.class);
        String source = "agent:" + TOKEN_NAME;
        JournalPage triggers = awaitRows(() -> journal.search(JournalFilter.all().withOperation("builds.trigger")
                .withSource(source).withStatus("OK"), 50, 0), 3);
        assertThat(triggers.rows()).allSatisfy(row -> assertThat(row.source()).isEqualTo(source));
        JournalRow freestyleRow = triggers.rows().stream().filter(row -> FREESTYLE.equals(row.job())).findFirst().orElseThrow();
        assertThat(freestyleRow.details()).isEqualTo(JournalRow.DetailsState.ENCRYPTED);
        assertThat(freestyleRow.build()).isEqualTo(Long.toString(freestyleBuild));
        JournalDetails details = journal.details(freestyleRow.id());
        assertThat(details.status()).isEqualTo(JournalDetails.Status.AVAILABLE);
        assertThat(details.parameters()).containsEntry("GREETING", uniqueGreeting).containsEntry("TARGET", "staging");
        assertThat(details.queueId()).isNotNull();

        JournalPage refusals = awaitRows(() -> journal.search(JournalFilter.all().withOperation("builds.stop")
                .withStatus("FORBIDDEN"), 50, 0), 1);
        // a disabled operation is refused before its parameters are parsed, so the row has no job
        assertThat(refusals.rows().getFirst().source()).isEqualTo(source);
        agent.get("/jobs/describe", "job", "secret/forbidden-job").error("FORBIDDEN");
        JournalPage outside = awaitRows(() -> journal.search(JournalFilter.all().withOperation("jobs.get")
                .withStatus("FORBIDDEN"), 50, 0), 1);
        assertThat(outside.rows().getFirst().job()).isEqualTo("secret/forbidden-job");
        assertThat(outside.rows().getFirst().source()).isEqualTo(source);

        JournalPage logs = awaitRows(() -> journal.search(JournalFilter.all().withOperation("logs.get").withStatus("OK"), 500, 0), 3);
        assertThat(logs.rows()).allSatisfy(row -> assertThat(row.job()).isIn(PIPELINE, "demo/long-running"))
                .anySatisfy(row -> assertThat(row.build()).isEqualTo(Long.toString(failedBuild)));
        // an unauthenticated call is journaled too, without a token
        new AgentClient(gw.baseUrl(), "jgw_" + "A".repeat(43), RECORDER).get("/jobs").error("UNAUTHORIZED");
        awaitRows(() -> journal.search(JournalFilter.all().withStatus("UNAUTHORIZED"), 50, 0), 1);

        // raw journal files: no parameter values, no tokens
        byte[] raw = journalBytes(gw.dataDir);
        String rawText = new String(raw, StandardCharsets.ISO_8859_1);
        assertThat(rawText).contains("builds.trigger"); // metadata is plain
        assertThat(rawText).doesNotContain(uniqueGreeting).doesNotContain("second line")
                .doesNotContain(ItEnv.JENKINS_TOKEN).doesNotContain("jgw_");
        for (String token : AGENT_TOKENS) {
            assertThat(rawText).doesNotContain(token);
        }
    }

    // ================================================================================================ helpers

    static byte[] journalBytes(Path dataDir) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try (Stream<Path> files = Files.list(dataDir)) {
            for (Path p : files.filter(p -> p.getFileName().toString().startsWith("journal.db")).toList()) {
                out.write(Files.readAllBytes(p));
            }
        }
        return out.toByteArray();
    }

    static JournalPage awaitRows(Supplier<JournalPage> query, int atLeast) {
        Instant until = Instant.now().plusSeconds(10);
        JournalPage page = query.get();
        while (page.rows().size() < atLeast && Instant.now().isBefore(until)) {
            sleep(200);
            page = query.get();
        }
        assertThat(page.rows()).as("journal rows").hasSizeGreaterThanOrEqualTo(atLeast);
        return page;
    }

    static long waitForStart(long queueId) {
        return waitForStartWith(agent, queueId);
    }

    static long waitForStartWith(AgentClient client, long queueId) {
        Instant until = Instant.now().plusSeconds(60);
        while (Instant.now().isBefore(until)) {
            JsonNode q = client.get("/queue", "id", queueId).result();
            if (q.path("state").asString().equals("started")) {
                return q.path("build").asLong();
            }
            sleep(1000);
        }
        throw new AssertionError("queue item " + queueId + " did not start");
    }

    @Test
    @Order(11)
    void theAgentReadsItsOwnRightsAndItsOwnJournal() {
        JsonNode me = agent.get("/me").result();
        assertThat(me.path("token").path("name").asString()).isEqualTo(TOKEN_NAME);
        assertThat(names(me.path("enabledOperations"), null)).contains("me.get", "me.journal", "builds.trigger");
        assertThat(names(me.path("jobs"), "pattern")).containsExactly("demo/**", "platform/payments/feature%2Flogin");
        assertThat(me.path("usage").path("triggersLastHour").asInt()).isPositive();
        assertThat(me.toString()).doesNotContain("127.0.0.1:18090").doesNotContain("gateway-test");

        JsonNode journal = agent.get("/me/journal", "operation", "builds.trigger", "limit", 50).result();
        assertThat(journal.path("available").asBoolean()).isTrue();
        assertThat(journal.path("entries").size()).isPositive();
        for (JsonNode e : journal.path("entries")) {
            assertThat(e.path("operation").asString()).isEqualTo("builds.trigger");
            assertThat(e.has("details")).isFalse();
        }
        // a second token sees none of the first token's entries
        AgentClient other = agent(gw, "scenario-other");
        JsonNode otherJournal = other.get("/me/journal", "limit", 50).result();
        for (JsonNode e : otherJournal.path("entries")) {
            assertThat(e.path("operation").asString()).startsWith("me.");
        }
    }

    /** builds.get?waitSeconds=90 until the build is no longer running. */
    static JsonNode waitForCompletion(String job, long number) {
        Instant until = Instant.now().plus(Duration.ofMinutes(3));
        while (true) {
            JsonNode b = agent.get("/builds/describe", "job", job, "build", number, "waitSeconds", 90).result();
            if (!b.path("building").asBoolean()) {
                return b;
            }
            assertThat(Instant.now()).as("build %s #%d still running", job, number).isBefore(until);
        }
    }

    static List<String> names(JsonNode array, String field) {
        List<String> out = new ArrayList<>();
        for (JsonNode n : array) {
            out.add(field == null ? n.asString() : n.path(field).asString());
        }
        return out;
    }

    static JsonNode find(JsonNode array, String field, String value) {
        for (JsonNode n : array) {
            if (value.equals(n.path(field).asString())) {
                return n;
            }
        }
        throw new AssertionError("no element with " + field + "=" + value + " in " + array);
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
