package io.jgw.jenkins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.jgw.core.AllowRule;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JobName;
import io.jgw.core.Limits;
import io.jgw.core.OperationResult;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@code logs.download} against a fake Jenkins (decision D11): the complete {@code consoleText} of one build, raw, in
 * two reads (scan and count, then copy exactly the counted bytes), with the artifact size limit, the call's deadline,
 * no redirects and no Jenkins headers. Every refusal also asserts which requests Jenkins did NOT get.
 */
class LogsDownloadTest {

    static final String CONSOLE = Fixtures.FREESTYLE_PATH + "/2/consoleText";
    static final String ESC = "\u001B";
    /** ANSI colours, a console-note-like sequence, CR, BEL, NUL, a bidi override, a zero-width space and a long line. */
    static final String NASTY = ESC + "[32mgreen" + ESC + "[0m\r\n" + ESC + "[8mha:////AAAA" + ESC + "[0mnote\n"
            + "bell\u0007 nul\u0000 bidi\u202Etxt.exe zero\u200Bwidth\n" + "L".repeat(10_000) + "\n";

    private FakeJenkins jenkins;
    private Harness h;

    @BeforeEach
    void setUp() throws Exception {
        jenkins = Fixtures.freestyle(FakeJenkins.http());
        jenkins.logState(Fixtures.FREESTYLE_PATH + "/2", false); // a finished build unless a test says otherwise
        h = new Harness(jenkins.baseUrl());
    }

    @AfterEach
    void tearDown() {
        h.close();
        jenkins.close();
    }

    private static Map<String, Object> dl(String build) {
        return Map.of("job", "demo/freestyle-params", "build", build);
    }

