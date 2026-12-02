package io.jgw.integration;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.AllowRule;
import io.jgw.core.Limits;
import java.time.Duration;
import java.util.Arrays;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Acceptance criterion 15 (decision D11): {@code logs.download} against the real test Jenkins. The complete log of a
 * finished build equals Jenkins' own {@code consoleText} byte for byte; of a running build it is the log up to the
 * first read, a prefix of what Jenkins serves later; a log above the artifact size limit is refused before any byte;
 * the operation starts disabled. Acceptance criterion 17 (decision D12): following a running build with
 * {@code logs.get} returns its log exactly once, without gap or overlap, and the download of a running build stays a
 * prefix of the final log.
 */
class LogsDownloadIntegrationTest extends IntegrationTestBase {

    static final String ROUTE = "/builds/log-file";
    static final String STAGES = "demo/pipeline-stages";
    static final String BIG = "demo/big-log";

    static GatewayInstance gw;
    static AgentClient agent;

    @BeforeAll
    static void startGateway() {
        gw = GatewayInstance.startFresh();
        gw.jenkins();
        gw.rules(AllowRule.of("demo/**", true, false, false));
        agent = agent(gw, "logs-download-agent");
        // a new operation is disabled in a fresh vault until the administrator enables it; nothing is read meanwhile
        agent.get(ROUTE, "job", STAGES).error("FORBIDDEN");
        gw.enable("logs.download", true);
        gw.enable("logs.get", true);
    }

    @AfterAll
    static void stopGateway() {
        if (gw != null) {
            gw.close();
            GatewayInstance.deleteQuietly(gw.dataDir);
        }
    }

    private static long lastCompleted(String job) {
        return JenkinsDirect.json(JenkinsDirect.jobPath(job) + "/lastCompletedBuild/api/json?"
                + JenkinsDirect.tree("number")).path("number").asLong();
    }

    @Test
    void theCompleteLogOfAFinishedBuildIsJenkinsConsoleTextByteForByte() {
        long build = lastCompleted(STAGES);
        assertThat(build).isPositive();

        byte[] jenkins = JenkinsDirect.consoleText(STAGES, build);
        AgentClient.Resp r = agent.get(ROUTE, "job", STAGES, "build", build);
        assertThat(r.status()).as(r.toString()).isEqualTo(200);
        assertThat(r.body()).isEqualTo(jenkins);
        // raw: ANSI colour sequences are kept (API-NOTES: consoleText keeps them), lines are not cut
        assertThat(r.text()).contains("\u001B[").contains("Finished: ");
        assertThat(r.header("Content-Type")).isEqualTo("application/octet-stream");
        assertThat(r.header("Content-Length")).isEqualTo(Integer.toString(jenkins.length));
        assertThat(r.header("Content-Disposition"))
                .isEqualTo("attachment; filename=\"demo__pipeline-stages_" + build + "_console.log\"");
        assertThat(r.headers().map().keySet()).filteredOn(h -> h.toLowerCase().startsWith("x-gateway-"))
                .containsExactly("x-gateway-request-id");

        // an alias is resolved to the build number, which names the file
        AgentClient.Resp alias = agent.get(ROUTE, "job", STAGES, "build", "lastCompletedBuild");
        assertThat(alias.status()).isEqualTo(200);
        assertThat(alias.header("Content-Disposition")).contains("_" + build + "_console.log");
        assertThat(alias.body()).isEqualTo(jenkins);

        agent.get(ROUTE, "job", STAGES, "build", 999_999).error("NOT_FOUND");
        agent.get(ROUTE, "job", "secret/forbidden-job").error("FORBIDDEN");
    }

