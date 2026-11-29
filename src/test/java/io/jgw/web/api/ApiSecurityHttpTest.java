package io.jgw.web.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.VaultState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

/** Steps 0-3 of the pipeline, the API security chain and path-level bypass attempts. */
class ApiSecurityHttpTest extends ApiHttpTestBase {

    private static final String DESCRIBE = "/api/v1/jobs/describe?job=team/app";

    @Test
    void validTokenReachesTheHandlerWithTheMatchedRuleAndContext() {
        RawHttp.Response r = authGet(DESCRIBE);
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        assertThat(r.header("Content-Type")).startsWith("application/json");
        assertSecurityHeaders(r);
        JsonNode body = json(r);
        assertThat(body.propertyNames()).containsExactly("requestId", "result", "truncated", "pagination");
        assertThat(body.get("requestId").asString()).isEqualTo(r.header("X-Gateway-Request-Id"));
        assertThat(body.get("result").get("operation").asString()).isEqualTo("jobs.get");
        assertThat(UPSTREAM.calls("jobs.get")).isEqualTo(1);
        FakeUpstream.Call call = UPSTREAM.received.getFirst();
        assertThat(call.context().matchedRule().pattern()).isEqualTo("team/app");
        assertThat(call.context().principal().name()).isEqualTo("ci-agent");
        assertThat(call.context().requestId()).isEqualTo(r.header("X-Gateway-Request-Id"));
        assertThat(call.context().remaining().getSeconds()).isBetween(25L, 30L);
        assertThat(call.request().job()).hasValueSatisfying(j -> assertThat(j.fullName()).isEqualTo("team/app"));
    }

    // ------------------------------------------------------------------ step 1: vault

    @Test
    void lockedVaultIsRefusedBeforeTheTokenIsLookedAt() {
        fake.state(VaultState.LOCKED);
        assertError(get(DESCRIBE), 423, "VAULT_LOCKED");
        assertError(get(DESCRIBE, http.auth(FakeGateway.UNKNOWN_TOKEN)), 423, "VAULT_LOCKED");
        assertError(authGet(DESCRIBE), 423, "VAULT_LOCKED");
        assertError(authGet("/api/v1/help"), 423, "VAULT_LOCKED");
        assertThat(fake.verifications.get()).as("no token verification while locked").isZero();
        assertThat(failedAuthLimiter.isTripped()).isFalse();
        assertThat(UPSTREAM.totalCalls()).isZero();
    }

    @Test
    void uninitializedVaultIsRefusedWithSetupHint() {
        fake.state(VaultState.UNINITIALIZED);
        JsonNode body = assertError(authGet(DESCRIBE), 423, "VAULT_LOCKED");
        assertThat(body.get("hint").asString()).contains("setup");
        assertThat(UPSTREAM.totalCalls()).isZero();
    }

    // ------------------------------------------------------------------ step 2: token

    @Test
    void missingTokenIsUnauthorized() {
        JsonNode body = assertError(get(DESCRIBE), 401, "UNAUTHORIZED");
        assertThat(body.get("hint").asString()).contains("Authorization: Bearer");
        assertThat(UPSTREAM.totalCalls()).isZero();
    }

    @Test
    void invalidMalformedOrWronglyTransportedTokensAreUnauthorized() {
        assertError(get(DESCRIBE, http.auth(FakeGateway.UNKNOWN_TOKEN)), 401, "UNAUTHORIZED");
        assertError(get(DESCRIBE, http.auth("not-a-token")), 401, "UNAUTHORIZED");
        assertError(get(DESCRIBE, "Authorization: Basic " + FakeGateway.TOKEN), 401, "UNAUTHORIZED");
        assertError(get(DESCRIBE, "Authorization: " + FakeGateway.TOKEN), 401, "UNAUTHORIZED");
        assertError(get(DESCRIBE, http.auth(FakeGateway.TOKEN), http.auth(FakeGateway.TOKEN)), 401, "UNAUTHORIZED");
        // token in the query string or a cookie is never accepted
        assertError(get(DESCRIBE + "&access_token=" + FakeGateway.TOKEN), 401, "UNAUTHORIZED");
        assertError(get("/api/v1/help?token=" + FakeGateway.TOKEN), 401, "UNAUTHORIZED");
        assertError(get(DESCRIBE, "Cookie: token=" + FakeGateway.TOKEN + "; Authorization=Bearer%20" + FakeGateway.TOKEN),
                401, "UNAUTHORIZED");
        assertThat(UPSTREAM.totalCalls()).isZero();
    }

