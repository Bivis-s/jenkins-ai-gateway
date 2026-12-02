package io.jgw.jenkins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.core.ArtifactStream;
import io.jgw.core.CancellationToken;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JenkinsCall;
import io.jgw.core.JobName;
import io.jgw.core.Limits;
import io.jgw.core.LogStream;
import io.jgw.core.MutationTracker;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Downloads through {@link JenkinsPortImpl}: the artifact list of a build (job {@code fullName} verified, decision
 * B3), artifacts only by a {@code relativePath} from that list (invariant 8) with the redirect rule of
 * {@code artifacts.download} (invariant 6), and {@code consoleText} without redirects, scanned while it is read
 * (invariant 9). Every test checks what reached the fake Jenkins; nothing is ever POSTed.
 */
class JenkinsPortDownloadTest {

    private static final String APP = "/job/team/job/app";
    private static final JobName JOB = JobName.parse("team/app", "job");
    private static final byte[] DATA = "binary \u0000 data".getBytes(StandardCharsets.UTF_8);

    private FakeJenkins jenkins;
    private JenkinsPortImpl port;

    @BeforeEach
    void setUp() throws Exception {
        jenkins = FakeJenkins.http();
        jenkins.json(APP + "/api/json", Fixtures.job("team/app", "hudson.model.FreeStyleProject", "\"buildable\":true"));
        jenkins.json(APP + "/7/api/json", "{\"number\":7,\"artifacts\":[{\"relativePath\":\"out/app.jar\","
                + "\"fileName\":\"app.jar\"},{\"relativePath\":\"reports/junit.xml\",\"fileName\":\"junit.xml\"},"
                + "{\"relativePath\":\"out/app.jar\",\"fileName\":\"app.jar\"}]}");
        jenkins.on("GET", APP + "/7/artifact/out/app.jar", ex -> {
            ex.sendResponseHeaders(200, DATA.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(DATA);
            }
        });
        port = new JenkinsPortImpl(new JenkinsClientFactory());
    }

    @AfterEach
    void tearDown() {
        jenkins.close();
    }

    private JenkinsCall call() {
        Limits limits = Harness.limits(10, Limits.DEFAULT_LOG_CHUNK_BYTES, Limits.DEFAULT_LOG_SCAN_BYTES,
                Limits.DEFAULT_ARTIFACT_MAX_BYTES);
        return new JenkinsCall(Harness.endpoint(jenkins.baseUrl(), null), limits, Harness.detector(),
                Instant.now().plus(Duration.ofSeconds(10)), new CancellationToken(), new MutationTracker());
    }

    private List<String> paths() {
        return jenkins.requests().stream().map(FakeJenkins.Recorded::path).toList();
    }

    // ------------------------------------------------------------------------------- artifact list

