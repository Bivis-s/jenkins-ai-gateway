package io.jgw.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * Real embedded Tomcat, raw sockets: the Host header is sent exactly as given (java.net.http would refuse to
 * set it). The only allowed host is the default 127.0.0.1:8090.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"gateway.data-dir=build/test-data", "server.address=127.0.0.1"})
class WebSkeletonTest {

    @LocalServerPort
    int port;

    record RawResponse(int status, Map<String, List<String>> headers, String body) {
        String header(String name) {
            List<String> v = headers.get(name.toLowerCase(Locale.ROOT));
            return v == null ? null : String.join(", ", v);
        }
    }

    private RawResponse send(String method, String path, String... headerLines) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10_000);
            StringBuilder req = new StringBuilder(method).append(' ').append(path).append(" HTTP/1.1\r\n");
            for (String h : headerLines) {
                req.append(h).append("\r\n");
            }
            req.append("Connection: close\r\n\r\n");
            OutputStream out = socket.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            in.transferTo(buf);
            return parse(buf.toString(StandardCharsets.UTF_8));
        }
    }

    private static RawResponse parse(String raw) {
        int split = raw.indexOf("\r\n\r\n");
        String head = raw.substring(0, split);
        String body = raw.substring(split + 4);
        String[] lines = head.split("\r\n");
        int status = Integer.parseInt(lines[0].split(" ")[1]);
        Map<String, List<String>> headers = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            headers.computeIfAbsent(lines[i].substring(0, c).trim().toLowerCase(Locale.ROOT), k -> new java.util.ArrayList<>())
                    .add(lines[i].substring(c + 1).trim());
        }
        if ("chunked".equalsIgnoreCase(String.join("", headers.getOrDefault("transfer-encoding", List.of())))) {
            body = dechunk(body);
        }
        return new RawResponse(status, headers, body);
    }

    private static String dechunk(String body) {
        StringBuilder sb = new StringBuilder();
        int pos = 0;
        while (true) {
            int eol = body.indexOf("\r\n", pos);
            int size = Integer.parseInt(body.substring(pos, eol).trim(), 16);
            if (size == 0) {
                return sb.toString();
            }
            sb.append(body, eol + 2, eol + 2 + size);
            pos = eol + 2 + size + 2;
        }
    }

    private static void assertSecurityHeaders(RawResponse r) {
        assertThat(r.header("Content-Security-Policy")).isEqualTo("default-src 'self'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'");
        assertThat(r.header("Referrer-Policy")).isEqualTo("no-referrer");
        assertThat(r.header("Cache-Control")).isEqualTo("no-store");
        assertThat(r.header("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(r.headers().keySet()).noneMatch(h -> h.startsWith("access-control-"));
        assertThat(r.header("Server")).isNull();
    }

    @Test
    void healthIsOpenAndReportsVaultState() throws IOException {
        RawResponse r = send("GET", "/health", "Host: 127.0.0.1:8090");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.header("Content-Type")).startsWith("application/json");
        assertThat(r.body()).isEqualTo("{\"status\":\"UP\",\"vault\":\"uninitialized\"}");
        assertSecurityHeaders(r);
    }

    @Test
    void localhostNameIsNotAllowedByDefault() throws IOException {
        // Only the literal loopback address is accepted by default: "localhost" may resolve to ::1, where the
        // gateway does not listen and another local process could serve a fake Unlock page (decisions G2).
        assertThat(send("GET", "/health", "Host: localhost:8090").status()).isEqualTo(400);
        assertThat(send("GET", "/health", "Host: LOCALHOST:8090").status()).isEqualTo(400);
    }

    @ParameterizedTest
    @ValueSource(strings = {"evil.example", "evil.example:8090", "127.0.0.1", "localhost", "127.0.0.1:8091",
            "localhost:80", "0.0.0.0:8090", "[::1]:8090"})
    void foreignHostIsRejectedBeforeAnyProcessing(String host) throws IOException {
        RawResponse r = send("GET", "/health", "Host: " + host);
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.header("Content-Type")).startsWith("application/json");
        assertThat(r.header("X-Gateway-Request-Id")).as("like every response").isNotBlank();
        assertThat(r.body()).contains("\"requestId\":\"" + r.header("X-Gateway-Request-Id") + "\"");
        assertThat(r.body()).contains("\"code\":\"INVALID_ARGUMENT\"").contains("\"field\":\"Host\"")
                .doesNotContain("vault");
        // default configuration: the hint names the default public base URL, never the rejected host
        assertThat(r.body()).contains("\"hint\":\"Use the gateway at http://127.0.0.1:8090, or ask the administrator to "
                + "add this host to GATEWAY_ALLOWED_HOSTS.\"}");
        if (!host.startsWith("127.0.0.1") && !host.contains("8090")) {
            assertThat(r.body()).doesNotContain(host);
        }
        assertSecurityHeaders(r);
    }

    @Test
    void foreignHostIsRejectedOnEveryPathAndMethod() throws IOException {
        assertThat(send("POST", "/api/v1/builds/trigger", "Host: evil.example", "Content-Length: 0").status()).isEqualTo(400);
        assertThat(send("GET", "/does-not-exist", "Host: evil.example").status()).isEqualTo(400);
    }

    @Test
    void malformedHostIsRejectedByTomcatItself() throws IOException {
        RawResponse r = send("GET", "/health", "Host: 127.0.0.1:8090.evil.example");
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.body()).doesNotContain("vault");
    }

    @Test
    void duplicateHostHeaderIsRejected() throws IOException {
        RawResponse r = send("GET", "/health", "Host: 127.0.0.1:8090", "Host: evil.example");
        assertThat(r.status()).isEqualTo(400);
    }

    @Test
    void absoluteFormTargetForAnotherHostIsRejected() throws IOException {
        RawResponse r = send("GET", "http://evil.example/health", "Host: 127.0.0.1:8090");
        assertThat(r.status()).isEqualTo(400);
    }

    @Test
    void apiIsRefusedUntilTheVaultIsUnlockedAndOtherPathsAreNotOpen() throws IOException {
        // fresh data directory: the vault is not set up, so every API call is VAULT_LOCKED (even before the token)
        RawResponse r = send("GET", "/api/v1/help", "Host: 127.0.0.1:8090", "Authorization: Bearer jgw_x");
        assertThat(r.status()).isEqualTo(423);
        assertThat(r.header("Content-Type")).startsWith("application/json");
        assertThat(r.body()).contains("\"code\":\"VAULT_LOCKED\"");
        assertSecurityHeaders(r);
        RawResponse other = send("GET", "/does-not-exist", "Host: 127.0.0.1:8090");
        assertThat(other.status()).isGreaterThanOrEqualTo(300);
        assertSecurityHeaders(other);
        RawResponse cors = send("OPTIONS", "/health", "Host: 127.0.0.1:8090", "Origin: http://evil.example",
                "Access-Control-Request-Method: GET");
        assertThat(cors.headers().keySet()).noneMatch(h -> h.startsWith("access-control-"));
    }
}
