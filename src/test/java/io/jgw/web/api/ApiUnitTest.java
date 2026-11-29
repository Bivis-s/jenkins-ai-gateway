package io.jgw.web.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.core.AgentPrincipal;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JournalEntry;
import io.jgw.core.Limits;
import io.jgw.core.OperationCatalog;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationHandler;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** Unit tests of the API building blocks, without a Spring context. */
class ApiUnitTest {

    // ------------------------------------------------------------------ StrictJsonReader

    private final StrictJsonReader reader = new StrictJsonReader();

    private Map<String, Object> parse(String json) {
        return reader.parse(json.getBytes(StandardCharsets.UTF_8));
    }

    private static GatewayException failure(Runnable r) {
        try {
            r.run();
        } catch (GatewayException e) {
            return e;
        }
        throw new AssertionError("expected a GatewayException");
    }

    @Test
    void jsonReaderProducesThePlainTree() {
        Map<String, Object> m = parse("{\"s\":\"x\",\"b\":true,\"n\":null,\"i\":42,\"big\":123456789012345678901234567890,"
                + "\"f\":1.5,\"o\":{\"k\":false},\"a\":[1,\"two\"]}");
        assertThat(m).containsEntry("s", "x").containsEntry("b", true).containsEntry("n", null).containsEntry("i", 42L)
                .containsEntry("big", new BigInteger("123456789012345678901234567890"))
                .containsEntry("f", new BigDecimal("1.5")).containsEntry("o", Map.of("k", false))
                .containsEntry("a", List.of(1L, "two"));
        assertThat(m.keySet()).containsExactly("s", "b", "n", "i", "big", "f", "o", "a");
    }

