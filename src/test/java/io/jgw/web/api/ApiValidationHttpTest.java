package io.jgw.web.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.AllowRule;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

/** Step 4 (schema, method, content type, strict JSON) and step 5 (allowlist, including bypass attempts). */
class ApiValidationHttpTest extends ApiHttpTestBase {

    private static final String TRIGGER = "/api/v1/builds/trigger";

    private void assertInvalid(RawHttp.Response r, String field) {
        JsonNode body = assertError(r, 400, "INVALID_ARGUMENT");
        assertThat(body.get("field").asString()).as(r.raw()).isEqualTo(field);
        assertThat(UPSTREAM.totalCalls()).isZero();
    }

    // ------------------------------------------------------------------ GET / query

    @Test
    void unknownQueryParameterIsRejected() {
        assertInvalid(authGet("/api/v1/jobs/describe?job=team/app&bogus=1"), "bogus");
    }

    @Test
    void repeatedMissingWrongTypeAndOutOfRangeQueryParametersAreRejected() {
        assertInvalid(authGet("/api/v1/jobs/describe?job=team/app&job=team/readonly"), "job");
        assertInvalid(authGet("/api/v1/jobs/describe"), "job");
        assertInvalid(authGet("/api/v1/jobs/describe?job="), "job");
        assertInvalid(authGet("/api/v1/builds/describe?job=team/app&waitSeconds=abc"), "waitSeconds");
        assertInvalid(authGet("/api/v1/builds/describe?job=team/app&waitSeconds=91"), "waitSeconds");
        assertInvalid(authGet("/api/v1/builds/describe?job=team/app&waitSeconds=-1"), "waitSeconds");
        assertInvalid(authGet("/api/v1/builds/describe?job=team/app&build=lastbuild"), "build");
        assertInvalid(authGet("/api/v1/builds/log?job=team/app&tailLines=0"), "tailLines");
        assertInvalid(authGet("/api/v1/builds/log?job=team/app&tailLines=10&grep=x"), "grep");
        assertInvalid(authGet("/api/v1/builds/tests?job=team/app&details=yes"), "details");
    }

    @Test
    void malformedQueryEncodingIsRejected() {
        assertInvalid(authGet("/api/v1/jobs/describe?job=team/app%zz"), "query");
        assertInvalid(authGet("/api/v1/jobs/describe?job=team/app%C0%AF"), "query");
        assertInvalid(authGet("/api/v1/jobs/describe?=x&job=team/app"), "query");
    }

    @Test
    void getWithBodyIsRejected() {
        RawHttp.Response r = http.send("GET", "/api/v1/jobs/describe?job=team/app",
                "{\"job\":\"team/app\"}".getBytes(StandardCharsets.UTF_8), http.auth(FakeGateway.TOKEN),
                "Content-Type: application/json");
        assertInvalid(r, "body");
    }

    @Test
    void validQueryReachesTheHandlerWithTypedParameters() {
        RawHttp.Response r = authGet("/api/v1/builds/describe?job=team%2Fapp&build=42&waitSeconds=5");
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        FakeUpstream.Call call = UPSTREAM.received.getFirst();
        assertThat(call.request().build()).hasValueSatisfying(b -> assertThat(b.pathSegment()).isEqualTo("42"));
        assertThat(call.request().params().integer("waitSeconds")).contains(5L);
        // the wait extends the deadline
        assertThat(call.context().remaining().getSeconds()).isBetween(30L, 35L);
    }

    @Test
    void multibranchSegmentWithEncodedSlashIsALiteralSegment() {
        assertThat(authGet("/api/v1/jobs/describe?job=platform/payments/feature%252Flogin").status()).isEqualTo(200);
        assertThat(UPSTREAM.received.getFirst().request().job().orElseThrow().segments())
                .containsExactly("platform", "payments", "feature%2Flogin");
    }

    // ------------------------------------------------------------------ POST / JSON

