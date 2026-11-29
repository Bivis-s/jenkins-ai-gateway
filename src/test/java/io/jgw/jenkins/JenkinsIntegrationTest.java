package io.jgw.jenkins;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.AllowRule;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.GatewayHeaders;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.Limits;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * Smoke test of the client and all 14 handlers (no web layer) against the disposable Jenkins of
 * {@code compose.test.yaml}. URL and token: system properties {@code jgw.it.jenkinsUrl}, {@code jgw.it.user},
 * {@code jgw.it.token} or environment {@code JGW_IT_JENKINS_URL}, {@code JGW_IT_USER}, {@code JGW_IT_TOKEN}; defaults
 * match integration/jenkins/README.md. Run: {@code ./gradlew integrationTest --tests 'io.jgw.jenkins*'}.
 */
@Tag("integration")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class JenkinsIntegrationTest {

    static Harness h;
    static long freestyleBuild;
    static long queueId;

    static String cfg(String prop, String env, String def) {
        String v = System.getProperty(prop);
        if (v == null || v.isBlank()) {
            v = System.getenv(env);
        }
        return v == null || v.isBlank() ? def : v;
    }

    @BeforeAll
    static void setUp() {
        String url = cfg("jgw.it.jenkinsUrl", "JGW_IT_JENKINS_URL", "http://127.0.0.1:18090");
        h = new Harness(url);
        h.endpoint = new JenkinsEndpoint(URI.create(url), cfg("jgw.it.user", "JGW_IT_USER", "gateway-test"),
                cfg("jgw.it.token", "JGW_IT_TOKEN", "11aabbccddeeff00112233445566778899").toCharArray(), null,
                url.startsWith("http:"));
        h.rules(AllowRule.of("demo/**", true, true, true),
                new AllowRule("demo/freestyle-params", true, true, true, Map.of("TARGET", List.of("dev", "staging")), ""),
                AllowRule.exclude("demo/disabled-job"),
                AllowRule.of("platform/payments/**", true, false, false));
        h.limits = Harness.limits(60, Limits.DEFAULT_LOG_CHUNK_BYTES, Limits.DEFAULT_LOG_SCAN_BYTES, Limits.DEFAULT_ARTIFACT_MAX_BYTES);
    }

    @AfterAll
    static void tearDown() {
        h.close();
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> list(Map<String, Object> m, String key) {
        return (List<Map<String, Object>>) m.get(key);
    }

    @Test
    @Order(1)
    void connectionTester() {
        JenkinsConnectionTester.Result r = new JenkinsConnectionTester(h.factory).test(h.endpoint, h.limits);
        assertThat(r.ok()).as(r.message()).isTrue();
        assertThat(r.jenkinsVersion()).startsWith("2.");
    }

    @Test
    @Order(2)
    void listAndDescribe() {
        assertThat(list(h.json("jobs.list", Map.of()), "items")).extracting(m -> m.get("fullName"))
                .containsExactlyInAnyOrder("demo", "platform");
        List<Map<String, Object>> demo = list(h.json("jobs.list", Map.of("folder", "demo")), "items");
        assertThat(demo).extracting(m -> m.get("name")).contains("freestyle-params", "pipeline-stages", "long-running", "big-log")
                .doesNotContain("disabled-job");
        assertThat(list(h.json("jobs.list", Map.of("folder", "platform")), "items")).singleElement()
                .satisfies(m -> assertThat(m).containsEntry("type", "folder").containsEntry("navigationOnly", true));
        assertThat(list(h.json("jobs.list", Map.of("folder", "platform/payments")), "items")).extracting(m -> m.get("fullName"))
                .contains("platform/payments/main", "platform/payments/feature%2Flogin");
        assertThat(h.fail("jobs.list", Map.of("folder", "secret")).code()).isEqualTo(ErrorCode.FORBIDDEN);

        Map<String, Object> job = h.json("jobs.get", Map.of("job", "demo/freestyle-params"));
        assertThat(list(job, "parameters")).extracting(p -> p.get("type")).containsExactly("string", "text", "boolean", "choice", "password");
        assertThat(new String(Json.toBytes(job))).doesNotContain("default-secret-pw");
        assertThat(h.json("jobs.get", Map.of("job", "platform/payments/feature%2Flogin"))).containsEntry("type", "pipeline");
        Map<String, Object> unsupported = h.json("jobs.get", Map.of("job", "demo/unsupported-params"));
        assertThat(list(unsupported, "parameters")).extracting(p -> p.get("type")).contains("credentials", "file");
        assertThat(new String(Json.toBytes(unsupported))).doesNotContain("demo-secret-text");

        // case-insensitive top-level lookup in Jenkins must not bypass the allowlist
        h.rules(AllowRule.of("DEMO/**", true, true, true), AllowRule.of("SECRET/**", true, false, false));
        try {
            assertThat(h.fail("jobs.get", Map.of("job", "DEMO/freestyle-params")).code()).isEqualTo(ErrorCode.NOT_FOUND);
            assertThat(h.fail("builds.list", Map.of("job", "SECRET/forbidden-job")).code()).isEqualTo(ErrorCode.NOT_FOUND);
        } finally {
            setUp();
        }
        Map<String, Object> resolved = h.json("jobs.resolve", Map.of("url",
                h.endpoint.baseUrl() + "/job/platform/job/payments/job/feature%252Flogin/1/console"));
        assertThat(resolved).containsEntry("job", "platform/payments/feature%2Flogin").containsEntry("build", "1");
    }

    @Test
    @Order(3)
    void triggerValidationAgainstRealDefinitions() {
        assertThat(h.fail("builds.trigger", Map.of("job", "demo/freestyle-params", "parameters", Map.of("TARGET", "prod"))).code())
                .isEqualTo(ErrorCode.FORBIDDEN);
        assertThat(h.fail("builds.trigger", Map.of("job", "demo/freestyle-params", "parameters", Map.of("SECRET_PW", "x"))).code())
                .isEqualTo(ErrorCode.UNSUPPORTED_OBJECT);
        assertThat(h.fail("builds.trigger", Map.of("job", "demo/freestyle-params", "parameters", Map.of("BOGUS", "x"))).code())
                .isEqualTo(ErrorCode.INVALID_ARGUMENT);
        assertThat(h.fail("builds.trigger", Map.of("job", "demo/unsupported-params", "parameters", Map.of("UPLOAD", "x"))).code())
                .isEqualTo(ErrorCode.UNSUPPORTED_OBJECT);
        h.rules(AllowRule.of("demo/**", true, true, true));
        try {
            assertThat(h.fail("builds.trigger", Map.of("job", "demo/disabled-job")).code()).isEqualTo(ErrorCode.UNSUPPORTED_OBJECT);
        } finally {
            setUp();
        }
    }

    @Test
    @Order(4)
    void triggerQueueAndWait() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("GREETING", "hi from gateway it " + Instant.now().toEpochMilli());
        params.put("FLAG", true);
        params.put("TARGET", "staging");
        params.put("NOTES", "a\nb");
        Map<String, Object> t = h.json("builds.trigger", Map.of("job", "demo/freestyle-params", "parameters", params,
                "waitForStartSeconds", 40));
        assertThat(t.get("outcome")).as(String.valueOf(t)).isEqualTo("started");
        queueId = (Long) t.get("queueId");
        freestyleBuild = (Long) t.get("build");
        Map<String, Object> q = h.json("queue.get", Map.of("id", queueId));
        assertThat(q).containsEntry("state", "started").containsEntry("build", freestyleBuild).containsEntry("job", "demo/freestyle-params");

        Map<String, Object> b = h.json("builds.get", Map.of("job", "demo/freestyle-params", "build", freestyleBuild, "waitSeconds", 60));
        assertThat(b).containsEntry("building", false).containsEntry("result", "SUCCESS").containsEntry("artifactCount", 2);
        assertThat(list(b, "parameters")).anySatisfy(p -> assertThat(p).containsEntry("name", "TARGET").containsEntry("value", "staging"))
                .anySatisfy(p -> assertThat(p).containsEntry("name", "SECRET_PW").containsEntry("value", null));
        assertThat(new String(Json.toBytes(b))).doesNotContain("default-secret-pw");
        assertThat(list(h.json("builds.list", Map.of("job", "demo/freestyle-params", "limit", 3)), "builds"))
                .extracting(x -> x.get("number")).contains(freestyleBuild);
    }

    @Test
    @Order(5)
    void logsOfTheBuild() {
        Map<String, Object> base = Map.of("job", "demo/freestyle-params", "build", freestyleBuild);
        Harness.Streamed tail = h.stream("logs.get", base);
        assertThat(tail.text()).contains("Finished: SUCCESS").doesNotContain("\u001B").doesNotContain("\r").doesNotContain("ha:////");
        assertThat(tail.text()).contains("Started by user");
        long size = Long.parseLong(tail.header(GatewayHeaders.LOG_SIZE));
        assertThat(tail.header(GatewayHeaders.LOG_NEXT_START)).isEqualTo(Long.toString(size));
        assertThat(tail.header(GatewayHeaders.LOG_MORE)).isEqualTo("false");

        Harness.Streamed two = h.stream("logs.get", with(base, "tailLines", 1));
        assertThat(two.text()).isEqualTo("Finished: SUCCESS\n");

        Harness.Streamed grep = h.stream("logs.get", with(with(base, "grep", "finished"), "ignoreCase", true));
        assertThat(grep.text()).matches("[0-9]+:Finished: SUCCESS\n");

        // follow with small ranges and reassemble: must equal the tail of the whole (short) log
        StringBuilder all = new StringBuilder();
        long start = 0;
        for (int i = 0; i < 1000 && start < size; i++) {
            Harness.Streamed r = h.stream("logs.get", with(with(base, "start", start), "maxBytes", 64));
            all.append(r.text());
            long next = Long.parseLong(r.header(GatewayHeaders.LOG_NEXT_START));
            assertThat(next).isGreaterThan(start);
            start = next;
        }
        assertThat(start).isEqualTo(size);
        assertThat(all.toString()).isEqualTo(tail.text());
    }

    @Test
    @Order(6)
    void artifacts() {
        Map<String, Object> l = h.json("artifacts.list", Map.of("job", "demo/freestyle-params", "build", freestyleBuild));
        assertThat(list(l, "artifacts")).extracting(a -> a.get("relativePath")).containsExactlyInAnyOrder("out/nested/data.bin", "out/result.txt");
        Harness.Streamed d = h.stream("artifacts.download", Map.of("job", "demo/freestyle-params", "build", freestyleBuild,
                "path", "out/nested/data.bin"));
        assertThat(d.failure()).isNull();
        byte[] expected = new byte[4096];
        for (int i = 0; i < expected.length; i++) {
            expected[i] = (byte) i;
        }
        assertThat(d.body()).isEqualTo(expected);
        assertThat(d.result().attachmentName()).isEqualTo("data.bin");
        assertThat(h.fail("artifacts.download", Map.of("job", "demo/freestyle-params", "build", freestyleBuild,
                "path", "out/../out/result.txt")).code()).isEqualTo(ErrorCode.NOT_FOUND);
        Harness.Streamed txt = h.stream("artifacts.download", Map.of("job", "demo/freestyle-params", "build", freestyleBuild,
                "path", "out/result.txt"));
        assertThat(txt.text()).contains("target=staging");
    }

    @Test
    @Order(7)
    void testsAndStages() {
        Map<String, Object> t = h.json("tests.get", Map.of("job", "demo/pipeline-stages", "build", "2", "details", true));
        assertThat(t.get("summary")).isEqualTo(Map.of("total", 7L, "passed", 5L, "failed", 1L, "skipped", 1L,
                "durationMs", ((Map<?, ?>) t.get("summary")).get("durationMs")));
        assertThat(list(t, "cases")).singleElement().satisfies(c -> {
            assertThat(c).containsEntry("name", "answerIs42");
            assertThat((String) c.get("errorStackTrace")).contains("CalculatorTest");
        });
        assertThat(h.fail("tests.get", Map.of("job", "demo/freestyle-params", "build", freestyleBuild)).code())
                .isEqualTo(ErrorCode.UNSUPPORTED_OBJECT);

        Map<String, Object> s = h.json("stages.list", Map.of("job", "demo/pipeline-stages", "build", "2"));
        List<Map<String, Object>> stages = list(s, "stages");
        assertThat(stages).extracting(x -> x.get("name")).contains("Build", "Test", "Package");
        String testId = (String) stages.stream().filter(x -> x.get("name").equals("Test")).findFirst().orElseThrow().get("id");
        Harness.Streamed log = h.stream("stages.log", Map.of("job", "demo/pipeline-stages", "build", "2", "stage", testId));
        assertThat(log.text()).contains("ERROR: assertion failed: expected 42 but got 41");
        String buildId = (String) stages.stream().filter(x -> x.get("name").equals("Build")).findFirst().orElseThrow().get("id");
        Harness.Streamed buildLog = h.stream("stages.log", Map.of("job", "demo/pipeline-stages", "build", "2", "stage", buildId));
        assertThat(buildLog.text()).contains("GREEN: compilation ok").doesNotContain("\u001B").contains(LogText.LINE_CUT_MARKER);
        assertThat(buildLog.header(GatewayHeaders.TRUNCATED)).isEqualTo("true");

        // stage selection by alias and by name (decision C19), measured against a real Jenkins
        Harness.Streamed failed = h.stream("stages.log", Map.of("job", "demo/pipeline-stages", "build", "2", "stage", "firstFailed"));
        assertThat(failed.header(GatewayHeaders.STAGE_ID)).isEqualTo(testId);
        assertThat(failed.header(GatewayHeaders.STAGE_NAME)).isEqualTo("Test");
        assertThat(failed.header(GatewayHeaders.STAGE_STATUS)).isEqualTo("FAILED");
        assertThat(failed.text()).contains("ERROR: assertion failed: expected 42 but got 41");
        Harness.Streamed byName = h.stream("stages.log", Map.of("job", "demo/pipeline-stages", "build", "2", "stageName", "Build"));
        assertThat(byName.header(GatewayHeaders.STAGE_ID)).isEqualTo(buildId);
        assertThat(byName.header(GatewayHeaders.STAGE_STATUS)).isEqualTo("SUCCESS");
        GatewayException unknown = h.fail("stages.log", Map.of("job", "demo/pipeline-stages", "build", "2", "stageName", "Deploy"));
        assertThat(unknown.code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(unknown.hint()).contains("id=" + testId + " name=\"Test\" status=FAILED")
                .contains("name=\"Build\"").contains("name=\"Package\"");
        GatewayException noneFailed = h.fail("stages.log", Map.of("job", "demo/pipeline-stages", "build", "1", "stage", "firstFailed"));
        assertThat(noneFailed.code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(noneFailed.hint()).contains("status=SUCCESS");
        assertThat(h.fail("stages.list", Map.of("job", "demo/freestyle-params", "build", freestyleBuild)).code())
                .isEqualTo(ErrorCode.UNSUPPORTED_OBJECT);
    }

    @Test
    @Order(8)
    void stopLongRunning() {
        Map<String, Object> t = h.json("builds.trigger", Map.of("job", "demo/long-running", "parameters", Map.of("SLEEP_SECONDS", "120"),
                "waitForStartSeconds", 40));
        assertThat(t.get("outcome")).as(String.valueOf(t)).isEqualTo("started");
        long number = (Long) t.get("build");
        // follow the running log once: X-Gateway-Log-More must be true
        Instant until = Instant.now().plusSeconds(20);
        boolean sawMore = false;
        while (Instant.now().isBefore(until) && !sawMore) {
            Harness.Streamed r = h.stream("logs.get", Map.of("job", "demo/long-running", "build", number, "start", 0));
            sawMore = "true".equals(r.header(GatewayHeaders.LOG_MORE));
        }
        assertThat(sawMore).isTrue();
        assertThat(h.json("builds.stop", Map.of("job", "demo/long-running", "build", number))).containsEntry("outcome", "stop_requested");
        Map<String, Object> b = h.json("builds.get", Map.of("job", "demo/long-running", "build", number, "waitSeconds", 30));
        assertThat(b).containsEntry("building", false).containsEntry("result", "ABORTED");
        assertThat(h.json("builds.stop", Map.of("job", "demo/long-running", "build", number))).containsEntry("outcome", "not_running");
        assertThat(h.json("queue.get", Map.of("id", t.get("queueId")))).containsEntry("state", "started");
    }

    @Test
    @Order(9)
    void bigLogTail() {
        long bigBuild = findBigLogBuild();
        if (bigBuild < 0) {
            Map<String, Object> t = h.json("builds.trigger", Map.of("job", "demo/big-log", "parameters", Map.of("SIZE_MB", "100"),
                    "waitForStartSeconds", 40));
            bigBuild = (Long) t.get("build");
            assertThat(h.json("builds.get", Map.of("job", "demo/big-log", "build", bigBuild, "waitSeconds", 60)))
                    .containsEntry("result", "SUCCESS");
        }
        long t0 = System.nanoTime();
        Harness.Streamed tail = h.stream("logs.get", Map.of("job", "demo/big-log", "build", bigBuild, "tailLines", 5000));
        Duration took = Duration.ofNanos(System.nanoTime() - t0);
        assertThat(took).isLessThan(Duration.ofSeconds(30));
        assertThat(Long.parseLong(tail.header(GatewayHeaders.LOG_SIZE))).isGreaterThan(100L * Limits.MIB);
        assertThat(tail.body().length).isLessThanOrEqualTo(Limits.DEFAULT_LOG_CHUNK_BYTES);
        assertThat(tail.header(GatewayHeaders.TRUNCATED)).isEqualTo("true");
        assertThat(tail.text()).endsWith("Finished: SUCCESS\n").contains("BIG-LOG DONE");

        Harness.Streamed grep = h.stream("logs.get", Map.of("job", "demo/big-log", "build", bigBuild, "grep", "NEEDLE"));
        assertThat(grep.header(GatewayHeaders.TRUNCATED)).isEqualTo("true");
        assertThat(grep.text()).as("no gateway note inside the untrusted body").doesNotContain("[gateway]");
        assertThat(grep.header(LogsGetHandler.LOG_SCAN_START)).isNotNull();
        System.out.println("big-log tail took " + took.toMillis() + " ms");
    }

    private static long findBigLogBuild() {
        for (Map<String, Object> b : list(h.json("builds.list", Map.of("job", "demo/big-log", "limit", 20)), "builds")) {
            if (!"SUCCESS".equals(b.get("result"))) {
                continue;
            }
            long n = (Long) b.get("number");
            Harness.Streamed r = h.stream("logs.get", Map.of("job", "demo/big-log", "build", n, "start", 0, "maxBytes", 1024));
            if (Long.parseLong(r.header(GatewayHeaders.LOG_SIZE)) > 100L * Limits.MIB) {
                return n;
            }
        }
        return -1;
    }

    private static Map<String, Object> with(Map<String, Object> m, String k, Object v) {
        Map<String, Object> c = new LinkedHashMap<>(m);
        c.put(k, v);
        return c;
    }
}