    @Test
    void bearerSchemeIsCaseInsensitive() {
        assertThat(get(DESCRIBE, "Authorization: bearer " + FakeGateway.TOKEN).status()).isEqualTo(200);
    }

    @Test
    void revokingATokenActsOnTheNextRequest() {
        assertThat(authGet(DESCRIBE).status()).isEqualTo(200);
        fake.revoke(FakeGateway.TOKEN);
        assertError(authGet(DESCRIBE), 401, "UNAUTHORIZED");
        assertThat(UPSTREAM.totalCalls()).isEqualTo(1);
    }

    @Test
    void failedTokenLimiterTripsAfterTwentyFailuresButKeepsTheKnownAgentWorking() {
        assertThat(authGet(DESCRIBE).status()).isEqualTo(200); // the agent's token is now "known valid"
        for (int i = 0; i < FailedAuthLimiter.MAX_FAILURES; i++) {
            assertError(get(DESCRIBE, http.auth(FakeGateway.UNKNOWN_TOKEN)), 401, "UNAUTHORIZED");
        }
        int verificationsBefore = fake.verifications.get();
        RawHttp.Response limited = get(DESCRIBE, http.auth(FakeGateway.UNKNOWN_TOKEN));
        assertError(limited, 429, "RATE_LIMITED");
        assertThat(Integer.parseInt(limited.header("Retry-After"))).isBetween(1, 60);
        assertError(get(DESCRIBE), 429, "RATE_LIMITED");
        // a never-seen token is not verified while tripped (no verification oracle) - even a valid one
        assertError(get(DESCRIBE, http.auth(FakeGateway.TOKEN2)), 429, "RATE_LIMITED");
        assertThat(fake.verifications.get()).isEqualTo(verificationsBefore);
        // the legitimate, recently verified agent token keeps working (and is still checked for revocation)
        assertThat(authGet(DESCRIBE).status()).isEqualTo(200);
        fake.revoke(FakeGateway.TOKEN);
        assertError(authGet(DESCRIBE), 401, "UNAUTHORIZED");
        assertThat(UPSTREAM.totalCalls()).isEqualTo(2);
    }

    // ------------------------------------------------------------------ step 3: operation enabled

    @Test
    void disabledOperationIsForbiddenWithHintAndTogglingActsOnTheNextRequest() {
        assertThat(authGet(DESCRIBE).status()).isEqualTo(200);
        fake.disable("jobs.get");
        JsonNode body = assertError(authGet(DESCRIBE), 403, "FORBIDDEN");
        assertThat(body.get("hint").asString()).contains("enable 'jobs.get'").contains("gateway UI");
        fake.enabled("jobs.get");
        assertThat(authGet(DESCRIBE).status()).isEqualTo(200);
        assertThat(UPSTREAM.calls("jobs.get")).isEqualTo(2);
    }