    @Test
    void validJsonBodyReachesTheHandler() {
        RawHttp.Response r = authPostJson(TRIGGER,
                "{\"job\":\"team/app\",\"parameters\":{\"ENV\":\"staging\",\"DRY\":true},\"waitForStartSeconds\":10}");
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        FakeUpstream.Call call = UPSTREAM.received.getFirst();
        assertThat(call.request().params().object("parameters")).isEqualTo(Map.of("ENV", "staging", "DRY", "true"));
        assertThat(call.context().matchedRule().pattern()).isEqualTo("team/app");
        assertThat(call.context().remaining().getSeconds()).isBetween(35L, 40L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/json", "application/json; charset=utf-8", "Application/JSON;charset=UTF-8",
            "application/json; charset=\"utf-8\""})
    void jsonContentTypesAreAccepted(String contentType) {
        assertThat(authPost(TRIGGER, contentType, "{\"job\":\"team/app\"}").status()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"text/plain", "application/x-www-form-urlencoded", "multipart/form-data; boundary=x",
            "application/json; charset=iso-8859-1", "application/jsonp", "application/json-patch+json",
            "text/json", "application/json; foo=bar", "application/json, text/plain"})
    void nonJsonContentTypeOnPostIsRejected(String contentType) {
        assertInvalid(authPost(TRIGGER, contentType, "{\"job\":\"team/app\"}"), "Content-Type");
    }

    @Test
    void missingContentTypeOnPostIsRejected() {
        assertInvalid(authPost(TRIGGER, null, "{\"job\":\"team/app\"}"), "Content-Type");
    }

    @Test
    void formEncodedBodyNeverBecomesParameters() {
        assertInvalid(authPost(TRIGGER, "application/x-www-form-urlencoded", "job=team/app"), "Content-Type");
    }

    @Test
    void queryParametersAreNotAcceptedOnPost() {
        assertInvalid(authPostJson(TRIGGER + "?job=team/app", "{}"), "job");
        assertInvalid(authPostJson(TRIGGER + "?waitForStartSeconds=1", "{\"job\":\"team/app\"}"), "waitForStartSeconds");
    }

    @Test
    void unknownFieldWrongTypeAndRangeInJsonAreRejected() {
        assertInvalid(authPostJson(TRIGGER, "{\"job\":\"team/app\",\"bogus\":1}"), "bogus");
        assertInvalid(authPostJson(TRIGGER, "{\"job\":5}"), "job");
        assertInvalid(authPostJson(TRIGGER, "{\"job\":\"team/app\",\"waitForStartSeconds\":\"5\"}"), "waitForStartSeconds");
        assertInvalid(authPostJson(TRIGGER, "{\"job\":\"team/app\",\"waitForStartSeconds\":1.5}"), "waitForStartSeconds");
        assertInvalid(authPostJson(TRIGGER, "{\"job\":\"team/app\",\"waitForStartSeconds\":61}"), "waitForStartSeconds");
        assertInvalid(authPostJson(TRIGGER, "{\"job\":\"team/app\",\"waitForStartSeconds\":99999999999999999999999}"),
                "waitForStartSeconds");
        assertInvalid(authPostJson(TRIGGER, "{\"job\":\"team/app\",\"parameters\":{\"A\":1}}"), "parameters.A");
        assertInvalid(authPostJson(TRIGGER, "{\"job\":\"team/app\",\"parameters\":[\"A\"]}"), "parameters");
        assertInvalid(authPostJson("/api/v1/builds/stop", "{\"job\":\"team/app\",\"build\":\"lastBuild\"}"), "build");
        assertInvalid(authPostJson("/api/v1/builds/stop", "{\"job\":\"team/app\"}"), "build");
    }

