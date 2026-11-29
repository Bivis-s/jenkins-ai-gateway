package io.jgw.web.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real embedded Tomcat with the slim {@link ApiTestApp}; requests go through raw sockets, so Tomcat's own
 * parsing, the Host filter, the Spring Security firewall and chains all take part.
 */
@SpringBootTest(classes = ApiTestApp.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "gateway.data-dir=build/test-data-api"})
abstract class ApiHttpTestBase {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final FakeUpstream UPSTREAM = FakeUpstream.INSTANCE;

    @LocalServerPort
    int port;

    @Autowired
    FakeGateway fake;
    @Autowired
    FailedAuthLimiter failedAuthLimiter;
    @Autowired
    OperationLimiter operationLimiter;
    @Autowired
    ApiJournal apiJournal;
    @Autowired
    InFlightRegistry inFlight;
    @Autowired
    SecretHitLimiter secretHits;

    RawHttp http;

    @BeforeEach
    void resetFakes() {
        http = new RawHttp(port);
        fake.reset();
        UPSTREAM.reset();
        failedAuthLimiter.reset();
        operationLimiter.reset();
        apiJournal.reset();
        secretHits.reset();
    }

    RawHttp.Response get(String target, String... headers) {
        return http.get(target, headers);
    }

    RawHttp.Response authGet(String target, String... extraHeaders) {
        return http.send("GET", target, null, with(http.auth(FakeGateway.TOKEN), extraHeaders));
    }

    RawHttp.Response authPost(String target, String contentType, String body, String... extraHeaders) {
        String[] headers = with(http.auth(FakeGateway.TOKEN), extraHeaders);
        if (contentType != null) {
            headers = with("Content-Type: " + contentType, headers);
        }
        return http.send("POST", target, body.getBytes(StandardCharsets.UTF_8), headers);
    }

    RawHttp.Response authPostJson(String target, String body) {
        return authPost(target, "application/json", body);
    }

    static String[] with(String first, String... rest) {
        String[] all = new String[rest.length + 1];
        all[0] = first;
        System.arraycopy(rest, 0, all, 1, rest.length);
        return all;
    }

    static JsonNode json(RawHttp.Response r) {
        return JSON.readTree(r.body());
    }

    /** Asserts the standard error JSON with the given status and code, and the API headers. */
    static JsonNode assertError(RawHttp.Response r, int status, String code) {
        assertThat(r.status()).as(r.raw()).isEqualTo(status);
        assertThat(r.header("Content-Type")).as(r.raw()).startsWith("application/json");
        JsonNode body = json(r);
        assertThat(body.propertyNames()).containsExactly("requestId", "code", "message", "field", "hint");
        assertThat(body.get("code").asString()).as(r.raw()).isEqualTo(code);
        assertThat(body.get("requestId").asString()).isNotBlank();
        assertSecurityHeaders(r);
        assertNoLeak(r);
        return body;
    }

    static void assertSecurityHeaders(RawHttp.Response r) {
        assertThat(r.header("Content-Security-Policy")).as(r.raw()).isEqualTo("default-src 'self'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'");
        assertThat(r.header("Referrer-Policy")).isEqualTo("no-referrer");
        assertThat(r.header("Cache-Control")).isEqualTo("no-store");
        assertThat(r.header("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(r.headers().keySet()).noneMatch(h -> h.startsWith("access-control-"));
        assertThat(r.header("Set-Cookie")).as("API must never set cookies").isNull();
    }

    /** No stack trace, no exception class names, no Jenkins URL/user/token, no agent token in a response. */
    static void assertNoLeak(RawHttp.Response r) {
        assertThat(r.body()).doesNotContain("Exception", "\tat ", "at io.jgw", "secret-host", FakeGateway.JENKINS_USER,
                FakeGateway.JENKINS_TOKEN, FakeGateway.TOKEN, FakeGateway.TOKEN2, "java.");
    }
}
