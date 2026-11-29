package io.jgw.integration;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.AllowRule;
import io.jgw.core.Limits;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Upstream failure modes with real processes: Jenkins rejecting the stored credentials, and Jenkins not reachable.
 * The agent gets the documented codes quickly, and no message carries the Jenkins address.
 */
class UpstreamFailureIntegrationTest extends IntegrationTestBase {

    static GatewayInstance gw;
    static AgentClient agent;

    @BeforeAll
    static void startGateway() {
        gw = GatewayInstance.startFresh();
        gw.rules(AllowRule.of("demo/**", true, true, true));
        gw.enableAllOperations();
        Limits d = Limits.defaults();
        gw.limits(new Limits(2, 10, d.triggersPerHour(), d.stopsPerHour(), d.maxConcurrentOperations(),
                d.maxConcurrentDownloads(), d.logChunkBytes(), d.logScanBytes(), d.artifactMaxBytes(),
                d.artifactDownloadTimeoutSeconds(), d.pageSize()));
        agent = agent(gw, "upstream-agent");
    }

    @AfterAll
    static void stopGateway() {
        if (gw != null) {
            gw.close();
            GatewayInstance.deleteQuietly(gw.dataDir);
        }
    }

    @Test
    void jenkinsNotConfiguredIsAnUpstreamProblemNotACrash() {
        // fresh vault without a Jenkins connection: refused with a JSON error, never a 500
        GatewayInstance fresh = GatewayInstance.startFresh();
        try {
            fresh.rules(AllowRule.of("demo/**", true, false, false));
            fresh.enableAllOperations();
            String token = fresh.token("unconfigured").plaintext();
            AGENT_TOKENS.add(token);
            AgentClient a = new AgentClient(fresh.baseUrl(), token, RECORDER);
            AgentClient.Resp r = a.get("/jobs");
            assertThat(r.status()).as(r.toString()).isBetween(400, 599);
            assertThat(r.status()).isNotEqualTo(500);
            assertThat(r.header("Content-Type")).startsWith("application/json");
            assertThat(a.get("/status").status()).isEqualTo(200);
        } finally {
            fresh.close();
            GatewayInstance.deleteQuietly(fresh.dataDir);
        }
    }

    @Test
    void wrongJenkinsTokenIsUpstreamAuth() {
        String wrong = "11aabbccddeeff0011223344556677ff";
        FORBIDDEN_IN_RESPONSES.add(wrong);
        gw.jenkins(ItEnv.JENKINS_URL, ItEnv.JENKINS_USER, wrong);
        for (AgentClient.Resp r : new AgentClient.Resp[] {
                agent.get("/jobs"),
                agent.get("/jobs/describe", "job", "demo/pipeline-stages"),
                agent.get("/builds/log", "job", "demo/pipeline-stages", "build", "1"),
                agent.post("/builds/trigger", Map.of("job", "demo/pipeline-stages"))}) {
            assertThat(r.status()).as(r.toString()).isEqualTo(502);
            JsonNode e = r.error("UPSTREAM_AUTH");
            assertThat(e.path("hint").asString().toLowerCase()).contains("administrator");
            assertThat(r.text()).doesNotContain(ItEnv.JENKINS_USER).doesNotContain("127.0.0.1");
        }
        gw.jenkins(); // the right token again
        assertThat(agent.get("/jobs").status()).isEqualTo(200);
    }

    @Test
    void unreachableJenkinsFailsFastWithoutTheAddress() {
        int closedPort = closedPort();
        String authority = "127.0.0.1:" + closedPort;
        FORBIDDEN_IN_RESPONSES.add(authority);
        gw.jenkins("http://" + authority, ItEnv.JENKINS_USER, ItEnv.JENKINS_TOKEN);
        try {
            for (int i = 0; i < 2; i++) {
                long t0 = System.nanoTime();
                AgentClient.Resp r = i == 0 ? agent.get("/jobs/describe", "job", "demo/pipeline-stages")
                        : agent.get("/builds/log", "job", "demo/pipeline-stages", "build", "1");
                Duration took = Duration.ofNanos(System.nanoTime() - t0);
                assertThat(took).isLessThan(Duration.ofSeconds(12));
                assertThat(r.status()).as(r.toString()).isIn(502, 504);
                assertThat(r.code()).isIn("UPSTREAM_ERROR", "TIMEOUT");
                assertThat(r.text()).doesNotContain(Integer.toString(closedPort)).doesNotContain("127.0.0.1")
                        .doesNotContain("Connection refused").doesNotContain("Exception");
            }
        } finally {
            gw.jenkins();
        }
        assertThat(agent.get("/jobs").status()).isEqualTo(200);
    }

    private static int closedPort() {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return s.getLocalPort(); // closed again when this returns: nothing listens there
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
