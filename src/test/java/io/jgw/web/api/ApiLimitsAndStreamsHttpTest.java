package io.jgw.web.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JournalEntry;
import io.jgw.core.Limits;
import io.jgw.core.OperationResult;
import io.jgw.core.VaultState;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

/** Step 7 (rate and concurrency limits), stream rendering, lock cancellation and deadlines. */
class ApiLimitsAndStreamsHttpTest extends ApiHttpTestBase {

    private static Limits limits(int triggers, int stops, int ops, int downloads, int operationTimeout) {
        return new Limits(5, operationTimeout, triggers, stops, ops, downloads, 64 * 1024, 20L << 20, 1L << 20, 600, 50);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).as("latch").isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ hourly limits

    @Test
    void triggersPerHourAreLimitedAndOnlyPassingCallsCount() {
        fake.limits(limits(2, 1, 4, 2, 30));
        assertError(authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/readonly\"}"), 403, "FORBIDDEN");
        assertError(authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/app\",\"bogus\":1}"), 400, "INVALID_ARGUMENT");
        assertThat(authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/app\"}").status()).isEqualTo(200);
        assertThat(authPostJson("/api/v1/builds/trigger", "{\"job\":\"platform/payments/main\"}").status()).isEqualTo(200);
        RawHttp.Response limited = authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/app\"}");
        JsonNode body = assertError(limited, 429, "RATE_LIMITED");
        assertThat(body.get("message").asString()).contains("builds.trigger");
        assertThat(Long.parseLong(limited.header("Retry-After"))).isBetween(3000L, 3600L);
        assertThat(UPSTREAM.calls("builds.trigger")).isEqualTo(2);
        // other operations are not affected; raising the limit applies to the next request
        assertThat(authGet("/api/v1/jobs/describe?job=team/app").status()).isEqualTo(200);
        fake.limits(limits(3, 1, 4, 2, 30));
        assertThat(authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/app\"}").status()).isEqualTo(200);
    }

    @Test
    void triggersRefusedInsideTheHandlerBeforeThePostDoNotConsumeTheBudget() {
        fake.limits(limits(1, 1, 4, 2, 30));
        // step-6 refusals (parameter checks, NOT_FOUND, UNSUPPORTED_OBJECT, constraint FORBIDDEN): no POST was sent
        UPSTREAM.behave("builds.trigger", (req, ctx) -> {
            throw GatewayException.invalidArgument("parameters.X", "The job has no parameter named 'X'.");
        });
        for (int i = 0; i < 3; i++) {
            assertError(authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/app\"}"), 400, "INVALID_ARGUMENT");
        }
        UPSTREAM.behave("builds.trigger", (req, ctx) -> {
            throw new GatewayException(ErrorCode.NOT_FOUND, "Job not found.", null, null);
        });
        assertError(authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/app\"}"), 404, "NOT_FOUND");
        // an error AFTER the POST was (or may have been) sent stays charged
        UPSTREAM.behave("builds.trigger", (req, ctx) -> {
            ctx.mutations().markSent();
            throw new GatewayException(ErrorCode.UPSTREAM_ERROR, "Jenkins returned HTTP 500.", null, null);
        });
        assertError(authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/app\"}"), 502, "UPSTREAM_ERROR");
        int handlerCalls = UPSTREAM.calls("builds.trigger");
        assertThat(handlerCalls).isEqualTo(5);
        // the budget of 1 is now used: refused before the handler, so nothing reaches the upstream
        assertError(authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/app\"}"), 429, "RATE_LIMITED");
        assertThat(UPSTREAM.calls("builds.trigger")).isEqualTo(handlerCalls);
    }

    @Test
    void stopOfABuildThatIsNotRunningDoesNotConsumeTheBudget() {
        fake.limits(limits(20, 1, 4, 2, 30));
        UPSTREAM.behave("builds.stop", (req, ctx) -> OperationResult.JsonResult.of(Map.of("outcome", "not_running")));
        for (int i = 0; i < 3; i++) {
            assertThat(authPostJson("/api/v1/builds/stop", "{\"job\":\"team/app\",\"build\":7}").status()).isEqualTo(200);
        }
        UPSTREAM.behave("builds.stop", (req, ctx) -> {
            ctx.mutations().markSent();
            return OperationResult.JsonResult.of(Map.of("outcome", "stop_requested"));
        });
        assertThat(authPostJson("/api/v1/builds/stop", "{\"job\":\"team/app\",\"build\":7}").status()).isEqualTo(200);
        assertError(authPostJson("/api/v1/builds/stop", "{\"job\":\"team/app\",\"build\":8}"), 429, "RATE_LIMITED");
        assertThat(UPSTREAM.calls("builds.stop")).isEqualTo(4);
    }

    @Test
    void stopsPerHourAreLimited() {
        fake.limits(limits(20, 1, 4, 2, 30));
        assertThat(authPostJson("/api/v1/builds/stop", "{\"job\":\"team/app\",\"build\":7}").status()).isEqualTo(200);
        assertError(authPostJson("/api/v1/builds/stop", "{\"job\":\"team/app\",\"build\":8}"), 429, "RATE_LIMITED");
        assertThat(UPSTREAM.calls("builds.stop")).isEqualTo(1);
        assertThat(authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/app\"}").status()).isEqualTo(200);
    }

    // ------------------------------------------------------------------ concurrency

    @Test
    void concurrentOperationsAreLimitedWithoutQueuing() {
        fake.limits(limits(20, 10, 1, 1, 30));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        UPSTREAM.behave("builds.get", (req, ctx) -> {
            entered.countDown();
            await(release);
            return OperationResult.JsonResult.of(Map.of("done", true));
        });
        CompletableFuture<RawHttp.Response> first = CompletableFuture.supplyAsync(
                () -> authGet("/api/v1/builds/describe?job=team/app"));
        await(entered);
        long start = System.nanoTime();
        assertError(authGet("/api/v1/jobs/describe?job=team/app"), 429, "RATE_LIMITED");
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).as("refused immediately").isLessThan(5000);
        // help and status are not operations and stay available
        assertThat(authGet("/api/v1/status").status()).isEqualTo(200);
        release.countDown();
        assertThat(first.join().status()).isEqualTo(200);
        assertThat(authGet("/api/v1/jobs/describe?job=team/app").status()).isEqualTo(200);
        assertThat(UPSTREAM.calls("jobs.get")).isEqualTo(1);
    }

    @Test
    void concurrentDownloadsAreLimitedSeparately() {
        fake.limits(limits(20, 10, 4, 1, 30));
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
        JsonNode body = assertError(authGet("/api/v1/builds/artifact?job=team/app&build=1&path=b.bin"), 429, "RATE_LIMITED");
        assertThat(body.get("message").asString()).contains("downloads");
        assertThat(authGet("/api/v1/jobs/describe?job=team/app").status()).isEqualTo(200);
        release.countDown();
        assertThat(first.join().status()).isEqualTo(200);
        assertThat(UPSTREAM.calls("artifacts.download")).isEqualTo(1);
    }

    // ------------------------------------------------------------------ streams

    @Test
    void logIsStreamedAsPlainTextWithGatewayHeaders() {
        UPSTREAM.behave("logs.get", (req, ctx) -> new OperationResult.StreamResult("text/html",
                Map.of("X-Gateway-Log-Size", "123", "X-Gateway-Log-More", "true", "X-Gateway-Truncated", "1\r\nSet-Cookie: a=b",
                        "X-Gateway-Request-Id", "spoofed"),
                null, -1, out -> out.write("line 1\nline 2\n".getBytes(StandardCharsets.UTF_8))));
        RawHttp.Response r = authGet("/api/v1/builds/log?job=team/app&build=3&tailLines=50");
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        assertThat(r.header("Content-Type")).isEqualToIgnoringCase("text/plain;charset=utf-8");
        assertThat(r.body()).isEqualTo("line 1\nline 2\n");
        assertThat(r.complete()).isTrue();
        assertThat(r.header("X-Gateway-Log-Size")).isEqualTo("123");
        assertThat(r.header("X-Gateway-Log-More")).isEqualTo("true");
        assertThat(r.header("X-Gateway-Truncated")).isEqualTo("1__Set-Cookie: a=b");
        assertThat(r.header("X-Gateway-Request-Id")).isNotEqualTo("spoofed").hasSize(36);
        assertThat(r.header("Content-Disposition")).isNull();
        assertSecurityHeaders(r);
    }

    @ParameterizedTest
    @ValueSource(strings = {"app.jar", "evil\"\r\nSet-Cookie: a=b.jar", "../../etc/passwd", "..\\..\\win.ini",
            "naïve résumé;x=y.txt", "‮txt.exe", "", "%0d%0a.bin", "a\"; filename*=UTF-8''x.sh",
            "\u0000\u0001.bin", "...", "x/", "😀.zip"})
    void artifactIsAnAttachmentWithASanitizedFileName(String name) {
        byte[] content = {1, 2, 3, 4};
        UPSTREAM.behave("artifacts.download", (req, ctx) -> new OperationResult.StreamResult("text/html",
                Map.of("X-Gateway-Artifact-Size", "4"), name, content.length, out -> out.write(content)));
        RawHttp.Response r = authGet("/api/v1/builds/artifact?job=team/app&build=3&path=x");
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        assertThat(r.header("Content-Type")).isEqualTo("application/octet-stream");
        assertThat(r.header("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(r.header("Content-Length")).isEqualTo("4");
        assertThat(r.bodyBytes()).containsExactly(content);
        assertThat(r.header("Set-Cookie")).isNull();
        String cd = r.header("Content-Disposition");
        assertThat(cd).startsWith("attachment; filename=\"");
        assertThat(cd.chars()).allMatch(c -> c >= 0x20 && c < 0x7F);
        String quoted = cd.substring("attachment; filename=\"".length(), cd.indexOf('"', "attachment; filename=\"".length()));
        assertThat(quoted).isNotBlank().doesNotContain("/", "\\", "\"", ";").doesNotStartWith(".");
        assertThat(r.headers().get("content-disposition")).hasSize(1);
    }

    @Test
    void streamFailureAfterCommitAbortsTheConnectionWithoutAppendingJson() {
        UPSTREAM.behave("artifacts.download", (req, ctx) -> new OperationResult.StreamResult("application/octet-stream",
                Map.of(), "big.bin", -1, out -> {
                    byte[] chunk = new byte[32 * 1024];
                    for (int i = 0; i < 8; i++) {
                        out.write(chunk);
                    }
                    out.flush();
                    throw new IOException("upstream connection reset");
                }));
        RawHttp.Response r = authGet("/api/v1/builds/artifact?job=team/app&build=3&path=big.bin");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.complete()).as("the transfer must look incomplete to the client").isFalse();
        assertThat(r.body()).doesNotContain("requestId", "UPSTREAM_ERROR", "<html");
        JournalEntry entry = lastEntry("artifacts.download");
        assertThat(entry.status()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
    }

    @Test
    void streamFailureBeforeAnyByteIsAJsonError() {
        UPSTREAM.behave("logs.get", (req, ctx) -> new OperationResult.StreamResult("text/plain", Map.of(), null, -1,
                out -> {
                    throw new IOException("failed early with " + FakeGateway.JENKINS_URL);
                }));
        JsonNode body = assertError(authGet("/api/v1/builds/log?job=team/app"), 502, "UPSTREAM_ERROR");
        assertThat(body.get("message").asString()).isEqualTo("The transfer failed.");
        UPSTREAM.behave("logs.get", (req, ctx) -> new OperationResult.StreamResult("text/plain", Map.of(), null, -1,
                out -> {
                    throw new GatewayException(ErrorCode.UNSUPPORTED_OBJECT, "No wfapi.", null, null);
                }));
        assertError(authGet("/api/v1/builds/log?job=team/app"), 422, "UNSUPPORTED_OBJECT");
    }

    @Test
    void artifactLargerThanTheLimitIsCutByTheGateway() {
        fake.limits(limits(20, 10, 4, 2, 30)); // artifactMaxBytes = 1 MiB
        UPSTREAM.behave("artifacts.download", (req, ctx) -> new OperationResult.StreamResult("application/octet-stream",
                Map.of(), "huge.bin", -1, out -> {
                    byte[] chunk = new byte[64 * 1024];
                    for (int i = 0; i < 40; i++) {
                        out.write(chunk);
                    }
                }));
        RawHttp.Response r = authGet("/api/v1/builds/artifact?job=team/app&build=3&path=huge.bin");
        assertThat(r.complete()).isFalse();
        assertThat(r.bodyBytes().length).isLessThanOrEqualTo(1 << 20);
        assertThat(lastEntry("artifacts.download").status()).isEqualTo(ErrorCode.LIMIT_EXCEEDED);
    }

    // ------------------------------------------------------------------ lock and deadline

    @Test
    void lockCancelsInFlightOperationsAndRefusesNewOnes() {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        UPSTREAM.behave("builds.get", (req, ctx) -> {
            ctx.cancellation().onCancel(cancelled::countDown);
            entered.countDown();
            await(cancelled);
            ctx.checkActive();
            return OperationResult.JsonResult.of(Map.of("unreachable", true));
        });
        CompletableFuture<RawHttp.Response> inFlightCall = CompletableFuture.supplyAsync(
                () -> authGet("/api/v1/builds/describe?job=team/app&waitSeconds=90"));
        await(entered);
        assertThat(inFlight.size()).isEqualTo(1);
        fake.state(VaultState.LOCKED);
        inFlight.onLock(); // what the vault does on lock
        assertError(inFlightCall.join(), 423, "VAULT_LOCKED");
        assertError(authGet("/api/v1/jobs/describe?job=team/app"), 423, "VAULT_LOCKED");
        assertThat(UPSTREAM.totalCalls()).isEqualTo(1);
        assertThat(inFlight.size()).isZero();
        assertThat(lastEntry("builds.get").status()).isEqualTo(ErrorCode.VAULT_LOCKED);
    }

    @Test
    void lockAfterTheTriggerPostWasSentTellsTheAgentItMayHaveBeenSent() {
        // case 1: the handler itself fails with VAULT_LOCKED after its POST went out
        UPSTREAM.behave("builds.trigger", (req, ctx) -> {
            ctx.mutations().markSent();
            throw GatewayException.vaultLocked();
        });
        RawHttp.Response r = authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/app\"}");
        assertError(r, 423, "VAULT_LOCKED");
        assertThat(json(r).get("hint").asString()).contains("may already have been sent").contains("builds.list");
        assertThat(lastEntry("builds.trigger").error()).contains("possibly sent");

        // case 2: the handler returns a result, but the vault locked meanwhile (the lock wins over a late result)
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        UPSTREAM.behave("builds.trigger", (req, ctx) -> {
            ctx.cancellation().onCancel(cancelled::countDown);
            ctx.mutations().markSent();
            entered.countDown();
            await(cancelled);
            return OperationResult.JsonResult.of(Map.of("job", "team/app", "outcome", "unknown"));
        });
        CompletableFuture<RawHttp.Response> call = CompletableFuture.supplyAsync(
                () -> authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/app\"}"));
        await(entered);
        inFlight.onLock();
        RawHttp.Response late = call.join();
        assertError(late, 423, "VAULT_LOCKED");
        assertThat(json(late).get("hint").asString()).contains("may already have been sent").contains("builds.list");
        assertThat(lastEntry("builds.trigger").error()).contains("possibly sent");

        // without a POST, a lock is the plain VAULT_LOCKED
        UPSTREAM.behave("builds.trigger", (req, ctx) -> {
            throw GatewayException.vaultLocked();
        });
        RawHttp.Response plain = authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/app\"}");
        assertError(plain, 423, "VAULT_LOCKED");
        assertThat(json(plain).get("hint").asString()).doesNotContain("may already have been sent");
        assertThat(lastEntry("builds.trigger").error()).doesNotContain("possibly sent");
    }

    @Test
    void repeatedSecretHitsPauseTheTokenButNotHelpAndStatus() {
        UPSTREAM.behave("jobs.get", (req, ctx) -> {
            throw GatewayException.secretInResponse();
        });
        for (int i = 0; i < SecretHitLimiter.MAX_HITS; i++) {
            RawHttp.Response r = authGet("/api/v1/jobs/describe?job=team/app");
            assertError(r, 502, "UPSTREAM_ERROR");
            assertThat(json(r).get("message").asString()).isEqualTo(GatewayException.UNEXPECTED_UPSTREAM_MESSAGE);
            assertThat(json(r).get("hint").isNull()).isTrue();
        }
        assertThat(lastEntry("jobs.get").error()).isEqualTo(GatewayException.SECRET_WITHHELD_JOURNAL_TEXT);
        int calls = UPSTREAM.totalCalls();
        RawHttp.Response paused = authGet("/api/v1/jobs/describe?job=team/app");
        assertError(paused, 429, "RATE_LIMITED");
        assertThat(json(paused).get("hint").asString()).contains("Contact the administrator");
        assertError(authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/app\"}"), 429, "RATE_LIMITED");
        assertThat(UPSTREAM.totalCalls()).as("a paused token reaches no handler").isEqualTo(calls);
        assertThat(authGet("/api/v1/help").status()).isEqualTo(200);
        assertThat(authGet("/api/v1/status").status()).isEqualTo(200);
        // another token is not affected
        assertThat(get("/api/v1/status", http.auth(FakeGateway.TOKEN2)).status()).isEqualTo(200);
        // a vault lock clears the pause
        secretHits.onLock();
        UPSTREAM.behave("jobs.get", (req, ctx) -> OperationResult.JsonResult.of(Map.of("fullName", "team/app")));
        assertThat(authGet("/api/v1/jobs/describe?job=team/app").status()).isEqualTo(200);
    }

    @Test
    void lockDuringStreamingAbortsTheTransfer() {
        CountDownLatch firstChunkSent = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        UPSTREAM.behave("artifacts.download", (req, ctx) -> {
            ctx.cancellation().onCancel(cancelled::countDown);
            return new OperationResult.StreamResult("application/octet-stream", Map.of(), "x.bin", -1, out -> {
                out.write(new byte[16 * 1024]);
                out.flush();
                firstChunkSent.countDown();
                await(cancelled);
                out.write(new byte[16 * 1024]); // the guarded stream refuses after cancellation
            });
        });
        CompletableFuture<RawHttp.Response> download = CompletableFuture.supplyAsync(
                () -> authGet("/api/v1/builds/artifact?job=team/app&build=1&path=x.bin"));
        await(firstChunkSent);
        inFlight.onLock();
        RawHttp.Response r = download.join();
        assertThat(r.complete()).isFalse();
        assertThat(r.body()).doesNotContain("requestId");
        assertThat(lastEntry("artifacts.download").status()).isEqualTo(ErrorCode.VAULT_LOCKED);
    }

    @Test
    void deadlineWatchdogTimesOutABlockedHandler() {
        fake.limits(limits(20, 10, 4, 2, 1)); // operation timeout 1 s
        UPSTREAM.behave("jobs.get", (req, ctx) -> {
            CountDownLatch cancelled = new CountDownLatch(1);
            ctx.cancellation().onCancel(cancelled::countDown);
            await(cancelled);
            ctx.checkActive();
            return OperationResult.JsonResult.of(Map.of());
        });
        long start = System.nanoTime();
        assertError(authGet("/api/v1/jobs/describe?job=team/app"), 504, "TIMEOUT");
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isBetween(800L, 8000L);
    }

    @Test
    void resultReturnedAfterTheWatchdogFiredIsStillDelivered() {
        fake.limits(limits(20, 10, 4, 2, 1));
        UPSTREAM.behave("builds.trigger", (req, ctx) -> {
            CountDownLatch cancelled = new CountDownLatch(1);
            ctx.cancellation().onCancel(cancelled::countDown);
            await(cancelled);
            return OperationResult.JsonResult.of(Map.of("outcome", "unknown", "queueId", 5));
        });
        RawHttp.Response r = authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/app\"}");
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        assertThat(json(r).get("result").get("outcome").asString()).isEqualTo("unknown");
    }

    private JournalEntry lastEntry(String operation) {
        // the journal entry is written right after the response; give the server thread a moment
        for (int i = 0; i < 100; i++) {
            JournalEntry found = fake.journal().stream().filter(e -> e.operation().equals(operation))
                    .reduce((a, b) -> b).orElse(null);
            if (found != null) {
                return found;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("no journal entry for " + operation + ": " + fake.journal());
    }
}
