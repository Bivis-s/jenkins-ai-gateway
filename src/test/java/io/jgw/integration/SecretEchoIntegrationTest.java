package io.jgw.integration;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.AllowRule;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * AGENTS.md §2 invariant 9: text and JSON responses are scanned for the Jenkins token and the gateway's agent tokens. A build makes
 * Jenkins echo a secret (passed as a build parameter, so it reaches the parameter list, the console log and a text
 * artifact); every text/JSON route that would carry it must refuse with {@code UPSTREAM_ERROR} instead.
 */
class SecretEchoIntegrationTest extends IntegrationTestBase {

    static final String JOB = "demo/freestyle-params";

    static GatewayInstance gw;
    static AgentClient agent;
    static String agentToken;
    /** A second token: withheld responses are counted per token (5 per hour pause it), so each test has its own. */
    static AgentClient agent2;

    @BeforeAll
    static void startGateway() {
        gw = GatewayInstance.startFresh();
        gw.jenkins();
        gw.rules(AllowRule.of("demo/**", true, true, false));
        gw.enableAllOperations();
        agent = agent(gw, "echo-agent");
        agentToken = AGENT_TOKENS.getLast();
        agent2 = agent(gw, "echo-agent-2");
    }

    @AfterAll
    static void stopGateway() {
        if (gw != null) {
            gw.close();
            GatewayInstance.deleteQuietly(gw.dataDir);
        }
    }

    @Test
    void anEchoedAgentTokenIsNeverReturned() {
        assertSecretIsWithheld(agent, agentToken);
    }

    @Test
    void anEchoedJenkinsTokenIsNeverReturned() {
        assertSecretIsWithheld(agent2, ItEnv.JENKINS_TOKEN);
    }

    private static void assertSecretIsWithheld(AgentClient agent, String secret) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("GREETING", "echo " + secret + " " + Instant.now().toEpochMilli());
        params.put("TARGET", "dev");
        JsonNode t = agent.post("/builds/trigger", Map.of("job", JOB, "parameters", params, "waitForStartSeconds", 20)).result();
        // the trigger response itself does not echo parameters; wait via Jenkins directly (builds.get would be refused)
        long queueId = t.path("queueId").asLong();
        long number = waitForBuildOfQueueItem(queueId);
        String build = Long.toString(number);

        for (AgentClient.Resp r : new AgentClient.Resp[] {
                agent.get("/builds/describe", "job", JOB, "build", build),
                agent.get("/builds/log", "job", JOB, "build", build),
                agent.get("/builds/log", "job", JOB, "build", build, "grep", "greeting"),
                agent.get("/builds/log", "job", JOB, "build", build, "start", 0),
                agent.get("/builds/artifact", "job", JOB, "build", build, "path", "out/result.txt")}) {
            if (r.target().contains("/builds/artifact")) {
                // binary artifacts are documented as not scanned (decision D4); only make sure it is an attachment
                assertThat(r.header("Content-Type")).isEqualTo("application/octet-stream");
                continue;
            }
            assertThat(r.status()).as(r.toString()).isEqualTo(502);
            // indistinguishable from any other unexpected upstream response
            assertThat(r.error("UPSTREAM_ERROR").path("message").asString()).isEqualTo("Unexpected response from Jenkins.");
            assertThat(r.json().path("hint").isNull()).as(r.toString()).isTrue();
            assertThat(r.text()).doesNotContain(secret);
        }
        // unaffected neighbours still work
        assertThat(agent.get("/builds/artifacts", "job", JOB, "build", build).status()).isEqualTo(200);
        RECORDER.exchanges.removeIf(e -> e.target().contains("/builds/artifact?")); // its body carries the secret by design

        // 4 responses were withheld; the 5th pauses the token for every operation except help and status
        assertThat(agent.get("/builds/log", "job", JOB, "build", build, "start", 0).status()).isEqualTo(502);
        AgentClient.Resp paused = agent.get("/builds/artifacts", "job", JOB, "build", build);
        assertThat(paused.status()).as(paused.toString()).isEqualTo(429);
        assertThat(paused.error("RATE_LIMITED").path("hint").asString()).contains("Contact the administrator");
        assertThat(agent.get("/status").status()).isEqualTo(200);
        assertThat(agent.get("/help").status()).isEqualTo(200);
    }

    private static long waitForBuildOfQueueItem(long queueId) {
        Instant until = Instant.now().plusSeconds(60);
        while (Instant.now().isBefore(until)) {
            JsonNode item = JenkinsDirect.json("/queue/item/" + queueId + "/api/json?tree=executable%5Bnumber%5D");
            JsonNode n = item.path("executable").path("number");
            if (n.isIntegralNumber()) {
                long number = n.asLong();
                waitUntilFinished(number);
                return number;
            }
            AgentScenarioIntegrationTest.sleep(500);
        }
        throw new AssertionError("queue item " + queueId + " did not start");
    }

    private static void waitUntilFinished(long number) {
        Instant until = Instant.now().plusSeconds(60);
        while (Instant.now().isBefore(until)) {
            JsonNode b = JenkinsDirect.json(JenkinsDirect.jobPath(JOB) + "/" + number + "/api/json?tree=building");
            if (!b.path("building").asBoolean()) {
                return;
            }
            AgentScenarioIntegrationTest.sleep(500);
        }
        throw new AssertionError("build " + number + " did not finish");
    }
}
