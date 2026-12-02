package io.jgw.web.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.AllowRule;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JournalEntry;
import io.jgw.core.Limits;
import io.jgw.core.OperationResult;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

/**
 * {@code logs.download} through the real pipeline (decision D11): steps 1-5 and 7 before any upstream call, the
 * attachment rendering, the download slot and time budget, the secret-hit answer and the journal record. The handler
 * itself (two reads of Jenkins' {@code consoleText}) is tested against a fake Jenkins in
 * {@code io.jgw.jenkins.LogsDownloadTest}.
 */
class ApiLogsDownloadHttpTest extends ApiHttpTestBase {

    private static final String ROUTE = "/api/v1/builds/log-file";
    private static final String ID = "logs.download";
    private static final byte[] RAW = "\u001B[32mok\u001B[0m\r\n\u0007bell \u202Ehidden\n".getBytes(StandardCharsets.UTF_8);

    private static Limits limits(int downloads) {
        return new Limits(5, 30, 20, 10, 4, downloads, 64 * 1024, 20L << 20, 1L << 20, 600, 50);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).as("latch").isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static OperationResult.StreamResult log(byte[] body) {
        return new OperationResult.StreamResult("application/octet-stream", Map.of(), "team__app_7_console.log",
                body.length, out -> out.write(body));
    }

    // ------------------------------------------------------------------ success and rendering

    @Test
    void theLogIsARawAttachmentWithoutJenkinsOrMetadataHeaders() {
        UPSTREAM.behave(ID, (req, ctx) -> log(RAW));
        RawHttp.Response r = authGet(ROUTE + "?job=team/app&build=7");
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        assertThat(r.bodyBytes()).containsExactly(RAW);
        assertThat(r.complete()).isTrue();
        assertThat(r.header("Content-Type")).isEqualTo("application/octet-stream");
        assertThat(r.header("Content-Length")).isEqualTo(Integer.toString(RAW.length));
        assertThat(r.header("Content-Disposition")).isEqualTo("attachment; filename=\"team__app_7_console.log\"");
        assertThat(r.headers().keySet()).filteredOn(h -> h.startsWith("x-gateway-")).containsExactly("x-gateway-request-id");
        assertSecurityHeaders(r);
        // the operation's own job and build reached the handler, with the download time budget
        FakeUpstream.Call call = UPSTREAM.received.getFirst();
        assertThat(call.request().job()).hasValueSatisfying(j -> assertThat(j.fullName()).isEqualTo("team/app"));
        assertThat(call.request().build()).hasValueSatisfying(b -> assertThat(b.pathSegment()).isEqualTo("7"));
        assertThat(Duration.between(Instant.now(), call.context().deadline()).getSeconds()).isBetween(590L, 600L);
    }

    @Test
    void theBuildDefaultsToLastBuild() {
        assertThat(authGet(ROUTE + "?job=team/app").status()).isEqualTo(200);
        assertThat(UPSTREAM.received.getFirst().request().build())
                .hasValueSatisfying(b -> assertThat(b.pathSegment()).isEqualTo("lastBuild"));
    }

    @Test
    void theJournalRecordNamesTheCallButHoldsNoLogText() {
        UPSTREAM.behave(ID, (req, ctx) -> log("SECRET-LOOKING build output line\n".getBytes(StandardCharsets.UTF_8)));
        assertThat(authGet(ROUTE + "?job=team/app&build=7").status()).isEqualTo(200);
        JournalEntry e = lastEntry();
        assertThat(e.source()).isNotEqualTo(JournalEntry.SOURCE_UI);
        assertThat(e.job()).isEqualTo("team/app");
        assertThat(e.build()).isEqualTo("7");
        assertThat(e.status()).isNull();
        assertThat(e.error()).isNull();
        assertThat(e.sensitive()).isNull();
        assertThat(e.toString()).doesNotContain("build output");
    }

    // ------------------------------------------------------------------ refusals before any upstream call

    @Test
    void aDisabledOperationIsRefusedEvenWhenLogsGetIsEnabled() {
        fake.disable(ID);
        JsonNode body = assertError(authGet(ROUTE + "?job=team/app&build=7"), 403, "FORBIDDEN");
        assertThat(body.get("message").asString()).contains(ID);
        assertThat(UPSTREAM.totalCalls()).isZero();
        // the reverse: logs.download alone does not need logs.get
        fake.enabled(ID);
        assertThat(authGet(ROUTE + "?job=team/app&build=7").status()).isEqualTo(200);
        assertError(authGet("/api/v1/builds/log?job=team/app&build=7"), 403, "FORBIDDEN");
        assertThat(UPSTREAM.calls("logs.get")).isZero();
    }

    @Test
    void missingOrInvalidTokensAreRefused() {
        assertError(get(ROUTE + "?job=team/app"), 401, "UNAUTHORIZED");
        assertError(get(ROUTE + "?job=team/app", http.auth(FakeGateway.UNKNOWN_TOKEN)), 401, "UNAUTHORIZED");
        assertError(get(ROUTE + "?job=team/app&access_token=" + FakeGateway.TOKEN), 401, "UNAUTHORIZED");
        assertError(get(ROUTE + "?job=team/app", "Cookie: token=" + FakeGateway.TOKEN), 401, "UNAUTHORIZED");
        assertThat(UPSTREAM.totalCalls()).isZero();
    }

