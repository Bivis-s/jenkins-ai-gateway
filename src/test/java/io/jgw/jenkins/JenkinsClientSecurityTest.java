package io.jgw.jenkins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.Limits;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Origin, redirect, auth-header, status mapping, timeout and cancellation rules of the Jenkins client (AGENTS.md §2 invariants 5-8). */
class JenkinsClientSecurityTest {

    private FakeJenkins jenkins;
    private FakeJenkins other;
    private Harness h;

    @BeforeEach
    void setUp() throws Exception {
        jenkins = Fixtures.freestyle(FakeJenkins.http());
        other = FakeJenkins.http();
        other.onPrefix("GET", "/", ex -> FakeJenkins.respond(ex, 200, "application/json",
                Fixtures.freestyle("demo/freestyle-params", Fixtures.FREESTYLE_PARAMS)));
        h = new Harness(jenkins.baseUrl());
    }

    @AfterEach
    void tearDown() {
        h.close();
        jenkins.close();
        other.close();
    }

    private static final Map<String, String> JOB = Map.of("job", "demo/freestyle-params");

    @Test
    void sendsBasicAuthOnlyToConfiguredOrigin() {
        h.json("jobs.get", JOB);
        String expected = "Basic " + Base64.getEncoder().encodeToString(("gateway-test:" + Harness.JENKINS_TOKEN).getBytes());
        assertThat(jenkins.requests()).isNotEmpty().allSatisfy(r -> {
            assertThat(r.header("Authorization")).isEqualTo(expected);
            assertThat(r.header("Cookie")).isNull();
        });
        assertThat(other.requests()).isEmpty();
    }