    @Test
    void ofARunningBuildTheLogUpToTheFirstReadIsReturned() {
        long build = JenkinsDirect.startLongRunning(40);
        try {
            // durable output reaches the log with a few seconds of delay, and the last bytes of a running build's log
            // are held back (D12): wait until several tick lines are written
            JenkinsDirect.pause(14_000);
            AgentClient.Resp r = agent.get(ROUTE, "job", "demo/long-running", "build", build);
            assertThat(r.status()).as(r.toString()).isEqualTo(200);
            assertThat(r.header("Content-Length")).isEqualTo(Integer.toString(r.body().length));
            assertThat(r.text()).contains("tick ");
            JenkinsDirect.pause(3_000);
            byte[] later = JenkinsDirect.consoleText("demo/long-running", build);
            assertThat(later.length).isGreaterThan(r.body().length);
            assertThat(Arrays.copyOf(later, r.body().length)).as("a prefix of the log Jenkins serves later")
                    .isEqualTo(r.body());
            assertThat(JenkinsDirect.result("demo/long-running", build)).as("still running").isNull();
        } finally {
            JenkinsDirect.stopBuild("demo/long-running", build);
        }
    }

    @Test
    void followingARunningBuildReturnsItsFinalLogExactlyOnce() {
        long build = JenkinsDirect.startLongRunning(15);
        java.io.ByteArrayOutputStream followed = new java.io.ByteArrayOutputStream();
        try {
            long start = 0;
            int calls = 0;
            int whileRunning = 0;
            boolean more = true;
            long deadline = System.nanoTime() + Duration.ofMinutes(3).toNanos();
            while (more) {
                assertThat(System.nanoTime()).as("the build ends in time").isLessThan(deadline);
                // small chunks, so that cuts fall inside lines and characters, too
                AgentClient.Resp r = agent.get("/builds/log", "job", "demo/long-running", "build", build,
                        "start", start, "maxBytes", 97);
                assertThat(r.status()).as(r.toString()).isEqualTo(200);
                followed.writeBytes(r.body());
                long next = Long.parseLong(r.header("X-Gateway-Log-Next-Start"));
                long size = Long.parseLong(r.header("X-Gateway-Log-Size"));
                assertThat(next).isBetween(start, size);
                more = "true".equals(r.header("X-Gateway-Log-More"));
                if (more && next == start) {
                    whileRunning++;
                    JenkinsDirect.pause(700);
                }
                start = next;
                calls++;
            }
            assertThat(calls).isGreaterThan(10);
            assertThat(whileRunning).as("the live end was reached while the build ran").isPositive();
            assertThat(JenkinsDirect.result("demo/long-running", build)).isNotNull();
            byte[] fin = JenkinsDirect.consoleText("demo/long-running", build);
            assertThat(new String(fin, java.nio.charset.StandardCharsets.UTF_8)).contains("long-running finished");
            assertThat(followed.toByteArray()).as("concatenated chunks equal the final consoleText")
                    .isEqualTo(fin);
        } finally {
            if (JenkinsDirect.result("demo/long-running", build) == null) {
                JenkinsDirect.stopBuild("demo/long-running", build);
            }
        }
    }

    @Test
    void aLogAboveTheArtifactSizeLimitIsRefusedBeforeAnyByte() {
        long build = JenkinsDirect.buildAndWait(BIG, "SIZE_MB=1", Duration.ofMinutes(2));
        byte[] jenkins = JenkinsDirect.consoleText(BIG, build);
        assertThat(jenkins.length).isGreaterThan(Limits.MIB);

        AgentClient.Resp whole = agent.get(ROUTE, "job", BIG, "build", build);
        assertThat(whole.status()).as(whole.toString()).isEqualTo(200);
        assertThat(whole.body()).isEqualTo(jenkins);

        Limits d = Limits.defaults();
        gw.limits(new Limits(d.connectTimeoutSeconds(), d.operationTimeoutSeconds(), d.triggersPerHour(),
                d.stopsPerHour(), d.maxConcurrentOperations(), d.maxConcurrentDownloads(), d.logChunkBytes(),
                d.logScanBytes(), Limits.MIN_ARTIFACT_MAX_BYTES, d.artifactDownloadTimeoutSeconds(), d.pageSize(),
                d.maxBatchRuns(), d.draftsPerToken(), d.archiveMaxBytes(), d.archiveDownloadTimeoutSeconds()));
        try {
            AgentClient.Resp refused = agent.get(ROUTE, "job", BIG, "build", build);
            assertThat(refused.status()).isEqualTo(413);
            refused.error("LIMIT_EXCEEDED");
            assertThat(refused.header("Content-Disposition")).isNull();
        } finally {
            gw.limits(d);
        }
    }
}