    @Test
    void jobsOutsideTheAllowlistOrWithoutReadAreForbidden() {
        assertError(authGet(ROUTE + "?job=other/secret"), 403, "FORBIDDEN");
        assertError(authGet(ROUTE + "?job=team/secret"), 403, "FORBIDDEN"); // exclusion rule
        assertError(authGet(ROUTE + "?job=platform/payments"), 403, "FORBIDDEN"); // folder above a rule
        fake.rules(AllowRule.exclude("team/app"), AllowRule.of("team/other", true, true, true));
        JsonNode body = assertError(authGet(ROUTE + "?job=team/app"), 403, "FORBIDDEN");
        assertThat(body.get("message").asString()).contains("'read'");
        assertThat(UPSTREAM.totalCalls()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"team/app/../../other/secret", "team/app/%2e%2e/%2e%2e/other/secret", "team%2Fapp%2F..",
            "team//app", "/team/app", "team/app/", "Team/App", "team/./app", "team%5Capp", "team/app%00",
            "team/app%0d%0aX-Injected:%201", "https://jenkins.secret-host.example/job/team/job/app/", "..", "*"})
    void pathTricksInTheJobNeverReachTheHandler(String rawJob) {
        fake.rules(AllowRule.of("team/app", true, true, true));
        RawHttp.Response r = authGet(ROUTE + "?job=" + rawJob);
        assertThat(r.status()).as(rawJob + " -> " + r.raw()).isIn(400, 403);
        assertNoLeak(r);
        assertThat(UPSTREAM.totalCalls()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "abc", "lastbuild", "7/../8", "7%2F..%2F8", "lastBuild/consoleText", "99999999999",
            "1e3", "%20"})
    void invalidBuildValuesAreRejected(String rawBuild) {
        JsonNode body = assertError(authGet(ROUTE + "?job=team/app&build=" + rawBuild), 400, "INVALID_ARGUMENT");
        assertThat(body.get("field").asString()).isIn("build", "query");
        assertThat(UPSTREAM.totalCalls()).isZero();
    }

    @Test
    void unknownRepeatedAndForeignParametersAreRejected() {
        String[] queries = {"job=team/app&path=a.log", "job=team/app&tailLines=10", "job=team/app&grep=ERROR",
                "job=team/app&start=0", "job=team/app&job=team/readonly", "job=team/app&build=1&build=2", "build=1",
                "job="};
        for (String q : queries) {
            assertError(authGet(ROUTE + "?" + q), 400, "INVALID_ARGUMENT");
        }
        RawHttp.Response withBody = http.send("GET", ROUTE + "?job=team/app",
                "{\"job\":\"team/app\"}".getBytes(StandardCharsets.UTF_8), http.auth(FakeGateway.TOKEN),
                "Content-Type: application/json");
        assertError(withBody, 400, "INVALID_ARGUMENT");
        assertThat(UPSTREAM.totalCalls()).isZero();
    }

    @Test
    void otherMethodsAre405OfThisOperation() {
        RawHttp.Response post = authPostJson(ROUTE, "{\"job\":\"team/app\"}");
        assertError(post, 405, "INVALID_ARGUMENT");
        assertThat(post.header("Allow")).isEqualTo("GET");
        RawHttp.Response delete = http.send("DELETE", ROUTE + "?job=team/app", null, http.auth(FakeGateway.TOKEN));
        assertThat(delete.status()).isEqualTo(405);
        // near misses of the route are not this operation
        assertError(authGet("/api/v1/builds/log-file/?job=team/app"), 404, "NOT_FOUND");
        assertError(authGet("/api/v1/builds/Log-File?job=team/app"), 404, "NOT_FOUND");
        assertError(authGet("/api/v1/builds/log%2Dfile?job=team/app"), 404, "NOT_FOUND");
        assertThat(UPSTREAM.totalCalls()).isZero();
    }

    @Test
    void aTakenDownloadSlotRefusesTheCallWithoutContactingJenkins() {
        fake.limits(limits(1));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        UPSTREAM.behave("artifacts.download", (req, ctx) -> {
            entered.countDown();
            await(release);
            return new OperationResult.StreamResult("application/octet-stream", Map.of(), "a.bin", 1, out -> out.write(7));
        });
        CompletableFuture<RawHttp.Response> first = CompletableFuture.supplyAsync(
                () -> authGet("/api/v1/builds/artifact?job=team/app&build=1&path=a.bin"));
        await(entered);
        JsonNode body = assertError(authGet(ROUTE + "?job=team/app&build=1"), 429, "RATE_LIMITED");
        assertThat(body.get("message").asString()).contains("downloads");
        assertThat(UPSTREAM.calls(ID)).isZero();
        // an ordinary read still has an operation slot
        assertThat(authGet("/api/v1/jobs/describe?job=team/app").status()).isEqualTo(200);
        release.countDown();
        assertThat(first.join().status()).isEqualTo(200);
        assertThat(authGet(ROUTE + "?job=team/app&build=1").status()).isEqualTo(200);
        assertThat(UPSTREAM.calls(ID)).isEqualTo(1);
    }