    @Test
    void theArtifactListIsReadWithTheJobNameVerified() {
        assertThat(port.artifacts(call(), JOB, 7)).contains(List.of("out/app.jar", "reports/junit.xml"));
        String query = URLDecoder.decode(jenkins.requests("GET").getLast().query(), StandardCharsets.UTF_8);
        assertThat(query).contains("artifacts[relativePath,fileName]{0,10000}");
        assertThat(port.artifacts(call(), JOB, 8)).as("build 404").isEmpty();
        assertThat(port.artifacts(call(), JobName.parse("team/gone", "job"), 7)).as("job 404").isEmpty();
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void aJobWhoseFullNameDiffersIsUnknown() {
        jenkins.json("/job/TEAM/job/app/api/json", Fixtures.job("team/app", "hudson.model.FreeStyleProject", ""));
        assertThat(port.artifacts(call(), JobName.parse("TEAM/app", "job"), 7)).isEmpty();
        assertThat(paths()).noneMatch(p -> p.startsWith("/job/TEAM/job/app/7"));
    }

    @Test
    void anotherBuildInTheAnswerIsAnUpstreamError() {
        jenkins.json(APP + "/9/api/json", "{\"number\":8,\"artifacts\":[]}");
        assertThatThrownBy(() -> port.artifacts(call(), JOB, 9)).isInstanceOf(GatewayException.class)
                .extracting(e -> ((GatewayException) e).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
    }

    // ------------------------------------------------------------------------------- artifacts

    @Test
    void anArtifactFromTheListIsStreamedWithItsLength() throws IOException {
        try (ArtifactStream a = port.openArtifact(call(), JOB, 7, "out/app.jar")) {
            assertThat(a.contentLength()).isEqualTo(DATA.length);
            assertThat(a.body().readAllBytes()).isEqualTo(DATA);
        }
        assertThat(paths()).contains(APP + "/7/artifact/out/app.jar");
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void aPathThatIsNotInJenkinsListIsNeverRequested() {
        for (String path : List.of("out/other.jar", "../7/artifact/out/app.jar", "out/./app.jar", "OUT/app.jar",
                "out/app.jar ", "/out/app.jar")) {
            assertThatThrownBy(() -> port.openArtifact(call(), JOB, 7, path)).as(path)
                    .isInstanceOf(GatewayException.class)
                    .extracting(e -> ((GatewayException) e).code()).isEqualTo(ErrorCode.NOT_FOUND);
        }
        assertThat(paths()).noneMatch(p -> p.contains("/artifact"));
    }

    @Test
    void anUnsafePathInJenkinsListIsRefusedWithoutRequest() {
        jenkins.json(APP + "/7/api/json", "{\"number\":7,\"artifacts\":[{\"relativePath\":\"../../secrets/key\"}]}");
        assertThatThrownBy(() -> port.openArtifact(call(), JOB, 7, "../../secrets/key"))
                .isInstanceOf(GatewayException.class)
                .extracting(e -> ((GatewayException) e).code()).isEqualTo(ErrorCode.UNSUPPORTED_OBJECT);
        assertThat(paths()).noneMatch(p -> p.contains("/artifact") || p.contains("secrets"));
    }

    @Test
    void aRedirectWithinTheBuildsArtifactsIsFollowed() throws IOException {
        jenkins.on("GET", APP + "/7/artifact/reports/junit.xml",
                FakeJenkins.redirect(302, jenkins.baseUrl() + APP + "/7/artifact/out/app.jar"));
        try (ArtifactStream a = port.openArtifact(call(), JOB, 7, "reports/junit.xml")) {
            assertThat(a.body().readAllBytes()).isEqualTo(DATA);
        }
    }

    @Test
    void aRedirectOutsideTheBuildsArtifactsIsRefused() throws Exception {
        try (FakeJenkins storage = FakeJenkins.http()) {
            jenkins.on("GET", APP + "/7/artifact/out/app.jar", FakeJenkins.redirect(302, storage.baseUrl() + "/bucket/app.jar"));
            jenkins.on("GET", APP + "/7/artifact/reports/junit.xml", FakeJenkins.redirect(302, APP + "/6/artifact/x"));
            assertThatThrownBy(() -> port.openArtifact(call(), JOB, 7, "out/app.jar"))
                    .extracting(e -> ((GatewayException) e).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
            assertThatThrownBy(() -> port.openArtifact(call(), JOB, 7, "reports/junit.xml"))
                    .extracting(e -> ((GatewayException) e).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
            assertThat(storage.requests()).isEmpty();
            assertThat(paths()).doesNotContain(APP + "/6/artifact/x");
        }
    }

    @Test
    void aMissingArtifactIsNotFound() {
        assertThatThrownBy(() -> port.openArtifact(call(), JOB, 7, "reports/junit.xml"))
                .extracting(e -> ((GatewayException) e).code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThatThrownBy(() -> port.openArtifact(call(), JOB, 8, "out/app.jar")).as("build 404")
                .extracting(e -> ((GatewayException) e).code()).isEqualTo(ErrorCode.NOT_FOUND);
    }

    // ------------------------------------------------------------------------------- console

    @Test
    void theWholeConsoleLogIsStreamed() throws IOException {
        String text = "line 1\n".repeat(50_000);
        jenkins.on("GET", APP + "/7/consoleText", ex -> FakeJenkins.respond(ex, 200, "text/plain", text));
        jenkins.logState(APP + "/7", false);
        try (LogStream log = port.openConsole(call(), JOB, 7)) {
            assertThat(log.live()).isFalse();
            assertThat(new String(log.body().readAllBytes(), StandardCharsets.UTF_8)).isEqualTo(text);
        }
        // Jenkins is asked whether it still writes the log before the log is opened (decision D12)
        assertThat(jenkins.requests()).extracting(r -> r.method() + " " + r.path()).containsExactly(
                "GET " + APP + "/api/json", "HEAD " + APP + "/7/logText/progressiveText", "GET " + APP + "/7/consoleText");
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void aRunningBuildsLogIsMarkedLive() throws IOException {
        jenkins.on("GET", APP + "/7/consoleText", ex -> FakeJenkins.respond(ex, 200, "text/plain", "tick 1\n"));
        jenkins.logState(APP + "/7", true);
        try (LogStream log = port.openConsole(call(), JOB, 7)) {
            assertThat(log.live()).isTrue();
            assertThat(new String(log.body().readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("tick 1\n");
        }
    }

    @Test
    void withoutAnAnswerToTheLogStateTheLogIsNotOpened() throws Exception {
        jenkins.on("GET", APP + "/7/consoleText", ex -> FakeJenkins.respond(ex, 200, "text/plain", "x"));
        // no progressiveText route: 404
        assertThatThrownBy(() -> port.openConsole(call(), JOB, 7))
                .extracting(e -> ((GatewayException) e).code()).isEqualTo(ErrorCode.NOT_FOUND);
        try (FakeJenkins other = FakeJenkins.http()) {
            jenkins.on("HEAD", APP + "/7/logText/progressiveText", FakeJenkins.redirect(302, other.baseUrl() + "/x"));
            assertThatThrownBy(() -> port.openConsole(call(), JOB, 7))
                    .extracting(e -> ((GatewayException) e).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
            assertThat(other.requests()).isEmpty();
        }
        assertThat(paths()).doesNotContain(APP + "/7/consoleText");
    }

    @Test
    void aSecretInTheLogFailsTheRead() throws IOException {
        jenkins.logState(APP + "/7", false);
        jenkins.on("GET", APP + "/7/consoleText", ex -> FakeJenkins.respond(ex, 200, "text/plain",
                "x".repeat(100_000) + Harness.JENKINS_TOKEN + "\nmore"));
        try (LogStream log = port.openConsole(call(), JOB, 7)) {
            InputStream in = log.body();
            assertThatThrownBy(in::readAllBytes).isInstanceOf(LogStream.SecretFound.class);
        }
        jenkins.on("GET", APP + "/7/consoleText", ex -> FakeJenkins.respond(ex, 200, "text/plain",
                "agent token " + Harness.AGENT_TOKEN));
        try (LogStream log = port.openConsole(call(), JOB, 7)) {
            assertThatThrownBy(() -> log.body().readAllBytes()).isInstanceOf(LogStream.SecretFound.class);
        }
    }

    @Test
    void theConsoleOfAnUnknownBuildIsNotFoundAndRedirectsAreNotFollowed() throws Exception {
        assertThatThrownBy(() -> port.openConsole(call(), JOB, 8))
                .extracting(e -> ((GatewayException) e).code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThatThrownBy(() -> port.openConsole(call(), JobName.parse("team/gone", "job"), 7))
                .extracting(e -> ((GatewayException) e).code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(paths()).doesNotContain("/job/team/job/gone/7/consoleText");
        try (FakeJenkins other = FakeJenkins.http()) {
            jenkins.logState(APP + "/7", false);
            jenkins.on("GET", APP + "/7/consoleText", FakeJenkins.redirect(302, other.baseUrl() + "/log"));
            assertThatThrownBy(() -> port.openConsole(call(), JOB, 7))
                    .extracting(e -> ((GatewayException) e).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
            assertThat(other.requests()).isEmpty();
        }
    }

    @Test
    void buildNumbersArePositive() {
        assertThatThrownBy(() -> port.openConsole(call(), JOB, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> port.artifacts(call(), JOB, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThat(jenkins.requests()).isEmpty();
    }
}
