package io.jgw.integration;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.AllowRule;
import io.jgw.core.GatewayHeaders;
import io.jgw.core.Limits;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Acceptance criterion 12: reading a 100 MiB console log through the gateway stays within the response size limit,
 * marks truncation, answers within seconds and does not buffer the log in memory.
 */
class BigLogIntegrationTest extends IntegrationTestBase {

    static final String JOB = "demo/big-log";
    static final long HUNDRED_MIB = 100L * Limits.MIB;

    static GatewayInstance gw;
    static AgentClient agent;
    static long build;
    static long size;

    @BeforeAll
    static void startGatewayAndFindTheBigLog() {
        gw = GatewayInstance.startFresh();
        gw.jenkins();
        gw.rules(AllowRule.of(JOB, true, true, false));
        gw.enableAllOperations();
        agent = agent(gw, "big-log-agent");
        build = findOrCreateBigLogBuild();
        size = Long.parseLong(agent.get("/builds/log", "job", JOB, "build", build, "start", 0, "maxBytes", 1024)
                .header(GatewayHeaders.LOG_SIZE));
        assertThat(size).isGreaterThan(HUNDRED_MIB);
    }

    @AfterAll
    static void stopGateway() {
        if (gw != null) {
            gw.close();
            GatewayInstance.deleteQuietly(gw.dataDir);
        }
    }

    private static long findOrCreateBigLogBuild() {
        JsonNode builds = agent.get("/builds", "job", JOB, "limit", 50).result().path("builds");
        for (JsonNode b : builds) {
            if (!"SUCCESS".equals(b.path("result").asString())) {
                continue;
            }
            long n = b.path("number").asLong();
            AgentClient.Resp r = agent.get("/builds/log", "job", JOB, "build", n, "start", 0, "maxBytes", 1024);
            if (Long.parseLong(r.header(GatewayHeaders.LOG_SIZE)) > HUNDRED_MIB) {
                return n;
            }
        }
        JsonNode t = agent.post("/builds/trigger", Map.of("job", JOB, "parameters", Map.of("SIZE_MB", "100"),
                "waitForStartSeconds", 20)).result();
        long n = t.path("build").isIntegralNumber() ? t.path("build").asLong() : AgentScenarioIntegrationTest.waitForStartWith(agent, t.path("queueId").asLong());
        JsonNode done = agent.get("/builds/describe", "job", JOB, "build", n, "waitSeconds", 90).result();
        assertThat(done.path("result").asString()).isEqualTo("SUCCESS");
        return n;
    }

    @Test
    void everyLogModeIsBoundedFastAndMarksTruncation() {
        int chunk = Limits.DEFAULT_LOG_CHUNK_BYTES;
        long heapBefore = usedHeapAfterGc();

        AgentClient.Resp tail = timed(() -> agent.get("/builds/log", "job", JOB, "build", build));
        assertThat(tail.status()).as(tail.toString()).isEqualTo(200);
        assertThat(tail.body().length).isLessThanOrEqualTo(chunk);
        assertThat(tail.text().lines().count()).isEqualTo(200);
        assertThat(tail.text()).endsWith("Finished: SUCCESS\n").contains("BIG-LOG DONE");
        assertThat(tail.header(GatewayHeaders.LOG_SIZE)).isEqualTo(Long.toString(size));
        assertThat(tail.header(GatewayHeaders.LOG_MORE)).isEqualTo("false");

        AgentClient.Resp tail5000 = timed(() -> agent.get("/builds/log", "job", JOB, "build", build, "tailLines", 5000));
        assertThat(tail5000.body().length).isLessThanOrEqualTo(chunk);
        assertThat(tail5000.header(GatewayHeaders.TRUNCATED)).isEqualTo("true"); // 5000 x 100 bytes > 64 KiB
        assertThat(tail5000.text()).endsWith("Finished: SUCCESS\n");

        // the needle is in the middle, beyond the 20 MiB scan window from the end: not found, truncation reported
        AgentClient.Resp needle = timed(() -> agent.get("/builds/log", "job", JOB, "build", build, "grep", "NEEDLE"));
        assertThat(needle.status()).as(needle.toString()).isEqualTo(200);
        assertThat(needle.body().length).isLessThanOrEqualTo(chunk);
        assertThat(needle.header(GatewayHeaders.TRUNCATED)).isEqualTo("true");
        assertThat(needle.text()).doesNotContain("NEEDLE: middle");

        AgentClient.Resp done = timed(() -> agent.get("/builds/log", "job", JOB, "build", build, "grep", "big-log done",
                "ignoreCase", "true"));
        assertThat(done.text()).containsPattern("(?m)^[0-9]+.BIG-LOG DONE$");
        assertThat(done.header(GatewayHeaders.LOG_MATCHES)).isEqualTo("1");

        // a grep with many matches is cut at the chunk limit
        AgentClient.Resp many = timed(() -> agent.get("/builds/log", "job", JOB, "build", build, "grep", "0", "maxMatches", 1000));
        assertThat(many.body().length).isLessThanOrEqualTo(chunk);
        assertThat(many.header(GatewayHeaders.TRUNCATED)).isEqualTo("true");

        long start = size - 1000;
        AgentClient.Resp range = timed(() -> agent.get("/builds/log", "job", JOB, "build", build, "start", start, "maxBytes", 600));
        assertThat(range.header(GatewayHeaders.LOG_MODE)).isEqualTo("range");
        assertThat(range.body().length).isLessThanOrEqualTo(600);
        long next = Long.parseLong(range.header(GatewayHeaders.LOG_NEXT_START));
        assertThat(next).isGreaterThan(start).isLessThanOrEqualTo(start + 600); // cut at the last complete line
        assertThat(range.text()).endsWith("\n");
        AgentClient.Resp rest = timed(() -> agent.get("/builds/log", "job", JOB, "build", build, "start", next));
        assertThat(rest.header(GatewayHeaders.LOG_NEXT_START)).isEqualTo(Long.toString(size));
        assertThat(rest.text()).endsWith("Finished: SUCCESS\n");

        AgentClient.Resp fromZero = timed(() -> agent.get("/builds/log", "job", JOB, "build", build, "start", 0));
        assertThat(fromZero.body().length).isLessThanOrEqualTo(chunk);
        assertThat(Long.parseLong(fromZero.header(GatewayHeaders.LOG_NEXT_START))).isLessThanOrEqualTo(chunk);

        long growth = usedHeapAfterGc() - heapBefore;
        System.out.println("big-log: heap growth " + (growth / 1024) + " KiB");
        assertThat(growth).as("heap growth after reading a 100 MiB log").isLessThan(64L * Limits.MIB);
    }

    private static AgentClient.Resp timed(java.util.function.Supplier<AgentClient.Resp> call) {
        long t0 = System.nanoTime();
        AgentClient.Resp r = call.get();
        Duration took = Duration.ofNanos(System.nanoTime() - t0);
        assertThat(r.status()).as(r.toString()).isEqualTo(200);
        assertThat(took).as("%s took %s", r.target(), took).isLessThan(Duration.ofSeconds(15));
        return r;
    }

    private static long usedHeapAfterGc() {
        MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
        for (int i = 0; i < 3; i++) {
            System.gc();
            AgentScenarioIntegrationTest.sleep(100);
        }
        return mem.getHeapMemoryUsage().getUsed();
    }
}