    // ------------------------------------------------------------------ secrets, limits, aborts

    /** C16: a withheld log is answered exactly like any other unexpected upstream response. */
    @Test
    void aWithheldLogLooksLikeAnyUpstreamFailureAndCountsAsASecretHit() {
        UPSTREAM.behave(ID, (req, ctx) -> {
            throw GatewayException.unexpectedUpstream(new IOException("boom"));
        });
        JsonNode failure = assertError(authGet(ROUTE + "?job=team/app&build=7"), 502, "UPSTREAM_ERROR");
        UPSTREAM.behave(ID, (req, ctx) -> {
            throw GatewayException.secretInResponse();
        });
        RawHttp.Response r = authGet(ROUTE + "?job=team/app&build=7");
        JsonNode withheld = assertError(r, 502, "UPSTREAM_ERROR");
        assertThat(withheld.get("message")).isEqualTo(failure.get("message"));
        assertThat(withheld.get("hint")).isEqualTo(failure.get("hint"));
        assertThat(withheld.get("field")).isEqualTo(failure.get("field"));
        assertThat(r.header("Content-Disposition")).isNull();
        assertThat(lastEntry().error()).isEqualTo(GatewayException.SECRET_WITHHELD_JOURNAL_TEXT);
        for (int i = 1; i < SecretHitLimiter.MAX_HITS; i++) {
            assertError(authGet(ROUTE + "?job=team/app&build=7"), 502, "UPSTREAM_ERROR");
        }
        int calls = UPSTREAM.totalCalls();
        assertError(authGet(ROUTE + "?job=team/app&build=7"), 429, "RATE_LIMITED");
        assertThat(UPSTREAM.totalCalls()).isEqualTo(calls);
    }

    /** A secret found in the second read after bytes were sent: the connection is cut and it counts as a hit. */
    @Test
    void aSecretInTheSecondReadCutsTheConnectionAndCountsAsAHit() {
        UPSTREAM.behave(ID, (req, ctx) -> new OperationResult.StreamResult("application/octet-stream", Map.of(),
                "team__app_7_console.log", 512 * 1024, out -> {
                    out.write(new byte[256 * 1024]);
                    out.flush();
                    throw GatewayException.secretInResponse();
                }));
        for (int i = 0; i < SecretHitLimiter.MAX_HITS; i++) {
            RawHttp.Response r = authGet(ROUTE + "?job=team/app&build=7");
            assertThat(r.status()).isEqualTo(200);
            assertThat(r.complete()).as("the transfer must look incomplete").isFalse();
            assertThat(r.body()).doesNotContain("requestId", "UPSTREAM_ERROR");
        }
        assertThat(lastEntry().error()).contains(GatewayException.SECRET_WITHHELD_JOURNAL_TEXT);
        assertThat(lastEntry().status()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
        assertError(authGet(ROUTE + "?job=team/app&build=7"), 429, "RATE_LIMITED");
    }

    @Test
    void theGatewayCutsABodyLargerThanTheArtifactSizeLimit() {
        fake.limits(limits(2)); // artifactMaxBytes = 1 MiB
        UPSTREAM.behave(ID, (req, ctx) -> new OperationResult.StreamResult("application/octet-stream", Map.of(),
                "x.log", -1, out -> {
                    byte[] chunk = new byte[64 * 1024];
                    for (int i = 0; i < 40; i++) {
                        out.write(chunk);
                    }
                }));
        RawHttp.Response r = authGet(ROUTE + "?job=team/app&build=7");
        assertThat(r.complete()).isFalse();
        assertThat(r.bodyBytes().length).isLessThanOrEqualTo(1 << 20);
        assertThat(lastEntry().status()).isEqualTo(ErrorCode.LIMIT_EXCEEDED);
    }

    @Test
    void aLimitRefusalBeforeTheTransferIsJson() {
        UPSTREAM.behave(ID, (req, ctx) -> {
            throw new GatewayException(ErrorCode.LIMIT_EXCEEDED, "The build log is larger than the gateway's artifact "
                    + "size limit.", null, "Use logs.get.");
        });
        assertError(authGet(ROUTE + "?job=team/app&build=7"), 413, "LIMIT_EXCEEDED");
        assertThat(lastEntry().status()).isEqualTo(ErrorCode.LIMIT_EXCEEDED);
    }

    private JournalEntry lastEntry() {
        for (int i = 0; i < 100; i++) {
            JournalEntry found = fake.journal().stream().filter(e -> e.operation().equals(ID)).reduce((a, b) -> b)
                    .orElse(null);
            if (found != null) {
                return found;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("no journal entry for " + ID + ": " + fake.journal());
    }
}
