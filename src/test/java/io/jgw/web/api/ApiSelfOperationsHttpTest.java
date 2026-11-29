package io.jgw.web.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.AllowRule;
import io.jgw.core.JournalEntry;
import io.jgw.core.Limits;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * {@code me.get} and {@code me.journal} over real HTTP with the fake ports (decision C18): they run through the same
 * pipeline steps as every operation (disabled -> 403, schema, limits, journal), never reach a Jenkins handler, and
 * reveal only the caller's own data - never the Jenkins URL or user, rule notes or other tokens.
 */
class ApiSelfOperationsHttpTest extends ApiHttpTestBase {

    @Test
    void meIsRefusedWhileDisabledWithoutTouchingAnything() {
        fake.enabled("jobs.list");
        RawHttp.Response r = authGet("/api/v1/me");
        assertThat(r.status()).isEqualTo(403);
        assertThat(json(r).get("code").asString()).isEqualTo("FORBIDDEN");
        RawHttp.Response j = authGet("/api/v1/me/journal");
        assertThat(j.status()).isEqualTo(403);
        assertThat(UPSTREAM.totalCalls()).isZero();
        assertThat(fake.journal()).extracting(JournalEntry::operation).contains("me.get", "me.journal");
        assertThat(fake.journal()).filteredOn(e -> e.operation().startsWith("me."))
                .allMatch(e -> e.status() == io.jgw.core.ErrorCode.FORBIDDEN && e.source().equals("agent:ci-agent"));
    }

    @Test
    void meDescribesTokenOperationsRulesAndLimitsButNoJenkinsDetailsOrNotes() {
        fake.enabled("me.get", "jobs.get", "builds.trigger");
        fake.rules(new AllowRule("team/**", true, false, false, Map.of(), "internal note: do not show"),
                new AllowRule("team/app", true, true, true, Map.of("ENV", List.of("dev", "staging")), "another note"),
                AllowRule.exclude("team/secret"));
        RawHttp.Response r = authGet("/api/v1/me");
        assertThat(r.status()).isEqualTo(200);
        JsonNode result = json(r).get("result");
        assertThat(result.get("token").get("name").asString()).isEqualTo("ci-agent");
        assertThat(result.get("token").get("expiresAt").isNull()).isTrue();
        assertThat(result.get("enabledOperations").toString()).isEqualTo("[\"jobs.get\",\"builds.trigger\",\"me.get\"]");
        assertThat(result.get("disabledOperations").toString()).contains("\"builds.stop\"").contains("\"me.journal\"")
                .doesNotContain("\"jobs.get\"");
        JsonNode jobs = result.get("jobs");
        assertThat(jobs.size()).isEqualTo(3);
        assertThat(jobs.get(1).get("pattern").asString()).isEqualTo("team/app");
        assertThat(jobs.get(1).get("trigger").asBoolean()).isTrue();
        assertThat(jobs.get(1).get("parameterConstraints").toString()).isEqualTo("{\"ENV\":[\"dev\",\"staging\"]}");
        assertThat(jobs.get(2).get("read").asBoolean()).isFalse();
        assertThat(result.get("limits").get("triggersPerHour").asInt()).isEqualTo(Limits.DEFAULT_TRIGGERS_PER_HOUR);
        assertThat(result.get("limits").get("pageSize").asInt()).isEqualTo(Limits.DEFAULT_PAGE_SIZE);
        assertThat(result.get("limits").get("maxBatchRuns").asInt()).isEqualTo(Limits.DEFAULT_MAX_BATCH_RUNS);
        assertThat(result.get("limits").get("draftsPerToken").asInt()).isEqualTo(Limits.DEFAULT_DRAFTS_PER_TOKEN);
        assertThat(result.get("limits").get("archiveMaxBytes").asLong()).isEqualTo(Limits.DEFAULT_ARCHIVE_MAX_BYTES);
        assertThat(result.get("limits").get("archiveDownloadTimeoutSeconds").asInt())
                .isEqualTo(Limits.DEFAULT_ARCHIVE_DOWNLOAD_TIMEOUT_SECONDS);
        assertThat(result.get("usage").get("triggersLastHour").asInt()).isZero();
        assertThat(r.body()).doesNotContain("note").doesNotContain("secret-host").doesNotContain(FakeGateway.JENKINS_USER)
                .doesNotContain(FakeGateway.JENKINS_TOKEN).doesNotContain("second-agent").doesNotContain(FakeGateway.TOKEN);
        assertThat(UPSTREAM.totalCalls()).as("me.get never reaches a Jenkins handler").isZero();
    }

