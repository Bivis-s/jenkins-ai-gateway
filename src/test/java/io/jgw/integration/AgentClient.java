package io.jgw.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The agent: plain {@link HttpClient} calls with {@code Authorization: Bearer}. Knows only the gateway base URL and
 * its token. Every exchange is appended to a {@link Recorder} for the end-of-class leak checks.
 */
final class AgentClient {

    static final JsonMapper JSON = JsonMapper.builder().build();

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    /** One recorded exchange. {@code excluded} marks calls whose input legitimately contains the Jenkins URL. */
    record Exchange(String method, String target, int status, HttpHeaders headers, byte[] body, boolean excluded) {
    }

    /** Collects every response seen by the agent. */
    static final class Recorder {
        final List<Exchange> exchanges = Collections.synchronizedList(new ArrayList<>());
    }

    /** A response with helpers. */
    record Resp(int status, HttpHeaders headers, byte[] body, String target) {
        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }

        JsonNode json() {
            return JSON.readTree(body);
        }

        JsonNode result() {
            assertThat(status).as("%s -> %s", target, text()).isEqualTo(200);
            return json().get("result");
        }

        String header(String name) {
            return headers.firstValue(name).orElse(null);
        }

        String code() {
            return json().path("code").asString();
        }

        /** Asserts an error response with the given code; returns the error JSON. */
        JsonNode error(String expectedCode) {
            assertThat(header("Content-Type")).as("%s -> %s", target, text()).startsWith("application/json");
            JsonNode n = json();
            assertThat(n.path("code").asString()).as("%s -> %d %s", target, status, text()).isEqualTo(expectedCode);
            assertThat(n.has("requestId") && n.has("message") && n.has("field") && n.has("hint")).as(text()).isTrue();
            return n;
        }

        @Override
        public String toString() {
            return target + " -> " + status + " " + (body.length > 2000 ? text().substring(0, 2000) + "..." : text());
        }
    }

    private final String base;
    private final String token;
    private final Recorder recorder;

    AgentClient(String gatewayBaseUrl, String token, Recorder recorder) {
        this.base = gatewayBaseUrl;
        this.token = token;
        this.recorder = recorder;
    }

    AgentClient withToken(String otherToken) {
        return new AgentClient(base, otherToken, recorder);
    }

    /** GET {@code /api/v1<path>} with form-encoded query parameters (like {@code curl -G --data-urlencode}). */
    Resp get(String path, Object... keyValues) {
        Map<String, Object> q = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            q.put((String) keyValues[i], keyValues[i + 1]);
        }
        return get(path, q);
    }

    Resp get(String path, Map<String, ?> query) {
        StringBuilder sb = new StringBuilder();
        query.forEach((k, v) -> {
            sb.append(sb.isEmpty() ? "" : "&").append(enc(k)).append('=').append(enc(String.valueOf(v)));
        });
        return getRaw(path, sb.toString());
    }

    /** GET with an already encoded query string, sent exactly as given. */
    Resp getRaw(String path, String rawQuery) {
        String target = "/api/v1" + path + (rawQuery == null || rawQuery.isEmpty() ? "" : "?" + rawQuery);
        return send("GET", target, null, path.startsWith("/jobs/resolve"));
    }

    Resp post(String path, String json) {
        return send("POST", "/api/v1" + path, json, false);
    }

    Resp post(String path, Map<String, ?> body) {
        return post(path, JSON.writeValueAsString(body));
    }

    /** Request to an arbitrary gateway path (e.g. {@code /health}). */
    Resp send(String method, String target, String jsonBody, boolean excluded) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + target)).timeout(Duration.ofSeconds(150));
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        if (jsonBody != null) {
            b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(jsonBody));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        try {
            HttpResponse<byte[]> r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
            Resp resp = new Resp(r.statusCode(), r.headers(), r.body(), method + " " + target);
            recorder.exchanges.add(new Exchange(method, target, r.statusCode(), r.headers(), r.body(), excluded));
            return resp;
        } catch (IOException e) {
            throw new UncheckedIOException(method + " " + target, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
