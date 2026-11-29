package io.jgw.web.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.ErrorCode;
import io.jgw.core.JournalEntry;
import io.jgw.core.Limits;
import io.jgw.core.OperationCatalog;
import io.jgw.core.OperationResult;
import io.jgw.core.VaultState;
import io.jgw.web.help.AgentHelp;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Journal entries, help and status. */
class ApiJournalAndHelpHttpTest extends ApiHttpTestBase {

    private List<JournalEntry> waitForEntries(int count) {
        for (int i = 0; i < 100 && fake.journal().size() < count; i++) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
        // success entries are written right after the response is flushed: order by request start time
        return fake.journal().stream().sorted(java.util.Comparator.comparing(JournalEntry::time)).toList();
    }

    private static void assertNoSecrets(JournalEntry e) {
        String all = e + " " + e.error() + " " + e.job() + " " + e.source()
                + (e.sensitive() == null ? "" : " " + e.sensitive().parameters());
        assertThat(all).doesNotContain(FakeGateway.TOKEN, FakeGateway.TOKEN2, FakeGateway.UNKNOWN_TOKEN,
                FakeGateway.JENKINS_TOKEN, "Bearer");
    }

    // ------------------------------------------------------------------ journal

    @Test
    void successIsJournaledWithAgentSourceJobBuildAndRequestId() {
        RawHttp.Response r = authGet("/api/v1/builds/describe?job=team/app&build=lastFailedBuild");
        assertThat(r.status()).isEqualTo(200);
        JournalEntry e = waitForEntries(1).getFirst();
        assertThat(e.requestId()).isEqualTo(r.header("X-Gateway-Request-Id"));
        assertThat(e.source()).isEqualTo("agent:ci-agent");
        assertThat(e.operation()).isEqualTo("builds.get");
        assertThat(e.job()).isEqualTo("team/app");
        assertThat(e.build()).isEqualTo("lastFailedBuild");
        assertThat(e.success()).isTrue();
        assertThat(e.error()).isNull();
        assertThat(e.durationMs()).isGreaterThanOrEqualTo(0);
        assertThat(e.sensitive()).isNull();
        assertNoSecrets(e);
    }