    @Test
    void pipelineOrderFirstFailureWins() {
        // invalid token beats disabled operation
        fake.disable("jobs.get");
        assertError(get(DESCRIBE, http.auth(FakeGateway.UNKNOWN_TOKEN)), 401, "UNAUTHORIZED");
        // disabled operation beats invalid parameters and wrong method
        assertError(authGet("/api/v1/jobs/describe?bogus=1"), 403, "FORBIDDEN");
        assertError(authPostJson("/api/v1/jobs/describe", "{}"), 403, "FORBIDDEN");
        fake.reset();
        // invalid parameters beat the allowlist
        JsonNode body = assertError(authGet("/api/v1/jobs/describe?job=other/secret&bogus=1"), 400, "INVALID_ARGUMENT");
        assertThat(body.get("field").asString()).isEqualTo("bogus");
        // the allowlist beats the rate limit
        fake.limits(new io.jgw.core.Limits(5, 30, 1, 1, 4, 2, 65536, 20L << 20, 500L << 20, 600, 50));
        assertThat(authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/app\"}").status()).isEqualTo(200);
        assertError(authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/readonly\"}"), 403, "FORBIDDEN");
        assertError(authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/app\"}"), 429, "RATE_LIMITED");
        assertThat(UPSTREAM.totalCalls()).isEqualTo(1);
    }

    // ------------------------------------------------------------------ sessions, cookies, CORS

    @Test
    void adminSessionNeverAuthorizesTheApiAndTheApiNeverSetsCookies() {
        RawHttp.Response login = http.send("POST", "/test-admin/login", new byte[0]);
        assertThat(login.status()).isEqualTo(204);
        String setCookie = login.header("Set-Cookie");
        assertThat(setCookie).contains("JGW_SESSION=");
        String cookie = "Cookie: " + setCookie.substring(0, setCookie.indexOf(';'));

        assertError(get("/api/v1/help", cookie), 401, "UNAUTHORIZED");
        assertError(get(DESCRIBE, cookie), 401, "UNAUTHORIZED");
        RawHttp.Response both = get(DESCRIBE, cookie, http.auth(FakeGateway.TOKEN));
        assertThat(both.status()).isEqualTo(200);
        assertThat(both.header("Set-Cookie")).isNull();
        assertThat(authGet("/api/v1/status").header("Set-Cookie")).isNull();
        assertThat(UPSTREAM.totalCalls()).isEqualTo(1);
    }

    @Test
    void noCorsHeadersEvenForPreflightOrCrossOriginRequests() {
        RawHttp.Response preflight = http.send("OPTIONS", "/api/v1/builds/trigger", null,
                "Origin: http://evil.example", "Access-Control-Request-Method: POST",
                "Access-Control-Request-Headers: authorization, content-type");
        assertError(preflight, 401, "UNAUTHORIZED");
        // browsers never send credentials on a preflight; even with a token there are no CORS headers
        RawHttp.Response authenticatedPreflight = http.send("OPTIONS", "/api/v1/builds/trigger", null,
                "Origin: http://evil.example", "Access-Control-Request-Method: POST", http.auth(FakeGateway.TOKEN));
        assertThat(authenticatedPreflight.status()).isIn(200, 403, 405);
        assertSecurityHeaders(authenticatedPreflight);
        RawHttp.Response authenticatedOptions = http.send("OPTIONS", "/api/v1/help", null, http.auth(FakeGateway.TOKEN));
        assertError(authenticatedOptions, 405, "INVALID_ARGUMENT");
        RawHttp.Response crossOrigin = authGet(DESCRIBE, "Origin: http://evil.example");
        assertThat(crossOrigin.status()).isEqualTo(200);
        assertSecurityHeaders(crossOrigin);
        assertThat(UPSTREAM.calls("jobs.get")).isEqualTo(1);
    }

    @Test
    void healthStaysOpenAndRevealsOnlyState() {
        RawHttp.Response r = get("/health");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body()).isEqualTo("{\"status\":\"UP\",\"vault\":\"unlocked\"}");
    }

    // ------------------------------------------------------------------ routing and generic errors

    @Test
    void unknownRoutesAreJsonNotFoundAfterAuthentication() {
        assertError(authGet("/api/v1/nope"), 404, "NOT_FOUND");
        assertError(authGet("/api"), 404, "NOT_FOUND");
        assertError(authGet("/api/v2/jobs"), 404, "NOT_FOUND");
        assertError(get("/api/v1/nope"), 401, "UNAUTHORIZED");
        assertThat(UPSTREAM.totalCalls()).isZero();
    }

    @Test
    void wrongMethodIs405JsonWithAllowHeader() {
        RawHttp.Response r = authGet("/api/v1/builds/trigger?job=team/app");
        JsonNode body = assertError(r, 405, "INVALID_ARGUMENT");
        assertThat(r.header("Allow")).isEqualTo("POST");
        assertThat(body.get("field").asString()).isEqualTo("method");
        RawHttp.Response post = authPostJson("/api/v1/jobs/describe", "{\"job\":\"team/app\"}");
        assertError(post, 405, "INVALID_ARGUMENT");
        assertThat(post.header("Allow")).isEqualTo("GET");
        assertError(http.send("PUT", DESCRIBE, new byte[0], http.auth(FakeGateway.TOKEN)), 405, "INVALID_ARGUMENT");
        assertError(http.send("DELETE", DESCRIBE, null, http.auth(FakeGateway.TOKEN)), 405, "INVALID_ARGUMENT");
        assertError(http.send("PATCH", "/api/v1/help", new byte[0], http.auth(FakeGateway.TOKEN)), 405, "INVALID_ARGUMENT");
        assertThat(http.send("HEAD", DESCRIBE, null, http.auth(FakeGateway.TOKEN)).status()).isEqualTo(405);
        assertError(http.send("TRACE", "/api/v1/help", null, http.auth(FakeGateway.TOKEN)), 405, "INVALID_ARGUMENT");
        assertThat(UPSTREAM.totalCalls()).isZero();
    }

    @Test
    void unexpectedHandlerExceptionIsAGenericErrorWithoutDetails() {
        UPSTREAM.behave("jobs.get", (req, ctx) -> {
            throw new IllegalStateException("boom " + FakeGateway.JENKINS_URL + " " + FakeGateway.JENKINS_TOKEN);
        });
        JsonNode body = assertError(authGet(DESCRIBE), 502, "UPSTREAM_ERROR");
        assertThat(body.get("message").asString()).isEqualTo("Internal gateway error.");
    }

    @Test
    void gatewayExceptionOfTheHandlerIsRenderedAsIs() {
        UPSTREAM.behave("jobs.get", (req, ctx) -> {
            throw new io.jgw.core.GatewayException(io.jgw.core.ErrorCode.NOT_FOUND, "Build not found.", "build", "Use builds.list.");
        });
        JsonNode body = assertError(authGet(DESCRIBE), 404, "NOT_FOUND");
        assertThat(body.get("message").asString()).isEqualTo("Build not found.");
        assertThat(body.get("field").asString()).isEqualTo("build");
        assertThat(body.get("hint").asString()).isEqualTo("Use builds.list.");
    }

    /** Disguised variants of a route never reach a handler (Tomcat, firewall or the exact raw-path router stop them). */
    @ParameterizedTest
    @ValueSource(strings = {
            "/api/v1/jobs/describe/", "/api/v1/jobs/describe/.", "/api/v1/./jobs/describe", "/api/v1/x/../jobs/describe",
            "/api/v1/x/%2e%2e/jobs/describe", "/api/v1/x/%252e%252e/jobs/describe", "/api/v1/jobs%2Fdescribe",
            "/api/v1/jobs%2fdescribe", "/api/v1//jobs/describe", "/api/v1/jobs/describe;jsessionid=1",
            "/api/v1/jobs/describe%3B", "/api/v1/JOBS/describe", "/api/v1/jobs/describ%65", "/api/v1/jobs/describe%00",
            "/api/v1/jobs/describe%252F", "/API/v1/jobs/describe", "/api/v1/jobs\\describe", "/api/v1/jobs%5Cdescribe",
            "/api;/v1/jobs/describe", "/api/v1/jobs/describe%20"})
    void pathVariantsNeverReachAHandler(String path) {
        RawHttp.Response r = get(path + "?job=team/app", http.auth(FakeGateway.TOKEN));
        assertThat(r.status()).as(path + " -> " + r.raw()).isIn(400, 403, 404);
        assertThat(r.header("Content-Type")).as(r.raw()).startsWith("application/json");
        assertThat(json(r).get("code").asString()).isIn("INVALID_ARGUMENT", "FORBIDDEN", "NOT_FOUND");
        assertSecurityHeaders(r);
        assertNoLeak(r);
        assertThat(UPSTREAM.totalCalls()).isZero();
    }

    @Test
    void foreignHostIsRejectedBeforeTheApi() {
        RawHttp.Response r = get(DESCRIBE, "Host: evil.example:8090", http.auth(FakeGateway.TOKEN));
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.body()).contains("\"field\":\"Host\"");
        assertThat(fake.verifications.get()).isZero();
        assertThat(UPSTREAM.totalCalls()).isZero();
    }
}