    @Test
    void duplicateJsonKeysAreRejectedAtEveryLevel() {
        assertInvalid(authPostJson(TRIGGER, "{\"job\":\"team/app\",\"job\":\"other/secret\"}"), "job");
        assertInvalid(authPostJson(TRIGGER, "{\"job\":\"team/app\",\"parameters\":{\"ENV\":\"a\",\"ENV\":\"b\"}}"),
                "parameters.ENV");
        // escaped key equal to an existing key is a duplicate too
        assertInvalid(authPostJson(TRIGGER, "{\"job\":\"team/app\",\"j\\u006fb\":\"other/secret\"}"), "job");
    }

    @Test
    void malformedJsonIsRejected() {
        for (String body : new String[]{"", " ", "[]", "\"job\"", "null", "{\"job\":\"team/app\"} {}", "{\"job\":\"team/app\"}x",
                "{\"job\":\"team/app\",}", "{'job':'team/app'}", "{job:\"team/app\"}", "{\"job\":\"team/app\" /*c*/}",
                "{\"job\":\"team/app\",\"waitForStartSeconds\":01}", "{\"job\":\"team/app\",\"waitForStartSeconds\":NaN}",
                "{\"job\":\"team/app\""}) {
            RawHttp.Response r = authPostJson(TRIGGER, body);
            assertInvalid(r, "body");
        }
    }

    @Test
    void invalidUtf8IsRejected() {
        byte[] body = {'{', '"', 'j', 'o', 'b', '"', ':', '"', (byte) 0xC3, (byte) 0x28, '"', '}'};
        RawHttp.Response r = http.send("POST", TRIGGER, body, http.auth(FakeGateway.TOKEN), "Content-Type: application/json");
        assertInvalid(r, "body");
    }

    @Test
    void tooDeepNestingIsRejected() {
        String deep = "{\"a\":".repeat(16) + "1" + "}".repeat(16);
        String body = "{\"job\":\"team/app\",\"parameters\":" + deep + "}"; // depth 17
        JsonNode error = assertError(authPostJson(TRIGGER, body), 400, "INVALID_ARGUMENT");
        assertThat(error.get("field").asString()).isEqualTo("body");
        assertThat(error.get("message").asString()).contains("nested");
        String arrays = "{\"job\":\"team/app\",\"parameters\":" + "[".repeat(40) + "]".repeat(40) + "}";
        assertError(authPostJson(TRIGGER, arrays), 400, "INVALID_ARGUMENT");
        assertThat(UPSTREAM.totalCalls()).isZero();
    }

    @Test
    void oversizedBodyIsRejectedWithLimitExceeded() {
        String body = "{\"job\":\"team/app\",\"parameters\":{\"X\":\"" + "a".repeat(70 * 1024) + "\"}}";
        JsonNode error = assertError(authPostJson(TRIGGER, body), 413, "LIMIT_EXCEEDED");
        assertThat(error.get("field").asString()).isEqualTo("body");
        assertThat(UPSTREAM.totalCalls()).isZero();
    }

    @Test
    void bodyJustBelowTheLimitIsAccepted() {
        // values are capped at 4096 chars by the schema, so 15 parameters of 4000 chars make ~60 KiB
        StringBuilder sb = new StringBuilder("{\"job\":\"team/app\",\"parameters\":{");
        for (int i = 0; i < 15; i++) {
            sb.append(i == 0 ? "" : ",").append("\"P").append(i).append("\":\"").append("v".repeat(4000)).append('"');
        }
        sb.append("}}");
        assertThat(sb.length()).isBetween(58 * 1024, 64 * 1024);
        assertThat(authPostJson(TRIGGER, sb.toString()).status()).isEqualTo(200);
        assertThat(UPSTREAM.received.getFirst().request().params().object("parameters")).hasSize(15);
    }

    // ------------------------------------------------------------------ step 5: allowlist