    @Test
    void triggerDetailsGoOnlyIntoTheSensitivePart() {
        UPSTREAM.behave("builds.trigger", (req, ctx) -> {
            ctx.mutations().markSent();
            return OperationResult.JsonResult.of(Map.of("job", "team/app", "outcome", "started", "queueId", 77, "build", 12));
        });
        RawHttp.Response r = authPostJson("/api/v1/builds/trigger",
                "{\"job\":\"team/app\",\"parameters\":{\"ENV\":\"staging\",\"DRY\":false}}");
        assertThat(r.status()).isEqualTo(200);
        JournalEntry e = waitForEntries(1).getFirst();
        assertThat(e.operation()).isEqualTo("builds.trigger");
        assertThat(e.build()).isEqualTo("12");
        assertThat(e.sensitive().parameters()).isEqualTo(Map.of("ENV", "staging", "DRY", "false"));
        assertThat(e.sensitive().queueId()).isEqualTo(77L);
        assertThat(e.error()).isNull();
        assertThat(e.toString()).doesNotContain("staging");
        assertNoSecrets(e);
        // a trigger refused by the allowlist stores no parameters: before step 5 they are attacker-controlled noise
        assertError(authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/readonly\",\"parameters\":{\"ENV\":\"prod\"}}"),
                403, "FORBIDDEN");
        JournalEntry refused = waitForEntries(2).get(1);
        assertThat(refused.status()).isEqualTo(ErrorCode.FORBIDDEN);
        assertThat(refused.sensitive()).isNull();
        // a trigger refused after the allowlist check (here: over budget) still records its parameters
        fake.limits(new Limits(5, 30, 1, 1, 4, 2, 65536, 20L << 20, 500L << 20, 600, 50));
        assertError(authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/app\",\"parameters\":{\"ENV\":\"qa\"}}"),
                429, "RATE_LIMITED");
        JournalEntry limited = waitForEntries(3).get(2);
        assertThat(limited.status()).isEqualTo(ErrorCode.RATE_LIMITED);
        assertThat(limited.sensitive().parameters()).containsEntry("ENV", "qa");
        assertThat(limited.sensitive().queueId()).isNull();
    }

    @Test
    void everyRefusalClassIsJournaledWithoutTokens() {
        assertError(get("/api/v1/jobs/describe?job=team/app", http.auth(FakeGateway.UNKNOWN_TOKEN)), 401, "UNAUTHORIZED");
        assertError(get("/api/v1/jobs/describe?job=team/app"), 401, "UNAUTHORIZED");
        fake.disable("builds.stop");
        assertError(authPostJson("/api/v1/builds/stop", "{\"job\":\"team/app\",\"build\":1}"), 403, "FORBIDDEN");
        assertError(authGet("/api/v1/jobs/describe?job=other/secret"), 403, "FORBIDDEN");
        assertError(authGet("/api/v1/jobs/describe?job=team/app&x=1"), 400, "INVALID_ARGUMENT");
        assertError(authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/app\",\"job\":\"x\"}"), 400, "INVALID_ARGUMENT");
        fake.limits(new Limits(5, 30, 1, 1, 4, 2, 65536, 20L << 20, 500L << 20, 600, 50));
        assertThat(authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/app\"}").status()).isEqualTo(200);
        assertError(authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/app\"}"), 429, "RATE_LIMITED");
        assertError(authGet("/api/v1/nope"), 404, "NOT_FOUND");
        fake.state(VaultState.LOCKED);
        assertError(authGet("/api/v1/help"), 423, "VAULT_LOCKED");

        List<JournalEntry> entries = waitForEntries(10);
        assertThat(entries).hasSize(10);
        entries.forEach(ApiJournalAndHelpHttpTest::assertNoSecrets);
        assertThat(entries.get(0)).extracting(JournalEntry::source, JournalEntry::status, JournalEntry::operation)
                .containsExactly(JournalEntry.SOURCE_ANONYMOUS, ErrorCode.UNAUTHORIZED, "jobs.get");
        assertThat(entries.get(1).status()).isEqualTo(ErrorCode.UNAUTHORIZED);
        assertThat(entries.get(2)).extracting(JournalEntry::source, JournalEntry::status, JournalEntry::operation)
                .containsExactly("agent:ci-agent", ErrorCode.FORBIDDEN, "builds.stop");
        assertThat(entries.get(2).error()).contains("disabled");
        assertThat(entries.get(3)).extracting(JournalEntry::status, JournalEntry::job)
                .containsExactly(ErrorCode.FORBIDDEN, "other/secret");
        assertThat(entries.get(4).status()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
        assertThat(entries.get(5).status()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
        assertThat(entries.get(6).success()).isTrue();
        assertThat(entries.get(7).status()).isEqualTo(ErrorCode.RATE_LIMITED);
        assertThat(entries.get(8)).extracting(JournalEntry::status, JournalEntry::operation)
                .containsExactly(ErrorCode.NOT_FOUND, "unknown");
        assertThat(entries.get(9)).extracting(JournalEntry::source, JournalEntry::status, JournalEntry::operation)
                .containsExactly(JournalEntry.SOURCE_ANONYMOUS, ErrorCode.VAULT_LOCKED, "help");
    }

    @Test
    void earlyRefusalsRecordTheRawJobOfAGetButNeverParseAPostBody() {
        fake.disable("jobs.get");
        fake.disable("builds.stop");
        assertError(authGet("/api/v1/jobs/describe?job=other/secret"), 403, "FORBIDDEN");
        assertError(authPostJson("/api/v1/builds/stop", "{\"job\":\"team/app\",\"build\":1}"), 403, "FORBIDDEN");
        String longJob = "a/" + "x".repeat(3000);
        assertError(authGet("/api/v1/jobs/describe?job=" + longJob), 403, "FORBIDDEN");
        assertError(authGet("/api/v1/builds/describe?job=team/../app&build=1"), 400, "INVALID_ARGUMENT");
        assertError(authGet("/api/v1/builds/describe?job=%ZZ&build=1"), 400, "INVALID_ARGUMENT");
        List<JournalEntry> entries = waitForEntries(5);
        assertThat(entries.get(0)).extracting(JournalEntry::status, JournalEntry::job)
                .containsExactly(ErrorCode.FORBIDDEN, "other/secret");
        assertThat(entries.get(0).error()).contains("disabled");
        assertThat(entries.get(1).operation()).isEqualTo("builds.stop");
        assertThat(entries.get(1).job()).as("the unvalidated POST body is not read for the journal").isNull();
        assertThat(entries.get(2).job()).as("an unvalidated raw job is cut short")
                .hasSize(ApiJournal.MAX_RAW_JOB_CHARS).startsWith("a/xxx");
        assertThat(entries.get(3).job()).isEqualTo("team/../app");
        assertThat(entries.get(4).job()).as("malformed query: nothing recorded").isNull();
        assertThat(UPSTREAM.totalCalls()).isZero();
    }

    @Test
    void unauthenticatedFloodIsJournaledBounded() {
        for (int i = 0; i < 40; i++) {
            get("/api/v1/help", http.auth(FakeGateway.UNKNOWN_TOKEN));
        }
        List<JournalEntry> entries = waitForEntries(ApiJournal.ANONYMOUS_PER_WINDOW);
        assertThat(entries).hasSize(ApiJournal.ANONYMOUS_PER_WINDOW);
        assertThat(entries).allMatch(e -> e.source().equals(JournalEntry.SOURCE_ANONYMOUS));
        // the agent's own calls are still journaled individually
        assertThat(authGet("/api/v1/help").status()).isIn(200, 429);
    }

    @Test
    void failingJournalDoesNotBreakTheRequest() {
        fake.journalFails = true;
        assertThat(authGet("/api/v1/jobs/describe?job=team/app").status()).isEqualTo(200);
        assertError(authGet("/api/v1/jobs/describe?job=other/secret"), 403, "FORBIDDEN");
    }

    // ------------------------------------------------------------------ help and status

    @Test
    void helpIndexWithAllOperationsEnabled() {
        RawHttp.Response r = authGet("/api/v1/help");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.header("Content-Type")).isEqualToIgnoringCase("text/markdown;charset=utf-8");
        assertSecurityHeaders(r);
        String[] lines = r.body().split("\n");
        assertThat(lines.length).isLessThanOrEqualTo(AgentHelp.INDEX_MAX_LINES);
        for (String id : OperationCatalog.ids()) {
            assertThat(r.body()).contains(id + " ");
        }
        assertThat(r.body()).contains("Disabled by administrator: none")
                .contains(OperationCatalog.TYPICAL_FLOW).contains(OperationCatalog.UNTRUSTED_CONTENT_WARNING)
                .doesNotContain("secret-host");
        assertThat(r.body()).isEqualTo(AgentHelp.index(OperationCatalog.ids()));
        assertThat(UPSTREAM.totalCalls()).isZero();
    }

    @Test
    void helpIndexWithMixedEnabledOperations() {
        fake.enabled("jobs.list", "jobs.get", "logs.get");
        String body = authGet("/api/v1/help").body();
        assertThat(body.split("\n").length).isLessThanOrEqualTo(AgentHelp.INDEX_MAX_LINES);
        assertThat(body).contains("jobs.list ").contains("logs.get ").doesNotContain("builds.trigger   POST");
        String disabled = body.lines().filter(l -> l.startsWith("Disabled by administrator: ")).findFirst().orElseThrow();
        assertThat(disabled).contains("builds.trigger", "builds.stop", "artifacts.download").doesNotContain("jobs.get");
    }

    @Test
    void helpAndStatusAreAvailableWhenEveryOperationIsDisabledButNeedAToken() {
        fake.enabled();
        assertThat(authGet("/api/v1/help").body()).contains("No operations are enabled yet");
        assertThat(authGet("/api/v1/help/builds.trigger").status()).isEqualTo(200);
        assertThat(authGet("/api/v1/status").status()).isEqualTo(200);
        assertError(get("/api/v1/help"), 401, "UNAUTHORIZED");
        assertError(get("/api/v1/help/jobs.get"), 401, "UNAUTHORIZED");
        assertError(get("/api/v1/status"), 401, "UNAUTHORIZED");
    }

    @Test
    void helpDetailForEnabledDisabledAndUnknownOperations() {
        RawHttp.Response enabled = authGet("/api/v1/help/builds.trigger");
        assertThat(enabled.status()).isEqualTo(200);
        assertThat(enabled.body()).startsWith("# builds.trigger").contains("| job |").contains("curl ")
                .doesNotContain("Currently disabled");
        assertThat(enabled.body()).isEqualTo(AgentHelp.operation(OperationCatalog.get("builds.trigger"), true));
        fake.disable("builds.trigger");
        RawHttp.Response disabled = authGet("/api/v1/help/builds.trigger");
        assertThat(disabled.body()).contains("Currently disabled by the administrator").contains("| job |");
        assertError(authGet("/api/v1/help/builds.nope"), 404, "NOT_FOUND");
        assertError(authGet("/api/v1/help/"), 404, "NOT_FOUND");
        assertError(authGet("/api/v1/help?verbose=1"), 400, "INVALID_ARGUMENT");
    }

    @Test
    void statusShowsStateOperationsAndLimitsButNoJenkinsDetails() {
        fake.enabled("jobs.get", "builds.trigger");
        RawHttp.Response r = authGet("/api/v1/status");
        assertThat(r.status()).isEqualTo(200);
        JsonNode result = json(r).get("result");
        assertThat(result.get("vault").asString()).isEqualTo("unlocked");
        assertThat(result.get("enabledOperations").toString()).isEqualTo("[\"jobs.get\",\"builds.trigger\"]");
        assertThat(result.get("limits").get("triggersPerHour").asInt()).isEqualTo(Limits.DEFAULT_TRIGGERS_PER_HOUR);
        assertThat(result.get("limits").get("jsonBodyMaxBytes").asInt()).isEqualTo(Limits.JSON_BODY_MAX_BYTES);
        assertThat(r.body()).doesNotContain("secret-host", "jenkins.", FakeGateway.JENKINS_USER, "team/app", "allowlist",
                "platform/");
    }
}