    @Test
    void meCountsTheHourlyTriggerBudgetAfterATrigger() {
        fake.enabled("me.get", "builds.trigger");
        UPSTREAM.behave("builds.trigger", (req, ctx) -> {
            ctx.mutations().markSent();
            return io.jgw.core.OperationResult.JsonResult.of(Map.of("job", "team/app", "outcome", "queued"));
        });
        assertThat(authPostJson("/api/v1/builds/trigger", "{\"job\":\"team/app\"}").status()).isEqualTo(200);
        JsonNode usage = json(authGet("/api/v1/me")).get("result").get("usage");
        assertThat(usage.get("triggersLastHour").asInt()).isEqualTo(1);
        assertThat(usage.get("stopsLastHour").asInt()).isZero();
    }

    @Test
    void meTakesNoParametersAndOnlyGet() {
        fake.enabled("me.get", "me.journal");
        RawHttp.Response extra = authGet("/api/v1/me?job=team/app");
        assertThat(extra.status()).isEqualTo(400);
        assertThat(json(extra).get("field").asString()).isEqualTo("job");
        RawHttp.Response post = authPostJson("/api/v1/me", "{}");
        assertThat(post.status()).isEqualTo(405);
        assertThat(authGet("/api/v1/me/").status()).isEqualTo(404);
        assertThat(authGet("/api/v1/me/journal?status=ok").status()).as("status pattern is upper case").isEqualTo(400);
        assertThat(authGet("/api/v1/me/journal?operation=jobs.list%27--").status()).isEqualTo(400);
        assertThat(authGet("/api/v1/me/journal?limit=0").status()).isEqualTo(400);
        assertThat(UPSTREAM.totalCalls()).isZero();
    }

    @Test
    void meNeedsAValidTokenAndAnUnlockedVault() {
        fake.enabled("me.get");
        assertThat(get("/api/v1/me").status()).isEqualTo(401);
        assertThat(http.send("GET", "/api/v1/me", null, http.auth(FakeGateway.UNKNOWN_TOKEN)).status()).isEqualTo(401);
        fake.state(io.jgw.core.VaultState.LOCKED);
        assertThat(authGet("/api/v1/me").status()).isEqualTo(423);
    }

    @Test
    void aSecretInTheAnswerIsWithheld() {
        fake.enabled("me.get");
        fake.rules(new AllowRule("team/app", true, true, false,
                Map.of("TOKEN_PARAM", List.of(FakeGateway.JENKINS_TOKEN)), ""));
        RawHttp.Response r = authGet("/api/v1/me");
        assertThat(r.status()).isEqualTo(502);
        assertThat(json(r).get("code").asString()).isEqualTo("UPSTREAM_ERROR");
        assertThat(r.body()).doesNotContain(FakeGateway.JENKINS_TOKEN);
    }

    @Test
    void journalWithoutAJournalServiceIsReportedUnavailable() {
        fake.enabled("me.journal");
        RawHttp.Response r = authGet("/api/v1/me/journal?limit=5");
        assertThat(r.status()).isEqualTo(200);
        JsonNode body = json(r);
        assertThat(body.get("result").get("available").asBoolean()).isFalse();
        assertThat(body.get("result").get("entries").size()).isZero();
        assertThat(body.get("pagination").get("limit").asInt()).isEqualTo(5);
        assertThat(UPSTREAM.totalCalls()).isZero();
    }
}
