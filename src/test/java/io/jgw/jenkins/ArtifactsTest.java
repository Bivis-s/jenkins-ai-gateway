package io.jgw.jenkins;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.GatewayHeaders;
import io.jgw.core.Limits;
import java.io.OutputStream;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** artifacts.list / artifacts.download: exact path matching, encoding, size limits. */
class ArtifactsTest {

    static final byte[] DATA = new byte[4096];

    static {
        for (int i = 0; i < DATA.length; i++) {
            DATA[i] = (byte) i;
        }
    }

    private FakeJenkins jenkins;
    private Harness h;

    @BeforeEach
    void setUp() throws Exception {
        jenkins = Fixtures.freestyle(FakeJenkins.http());
        jenkins.on("GET", Fixtures.FREESTYLE_PATH + "/2/artifact/out/nested/data.bin", ex -> {
            ex.getResponseHeaders().set("Content-Type", "text/html"); // must not matter
            ex.sendResponseHeaders(200, DATA.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(DATA);
            }
        });
        h = new Harness(jenkins.baseUrl());
    }

    @AfterEach
    void tearDown() {
        h.close();
        jenkins.close();
    }

    private static Map<String, Object> dl(String path) {
        return Map.of("job", "demo/freestyle-params", "build", "lastBuild", "path", path);
    }

    @Test
    @SuppressWarnings("unchecked")
    void listResolvesAliasToNumber() {
        Map<String, Object> r = h.json("artifacts.list", Map.of("job", "demo/freestyle-params", "build", "lastBuild"));
        assertThat(r).containsEntry("build", 2);
        assertThat((List<Map<String, Object>>) r.get("artifacts")).extracting(a -> a.get("relativePath"))
                .containsExactly("out/nested/data.bin", "out/result.txt");
    }

    @Test
    void downloadStreamsExactBytesWithFileName() {
        Harness.Streamed s = h.stream("artifacts.download", dl("out/nested/data.bin"));
        assertThat(s.failure()).isNull();
        assertThat(s.body()).isEqualTo(DATA);
        assertThat(s.result().contentType()).isEqualTo("application/octet-stream");
        assertThat(s.result().attachmentName()).isEqualTo("data.bin");
        assertThat(s.result().contentLength()).isEqualTo(4096);
        assertThat(s.header(GatewayHeaders.ARTIFACT_SIZE)).isEqualTo("4096");
        assertThat(s.result().gatewayHeaders().keySet()).allMatch(k -> k.startsWith("X-Gateway-"));
        // the build number, not the alias, is used for the download
        assertThat(jenkins.requests()).extracting(FakeJenkins.Recorded::path).contains(Fixtures.FREESTYLE_PATH + "/2/artifact/out/nested/data.bin");
    }

    @ParameterizedTest
    @ValueSource(strings = {"../out/result.txt", "out/../out/result.txt", "%2e%2e/build.xml", "out%2Fresult.txt",
            "/out/result.txt", "OUT/result.txt", "out/Result.txt", "out//result.txt", "out/result.txt ", "./out/result.txt",
            "http://127.0.0.1/job/demo/job/freestyle-params/2/artifact/out/result.txt", "out\\result.txt", "out/",
            "*zip*/archive.zip", "out/nope.txt"})
    void pathTricksAreRejectedWithoutArtifactRequest(String path) {
        GatewayException e = h.fail("artifacts.download", dl(path));
        assertThat(e.code()).isIn(ErrorCode.NOT_FOUND, ErrorCode.INVALID_ARGUMENT);
        assertThat(jenkins.requests()).noneMatch(r -> r.path().contains("/artifact"));
    }

    @Test
    void hostileRelativePathFromJenkinsIsRefused() {
        jenkins.json(Fixtures.FREESTYLE_PATH + "/lastBuild/api/json",
                "{\"number\":2,\"artifacts\":[{\"relativePath\":\"../../../secrets/master.key\",\"fileName\":\"master.key\"}]}");
        GatewayException e = h.fail("artifacts.download", dl("../../../secrets/master.key"));
        assertThat(e.code()).isEqualTo(ErrorCode.UNSUPPORTED_OBJECT);
        assertThat(jenkins.requests()).noneMatch(r -> r.path().contains("/artifact"));
    }

    @Test
    void segmentsAreEncoded() {
        jenkins.json(Fixtures.FREESTYLE_PATH + "/lastBuild/api/json",
                "{\"number\":2,\"artifacts\":[{\"relativePath\":\"dir with space/a%2Fb?#.txt\",\"fileName\":\"a%2Fb?#.txt\"}]}");
        jenkins.onPrefix("GET", Fixtures.FREESTYLE_PATH + "/2/artifact/", ex -> FakeJenkins.respond(ex, 200, "application/octet-stream", "ok"));
        Harness.Streamed s = h.stream("artifacts.download", dl("dir with space/a%2Fb?#.txt"));
        assertThat(s.text()).isEqualTo("ok");
        assertThat(jenkins.requests()).extracting(FakeJenkins.Recorded::path)
                .contains(Fixtures.FREESTYLE_PATH + "/2/artifact/dir%20with%20space/a%252Fb%3F%23.txt");
    }

    @Test
    void knownOversizeFailsBeforeStreaming() {
        h.limits = Harness.limits(30, Limits.DEFAULT_LOG_CHUNK_BYTES, Limits.DEFAULT_LOG_SCAN_BYTES, Limits.MIN_ARTIFACT_MAX_BYTES);
        jenkins.on("GET", Fixtures.FREESTYLE_PATH + "/2/artifact/out/result.txt", ex -> {
            ex.sendResponseHeaders(200, 2L * Limits.MIB);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(new byte[2 * Limits.MIB]);
            }
        });
        GatewayException e = h.fail("artifacts.download", dl("out/result.txt"));
        assertThat(e.code()).isEqualTo(ErrorCode.LIMIT_EXCEEDED);
    }

    @Test
    void unknownSizeIsAbortedAtTheLimit() {
        h.limits = Harness.limits(30, Limits.DEFAULT_LOG_CHUNK_BYTES, Limits.DEFAULT_LOG_SCAN_BYTES, Limits.MIN_ARTIFACT_MAX_BYTES);
        jenkins.on("GET", Fixtures.FREESTYLE_PATH + "/2/artifact/out/result.txt", ex -> {
            ex.sendResponseHeaders(200, 0); // chunked, size unknown
            try (OutputStream out = ex.getResponseBody()) {
                byte[] chunk = new byte[64 * 1024];
                for (int i = 0; i < 48; i++) { // 3 MiB
                    out.write(chunk);
                }
            }
        });
        Harness.Streamed s = h.stream("artifacts.download", dl("out/result.txt"));
        assertThat(s.result().contentLength()).isEqualTo(-1);
        assertThat(s.failure()).isNotNull();
        assertThat(s.body()).hasSize((int) Limits.MIN_ARTIFACT_MAX_BYTES);
    }

    @Test
    void redirectToExternalStorageIsRefused() throws Exception {
        try (FakeJenkins s3 = FakeJenkins.http()) {
            jenkins.on("GET", Fixtures.FREESTYLE_PATH + "/2/artifact/out/result.txt", FakeJenkins.redirect(302, s3.baseUrl() + "/bucket/result.txt"));
            assertThat(h.fail("artifacts.download", dl("out/result.txt")).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
            assertThat(s3.requests()).isEmpty();
        }
    }
}