    /** Serves the given bodies to successive requests (the last one again after that). */
    private static FakeJenkins.Handler reads(boolean chunked, byte[]... bodies) {
        AtomicInteger n = new AtomicInteger();
        return ex -> {
            byte[] body = bodies[Math.min(n.getAndIncrement(), bodies.length - 1)];
            ex.getResponseHeaders().set("Content-Type", "text/plain;charset=utf-8");
            ex.getResponseHeaders().set("X-Jenkins", "2.580.2");
            ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"evil.sh\"");
            ex.getResponseHeaders().set("Set-Cookie", "JSESSIONID=abc");
            ex.getResponseHeaders().set("X-Gateway-Truncated", "spoofed");
            ex.sendResponseHeaders(200, body.length == 0 ? -1 : chunked ? 0 : body.length);
            if (body.length > 0) {
                try (OutputStream out = ex.getResponseBody()) {
                    for (int off = 0; off < body.length; off += 7_777) { // odd chunk sizes, unlike the gateway buffer
                        out.write(body, off, Math.min(7_777, body.length - off));
                    }
                }
            }
        };
    }

    private static byte[] bigLog(int bytes) {
        byte[] b = new byte[bytes];
        byte[] nasty = NASTY.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < bytes; i++) {
            b[i] = nasty[i % nasty.length];
        }
        return b;
    }

    private List<FakeJenkins.Recorded> consoleRequests() {
        return jenkins.requests().stream().filter(r -> r.path().endsWith("/consoleText")).toList();
    }

    private record Written(OperationResult.StreamResult result, byte[] body, Throwable failure) {
    }

    /** Calls the handler and writes the body, keeping a runtime failure of the body writer too. */
    private Written write(Map<String, Object> params) {
        OperationResult r = h.call("logs.download", params);
        assertThat(r).isInstanceOf(OperationResult.StreamResult.class);
        OperationResult.StreamResult sr = (OperationResult.StreamResult) r;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Throwable failure = catchThrowable(() -> sr.body().writeTo(out));
        return new Written(sr, out.toByteArray(), failure);
    }

    // ------------------------------------------------------------------ success

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theCompleteLogIsReturnedRawAndExactly(boolean chunked) {
        // larger than the log chunk limit (64 KiB) and than several read buffers
        byte[] log = bigLog(5 * Limits.DEFAULT_LOG_CHUNK_BYTES + 123);
        jenkins.on("GET", CONSOLE, reads(chunked, log));
        Written w = write(dl("lastBuild"));
        assertThat(w.failure()).isNull();
        assertThat(w.body()).isEqualTo(log);
        assertThat(new String(w.body(), StandardCharsets.UTF_8)).contains(ESC + "[32m", "\u0007", "\u0000", "\u202E",
                "\u200B", "\r\n", "L".repeat(10_000));
        assertThat(w.result().contentType()).isEqualTo("application/octet-stream");
        assertThat(w.result().contentLength()).isEqualTo(log.length);
        assertThat(w.result().attachmentName()).isEqualTo("demo__freestyle-params_2_console.log");
        // no Jenkins header reaches the agent, not even one named like a gateway header
        assertThat(w.result().gatewayHeaders()).isEmpty();
        // the alias was resolved once; both reads use the number, never the alias
        assertThat(consoleRequests()).extracting(FakeJenkins.Recorded::path).containsExactly(CONSOLE, CONSOLE);
        // progressiveText only for the question whether the build still writes its log (HEAD, no body; D12)
        assertThat(jenkins.requests()).filteredOn(r -> r.path().contains("progressiveText"))
                .extracting(r -> r.method() + " " + r.path())
                .containsExactly("HEAD " + Fixtures.FREESTYLE_PATH + "/2/logText/progressiveText");
        assertThat(jenkins.requests()).filteredOn(r -> !r.path().contains("progressiveText"))
                .allMatch(r -> r.method().equals("GET"));
    }

    @Test
    void anEmptyLogIsAnEmptyFileWithoutASecondRead() {
        jenkins.on("GET", CONSOLE, reads(true, new byte[0]));
        Written w = write(dl("2"));
        assertThat(w.failure()).isNull();
        assertThat(w.body()).isEmpty();
        assertThat(w.result().contentLength()).isZero();
        assertThat(consoleRequests()).hasSize(1);
    }

    @Test
    void ofARunningBuildOnlyTheBytesOfTheFirstReadAreReturned() {
        jenkins.logState(Fixtures.FREESTYLE_PATH + "/2", true);
        int h = this.h.detectorHoldBack();
        byte[] first = "tick 1/60\ntick 2/60\n".repeat(10).getBytes(StandardCharsets.UTF_8);
        byte[] grown = ("tick 1/60\ntick 2/60\n".repeat(10) + "tick 3/60\n").getBytes(StandardCharsets.UTF_8);
        jenkins.on("GET", CONSOLE, reads(true, first, grown));
        Written w = write(dl("2"));
        assertThat(w.failure()).isNull();
        // the end of the first read is held back (D12): it may be the beginning of a secret being printed
        assertThat(w.body()).isEqualTo(java.util.Arrays.copyOf(first, first.length - h));
        assertThat(w.result().contentLength()).isEqualTo(first.length - h);
    }

    // ------------------------------------------------------------------ live end (D12)

    @Test
    void noByteOfASecretCutByTheLiveEndIsDownloaded() {
        jenkins.logState(Fixtures.FREESTYLE_PATH + "/2", true);
        String safe = NASTY + "TOKEN=";
        for (String secret : LogsLiveEndTest.SECRETS) {
            for (int k = 1; k < secret.length(); k++) {
                byte[] first = (safe + secret.substring(0, k)).getBytes(StandardCharsets.UTF_8);
                // the second read already holds the whole secret: only the counted bytes are copied
                byte[] second = (safe + secret + "\nmore\n").getBytes(StandardCharsets.UTF_8);
                jenkins.on("GET", CONSOLE, reads(true, first, second));
                Written w = write(dl("2"));
                String what = secret.substring(0, 6) + "... cut after " + k;
                assertThat(w.failure()).as(what).isNull();
                assertThat(w.body().length).as(what).isEqualTo(first.length - h.detectorHoldBack());
                assertThat(w.result().contentLength()).isEqualTo(w.body().length);
                assertThat(java.util.Arrays.copyOf(safe.getBytes(StandardCharsets.UTF_8), w.body().length))
                        .as(what).isEqualTo(w.body());
            }
        }
    }

    @Test
    void theLogStateIsAskedBeforeTheFirstRead() {
        jenkins.logState(Fixtures.FREESTYLE_PATH + "/2", true);
        jenkins.on("GET", CONSOLE, reads(true, bigLog(10_000)));
        assertThat(write(dl("2")).failure()).isNull();
        assertThat(jenkins.requests()).extracting(r -> r.method() + " " + r.path()).containsExactly(
                "GET " + Fixtures.FREESTYLE_PATH + "/api/json", "GET " + Fixtures.FREESTYLE_PATH + "/2/api/json",
                "HEAD " + Fixtures.FREESTYLE_PATH + "/2/logText/progressiveText", "GET " + CONSOLE, "GET " + CONSOLE);
    }

    @Test
    void aBuildThatFinishesBetweenTheReadsIsStillCutAtTheFirstCount() {
        AtomicInteger heads = new AtomicInteger();
        // running when asked; the two reads see a log that grew and then ended
        jenkins.on("HEAD", Fixtures.FREESTYLE_PATH + "/2/logText/progressiveText", ex -> FakeJenkins.respond(ex, 200,
                "text/plain", "", heads.getAndIncrement() == 0 ? new String[] {"X-Text-Size", "1", "X-More-Data", "true"}
                        : new String[] {"X-Text-Size", "1"}));
        byte[] first = bigLog(150_000);
        byte[] finished = bigLog(160_000);
        jenkins.on("GET", CONSOLE, reads(true, first, finished));
        Written w = write(dl("2"));
        assertThat(w.failure()).isNull();
        assertThat(w.body()).isEqualTo(java.util.Arrays.copyOf(first, first.length - h.detectorHoldBack()));
        assertThat(heads.get()).as("asked once, before the first read").isEqualTo(1);
    }

    @Test
    void aRunningLogShorterThanTheHoldBackIsAnEmptyFileForNow() {
        jenkins.logState(Fixtures.FREESTYLE_PATH + "/2", true);
        jenkins.on("GET", CONSOLE, reads(true, "tick".getBytes(StandardCharsets.UTF_8)));
        Written w = write(dl("2"));
        assertThat(w.failure()).isNull();
        assertThat(w.body()).isEmpty();
        assertThat(w.result().contentLength()).isZero();
        assertThat(consoleRequests()).as("nothing to copy: no second read").hasSize(1);
    }

    @Test
    void aCompleteSecretInARunningLogIsWithheld() {
        jenkins.logState(Fixtures.FREESTYLE_PATH + "/2", true);
        for (String secret : LogsLiveEndTest.SECRETS) {
            jenkins.on("GET", CONSOLE, reads(true, (NASTY + "TOKEN=" + secret).getBytes(StandardCharsets.UTF_8)));
            assertWithheld(h.fail("logs.download", dl("2")));
        }
    }

    @Test
    void withoutAnAnswerToTheLogStateNothingIsRead() {
        jenkins.on("HEAD", Fixtures.FREESTYLE_PATH + "/2/logText/progressiveText",
                ex -> FakeJenkins.respond(ex, 404, "text/html", ""));
        jenkins.on("GET", CONSOLE, reads(true, bigLog(1000)));
        assertThat(h.fail("logs.download", dl("2")).code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(consoleRequests()).isEmpty();
    }

    @Test
    void aLogThatIsShorterInTheSecondReadFailsTheTransfer() {
        jenkins.on("GET", CONSOLE, reads(true, bigLog(200_000), bigLog(100_000)));
        Written w = write(dl("2"));
        assertThat(w.failure()).isInstanceOf(IOException.class);
        assertThat(w.body().length).isLessThan(200_000);
    }

    @Test
    void theFileNameIsBuiltFromTheJobNameAndTheBuildNumberOnly() {
        assertThat(LogsDownloadHandler.fileName(JobName.parse("platform/payments/feature%2Flogin"), 5))
                .isEqualTo("platform__payments__feature_2Flogin_5_console.log");
        assertThat(LogsDownloadHandler.fileName(JobName.parse("team/n\u00e4me with \"quotes\" x"), 12))
                .isEqualTo("team__n_me_with__quotes__x_12_console.log");
        assertThat(LogsDownloadHandler.fileName(JobName.parse(".hidden"), 1)).isEqualTo("_hidden_1_console.log");
        String longName = LogsDownloadHandler.fileName(JobName.parse("a".repeat(255)), 7);
        assertThat(longName).isEqualTo("a".repeat(LogsDownloadHandler.MAX_JOB_NAME_CHARS) + "_7_console.log");
        for (String n : List.of("platform/payments/feature%2Flogin", "team/n\u00e4me with \"quotes\" x", ".hidden",
                "team/caf\u00e9 \u4e2d\u6587")) {
            assertThat(LogsDownloadHandler.fileName(JobName.parse(n), 3)).matches("[A-Za-z0-9._+-]+")
                    .doesNotStartWith(".");
        }
    }

    // ------------------------------------------------------------------ secrets

    @ParameterizedTest
    @ValueSource(ints = {0, 65_536 - 10, 300_000})
    void aLogWithTheJenkinsTokenIsWithheldWithoutAnyByte(int offset) {
        byte[] log = bigLog(400_000);
        byte[] token = Harness.JENKINS_TOKEN.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(token, 0, log, offset, token.length);
        jenkins.on("GET", CONSOLE, reads(true, log));
        GatewayException e = h.fail("logs.download", dl("2"));
        assertWithheld(e);
        assertThat(consoleRequests()).as("no second read after a secret").hasSize(1);
    }

    @Test
    void aLogWithAnAgentTokenIsWithheld() {
        byte[] log = (NASTY + "export TOKEN=" + Harness.AGENT_TOKEN + "\n" + NASTY).getBytes(StandardCharsets.UTF_8);
        jenkins.on("GET", CONSOLE, reads(false, log));
        assertWithheld(h.fail("logs.download", dl("2")));
        assertThat(consoleRequests()).hasSize(1);
    }

    /** C16: the same answer as every other withheld response (here: logs.get on the same log). */
    @Test
    void aWithheldLogLooksLikeAnyOtherWithheldOrUnexpectedResponse() {
        String log = "line\n" + Harness.JENKINS_TOKEN + "\n";
        jenkins.on("GET", CONSOLE, reads(true, log.getBytes(StandardCharsets.UTF_8)));
        ConsoleFakes.register(jenkins, Fixtures.FREESTYLE_PATH + "/2", ConsoleFakes.fixed(log, false));
        GatewayException withheld = h.fail("logs.download", dl("2"));
        GatewayException viaLogsGet = h.fail("logs.get", dl("2"));
        GatewayException unexpected = GatewayException.unexpectedUpstream(new IOException("x"));
        for (GatewayException other : List.of(viaLogsGet, unexpected)) {
            assertThat(withheld.code()).isEqualTo(other.code());
            assertThat(withheld.getMessage()).isEqualTo(other.getMessage());
            assertThat(withheld.hint()).isEqualTo(other.hint());
            assertThat(withheld.field()).isEqualTo(other.field());
            assertThat(withheld.httpStatus()).isEqualTo(other.httpStatus());
        }
        assertThat(withheld.secretWithheld()).isTrue();
        assertThat(viaLogsGet.secretWithheld()).isTrue();
    }

    @Test
    void aSecretThatAppearsOnlyInTheSecondReadAbortsTheTransfer() {
        byte[] clean = bigLog(300_000);
        byte[] changed = clean.clone();
        byte[] token = Harness.JENKINS_TOKEN.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(token, 0, changed, 250_000, token.length);
        jenkins.on("GET", CONSOLE, reads(true, clean, changed));
        Written w = write(dl("2"));
        assertThat(w.failure()).isInstanceOf(GatewayException.class);
        assertWithheld((GatewayException) w.failure());
        assertThat(w.body().length).isLessThan(clean.length);
        assertThat(new String(w.body(), StandardCharsets.ISO_8859_1)).doesNotContain(Harness.JENKINS_TOKEN);
        assertThat(consoleRequests()).hasSize(2);
    }

    private static void assertWithheld(GatewayException e) {
        assertThat(e.code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
        assertThat(e.secretWithheld()).isTrue();
        assertThat(e.getMessage()).isEqualTo(GatewayException.UNEXPECTED_UPSTREAM_MESSAGE);
        assertThat(e.hint()).isNull();
        assertThat(e.journalMessage()).isEqualTo(GatewayException.SECRET_WITHHELD_JOURNAL_TEXT);
    }

    // ------------------------------------------------------------------ limits

    @Test
    void aLogLargerThanTheArtifactSizeLimitIsRefusedBeforeAnyByte() {
        h.limits = Harness.limits(30, Limits.DEFAULT_LOG_CHUNK_BYTES, Limits.DEFAULT_LOG_SCAN_BYTES,
                Limits.MIN_ARTIFACT_MAX_BYTES);
        jenkins.on("GET", CONSOLE, reads(true, bigLog((int) Limits.MIN_ARTIFACT_MAX_BYTES + 1)));
        GatewayException e = h.fail("logs.download", dl("2"));
        assertThat(e.code()).isEqualTo(ErrorCode.LIMIT_EXCEEDED);
        assertThat(e.hint()).contains("logs.get");
        assertThat(consoleRequests()).as("no second read").hasSize(1);
    }

    @Test
    void aLogOfExactlyTheArtifactSizeLimitIsReturned() {
        h.limits = Harness.limits(30, Limits.DEFAULT_LOG_CHUNK_BYTES, Limits.DEFAULT_LOG_SCAN_BYTES,
                Limits.MIN_ARTIFACT_MAX_BYTES);
        byte[] log = bigLog((int) Limits.MIN_ARTIFACT_MAX_BYTES);
        jenkins.on("GET", CONSOLE, reads(true, log));
        Written w = write(dl("2"));
        assertThat(w.failure()).isNull();
        assertThat(w.body()).isEqualTo(log);
    }

    @Test
    void theDeadlineEndsAStalledFirstRead() {
        h.budget = Duration.ofSeconds(1);
        jenkins.on("GET", CONSOLE, stalling());
        long start = System.nanoTime();
        GatewayException e = h.fail("logs.download", dl("2"));
        assertThat(e.code()).isEqualTo(ErrorCode.TIMEOUT);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(8));
    }

    @Test
    void theDeadlineEndsAStalledSecondRead() {
        h.budget = Duration.ofSeconds(2);
        byte[] log = bigLog(200_000);
        AtomicInteger n = new AtomicInteger();
        FakeJenkins.Handler first = reads(true, log);
        FakeJenkins.Handler second = stalling();
        jenkins.on("GET", CONSOLE, ex -> (n.getAndIncrement() == 0 ? first : second).handle(ex));
        Written w = write(dl("2"));
        assertThat(w.failure()).isNotNull();
        assertThat(w.body().length).isLessThan(log.length);
    }

    /** Sends the headers and a little text, then stops sending until the test ends. */
    private static FakeJenkins.Handler stalling() {
        return ex -> {
            ex.sendResponseHeaders(200, 0);
            OutputStream out = ex.getResponseBody();
            out.write("started\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            Thread.sleep(10_000);
            out.close();
        };
    }

    // ------------------------------------------------------------------ refusals and upstream errors

    @Test
    void anUnknownBuildOrJobIsNotFoundWithoutAConsoleRequest() {
        assertThat(h.fail("logs.download", dl("999")).code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(h.fail("logs.download", Map.of("job", "demo/nope")).code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(consoleRequests()).isEmpty();
        // the build JSON exists but Jenkins no longer has its log
        assertThat(h.fail("logs.download", dl("2")).code()).isEqualTo(ErrorCode.NOT_FOUND);
    }

    @Test
    void aJobWhoseFullNameDiffersIsNotFound() {
        jenkins.json("/job/DEMO/job/freestyle-params/api/json", Fixtures.freestyle("demo/freestyle-params", ""));
        h.rules(AllowRule.of("DEMO/**", true, false, false));
        assertThat(h.fail("logs.download", Map.of("job", "DEMO/freestyle-params")).code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(consoleRequests()).isEmpty();
    }

    @Test
    void withoutTheReadRightNothingIsRequested() {
        h.rules(AllowRule.exclude("demo/**"), AllowRule.of("demo/other", true, true, true));
        GatewayException e = catchThrowableOfGateway(() -> h.call("logs.download", dl("2")));
        assertThat(e.code()).isEqualTo(ErrorCode.FORBIDDEN);
        h.rules(AllowRule.of("other/**", true, true, true));
        assertThat(catchThrowableOfGateway(() -> h.call("logs.download", dl("2"))).code()).isEqualTo(ErrorCode.FORBIDDEN);
        assertThat(jenkins.requests()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"demo/../secret/forbidden-job", "demo/./freestyle-params", "/demo/freestyle-params",
            "demo//freestyle-params", "demo/freestyle-params/", "demo\\freestyle-params", ""})
    void invalidJobNamesAreRejectedWithoutARequest(String job) {
        Throwable t = catchThrowable(() -> h.call("logs.download", Map.of("job", job)));
        assertThat(t).isInstanceOf(GatewayException.class);
        assertThat(((GatewayException) t).code()).isIn(ErrorCode.INVALID_ARGUMENT, ErrorCode.FORBIDDEN);
        assertThat(jenkins.requests()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-2", "2/../3", "lastBuild/consoleText", "abc", "2 "})
    void invalidBuildValuesAreRejectedWithoutARequest(String build) {
        Throwable t = catchThrowable(() -> h.call("logs.download", dl(build)));
        assertThat(t).isInstanceOf(GatewayException.class);
        assertThat(((GatewayException) t).code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
        assertThat(jenkins.requests()).isEmpty();
    }

    @Test
    void unknownParametersAreRejectedWithoutARequest() {
        Throwable t = catchThrowable(() -> h.call("logs.download", Map.of("job", "demo/freestyle-params",
                "start", "0")));
        assertThat(((GatewayException) t).code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
        assertThat(jenkins.requests()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {301, 302, 303, 307, 308})
    void aRedirectOfTheLogIsNotFollowed(int status) throws Exception {
        try (FakeJenkins elsewhere = FakeJenkins.http()) {
            elsewhere.onPrefix("GET", "/", reads(true, "stolen".getBytes(StandardCharsets.UTF_8)));
            jenkins.on("GET", CONSOLE, FakeJenkins.redirect(status, elsewhere.baseUrl() + CONSOLE));
            assertThat(h.fail("logs.download", dl("2")).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
            assertThat(elsewhere.requests()).as("the Authorization header never leaves the origin").isEmpty();
            // a same-origin redirect is not followed either
            jenkins.clearRequests();
            jenkins.on("GET", CONSOLE, FakeJenkins.redirect(status, CONSOLE + "/"));
            jenkins.on("GET", CONSOLE + "/", reads(true, "followed".getBytes(StandardCharsets.UTF_8)));
            assertThat(h.fail("logs.download", dl("2")).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
            assertThat(jenkins.requests()).noneMatch(r -> r.path().equals(CONSOLE + "/"));
        }
    }

    @Test
    void everyRequestCarriesTheGatewayCredentialsOnlyToTheConfiguredJenkins() {
        jenkins.on("GET", CONSOLE, reads(true, "ok\n".getBytes(StandardCharsets.UTF_8)));
        assertThat(write(dl("2")).failure()).isNull();
        assertThat(jenkins.requests()).extracting(FakeJenkins.Recorded::path).containsExactly(
                Fixtures.FREESTYLE_PATH + "/api/json", Fixtures.FREESTYLE_PATH + "/2/api/json",
                Fixtures.FREESTYLE_PATH + "/2/logText/progressiveText", CONSOLE, CONSOLE);
        assertThat(jenkins.requests()).allSatisfy(r -> assertThat(r.header("Authorization")).startsWith("Basic "));
        assertThat(consoleRequests()).allSatisfy(r -> assertThat(r.query()).isNull());
    }

    private static GatewayException catchThrowableOfGateway(org.assertj.core.api.ThrowableAssert.ThrowingCallable c) {
        Throwable t = catchThrowable(c);
        assertThat(t).isInstanceOf(GatewayException.class);
        return (GatewayException) t;
    }
}