    @Test
    void jobOutsideTheAllowlistIsForbiddenWithoutUpstreamCall() {
        assertError(authGet("/api/v1/jobs/describe?job=other/secret"), 403, "FORBIDDEN");
        assertError(authGet("/api/v1/jobs/describe?job=team/secret"), 403, "FORBIDDEN"); // exclusion rule
        assertError(authGet("/api/v1/builds/log?job=platform/payments"), 403, "FORBIDDEN"); // folder above a rule
        assertError(authGet("/api/v1/builds/artifact?job=other/secret&path=a.jar"), 403, "FORBIDDEN");
        assertThat(UPSTREAM.totalCalls()).isZero();
    }

    @Test
    void jobWithoutTheNeededPermissionIsForbidden() {
        JsonNode body = assertError(authPostJson(TRIGGER, "{\"job\":\"team/readonly\"}"), 403, "FORBIDDEN");
        assertThat(body.get("field").asString()).isEqualTo("job");
        assertThat(body.get("message").asString()).contains("'trigger'");
        assertError(authPostJson(TRIGGER, "{\"job\":\"team/other\"}"), 403, "FORBIDDEN"); // team/** is read-only
        assertError(authPostJson("/api/v1/builds/stop", "{\"job\":\"platform/payments/main\",\"build\":3}"), 403, "FORBIDDEN");
        assertThat(UPSTREAM.totalCalls()).isZero();
        assertThat(authGet("/api/v1/jobs/describe?job=team/readonly").status()).isEqualTo(200);
    }

    /** Criterion 6: with only the exact rule team/app, no spelling of another job reaches a handler. */
    @ParameterizedTest
    @ValueSource(strings = {
            "team/app/../../other/secret", "team/app/%2e%2e/%2e%2e/other/secret",
            "team/app/%252e%252e/%252e%252e/other/secret", "team%2Fapp%2F..%2F..%2Fother%2Fsecret", "team%252Fapp",
            "team//app", "/team/app", "team/app/", "Team/App", "TEAM/APP", "team/APP",
            "https://jenkins.secret-host.example/job/team/job/app/", "https%3A%2F%2Fevil.example%2Fjob%2Fteam%2Fjob%2Fapp",
            "%2F%2Fevil.example%2Fteam%2Fapp", "team%5Capp", "team/app%3Bx", "team/app%00", "team/app%0d%0aX-Injected:%201",
            "team/./app", "./team/app", "team/app/.", "%20team/app", "team/app%20", "team/app%E2%80%AE", "team/app%C0%AF",
            "team/app/x", "team", "team/app%23x", "team/app%3Fx=1", "..", "%2e%2e", "*", "team/*", "team/**"})
    void allowlistBypassAttemptsNeverReachAHandler(String rawJob) {
        fake.rules(AllowRule.of("team/app", true, true, true));
        RawHttp.Response r = authGet("/api/v1/jobs/describe?job=" + rawJob);
        assertThat(r.status()).as(rawJob + " -> " + r.raw()).isIn(400, 403);
        assertThat(json(r).get("code").asString()).isIn("INVALID_ARGUMENT", "FORBIDDEN");
        assertNoLeak(r);
        assertThat(UPSTREAM.totalCalls()).isZero();
        // control: the exact name works
        assertThat(authGet("/api/v1/jobs/describe?job=team/app").status()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"team/app/..", "team/app/", "Team/app", "team//app", "/team/app", "team\\\\app",
            "https://jenkins.secret-host.example/job/team/job/app", "team/app;x", "team%2Fapp", "team/app\\u0000",
            "team/app/x", "team/readonly"})
    void allowlistBypassAttemptsInJsonNeverTrigger(String jsonJob) {
        fake.rules(AllowRule.of("team/app", true, true, true), AllowRule.of("team/readonly", true, false, false));
        RawHttp.Response r = authPostJson(TRIGGER, "{\"job\":\"" + jsonJob + "\"}");
        assertThat(r.status()).as(jsonJob + " -> " + r.raw()).isIn(400, 403);
        assertThat(UPSTREAM.totalCalls()).isZero();
    }
}