    @Test
    void crossOriginRedirectIsNotFollowedAndNoCredentialsLeak() {
        jenkins.on("GET", Fixtures.FREESTYLE_PATH + "/api/json",
                FakeJenkins.redirect(302, other.baseUrl() + Fixtures.FREESTYLE_PATH + "/api/json"));
        GatewayException e = h.fail("jobs.get", JOB);
        assertThat(e.code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
        assertThat(e.getMessage()).doesNotContain(other.baseUrl()).doesNotContain(String.valueOf(other.port()));
        assertThat(other.requests()).isEmpty();
    }

    @Test
    void redirectToSameHostOtherPortOrSchemeIsRefused() {
        jenkins.on("GET", Fixtures.FREESTYLE_PATH + "/api/json",
                FakeJenkins.redirect(301, "https://127.0.0.1:" + jenkins.port() + "/x"));
        assertThat(h.fail("jobs.get", JOB).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
        jenkins.on("GET", Fixtures.FREESTYLE_PATH + "/api/json", FakeJenkins.redirect(307, "//127.0.0.1:" + other.port() + "/x"));
        assertThat(h.fail("jobs.get", JOB).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
        jenkins.on("GET", Fixtures.FREESTYLE_PATH + "/api/json",
                FakeJenkins.redirect(302, "http://user:pw@127.0.0.1:" + jenkins.port() + "/x"));
        assertThat(h.fail("jobs.get", JOB).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
        assertThat(other.requests()).isEmpty();
    }

    @Test
    void apiRequestsFollowNoRedirectEvenWithinTheOrigin() {
        jenkins.on("GET", Fixtures.FREESTYLE_PATH + "/api/json", FakeJenkins.redirect(302, "/moved/api/json"));
        jenkins.json("/moved/api/json", Fixtures.freestyle("demo/freestyle-params", Fixtures.FREESTYLE_PARAMS));
        GatewayException e = h.fail("jobs.get", JOB);
        assertThat(e.code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
        assertThat(e.getMessage()).doesNotContain("moved");
        assertThat(jenkins.requests()).extracting(FakeJenkins.Recorded::path)
                .containsExactly(Fixtures.FREESTYLE_PATH + "/api/json"); // the target is never requested
    }

    private static final String ARTIFACT = Fixtures.FREESTYLE_PATH + "/2/artifact/out/result.txt";
    private static final String ARTIFACT_DIR = Fixtures.FREESTYLE_PATH + "/2/artifact/";
    private static final Map<String, Object> DL = Map.of("job", "demo/freestyle-params", "build", "lastBuild",
            "path", "out/result.txt");

    @Test
    void sameOriginArtifactRedirectIsFollowedWithCredentials() {
        jenkins.on("GET", ARTIFACT, FakeJenkins.redirect(302, ARTIFACT_DIR + "moved/result.txt"));
        jenkins.on("GET", ARTIFACT_DIR + "moved/result.txt", ex -> FakeJenkins.respond(ex, 200, "application/octet-stream", "ok"));
        Harness.Streamed s = h.stream("artifacts.download", DL);
        assertThat(s.text()).isEqualTo("ok");
        assertThat(jenkins.requests()).extracting(FakeJenkins.Recorded::path).endsWith(ARTIFACT, ARTIFACT_DIR + "moved/result.txt");
        assertThat(jenkins.requests().getLast().header("Authorization")).startsWith("Basic ");
    }

    @Test
    void moreThanThreeArtifactRedirectsFail() {
        jenkins.on("GET", ARTIFACT, FakeJenkins.redirect(302, ARTIFACT_DIR + "r1"));
        jenkins.on("GET", ARTIFACT_DIR + "r1", FakeJenkins.redirect(302, ARTIFACT_DIR + "r2"));
        jenkins.on("GET", ARTIFACT_DIR + "r2", FakeJenkins.redirect(302, ARTIFACT_DIR + "r3"));
        jenkins.on("GET", ARTIFACT_DIR + "r3", FakeJenkins.redirect(302, ARTIFACT_DIR + "r4"));
        jenkins.on("GET", ARTIFACT_DIR + "r4", ex -> FakeJenkins.respond(ex, 200, "application/octet-stream", "ok"));
        GatewayException e = h.fail("artifacts.download", DL);
        assertThat(e.code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
        assertThat(jenkins.requests()).filteredOn(r -> r.path().startsWith(ARTIFACT_DIR)).hasSize(4); // + 3 followed
        assertThat(jenkins.requests()).noneMatch(r -> r.path().equals(ARTIFACT_DIR + "r4"));
    }

    @Test
    void exactlyThreeArtifactRedirectsAreFollowed() {
        jenkins.on("GET", ARTIFACT, FakeJenkins.redirect(302, ARTIFACT_DIR + "r1"));
        jenkins.on("GET", ARTIFACT_DIR + "r1", FakeJenkins.redirect(302, ARTIFACT_DIR + "r2"));
        jenkins.on("GET", ARTIFACT_DIR + "r2", FakeJenkins.redirect(302, ARTIFACT_DIR + "r3"));
        jenkins.on("GET", ARTIFACT_DIR + "r3", ex -> FakeJenkins.respond(ex, 200, "application/octet-stream", "ok"));
        assertThat(h.stream("artifacts.download", DL).text()).isEqualTo("ok");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/job/demo/job/other/2/artifact/x", "/job/demo/job/freestyle-params/2/artifactX",
            "/job/demo/job/freestyle-params/2/artifact/../../../credentials/", "/job/demo/job/freestyle-params/2/artifact/%2e%2e/x",
            "/job/demo/job/freestyle-params/2/artifact/a\\..\\b", "/whoAmI/api/json",
            "/job/demo/job/freestyle-params/2/artifact/%2e%2E/%2e%2e/config.xml"})
    void artifactRedirectOutsideTheArtifactPrefixIsRefused(String target) {
        jenkins.on("GET", ARTIFACT, FakeJenkins.redirect(302, target));
        jenkins.onPrefix("GET", "/whoAmI", ex -> FakeJenkins.respond(ex, 200, "application/json", "{}"));
        jenkins.onPrefix("GET", "/job/demo/job/other", ex -> FakeJenkins.respond(ex, 200, "application/octet-stream", "x"));
        GatewayException e = h.fail("artifacts.download", DL);
        assertThat(e.code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
        assertThat(jenkins.requests()).extracting(FakeJenkins.Recorded::path).endsWith(ARTIFACT); // target never requested
    }

    @Test
    void statusMapping() {
        jenkins.on("GET", Fixtures.FREESTYLE_PATH + "/api/json", ex -> FakeJenkins.respond(ex, 401, "text/html", "no",
                "WWW-Authenticate", "Basic realm=\"Jenkins\""));
        assertThat(h.fail("jobs.get", JOB).code()).isEqualTo(ErrorCode.UPSTREAM_AUTH);
        jenkins.on("GET", Fixtures.FREESTYLE_PATH + "/api/json", ex -> FakeJenkins.respond(ex, 403, "text/html", "denied"));
        assertThat(h.fail("jobs.get", JOB).code()).isEqualTo(ErrorCode.UPSTREAM_AUTH);
        jenkins.on("GET", Fixtures.FREESTYLE_PATH + "/api/json", ex -> FakeJenkins.respond(ex, 404, "text/html", "nope"));
        assertThat(h.fail("jobs.get", JOB).code()).isEqualTo(ErrorCode.NOT_FOUND);
        jenkins.on("GET", Fixtures.FREESTYLE_PATH + "/api/json", ex -> FakeJenkins.respond(ex, 500, "text/html",
                "Oops! java.lang.NullPointerException at " + jenkins.baseUrl()));
        GatewayException e = h.fail("jobs.get", JOB);
        assertThat(e.code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
        assertThat(e.getMessage()).doesNotContain("Oops");
        jenkins.on("GET", Fixtures.FREESTYLE_PATH + "/api/json", ex -> FakeJenkins.respond(ex, 200, "application/json", "{not json"));
        assertThat(h.fail("jobs.get", JOB).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
    }

    @Test
    void hugeJsonBodyIsRefused() {
        jenkins.on("GET", Fixtures.FREESTYLE_PATH + "/api/json", ex -> {
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, 0);
            try (var out = ex.getResponseBody()) {
                out.write("{\"fullName\":\"demo/freestyle-params\",\"description\":\"".getBytes());
                byte[] chunk = "x".repeat(1 << 20).getBytes();
                for (int i = 0; i < 20; i++) {
                    out.write(chunk);
                }
                out.write("\"}".getBytes());
            }
        });
        assertThat(h.fail("jobs.get", JOB).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
    }

    @Test
    void fullNameCaseMismatchIsNotFound() {
        // Jenkins resolves top-level names case-insensitively: DEMO/freestyle-params answers with demo/...
        jenkins.json("/job/DEMO/job/freestyle-params/api/json", Fixtures.freestyle("demo/freestyle-params", Fixtures.FREESTYLE_PARAMS));
        h.rules(io.jgw.core.AllowRule.of("DEMO/**", true, true, true));
        GatewayException e = h.fail("jobs.get", Map.of("job", "DEMO/freestyle-params"));
        assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
        e = h.fail("builds.trigger", Map.of("job", "DEMO/freestyle-params"));
        assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    /** Every job-addressed operation with the parameters it needs besides the job. */
    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> jobAddressedOperations() {
        return java.util.stream.Stream.of(
                org.junit.jupiter.params.provider.Arguments.of("jobs.get", Map.of()),
                org.junit.jupiter.params.provider.Arguments.of("jobs.list", Map.of()),
                org.junit.jupiter.params.provider.Arguments.of("builds.list", Map.of()),
                org.junit.jupiter.params.provider.Arguments.of("builds.get", Map.of("build", "2")),
                org.junit.jupiter.params.provider.Arguments.of("builds.trigger", Map.of()),
                org.junit.jupiter.params.provider.Arguments.of("builds.stop", Map.of("build", 2)),
                org.junit.jupiter.params.provider.Arguments.of("logs.get", Map.of("build", "2")),
                org.junit.jupiter.params.provider.Arguments.of("artifacts.list", Map.of("build", "2")),
                org.junit.jupiter.params.provider.Arguments.of("artifacts.download", Map.of("build", "2", "path", "out/result.txt")),
                org.junit.jupiter.params.provider.Arguments.of("tests.get", Map.of("build", "2")),
                org.junit.jupiter.params.provider.Arguments.of("stages.list", Map.of("build", "2")),
                org.junit.jupiter.params.provider.Arguments.of("stages.log", Map.of("build", "2", "stage", "6")));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("jobAddressedOperations")
    void fullNameMismatchStopsEveryJobAddressedOperationAfterTheFirstRequest(String op, Map<String, Object> extra) {
        // case: Jenkins resolves DEMO/... case-insensitively; alias: Jenkins answers for a different item name
        String target = Fixtures.job("demo/freestyle-params", "com.cloudbees.hudson.plugins.folder.Folder",
                "\"buildable\":true,\"jobs\":[],\"property\":[{}]");
        String[][] cases = {{"DEMO/freestyle-params", "/job/DEMO/job/freestyle-params"},
                {"demo/old-name", "/job/demo/job/old-name"}};
        for (String[] c : cases) {
            jenkins.clearRequests();
            // everything below the requested path would answer, so only the gateway's own check can stop the call
            jenkins.onPrefix("GET", c[1] + "/", ex -> FakeJenkins.respond(ex, 200, "application/json",
                    ex.getRequestURI().getRawPath().endsWith(c[1] + "/api/json") ? target : "{\"number\":2}"));
            jenkins.onPrefix("POST", c[1] + "/", ex -> FakeJenkins.respond(ex, 200, "text/plain", ""));
            jenkins.on("GET", "/crumbIssuer/api/json", ex -> FakeJenkins.respond(ex, 200, "application/json",
                    "{\"crumb\":\"c\",\"crumbRequestField\":\"Jenkins-Crumb\"}"));
            h.rules(io.jgw.core.AllowRule.of(c[0].substring(0, c[0].indexOf('/')) + "/**", true, true, true),
                    io.jgw.core.AllowRule.of(c[0].substring(0, c[0].indexOf('/')), true, true, true));
            Map<String, Object> params = new java.util.LinkedHashMap<>(extra);
            if (op.equals("jobs.list")) {
                params.put("folder", c[0]);
            } else {
                params.put("job", c[0]);
            }
            GatewayException e = h.fail(op, params);
            assertThat(e.code()).as(op + " " + c[0]).isIn(ErrorCode.NOT_FOUND, ErrorCode.INVALID_ARGUMENT);
            assertThat(jenkins.requests()).as(op + " " + c[0]).hasSize(1);
            assertThat(jenkins.requests().getFirst().path()).isEqualTo(c[1] + "/api/json");
            assertThat(jenkins.requests("POST")).isEmpty();
        }
    }

    @Test
    void responseHeadersAndCookiesAreNotPropagated() {
        jenkins.on("GET", Fixtures.FREESTYLE_PATH + "/api/json", ex -> FakeJenkins.respond(ex, 200, "application/json",
                Fixtures.freestyle("demo/freestyle-params", Fixtures.FREESTYLE_PARAMS),
                "Set-Cookie", "JSESSIONID=abc; Path=/", "X-Jenkins", "2.580.2", "X-Evil", "1"));
        h.json("jobs.get", JOB);
        h.json("jobs.get", JOB);
        assertThat(jenkins.requests()).allSatisfy(r -> assertThat(r.header("Cookie")).isNull());
        String serialized = new String(Json.toBytes(h.json("jobs.get", JOB)));
        assertThat(serialized).doesNotContain("X-Evil").doesNotContain("JSESSIONID").doesNotContain("2.580.2");
    }

    @Test
    void slowJenkinsTimesOut() {
        h.limits = Harness.limits(1, Limits.DEFAULT_LOG_CHUNK_BYTES, Limits.DEFAULT_LOG_SCAN_BYTES, Limits.DEFAULT_ARTIFACT_MAX_BYTES);
        jenkins.on("GET", Fixtures.FREESTYLE_PATH + "/api/json", ex -> {
            Thread.sleep(4000);
            FakeJenkins.respond(ex, 200, "application/json", "{}");
        });
        long t0 = System.nanoTime();
        assertThat(h.fail("jobs.get", JOB).code()).isEqualTo(ErrorCode.TIMEOUT);
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(3));
    }

    @Test
    void slowBodyIsAbortedAtDeadline() {
        h.limits = Harness.limits(1, Limits.DEFAULT_LOG_CHUNK_BYTES, Limits.DEFAULT_LOG_SCAN_BYTES, Limits.DEFAULT_ARTIFACT_MAX_BYTES);
        jenkins.on("GET", Fixtures.FREESTYLE_PATH + "/api/json", ex -> {
            ex.sendResponseHeaders(200, 0);
            var out = ex.getResponseBody();
            out.write("{\"fullName\":".getBytes());
            out.flush();
            Thread.sleep(5000);
            out.write("\"demo/freestyle-params\"}".getBytes());
            out.close();
        });
        long t0 = System.nanoTime();
        assertThat(h.fail("jobs.get", JOB).code()).isEqualTo(ErrorCode.TIMEOUT);
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(4));
    }

    @Test
    void cancellationAbortsInFlightRequest() throws Exception {
        jenkins.on("GET", Fixtures.FREESTYLE_PATH + "/api/json", ex -> {
            Thread.sleep(10_000);
            FakeJenkins.respond(ex, 200, "application/json", "{}");
        });
        CompletableFuture<Throwable> f = CompletableFuture.supplyAsync(() -> {
            try {
                h.call("jobs.get", JOB);
                return null;
            } catch (Throwable t) {
                return t;
            }
        });
        Thread.sleep(300);
        long t0 = System.nanoTime();
        h.cancellation.cancel();
        Throwable t = f.get(5, TimeUnit.SECONDS);
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(2));
        assertThat(t).isInstanceOf(GatewayException.class);
        assertThat(((GatewayException) t).code()).isEqualTo(ErrorCode.VAULT_LOCKED);
    }

    @Test
    void connectionRefusedIsUpstreamError() {
        int port = jenkins.port();
        jenkins.close();
        h.endpoint = Harness.endpoint("http://127.0.0.1:" + port, null);
        assertThat(h.fail("jobs.get", JOB).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
    }

    @Test
    void destroyedEndpointMeansVaultLocked() {
        h.endpoint.destroy();
        assertThat(h.fail("jobs.get", JOB).code()).isEqualTo(ErrorCode.VAULT_LOCKED);
        assertThat(jenkins.requests()).isEmpty();
    }

    @Test
    void plainHttpRequiresExplicitFlag() {
        assertThatThrownBy(() -> new JenkinsEndpoint(URI.create(jenkins.baseUrl()), "u", Harness.JENKINS_TOKEN.toCharArray(), null, false))
                .isInstanceOf(GatewayException.class);
        // and the session refuses to send to http even if a URI slipped through
        JenkinsEndpoint ok = Harness.endpoint(jenkins.baseUrl(), null);
        JenkinsSession s = h.factory.session(ok, Limits.defaults(), Instant.now().plusSeconds(5), h.cancellation, null);
        assertThat(s.getJsonIfFound("/nope/api/json")).isEmpty(); // allowed because the flag is set
    }

    @Test
    void connectionTesterReportsSafeMessages() {
        JenkinsConnectionTester tester = new JenkinsConnectionTester(h.factory);
        jenkins.on("GET", "/whoAmI/api/json", ex -> FakeJenkins.respond(ex, 200, "application/json",
                "{\"name\":\"gateway-test\",\"authenticated\":true,\"anonymous\":false}", "X-Jenkins", "2.580.2"));
        JenkinsConnectionTester.Result ok = tester.test(h.endpoint, Limits.defaults());
        assertThat(ok.ok()).isTrue();
        assertThat(ok.jenkinsVersion()).isEqualTo("2.580.2");

        jenkins.on("GET", "/whoAmI/api/json", ex -> FakeJenkins.respond(ex, 401, "text/html", "x"));
        JenkinsConnectionTester.Result auth = tester.test(h.endpoint, Limits.defaults());
        assertThat(auth.ok()).isFalse();
        assertThat(auth.message()).contains("rejected").doesNotContain("127.0.0.1").doesNotContain(Harness.JENKINS_TOKEN);

        jenkins.on("GET", "/whoAmI/api/json", FakeJenkins.redirect(302, other.baseUrl() + "/login"));
        JenkinsConnectionTester.Result redirect = tester.test(h.endpoint, Limits.defaults());
        assertThat(redirect.ok()).isFalse();
        assertThat(redirect.message()).contains("different origin");
        assertThat(other.requests()).isEmpty();

        int port = other.port();
        other.close();
        JenkinsConnectionTester.Result down = tester.test(Harness.endpoint("http://127.0.0.1:" + port, null), Limits.defaults());
        assertThat(down.ok()).isFalse();
        assertThat(down.message()).contains("Cannot connect");
    }
}