    @Test
    void jsonReaderRejectsDuplicatesDepthAndJunk() {
        assertThat(failure(() -> parse("{\"a\":1,\"a\":2}")).field()).isEqualTo("a");
        assertThat(failure(() -> parse("{\"o\":{\"a\":1,\"a\":2}}")).field()).isEqualTo("o.a");
        assertThat(failure(() -> parse("{\"o\":[{\"a\":1,\"a\":2}]}")).field()).isEqualTo("o.a");
        String depth16 = "{\"a\":".repeat(15) + "{}" + "}".repeat(15);
        assertThat(parse(depth16)).isNotNull();
        String depth17 = "{\"a\":".repeat(16) + "{}" + "}".repeat(16);
        assertThat(failure(() -> parse(depth17)).getMessage()).contains("nested");
        String arrays17 = "{\"a\":" + "[".repeat(16) + "]".repeat(16) + "}";
        assertThat(failure(() -> parse(arrays17)).code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
        for (String bad : new String[]{"", "[]", "1", "\"s\"", "{} {}", "{}x", "{\"a\":01}", "{\"a\":NaN}", "{'a':1}",
                "{\"a\":1,}", "{/*x*/}", "{\"a\":\"\u0001\"}"}) {
            GatewayException e = failure(() -> parse(bad));
            assertThat(e.code()).as(bad).isEqualTo(ErrorCode.INVALID_ARGUMENT);
            assertThat(e.field()).as(bad).isEqualTo("body");
        }
    }

    @Test
    void jsonReaderEnforcesTheSizeLimitWithoutReadingEverything() throws Exception {
        byte[] big = ("{\"a\":\"" + "x".repeat(Limits.JSON_BODY_MAX_BYTES) + "\"}").getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> reader.read(new ByteArrayInputStream(big), -1))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.LIMIT_EXCEEDED));
        assertThatThrownBy(() -> reader.read(new ByteArrayInputStream(new byte[0]), Limits.JSON_BODY_MAX_BYTES + 1L))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.LIMIT_EXCEEDED));
        assertThat(reader.read(new ByteArrayInputStream("{\"a\":1}".getBytes(StandardCharsets.UTF_8)), 7)).containsKey("a");
    }

    // ------------------------------------------------------------------ QueryStrings

    @Test
    void queryStringsDecodeOnceAndStrictly() {
        assertThat(QueryStrings.parse("job=a%2Fb&x=1&x=2&flag&&e=")).containsEntry("job", List.of("a/b"))
                .containsEntry("x", List.of("1", "2")).containsEntry("flag", List.of("")).containsEntry("e", List.of(""));
        assertThat(QueryStrings.parse("j=%252e%252e+x")).containsEntry("j", List.of("%2e%2e x"));
        assertThat(QueryStrings.parse("j=%C3%A9")).containsEntry("j", List.of("é"));
        assertThat(QueryStrings.parse(null)).isEmpty();
        for (String bad : new String[]{"a=%", "a=%2", "a=%zz", "a=%C0%AF", "a=%FF", "=x", "a=é"}) {
            assertThat(failure(() -> QueryStrings.parse(bad)).field()).as(bad).isEqualTo("query");
        }
    }

    // ------------------------------------------------------------------ ContentDispositions

    @Test
    void contentDispositionIsSafe() {
        assertThat(ContentDispositions.attachment("app.jar")).isEqualTo("attachment; filename=\"app.jar\"");
        assertThat(ContentDispositions.attachment(null)).isEqualTo("attachment; filename=\"artifact\"");
        assertThat(ContentDispositions.attachment("dir/sub/report.html")).isEqualTo("attachment; filename=\"report.html\"");
        assertThat(ContentDispositions.attachment("résumé.pdf"))
                .isEqualTo("attachment; filename=\"r_sum_.pdf\"; filename*=UTF-8''r%C3%A9sum%C3%A9.pdf");
        // only the last path component survives; the bidi override is dropped; leading dots are removed
        assertThat(ContentDispositions.attachment("a\"\r\nSet-Cookie: x=y;\\..‮.exe"))
                .isEqualTo("attachment; filename=\"exe\"");
        assertThat(ContentDispositions.attachment("a\"\r\nSet-Cookie: x=y;.txt"))
                .isEqualTo("attachment; filename=\"a_Set-Cookie_ x=y_.txt\"; filename*=UTF-8''a_Set-Cookie_%20x%3Dy_.txt");
        assertThat(ContentDispositions.attachment("x".repeat(1000)).length()).isLessThan(300);
        assertThat(ContentDispositions.attachment("..")).isEqualTo("attachment; filename=\"artifact\"");
        assertThat(ContentDispositions.attachment("  ")).isEqualTo("attachment; filename=\"artifact\"");
    }

    // ------------------------------------------------------------------ limiters

    @Test
    void failedAuthLimiterSlidingWindowAndKnownTokens() {
        AtomicLong now = new AtomicLong(1_000_000);
        FailedAuthLimiter limiter = new FailedAuthLimiter(now::get);
        String token = FakeGateway.TOKEN;
        for (int i = 0; i < FailedAuthLimiter.MAX_FAILURES - 1; i++) {
            limiter.recordFailure();
            now.addAndGet(1000);
        }
        assertThat(limiter.isTripped()).isFalse();
        limiter.recordFailure();
        assertThat(limiter.isTripped()).isTrue();
        assertThat(limiter.retryAfterSeconds()).isBetween(1L, 60L);
        assertThat(limiter.isKnownValid(token)).isFalse();
        limiter.rememberValid(token);
        assertThat(limiter.isKnownValid(token)).isTrue();
        assertThat(limiter.isKnownValid("jgw_" + "A".repeat(43))).isFalse();
        now.addAndGet(60_000);
        assertThat(limiter.isTripped()).as("oldest failure left the window").isFalse();
        limiter.onLock();
        assertThat(limiter.isKnownValid(token)).isFalse();
    }

    @Test
    void operationLimiterCountsOnlyAcquiredCallsAndReleases() {
        AtomicLong now = new AtomicLong(0);
        OperationLimiter limiter = new OperationLimiter(now::get);
        Limits limits = new Limits(5, 30, 2, 1, 2, 1, 65536, 20L << 20, 500L << 20, 600, 50);
        var trigger = OperationCatalog.get("builds.trigger");
        var download = OperationCatalog.get("artifacts.download");
        var read = OperationCatalog.get("jobs.get");
        try (var a = limiter.acquire(trigger, limits); var b = limiter.acquire(download, limits)) {
            assertThat(failure(() -> limiter.acquire(read, limits)).code()).isEqualTo(ErrorCode.RATE_LIMITED);
            assertThat(a).isNotNull();
            assertThat(b).isNotNull();
        }
        try (var b = limiter.acquire(download, limits)) {
            assertThat(failure(() -> limiter.acquire(download, limits)).getMessage()).contains("downloads");
            assertThat(b).isNotNull();
        }
        limiter.acquire(trigger, limits).close();
        assertThat(failure(() -> limiter.acquire(trigger, limits)).code()).isEqualTo(ErrorCode.RATE_LIMITED);
        now.addAndGet(3_600_000);
        limiter.acquire(trigger, limits).close();
    }

    @Test
    void hourlyEntryIsReservedAtAcquireAndCanBeRefundedOnce() {
        AtomicLong now = new AtomicLong(0);
        OperationLimiter limiter = new OperationLimiter(now::get);
        Limits limits = new Limits(5, 30, 2, 1, 4, 1, 65536, 20L << 20, 500L << 20, 600, 50);
        var trigger = OperationCatalog.get("builds.trigger");
        var read = OperationCatalog.get("jobs.get");
        var a = limiter.acquire(trigger, limits);
        var b = limiter.acquire(trigger, limits);
        // both reserved while in flight: a concurrent third call is refused before its handler runs
        assertThat(failure(() -> limiter.acquire(trigger, limits)).code()).isEqualTo(ErrorCode.RATE_LIMITED);
        a.refundHourly();
        a.refundHourly(); // idempotent: must not give back b's entry as well
        a.close();
        var c = limiter.acquire(trigger, limits);
        assertThat(failure(() -> limiter.acquire(trigger, limits)).code()).isEqualTo(ErrorCode.RATE_LIMITED);
        b.close();
        c.close();
        // refunding a permit without an hourly window is a no-op
        var r = limiter.acquire(read, limits);
        r.refundHourly();
        r.close();
        assertThat(failure(() -> limiter.acquire(trigger, limits)).code()).isEqualTo(ErrorCode.RATE_LIMITED);
    }

    @Test
    void anonymousJournalIsBoundedAndSummarized() {
        List<JournalEntry> written = new ArrayList<>();
        AtomicLong now = new AtomicLong(0);
        ApiJournal journal = new ApiJournal(() -> written::add, now::get);
        for (int i = 0; i < 50; i++) {
            journal.anonymous(new ApiCall(), "help", ErrorCode.UNAUTHORIZED, "Missing or invalid agent token.");
        }
        assertThat(written).hasSize(ApiJournal.ANONYMOUS_PER_WINDOW);
        now.addAndGet(61_000);
        journal.anonymous(new ApiCall(), "help", ErrorCode.UNAUTHORIZED, "x");
        assertThat(written).hasSize(ApiJournal.ANONYMOUS_PER_WINDOW + 2);
        JournalEntry summary = written.get(ApiJournal.ANONYMOUS_PER_WINDOW);
        assertThat(summary.operation()).isEqualTo(ApiJournal.SUMMARY_OPERATION);
        assertThat(summary.error()).startsWith("30 further");
        // an authenticated call is always written, once
        ApiCall call = new ApiCall();
        call.authenticated(new AgentPrincipal("a", "1"));
        journal.agent(call, new ApiJournal.Outcome("jobs.get", "x", null, null, null, null));
        journal.agent(call, new ApiJournal.Outcome("jobs.get", "x", null, null, null, null));
        assertThat(written.getLast().source()).isEqualTo("agent:a");
        assertThat(written).hasSize(ApiJournal.ANONYMOUS_PER_WINDOW + 3);
    }

    @Test
    void journalFailuresAreSwallowed() {
        ApiJournal journal = new ApiJournal(() -> entry -> {
            throw new IllegalStateException("db down");
        });
        journal.anonymous(new ApiCall(), "help", ErrorCode.UNAUTHORIZED, "x");
    }

    // ------------------------------------------------------------------ handlers registry and missing handler

    @Test
    void handlerRegistryRejectsDuplicatesAndUnknownIds() {
        OperationHandler a = handler("jobs.get");
        assertThatThrownBy(() -> new OperationHandlers(List.of(a, handler("jobs.get")))).hasMessageContaining("Two");
        assertThatThrownBy(() -> new OperationHandlers(List.of(handler("jobs.delete")))).hasMessageContaining("unknown");
        assertThat(new OperationHandlers(List.of(a)).find("jobs.get")).contains(a);
        assertThat(new OperationHandlers(List.of()).find("jobs.get")).isEmpty();
    }

    @Test
    void missingHandlerFailsSafelyWithoutStackTrace() throws Exception {
        FakeGateway fake = new FakeGateway();
        List<JournalEntry> journaled = new ArrayList<>();
        ApiResponseWriter writer = new ApiResponseWriter();
        ApiPipeline pipeline = new ApiPipeline(() -> fake, () -> fake, () -> fake::endpoint, () -> fake,
                new OperationHandlers(List.of()), new OperationLimiter(), new InFlightRegistry(), new StrictJsonReader(),
                writer, new ApiJournal(() -> journaled::add));
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/jobs/describe");
        request.setQueryString("job=team/app");
        ApiCall call = ApiCall.begin(request);
        call.authenticated(new AgentPrincipal("ci-agent", "t1"));
        MockHttpServletResponse response = new MockHttpServletResponse();
        pipeline.handle(request, response);
        assertThat(response.getStatus()).isEqualTo(502);
        assertThat(response.getContentAsString()).contains("\"code\":\"UPSTREAM_ERROR\"").contains("not available")
                .doesNotContain("Exception");
        assertThat(journaled).singleElement().satisfies(e -> assertThat(e.status()).isEqualTo(ErrorCode.UPSTREAM_ERROR));
    }

    @Test
    void pipelineWithoutAuthenticatedCallRefuses() throws Exception {
        FakeGateway fake = new FakeGateway();
        ApiPipeline pipeline = new ApiPipeline(() -> fake, () -> fake, () -> fake::endpoint, () -> fake,
                new OperationHandlers(List.of()), new OperationLimiter(), new InFlightRegistry(), new StrictJsonReader(),
                new ApiResponseWriter(), new ApiJournal(() -> e -> { }));
        MockHttpServletResponse response = new MockHttpServletResponse();
        pipeline.handle(new MockHttpServletRequest("GET", "/api/v1/help"), response);
        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    void contentTypeCheck() {
        ApiPipeline.requireJsonContentType("application/json");
        ApiPipeline.requireJsonContentType("application/json;charset=UTF-8");
        for (String bad : new String[]{null, "", "text/plain", "application/json;charset=latin1", "application/json;x=y",
                "application/jsonx", "application/json; charset"}) {
            assertThat(failure(() -> ApiPipeline.requireJsonContentType(bad)).field()).as(String.valueOf(bad))
                    .isEqualTo("Content-Type");
        }
    }

    private static OperationHandler handler(String id) {
        return new OperationHandler() {
            @Override
            public String operationId() {
                return id;
            }

            @Override
            public OperationResult execute(OperationRequest request, OperationContext context) {
                return OperationResult.JsonResult.of(Map.of());
            }
        };
    }
}
