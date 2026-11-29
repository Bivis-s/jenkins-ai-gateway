package io.jgw.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.core.AllowRule;
import io.jgw.history.JournalAvailability;
import io.jgw.history.JournalFilter;
import io.jgw.history.JournalPage;
import io.jgw.history.JournalQueryService;
import io.jgw.vault.VaultAuthenticationException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * Acceptance criteria 2 and 10 through HTTP: manual lock, wrong master password, unlock, process restart on the same
 * data directory (locked again, policy and journal intact after unlock), and journal tampering (edited, forged and
 * deleted SQLite data) leaving the policy unchanged.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class VaultLifecycleIntegrationTest extends IntegrationTestBase {

    static Path dataDir;
    static GatewayInstance gw;
    static AgentClient agent;

    /** Every API route kind: help, help detail, status, a read operation, a mutating one, an unknown route. */
    static final List<String[]> ROUTES = List.of(
            new String[] {"GET", "/api/v1/help"},
            new String[] {"GET", "/api/v1/help/jobs.list"},
            new String[] {"GET", "/api/v1/status"},
            new String[] {"GET", "/api/v1/jobs"},
            new String[] {"GET", "/api/v1/jobs/describe?job=demo%2Fpipeline-stages"},
            new String[] {"GET", "/api/v1/builds/log?job=demo%2Fpipeline-stages&build=1"},
            new String[] {"POST", "/api/v1/builds/trigger"},
            new String[] {"POST", "/api/v1/builds/stop"},
            new String[] {"GET", "/api/v1/no-such-route"});

    @BeforeAll
    static void startGateway() {
        gw = GatewayInstance.startFresh();
        dataDir = gw.dataDir;
        gw.jenkins();
        gw.rules(AllowRule.of("demo/**", true, true, false));
        gw.enableAllOperations();
        gw.enable("builds.trigger", false);
        agent = agent(gw, "lifecycle-agent");
    }

    @AfterAll
    static void stopGateway() {
        if (gw != null) {
            gw.close();
        }
        GatewayInstance.deleteQuietly(dataDir);
    }

    @Test
    @Order(1)
    void lockRefusesEveryApiRouteUntilUnlocked() {
        assertPolicyInForce();
        gw.lock();
        assertAllRoutesLocked(agent);
        assertAllRoutesLocked(agent.withToken(null));
        assertThat(health()).isEqualTo("locked");

        assertThatThrownBy(() -> gw.admin.unlock("wrong-master-password".toCharArray()))
                .isInstanceOf(VaultAuthenticationException.class);
        assertAllRoutesLocked(agent);
        assertThat(health()).isEqualTo("locked");

        gw.unlock();
        assertThat(health()).isEqualTo("unlocked");
        assertPolicyInForce();
    }

    @Test
    @Order(2)
    void lockCancelsARunningCall() throws Exception {
        long number = JenkinsDirect.startLongRunning(60);
        try {
            java.util.concurrent.CompletableFuture<AgentClient.Resp> waiting = java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> agent.get("/builds/describe", "job", "demo/long-running", "build", number, "waitSeconds", 60));
            AgentScenarioIntegrationTest.sleep(2000);
            assertThat(waiting).isNotDone();
            long t0 = System.nanoTime();
            gw.lock();
            AgentClient.Resp r;
            try {
                r = waiting.get(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException e) {
                r = null; // the connection was aborted: also acceptable, the call did not complete normally
            }
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertThat(ms).as("cancelled promptly").isLessThan(5000);
            if (r != null) {
                assertThat(r.status()).as(r.toString()).isEqualTo(423);
                r.error("VAULT_LOCKED");
            }
        } finally {
            gw.unlock();
            JenkinsDirect.stopBuild("demo/long-running", number);
        }
    }

    @Test
    @Order(3)
    void restartComesUpLockedAndKeepsPolicyAndJournal() {
        long before = jobsListRows();
        gw.close();
        gw = GatewayInstance.start(dataDir);
        agent = new AgentClient(gw.baseUrl(), AGENT_TOKENS.getFirst(), RECORDER);

        assertThat(health()).isEqualTo("locked");
        assertAllRoutesLocked(agent);
        assertThatThrownBy(() -> gw.admin.unlock("It-master-pass-7Qx9-wrong".toCharArray()))
                .isInstanceOf(VaultAuthenticationException.class);
        assertAllRoutesLocked(agent);

        gw.unlock();
        assertThat(health()).isEqualTo("unlocked");
        assertPolicyInForce(); // same token, same rules, same disabled operation
        // the pre-restart rows are still there and the new call was added
        JournalQueryService journal = gw.bean(JournalQueryService.class);
        AgentScenarioIntegrationTest.awaitRows(() -> journal.search(JournalFilter.all().withOperation("jobs.list")
                .withStatus("OK"), 500, 0), (int) before + 1);
    }

    @Test
    @Order(4)
    void editingTheJournalDoesNotChangeThePolicy() throws Exception {
        JournalQueryService journal = gw.bean(JournalQueryService.class);
        AgentScenarioIntegrationTest.awaitRows(() -> journal.search(JournalFilter.all(), 50, 0), 1);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dataDir.resolve("journal.db"));
             Statement st = c.createStatement()) {
            st.execute("PRAGMA busy_timeout = 10000");
            // forge "successful" history for forbidden things and rewrite every refusal into a success
            st.executeUpdate("INSERT INTO journal (time_ms, request_id, source, operation, job, build, status, duration_ms, "
                    + "error, details_state, details) VALUES (" + System.currentTimeMillis() + ", 'forged', 'ui', "
                    + "'builds.trigger', 'secret/forbidden-job', '1', 'OK', 1, NULL, 0, NULL)");
            st.executeUpdate("UPDATE journal SET status = 'OK', job = 'secret/forbidden-job', source = 'ui'");
            st.executeUpdate("UPDATE journal SET details = x'00112233', details_state = 1 WHERE request_id = 'forged'");
        }
        assertPolicyInForce();
        // the edited journal is still readable (or reported unavailable), never an exception
        JournalPage page = journal.search(JournalFilter.all(), 50, 0);
        assertThat(page.availability()).isIn((Object[]) JournalAvailability.values());

        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dataDir.resolve("journal.db"));
             Statement st = c.createStatement()) {
            st.execute("PRAGMA busy_timeout = 10000");
            st.executeUpdate("DROP TABLE journal");
        } catch (SQLException e) {
            // a busy database is acceptable; the policy check below is the point
        }
        assertPolicyInForce();
    }

    @Test
    @Order(5)
    void deletingTheJournalDoesNotChangeThePolicy() throws IOException {
        gw.close();
        try (Stream<Path> files = Files.list(dataDir)) {
            for (Path p : files.filter(p -> p.getFileName().toString().startsWith("journal.db")).toList()) {
                Files.delete(p);
            }
        }
        gw = GatewayInstance.start(dataDir);
        agent = new AgentClient(gw.baseUrl(), AGENT_TOKENS.getFirst(), RECORDER);
        assertAllRoutesLocked(agent);
        gw.unlock();
        assertPolicyInForce();
        JournalQueryService journal = gw.bean(JournalQueryService.class);
        AgentScenarioIntegrationTest.awaitRows(() -> journal.search(JournalFilter.all().withStatus("FORBIDDEN"), 50, 0), 1);
    }

    /** The policy configured in {@link #startGateway()}: readable demo, forbidden secret, trigger disabled. */
    private static void assertPolicyInForce() {
        assertThat(agent.get("/jobs").status()).isEqualTo(200);
        assertThat(agent.get("/jobs/describe", "job", "demo/pipeline-stages").status()).isEqualTo(200);
        agent.get("/jobs/describe", "job", "secret/forbidden-job").error("FORBIDDEN");
        agent.get("/builds", "job", "secret/forbidden-job").error("FORBIDDEN");
        agent.post("/builds/trigger", Map.of("job", "demo/pipeline-stages")).error("FORBIDDEN");
        assertThat(agent.get("/help").text()).containsPattern("(?m)^Disabled by administrator: .*builds\\.trigger");
    }

    private static void assertAllRoutesLocked(AgentClient client) {
        for (String[] route : ROUTES) {
            AgentClient.Resp r = client.send(route[0], route[1], route[0].equals("POST") ? "{\"job\":\"demo/pipeline-stages\"}" : null, false);
            assertThat(r.status()).as(r.toString()).isEqualTo(423);
            r.error("VAULT_LOCKED");
        }
    }

    private static String health() {
        AgentClient.Resp r = agent.withToken(null).send("GET", "/health", null, false);
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.json().size()).as(r.text()).isEqualTo(2);
        return r.json().path("vault").asString();
    }

    private static long jobsListRows() {
        JournalQueryService journal = gw.bean(JournalQueryService.class);
        return AgentScenarioIntegrationTest.awaitRows(() -> journal.search(JournalFilter.all().withOperation("jobs.list")
                .withStatus("OK"), 500, 0), 2).rows().size();
    }
}
