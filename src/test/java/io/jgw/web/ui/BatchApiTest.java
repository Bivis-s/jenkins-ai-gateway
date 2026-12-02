package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.batch.BatchRecord;
import io.jgw.batch.BatchStatus;
import io.jgw.batch.BatchStore;
import io.jgw.batch.DelayDefaults;
import io.jgw.batch.NewBatch;
import io.jgw.batch.NewRun;
import io.jgw.batch.NewTemplate;
import io.jgw.batch.RunRecord;
import io.jgw.batch.RunStatus;
import io.jgw.core.AllowRule;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.OperationCatalog;
import io.jgw.core.ParamDefinition;
import io.jgw.core.ParamKind;
import io.jgw.core.ParamSpec;
import io.jgw.core.ParamType;
import io.jgw.core.RiskClass;
import io.jgw.history.JournalDetails;
import io.jgw.history.JournalRow;
import io.jgw.jenkins.FakeJenkins;
import io.jgw.vault.VaultView;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * The agent's batch operations against the full application (decisions C20-C23): what the agent may see, launch,
 * rerun, stop and download, the draft that a refused batch becomes, the limits that refuse a batch before anything is
 * stored, the journal record of each call, and the separation of agent token and admin session. Every refusal is
 * checked to leave the fake Jenkins untouched (or at least without any POST where definitions must be read first).
 */
class BatchApiTest extends BatchStackTestBase {

    private static String postBody(FakeJenkins.Recorded r) {
        return new String(r.body(), StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------------------- batches.create

    @Test
    void createLaunchesEveryAllowedRunOnceAndWritesOneJournalRecord() throws Exception {
        rule(folder + "/**", true, true, true);
        define(job("app"), true, 801, sJson("BRANCH", "main"));
        define(job("lib"), true, 802, cJson("ENV", "dev", "prod"));

        JsonNode r = ok(apiPost("/batches/create", "{\"name\":\"nightly\",\"runs\":[{\"job\":\"" + job("app")
                + "\",\"parameters\":{\"BRANCH\":\"release-77\"}},{\"job\":\"" + job("lib") + "\"},{\"job\":\""
                + job("gone") + "\"}]}"));
        long n = r.get("batch").asLong();
        assertThat(r.get("name").asString()).isEqualTo("nightly");
        JsonNode runs = r.get("runs");
        assertThat(runs).hasSize(3);
        assertThat(runs.get(0).get("position").asInt()).isEqualTo(1);
        assertThat(runs.get(0).get("status").asString()).isEqualTo("QUEUED");
        assertThat(runs.get(0).get("queueId").asLong()).isEqualTo(801);
        assertThat(runs.get(1).get("queueId").asLong()).isEqualTo(802);
        assertThat(runs.get(2).get("status").asString()).as("unknown to Jenkins").isEqualTo("SKIPPED");

        awaitPosts(2);
        assertThat(jenkins.requests("POST")).extracting(FakeJenkins.Recorded::path)
                .containsExactlyInAnyOrder(path(job("app")) + "/buildWithParameters",
                        path(job("lib")) + "/buildWithParameters");
        assertThat(jenkins.requests("POST")).extracting(BatchApiTest::postBody)
                .containsExactlyInAnyOrder("BRANCH=release-77", "ENV=dev");

        BatchRecord b = store.batch(n).orElseThrow();
        assertThat(b.source()).isEqualTo("agent:" + token.name());
        assertThat(b.sourceTokenId()).isEqualTo(token.id());
        assertThat(b.confirmedBy()).isEqualTo("agent");
        assertThat(b.isDraft()).isFalse();

        List<JournalRow> rows = journalRows(n, "batches.create", 1);
        assertThat(rows).as("one record per call").hasSize(1);
        JournalRow row = rows.getFirst();
        assertThat(row.status()).isEqualTo("OK");
        assertThat(row.source()).isEqualTo("agent:" + token.name());
        assertThat(row.batch()).isEqualTo(n);
        assertThat(row.details()).isEqualTo(JournalRow.DetailsState.ENCRYPTED);
        JournalDetails d = journal.details(row.id());
        assertThat(d.document()).contains("\"queueId\":801").contains("release-77");
        assertThat(journalRows(n, "batch.launch", 0)).as("no second record from the launcher").isEmpty();

        // batches.get and batches.list show the batch without any parameter value
        MvcResult get = apiGet("/batches/describe?batch=" + n);
        JsonNode got = ok(get);
        assertThat(got.get("source").asString()).isEqualTo("agent");
        assertThat(got.get("runs")).hasSize(3);
        assertThat(got.get("runs").get(2).get("reason").isNull()).isFalse();
        assertThat(body(get)).doesNotContain("release-77").doesNotContain(token.name());
        JsonNode list = ok(apiGet("/batches?limit=500"));
        assertThat(list.toString()).contains("\"batch\":" + n);
        assertThat(jenkins.requests("POST")).as("reads send nothing").hasSize(2);
    }

    @Test
    void aJobWithoutTriggerSavesADraftAndNeverContactsJenkins() throws Exception {
        rule(job("app"), true, true, false);
        rule(job("ro"), true, false, false);
        define(job("app"), true, 811, sJson("BRANCH", "main"));
        define(job("ro"), true, 812, sJson("BRANCH", "main"));
        long before = newestBatch();

        MvcResult refused = apiPost("/batches/create", "{\"runs\":[{\"job\":\"" + job("app")
                + "\",\"parameters\":{\"BRANCH\":\"draft-value\"}},{\"job\":\"" + job("ro") + "\"}]}");
        JsonNode e = error(refused, 403, "FORBIDDEN");
        assertThat(e.get("field").asString()).isEqualTo("runs[1].job");
        assertThat(newestBatch()).isEqualTo(before + 1);
        long draft = newestBatch();
        assertThat(e.get("message").asString()).contains("draft #" + draft);
        assertThat(e.get("hint").asString()).isEqualTo("Saved as draft batch #" + draft
                + ". Ask the user to review and launch it in the gateway UI.");
        assertThat(UiTestBase.body(refused)).doesNotContain("draft-value");
        assertThat(upstream()).as("a draft is saved without any Jenkins request").isEmpty();

        BatchRecord b = store.batch(draft).orElseThrow();
        assertThat(b.status()).isEqualTo(BatchStatus.DRAFT);
        assertThat(b.isDraft()).isTrue();
        assertThat(b.source()).isEqualTo("agent:" + token.name());
        assertThat(store.values(draft, 1).values()).containsEntry("BRANCH", "draft-value");
        List<JournalRow> rows = journalRows(draft, "batches.create", 1);
        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(row.status()).isEqualTo("FORBIDDEN");
            assertThat(row.details()).isEqualTo(JournalRow.DetailsState.ENCRYPTED);
        });

        // the draft is visible but cannot be rerun, stopped or downloaded by the agent
        assertThat(ok(apiGet("/batches/describe?batch=" + draft)).get("status").asString()).isEqualTo("DRAFT");
        assertThat(error(apiPost("/batches/rerun", "{\"batch\":" + draft + ",\"scope\":\"all\"}"), 400,
                "INVALID_ARGUMENT").get("field").asString()).isEqualTo("batch");
        assertThat(error(apiPost("/batches/stop", "{\"batch\":" + draft + "}"), 403, "FORBIDDEN")
                .get("field").asString()).as("no stop right on these jobs").isEqualTo("batch");
        assertThat(error(apiGet("/batches/archive?batch=" + draft), 400, "INVALID_ARGUMENT").get("field").asString())
                .isEqualTo("batch");
        assertThat(store.batch(draft).orElseThrow().stopRequested()).isNull();

        // the token's draft limit: nothing more is saved
        limits(l -> withBatchLimits(l, l.maxBatchRuns(), 1));
        JsonNode full = error(apiPost("/batches/create", "{\"runs\":[{\"job\":\"" + job("ro") + "\"}]}"), 413,
                "LIMIT_EXCEEDED");
        assertThat(full.get("field").asString()).isEqualTo("runs");
        assertThat(newestBatch()).isEqualTo(before + 1);
        assertThat(upstream()).isEmpty();
    }

    @Test
    void tooManyRunsOrAnExhaustedHourlyBudgetStoreAndSendNothing() throws Exception {
        rule(folder + "/**", true, true, false);
        define(job("app"), true, 821, sJson("BRANCH", "main"));
        String one = "{\"job\":\"" + job("app") + "\"}";
        long before = newestBatch();

        limits(l -> withBatchLimits(l, 2, l.draftsPerToken()));
        JsonNode big = error(apiPost("/batches/create", "{\"runs\":[" + one + "," + one + "," + one + "]}"), 413,
                "LIMIT_EXCEEDED");
        assertThat(big.get("field").asString()).isEqualTo("runs");

        limits(l -> withRates(l, 1, l.stopsPerHour()));
        error(apiPost("/batches/create", "{\"runs\":[" + one + "," + one + "]}"), 429, "RATE_LIMITED");
        assertThat(newestBatch()).isEqualTo(before);
        assertThat(upstream()).as("refused before any definition is read").isEmpty();
        assertThat(limiter.hourlyUsage().triggers()).as("a refused reservation takes nothing").isZero();

        // one run fits and uses the budget; then it is gone
        ok(apiPost("/batches/create", "{\"runs\":[" + one + "]}"));
        awaitPosts(1);
        assertThat(limiter.hourlyUsage().triggers()).isEqualTo(1);
        error(apiPost("/batches/create", "{\"runs\":[" + one + "]}"), 429, "RATE_LIMITED");
        assertThat(newestBatch()).isEqualTo(before + 1);
        assertThat(jenkins.requests("POST")).hasSize(1);
    }

    @Test
    void runsSkippedWithoutAPostGiveTheirHourlyEntryBack() throws Exception {
        rule(folder + "/**", true, true, false);
        define(job("app"), true, 841, sJson("BRANCH", "main"));
        define(job("off"), false, 842, sJson("BRANCH", "main"));
        JsonNode r = ok(apiPost("/batches/create", "{\"runs\":[{\"job\":\"" + job("app") + "\"},{\"job\":\""
                + job("gone") + "\"},{\"job\":\"" + job("off") + "\"}]}"));
        long n = r.get("batch").asLong();
        awaitPosts(1);
        long deadline = System.currentTimeMillis() + 10_000;
        while (limiter.hourlyUsage().triggers() != 1 && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
        assertThat(store.runs(n)).extracting(RunRecord::status)
                .containsExactly(RunStatus.QUEUED, RunStatus.SKIPPED, RunStatus.SKIPPED);
        assertThat(limiter.hourlyUsage().triggers()).as("only the run that sent a POST stays charged").isEqualTo(1);
        assertThat(jenkins.requests("POST")).hasSize(1);
    }

    @Test
    void jobsThatCannotRunInABatchAndForbiddenValuesStartNothing() throws Exception {
        rule(new AllowRule(folder + "/**", true, true, false, Map.of("ENV", List.of("dev")), ""));
        define(job("app"), true, 831, cJson("ENV", "dev", "prod"));
        define(job("secretive"), true, 832, pwJson("DEPLOY_PASSWORD"));
        jenkins.json(path(job("dir")) + "/api/json", "{\"_class\":\"com.cloudbees.hudson.plugins.folder.Folder\","
                + "\"fullName\":\"" + job("dir") + "\",\"name\":\"dir\",\"jobs\":[]}");
        String app = "{\"job\":\"" + job("app") + "\"}";
        long before = newestBatch();

        JsonNode dir = error(apiPost("/batches/create", "{\"runs\":[" + app + ",{\"job\":\"" + job("dir") + "\"}]}"),
                422, "UNSUPPORTED_OBJECT");
        assertThat(dir.get("field").asString()).isEqualTo("runs[1].job");
        JsonNode blocked = error(apiPost("/batches/create", "{\"runs\":[{\"job\":\"" + job("secretive") + "\"}]}"),
                422, "UNSUPPORTED_OBJECT");
        assertThat(blocked.get("field").asString()).isEqualTo("runs[0].job");
        assertThat(blocked.get("message").asString()).contains("DEPLOY_PASSWORD");

        JsonNode constrained = error(apiPost("/batches/create", "{\"runs\":[" + app + ",{\"job\":\"" + job("app")
                + "\",\"parameters\":{\"ENV\":\"prod\"}}]}"), 403, "FORBIDDEN");
        assertThat(constrained.get("field").asString()).isEqualTo("runs[1].parameters.ENV");
        JsonNode badChoice = error(apiPost("/batches/create", "{\"runs\":[{\"job\":\"" + job("app")
                + "\",\"parameters\":{\"ENV\":\"qa\"}}]}"), 400, "INVALID_ARGUMENT");
        assertThat(badChoice.get("field").asString()).isEqualTo("runs[0].parameters.ENV");
        JsonNode unknown = error(apiPost("/batches/create", "{\"runs\":[{\"job\":\"" + job("app")
                + "\",\"parameters\":{\"NOPE\":\"x\"}}]}"), 400, "INVALID_ARGUMENT");
        assertThat(unknown.get("field").asString()).isEqualTo("runs[0].parameters.NOPE");

        assertThat(newestBatch()).isEqualTo(before);
        assertThat(jenkins.requests("POST")).as("definitions are read, nothing is sent").isEmpty();
        assertThat(limiter.hourlyUsage().triggers()).as("the reservation is given back").isZero();
    }

    // ------------------------------------------------------------------------------- delaySeconds

    @Test
    void theDelayParameterHasTheRangeOfTheBatchLayer() {
        assertThat(OperationCatalog.BATCH_DELAY_MIN_SECONDS).isEqualTo(NewBatch.MIN_DELAY_SECONDS);
        assertThat(OperationCatalog.BATCH_DELAY_MAX_SECONDS).isEqualTo(NewBatch.MAX_DELAY_SECONDS);
        for (String id : List.of("batches.create", "batches.rerun")) {
            ParamSpec spec = OperationCatalog.get(id).param("delaySeconds").orElseThrow();
            assertThat(spec.type()).as(id).isEqualTo(ParamType.INT);
            assertThat(spec.required()).as(id).isFalse();
            assertThat(spec.defaultValue()).as(id + ": absent means no delay").isNull();
            assertThat(spec.min()).as(id).isEqualTo((long) NewBatch.MIN_DELAY_SECONDS);
            assertThat(spec.max()).as(id).isEqualTo((long) NewBatch.MAX_DELAY_SECONDS);
        }
    }

    @Test
    void delaySecondsAtTheBoundariesIsStoredAndAbsentOrNullMeansNoDelay() throws Exception {
        rule(folder + "/**", true, true, false);
        define(job("app"), true, 901, sJson("BRANCH", "main"));
        String one = "{\"runs\":[{\"job\":\"" + job("app") + "\"}]";
        Map<String, Integer> bodies = new LinkedHashMap<>();
        bodies.put(one + ",\"delaySeconds\":1}", 1);
        bodies.put(one + ",\"delaySeconds\":3600}", 3600);
        bodies.put(one + "}", null);
        bodies.put(one + ",\"delaySeconds\":null}", null); // an explicit JSON null is absent (ParamValidator)
        int posts = 0;
        for (Map.Entry<String, Integer> e : bodies.entrySet()) {
            JsonNode r = ok(apiPost("/batches/create", e.getKey()));
            long n = r.get("batch").asLong();
            assertThat(store.batch(n).orElseThrow().delaySeconds()).as(e.getKey()).isEqualTo(e.getValue());
            if (e.getValue() == null) {
                assertThat(r.get("delaySeconds").isNull()).as(e.getKey()).isTrue();
            } else {
                assertThat(r.get("delaySeconds").asInt()).as(e.getKey()).isEqualTo(e.getValue());
            }
            assertThat(r.get("runs").get(0).get("waitingToBeSent").asBoolean()).as("a single run is sent at once")
                    .isFalse();
            awaitPosts(++posts);
        }

        // batches.rerun: the same parameter; the source's delay is not taken over
        long source = store.batch(ok(apiPost("/batches/create", one + ",\"delaySeconds\":3600}")).get("batch").asLong())
                .orElseThrow().number();
        awaitPosts(++posts);
        Map<String, Integer> reruns = new LinkedHashMap<>();
        reruns.put("{\"batch\":" + source + ",\"scope\":\"all\",\"delaySeconds\":1}", 1);
        reruns.put("{\"batch\":" + source + ",\"scope\":\"all\",\"delaySeconds\":3600}", 3600);
        reruns.put("{\"batch\":" + source + ",\"scope\":\"all\"}", null);
        for (Map.Entry<String, Integer> e : reruns.entrySet()) {
            long n = ok(apiPost("/batches/rerun", e.getKey())).get("batch").asLong();
            BatchRecord b = store.batch(n).orElseThrow();
            assertThat(b.rerunOf()).isEqualTo(source);
            assertThat(b.delaySeconds()).as(e.getKey()).isEqualTo(e.getValue());
            awaitPosts(++posts);
        }
    }

    /**
     * Decision H22 through the API: the record of a {@code batches.create} call with a delay holds the first run's
     * outcome and the waiting runs; that run gets no record of its own (the call waited for it), and the waiting runs
     * are not journaled until they are handled.
     */
    @Test
    void theCallRecordOfADelayedBatchHoldsTheFirstRunAndMarksTheWaitingOnes() throws Exception {
        rule(folder + "/**", true, true, false);
        define(job("app"), true, 931, sJson("BRANCH", "main"));
        long n = ok(apiPost("/batches/create", "{\"runs\":[{\"job\":\"" + job("app") + "\"},{\"job\":\""
                + job("app") + "\"}],\"delaySeconds\":3600}")).get("batch").asLong();
        awaitPosts(1);
        List<JournalRow> rows = journalRows(n, "batches.create", 1);
        assertThat(rows).hasSize(1);
        String d = journal.details(rows.getFirst().id()).document();
        assertThat(d).contains("\"delaySeconds\":3600").contains("\"waitingRuns\":1").contains("\"queueId\":931")
                .contains("\"waiting\":true");
        Thread.sleep(200);
        assertThat(journalRows(n, "batch.run.send", 0)).as("run 1 is in the call's record").isEmpty();
        assertThat(journalRows(n, "batch.launch", 0)).isEmpty();
        store.requestStop(n, Instant.now()); // the waiting run is never sent
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "3601", "-1", "-3600", "1.5", "60.0", "1e2", "\"60\"", "true", "[60]", "{\"s\":60}",
            "99999999999999999999999", "60,\"delaySeconds\":61"})
    void anInvalidDelayIsRefusedByTheSchemaBeforeAnythingIsStoredOrSent(String value) throws Exception {
        rule(folder + "/**", true, true, true);
        define(job("app"), true, 911, sJson("BRANCH", "main"));
        long source = launched("source", List.of(new NewRun(JobName.parse(job("app")), JobKind.FREESTYLE,
                Map.of("BRANCH", "b1"), List.of(new ParamDefinition("BRANCH", ParamKind.STRING, "main", null, null)))));
        finished(source, 1, RunStatus.FAILURE, 3);
        store.finishBatch(source, BatchStatus.FAILED, Instant.now());
        long before = newestBatch();
        jenkins.clearRequests();

        for (String[] call : List.of(
                new String[]{"/batches/create", "{\"runs\":[{\"job\":\"" + job("app") + "\"}],\"delaySeconds\":"},
                new String[]{"/batches/rerun", "{\"batch\":" + source + ",\"scope\":\"all\",\"delaySeconds\":"})) {
            JsonNode e = error(apiPost(call[0], call[1] + value + "}"), 400, "INVALID_ARGUMENT");
            assertThat(e.get("field").asString()).as(call[0] + " " + value).isEqualTo("delaySeconds");
        }
        assertThat(newestBatch()).as("nothing stored, no draft").isEqualTo(before);
        assertThat(upstream()).as("Jenkins is never contacted").isEmpty();
        assertThat(limiter.hourlyUsage().triggers()).as("no hourly entry is taken").isZero();
    }

    @Test
    void unknownDelayFieldsAreStillRefusedAndAQueryDelayIsNoParameterOfAGet() throws Exception {
        rule(folder + "/**", true, true, false);
        define(job("app"), true, 912, sJson("BRANCH", "main"));
        long before = newestBatch();
        for (String field : List.of("delay", "DelaySeconds", "delay_seconds")) {
            JsonNode e = error(apiPost("/batches/create", "{\"runs\":[{\"job\":\"" + job("app") + "\"}],\"" + field
                    + "\":60}"), 400, "INVALID_ARGUMENT");
            assertThat(e.get("field").asString()).isEqualTo(field);
            assertThat(e.get("message").asString()).contains("Known parameters:").contains("delaySeconds");
        }
        error(apiGet("/batches/describe?batch=1&delaySeconds=60"), 400, "INVALID_ARGUMENT");
        assertThat(newestBatch()).isEqualTo(before);
        assertThat(upstream()).isEmpty();
        assertThat(limiter.hourlyUsage().triggers()).isZero();
    }

    /**
     * A delayed batch: the call returns once the first run is sent, the waiting run is marked with its estimated send
     * time (the first send plus the delay) in the answer, batches.get and batches.list, and only the sent run is
     * charged to the hourly window. After a stop nothing waits any more and nothing more is sent.
     */
    @Test
    void aDelayedBatchReturnsWhileRunsWaitAndShowsWhenTheyAreExpected() throws Exception {
        rule(folder + "/**", true, true, true);
        define(job("app"), true, 921, sJson("BRANCH", "main"));
        define(job("lib"), true, 922, sJson("BRANCH", "main"));

        JsonNode r = ok(apiPost("/batches/create", "{\"runs\":[{\"job\":\"" + job("app") + "\",\"parameters\":"
                + "{\"BRANCH\":\"delayed-value\"}},{\"job\":\"" + job("lib") + "\"}],\"delaySeconds\":3600}"));
        long n = r.get("batch").asLong();
        awaitPosts(1);
        RunRecord first = runOf(n, 1);
        assertThat(first.sent()).isTrue();
        String expected = first.sentAt().plusSeconds(3600).toString();

        assertThat(r.get("status").asString()).isEqualTo("RUNNING");
        assertThat(r.get("delaySeconds").asInt()).isEqualTo(3600);
        assertThat(r.get("schedule").asString()).isEqualTo("SCHEDULED");
        assertThat(r.get("runs").get(0).get("waitingToBeSent").asBoolean()).isFalse();
        assertThat(r.get("runs").get(0).get("estimatedSendAt").isNull()).isTrue();
        JsonNode waiting = r.get("runs").get(1);
        assertThat(waiting.get("status").asString()).isEqualTo("PENDING");
        assertThat(waiting.get("queueId").isNull()).isTrue();
        assertThat(waiting.get("waitingToBeSent").asBoolean()).isTrue();
        assertThat(waiting.get("estimatedSendAt").asString()).isEqualTo(expected);

        MvcResult get = apiGet("/batches/describe?batch=" + n);
        JsonNode got = ok(get);
        assertThat(got.get("delaySeconds").asInt()).isEqualTo(3600);
        assertThat(got.get("schedule").asString()).isEqualTo("SCHEDULED");
        assertThat(got.get("runs").get(0).get("waitingToBeSent").asBoolean()).isFalse();
        assertThat(got.get("runs").get(1).get("waitingToBeSent").asBoolean()).isTrue();
        assertThat(got.get("runs").get(1).get("estimatedSendAt").asString()).isEqualTo(expected);
        assertThat(body(get)).as("never a parameter value").doesNotContain("delayed-value");
        JsonNode item = itemOf(ok(apiGet("/batches?limit=500")), n);
        assertThat(item.get("delaySeconds").asInt()).isEqualTo(3600);
        assertThat(item.get("waitingToBeSent").asInt()).isEqualTo(1);
        assertThat(limiter.hourlyUsage().triggers()).as("the waiting run takes its entry when it is sent").isEqualTo(1);

        ok(apiPost("/batches/stop", "{\"batch\":" + n + "}"));
        assertThat(runOf(n, 2).status()).isEqualTo(RunStatus.CANCELLED);
        JsonNode stopped = ok(apiGet("/batches/describe?batch=" + n));
        assertThat(stopped.get("schedule").isNull()).isTrue();
        assertThat(stopped.get("runs").get(1).get("waitingToBeSent").asBoolean()).isFalse();
        assertThat(stopped.get("runs").get(1).get("estimatedSendAt").isNull()).isTrue();
        Thread.sleep(200);
        assertThat(jenkins.requests("POST")).filteredOn(x -> x.path().endsWith("/buildWithParameters"))
                .as("the waiting run is never sent").hasSize(1);
    }

    @Test
    void onceTheDelayedRunsAreSentNothingIsMarkedAsWaiting() throws Exception {
        rule(folder + "/**", true, true, false);
        define(job("app"), true, 931, sJson("BRANCH", "main"));
        define(job("lib"), true, 932, sJson("BRANCH", "main"));
        long n = ok(apiPost("/batches/create", "{\"runs\":[{\"job\":\"" + job("app") + "\"},{\"job\":\"" + job("lib")
                + "\"}],\"delaySeconds\":1}")).get("batch").asLong();
        awaitPosts(2);
        assertThat(runOf(n, 2).sentAt()).as("sent one delay after the first")
                .isAfterOrEqualTo(runOf(n, 1).sentAt().plusSeconds(1));
        JsonNode got = ok(apiGet("/batches/describe?batch=" + n));
        assertThat(got.get("delaySeconds").asInt()).isEqualTo(1);
        assertThat(got.get("schedule").isNull()).isTrue();
        for (JsonNode run : got.get("runs")) {
            assertThat(run.get("waitingToBeSent").asBoolean()).isFalse();
            assertThat(run.get("estimatedSendAt").isNull()).isTrue();
        }
        assertThat(itemOf(ok(apiGet("/batches?limit=500")), n).get("waitingToBeSent").asInt()).isZero();
        assertThat(limiter.hourlyUsage().triggers()).isEqualTo(2);
    }

    /** Stored schedules: on time, late by at most 30 minutes, and more than 30 minutes late (decision of DelaySchedule). */
    @Test
    void batchesGetReportsLateAndOverdueSchedules() throws Exception {
        rule(folder + "/**", true, true, false);
        Instant now = Instant.now();
        long behind = delayed(now.minusSeconds(100), 60);
        long overdue = delayed(now.minusSeconds(3600), 60);
        try {
            Instant before = Instant.now();
            JsonNode b = ok(apiGet("/batches/describe?batch=" + behind));
            Instant after = Instant.now();
            assertThat(b.get("schedule").asString()).isEqualTo("BEHIND");
            Instant second = Instant.parse(b.get("runs").get(1).get("estimatedSendAt").asString());
            assertThat(second).as("due already: expected now").isBetween(before, after);
            assertThat(Instant.parse(b.get("runs").get(2).get("estimatedSendAt").asString()))
                    .isEqualTo(second.plusSeconds(60));

            JsonNode o = ok(apiGet("/batches/describe?batch=" + overdue));
            assertThat(o.get("schedule").asString()).isEqualTo("OVERDUE");
            for (int i = 1; i <= 2; i++) {
                assertThat(o.get("runs").get(i).get("waitingToBeSent").asBoolean()).isTrue();
                assertThat(o.get("runs").get(i).get("estimatedSendAt").isNull()).isTrue();
            }
            assertThat(o.get("runs").get(0).get("waitingToBeSent").asBoolean()).isFalse();
        } finally {
            // finished, so that no later recovery of the shared application continues these chains
            assertThat(store.finishBatch(behind, BatchStatus.FAILED, Instant.now())).isTrue();
            assertThat(store.finishBatch(overdue, BatchStatus.FAILED, Instant.now())).isTrue();
        }
        JsonNode done = ok(apiGet("/batches/describe?batch=" + behind));
        assertThat(done.get("schedule").isNull()).isTrue();
        assertThat(done.get("runs").get(1).get("waitingToBeSent").asBoolean()).as("a finished batch waits for nothing")
                .isFalse();
        assertThat(upstream()).noneMatch(x -> x.method().equals("POST"));
    }

    /** A UI batch with a delay whose first run was sent at {@code sentAt}; runs 2 and 3 wait. */
    private long delayed(Instant sentAt, int delay) {
        Instant t = sentAt.minusSeconds(1);
        long n = store.insertBatch(new NewBatch("delayed", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING, t, t, null,
                null, null, null, "password", delay), List.of(run(job("a")), run(job("b")), run(job("c"))));
        assertThat(store.markSending(n, 1, sentAt)).isTrue();
        store.updateRun(runOf(n, 1).update().status(RunStatus.QUEUED).queueId(9900 + n).queued(sentAt).build());
        return n;
    }

    @Test
    void aDraftKeepsTheDelayTheAgentAskedFor() throws Exception {
        rule(job("app"), true, true, false);
        rule(job("ro"), true, false, false);
        String runs = "{\"runs\":[{\"job\":\"" + job("app") + "\"},{\"job\":\"" + job("ro") + "\"}]";
        error(apiPost("/batches/create", runs + ",\"delaySeconds\":120}"), 403, "FORBIDDEN");
        long draft = newestBatch();
        BatchRecord d = store.batch(draft).orElseThrow();
        assertThat(d.isDraft()).isTrue();
        assertThat(d.delaySeconds()).isEqualTo(120);
        JsonNode got = ok(apiGet("/batches/describe?batch=" + draft));
        assertThat(got.get("status").asString()).isEqualTo("DRAFT");
        assertThat(got.get("delaySeconds").asInt()).isEqualTo(120);
        assertThat(got.get("schedule").isNull()).isTrue();
        assertThat(got.get("runs").get(0).get("waitingToBeSent").asBoolean()).as("a draft waits for the user")
                .isFalse();

        error(apiPost("/batches/create", runs + "}"), 403, "FORBIDDEN");
        assertThat(store.batch(newestBatch()).orElseThrow().delaySeconds()).isNull();

        // a rerun that becomes a draft keeps it too
        long source = launched("source", List.of(run(job("ro"))));
        finished(source, 1, RunStatus.SUCCESS, 2);
        store.finishBatch(source, BatchStatus.SUCCESS, Instant.now());
        error(apiPost("/batches/rerun", "{\"batch\":" + source + ",\"scope\":\"all\",\"delaySeconds\":3600}"), 403,
                "FORBIDDEN");
        BatchRecord rerunDraft = store.batch(newestBatch()).orElseThrow();
        assertThat(rerunDraft.isDraft()).isTrue();
        assertThat(rerunDraft.rerunOf()).isEqualTo(source);
        assertThat(rerunDraft.delaySeconds()).isEqualTo(3600);
        assertThat(upstream()).as("a draft is saved without any Jenkins request").isEmpty();
    }

    @Test
    void meGetShowsTheDelayRecommendationOfTheBatchSettings() throws Exception {
        enable(List.of("me.get"));
        int poll = store.pollIntervalSeconds();
        DelayDefaults saved = store.delayDefaults();
        try {
            store.saveBatchSettings(poll, DelayDefaults.DEFAULT);
            JsonNode d = ok(apiGet("/me")).get("batchDelay");
            assertThat(d.get("recommendedFromRuns").asInt()).isEqualTo(10);
            assertThat(d.get("recommendedSeconds").asInt()).isEqualTo(60);

            store.saveBatchSettings(poll, new DelayDefaults(25, 90));
            JsonNode changed = ok(apiGet("/me")).get("batchDelay");
            assertThat(changed.get("recommendedFromRuns").asInt()).isEqualTo(25);
            assertThat(changed.get("recommendedSeconds").asInt()).isEqualTo(90);
        } finally {
            store.saveBatchSettings(poll, saved);
        }
        assertThat(upstream()).isEmpty();
    }

    private static JsonNode itemOf(JsonNode list, long batch) {
        for (JsonNode b : list.get("batches")) {
            if (b.get("batch").asLong() == batch) {
                return b;
            }
        }
        throw new AssertionError("batch " + batch + " not listed");
    }

    // ------------------------------------------------------------------------------- batches.params

    @Test
    void paramsMergesDefinitionsAndRefusesUnreadableJobsBeforeJenkins() throws Exception {
        rule(folder + "/**", true, false, false);
        define(job("app"), true, 841, sJson("BRANCH", "main"), cJson("ENV", "dev", "prod"));
        define(job("lib"), true, 842, sJson("BRANCH", "main"));
        define(job("off"), false, 843, sJson("BRANCH", "main"));

        JsonNode r = ok(apiGet("/batches/params?job=" + job("app") + "&job=" + job("lib") + "&job=" + job("off")
                + "&job=" + job("gone") + "&job=" + job("app")));
        assertThat(r.get("shared")).hasSize(2);
        assertThat(r.get("shared").get(0).get("name").asString()).isEqualTo("BRANCH");
        assertThat(texts(r.get("shared").get(0).get("usedBy"))).containsExactly(job("app") + " ×2", job("lib"));
        assertThat(r.get("shared").get(1).get("name").asString()).as("two runs of one job share a parameter")
                .isEqualTo("ENV");
        assertThat(texts(r.get("shared").get(1).get("usedBy"))).containsExactly(job("app") + " ×2");
        assertThat(texts(r.get("disabled"))).containsExactly(job("off"));
        assertThat(texts(r.get("notFound"))).containsExactly(job("gone"));
        assertThat(r.get("warnings").toString()).contains(job("app") + " is given 2 times");
        assertThat(r.toString()).contains("ENV");
        assertThat(jenkins.requests("POST")).isEmpty();

        jenkins.clearRequests();
        JsonNode refused = error(apiGet("/batches/params?job=" + job("app") + "&job=" + folder + "z/hidden"), 403,
                "FORBIDDEN");
        assertThat(refused.get("field").asString()).isEqualTo("job");
        assertThat(upstream()).as("no definition is read when one job is not readable").isEmpty();
    }

    @Test
    void textFromJenkinsWithTheJenkinsTokenIsNeverReturned() throws Exception {
        rule(folder + "/**", true, false, false);
        define(job("leaky"), true, 851, sJson("BRANCH", "main", "token " + JENKINS_TOKEN));
        MvcResult r = apiGet("/batches/params?job=" + job("leaky"));
        error(r, 502, "UPSTREAM_ERROR");
        assertThat(UiTestBase.body(r)).doesNotContain(JENKINS_TOKEN);
    }

    // ------------------------------------------------------------------------------- visibility

    @Test
    void aBatchWithAJobTheAgentMayNotReadIsReportedLikeAnUnknownBatch() throws Exception {
        rule(folder + "/vis/**", true, true, true);
        long hidden = launched("mixed", List.of(run(folder + "/vis/app"), run(folder + "/hid/app")));
        finished(hidden, 1, RunStatus.SUCCESS, 3);
        queued(hidden, 2, 4242);
        long visible = launched("visible", List.of(run(folder + "/vis/app")));
        finished(visible, 1, RunStatus.FAILURE, 4);
        store.finishBatch(visible, BatchStatus.FAILED, Instant.now());
        long unknown = 999_999_999L;
        long before = newestBatch();

        List<String> gets = List.of("/batches/describe?batch=", "/batches/archive?batch=");
        for (String g : gets) {
            MvcResult a = apiGet(g + hidden);
            MvcResult b = apiGet(g + unknown);
            error(a, 404, "NOT_FOUND");
            assertThat(withoutRequestId(a)).as(g).isEqualTo(withoutRequestId(b));
        }
        for (String op : List.of("/batches/stop", "/batches/rerun")) {
            String extra = op.endsWith("rerun") ? ",\"scope\":\"all\"" : "";
            MvcResult a = apiPost(op, "{\"batch\":" + hidden + extra + "}");
            MvcResult b = apiPost(op, "{\"batch\":" + unknown + extra + "}");
            error(a, 404, "NOT_FOUND");
            assertThat(withoutRequestId(a)).as(op).isEqualTo(withoutRequestId(b));
        }
        JsonNode list = ok(apiGet("/batches?limit=500"));
        assertThat(list.toString()).contains("\"batch\":" + visible).doesNotContain("\"batch\":" + hidden + ",");

        assertThat(upstream()).isEmpty();
        assertThat(store.batch(hidden).orElseThrow().stopRequested()).isNull();
        assertThat(newestBatch()).as("no rerun was stored").isEqualTo(before);

        // a visible rerun of the hidden batch does not reveal its number; a rerun of a visible batch names it
        Instant t = Instant.now();
        long rerunOfHidden = store.insertBatch(new NewBatch("rerun", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING,
                t, t, hidden, io.jgw.batch.RerunKind.FAILED, null, null, "password"), List.of(run(folder + "/vis/app")));
        long rerunOfVisible = store.insertBatch(new NewBatch("rerun", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING,
                t, t, visible, io.jgw.batch.RerunKind.ALL, null, null, "password"), List.of(run(folder + "/vis/app")));
        JsonNode r1 = ok(apiGet("/batches/describe?batch=" + rerunOfHidden));
        assertThat(r1.get("rerunOf").isNull()).as("indistinguishable from no source").isTrue();
        assertThat(ok(apiGet("/batches/describe?batch=" + rerunOfVisible)).get("rerunOf").asLong()).isEqualTo(visible);
        assertThat(ok(apiGet("/batches?limit=500")).toString()).doesNotContain("rerunOf");
    }

    // ------------------------------------------------------------------------------- templates

    @Test
    void templatesWithAHiddenJobAreNeitherListedNorLaunchable() throws Exception {
        rule(folder + "/**", true, true, false);
        define(job("app"), true, 861, sJson("BRANCH", "main"));
        long shown = store.insertTemplate(new NewTemplate("Shown " + folder, null, List.of(JobName.parse(job("app"))),
                null, null, Instant.now()));
        long hidden = store.insertTemplate(new NewTemplate("Hidden " + folder, null,
                List.of(JobName.parse(job("app")), JobName.parse(folder + "z/secret")), null, null, Instant.now()));

        JsonNode list = ok(apiGet("/templates?limit=500"));
        assertThat(list.toString()).contains("Shown " + folder).doesNotContain("Hidden " + folder);
        assertThat(list.toString()).doesNotContain(folder + "z/secret");

        MvcResult a = apiPost("/batches/create", "{\"template\":" + hidden + "}");
        MvcResult b = apiPost("/batches/create", "{\"template\":999999999}");
        assertThat(error(a, 404, "NOT_FOUND").get("field").asString()).isEqualTo("template");
        assertThat(withoutRequestId(a)).isEqualTo(withoutRequestId(b));
        error(apiPost("/batches/create", "{\"template\":" + shown + ",\"runs\":[{\"job\":\"" + job("app") + "\"}]}"),
                400, "INVALID_ARGUMENT");
        assertThat(upstream()).isEmpty();

        JsonNode r = ok(apiPost("/batches/create", "{\"template\":" + shown
                + ",\"runs\":[{\"parameters\":{\"BRANCH\":\"tpl\"}}]}"));
        awaitPosts(1);
        assertThat(postBody(jenkins.requests("POST").getFirst())).isEqualTo("BRANCH=tpl");
        assertThat(store.batch(r.get("batch").asLong()).orElseThrow().templateId()).isEqualTo(shown);
    }

    /**
     * Decision H10: a template whose stored data was edited is neither listed nor launchable, and the refusal is the
     * same as for an unknown template (no oracle); nothing is stored, no draft saved and Jenkins is never asked.
     */
    @Test
    void aDamagedTemplateIsReportedLikeAnUnknownOneAndNeverReachesJenkins() throws Exception {
        rule(folder + "/**", true, true, false);
        define(job("app"), true, 862, sJson("BRANCH", "main"));
        define(job("forged"), true, 863, sJson("BRANCH", "main"));
        long id = store.insertTemplate(new NewTemplate("Damaged " + folder, "desc " + folder,
                List.of(JobName.parse(job("app"))), null, null, Instant.now()));
        assertThat(ok(apiGet("/templates?limit=500")).toString()).contains("Damaged " + folder);

        BatchDbTamper.exec(store, "UPDATE template_item SET job = '" + job("forged") + "' WHERE template = " + id);
        int batches = store.search(null, 1000, 0).items().size();

        JsonNode list = ok(apiGet("/templates?limit=500"));
        assertThat(list.toString()).doesNotContain("Damaged " + folder).doesNotContain(job("forged"));
        MvcResult damaged = apiPost("/batches/create", "{\"template\":" + id + "}");
        MvcResult unknown = apiPost("/batches/create", "{\"template\":999999999}");
        assertThat(error(damaged, 404, "NOT_FOUND").get("field").asString()).isEqualTo("template");
        assertThat(withoutRequestId(damaged)).isEqualTo(withoutRequestId(unknown));
        assertThat(store.search(null, 1000, 0).items()).as("no batch or draft was stored").hasSize(batches);
        assertThat(upstream()).isEmpty();
    }

    @Test
    void theTemplatesScreenSaysWhenTheAgentCanLaunchATemplate() throws Exception {
        rule(folder + "/**", true, true, false);
        store.insertTemplate(new NewTemplate("Plaque " + folder, null, List.of(JobName.parse(job("app"))), null, null,
                Instant.now()));
        MockHttpSession admin = adminSession();
        String on = page(admin, "/templates?q=" + folder).replaceAll("\\s+", " ");
        assertThat(on).contains("Agent can launch").doesNotContain("batches.create is disabled");

        vault.setOperationEnabled(PASSWORD.toCharArray(), revision(), "batches.create", false);
        String off = page(admin, "/templates?q=" + folder).replaceAll("\\s+", " ");
        assertThat(off).doesNotContain("Agent can launch").doesNotContain("(Agent → Operations)")
                .contains("Agent can't launch: <a href=\"/agent/operations#op-batches.create\">batches.create is disabled</a>");
        // the link text is the cause and the link lands on the operation's row (AGENTS.md section 8)
        assertLinksToSetting(admin, off, "/agent/operations", "op-batches.create");
        assertThat(upstream()).isEmpty();
    }

    /**
     * Decision H15: the queue id, build number, number of rows and the batch row itself are authenticated. A batch
     * whose stored data was edited in any of these ways is answered exactly like a batch that does not exist (describe,
     * list, stop, rerun, archive) and no request about it reaches Jenkins.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE batch_run SET queue_id = CASE position WHEN 1 THEN 872 ELSE 871 END WHERE batch = {n}",
            "UPDATE batch_run SET queue_id = 999 WHERE batch = {n} AND position = 2",
            "UPDATE batch_run SET build_number = 77 WHERE batch = {n} AND position = 1",
            "UPDATE batch_run SET build_number = 6 WHERE batch = {n} AND position = 2",
            "DELETE FROM batch_run WHERE batch = {n} AND position = 2",
            "INSERT INTO batch_run (batch, position, job, status, sent, queue_id, values_blob, seal) SELECT batch, 3,"
                    + " job, status, sent, queue_id, values_blob, seal FROM batch_run WHERE batch = {n} AND position = 2",
            "UPDATE batch SET run_count = 1 WHERE number = {n}",
            "UPDATE batch SET stop_requested_ms = 1 WHERE number = {n}",
            "UPDATE batch SET batch_id = zeroblob(16) WHERE number = {n}"})
    void aBatchWithEditedTrackingDataOrRowsIsAnsweredLikeAnUnknownOne(String tamper) throws Exception {
        rule(folder + "/**", true, true, true);
        long n = launched("sealed", List.of(run(job("app")), run(job("lib"))));
        queued(n, 1, 871);
        store.updateRun(runOf(n, 1).update().status(RunStatus.RUNNING).build(5).started(Instant.now()).build());
        queued(n, 2, 872);
        assertThat(ok(apiGet("/batches/describe?batch=" + n)).get("runs")).hasSize(2);
        long unknown = 999_999_999L;
        String unknownDescribe = withoutRequestId(apiGet("/batches/describe?batch=" + unknown));
        String unknownStop = withoutRequestId(apiPost("/batches/stop", "{\"batch\":" + unknown + "}"));
        String unknownRerun = withoutRequestId(apiPost("/batches/rerun", "{\"batch\":" + unknown
                + ",\"scope\":\"all\"}"));
        String unknownArchive = withoutRequestId(apiGet("/batches/archive?batch=" + unknown));
        jenkins.clearRequests();

        BatchDbTamper.exec(store, tamper.replace("{n}", Long.toString(n)));
        assertThat(store.verifyIntegrity(n)).as("shown as damaged").isFalse();
        assertThat(withoutRequestId(apiGet("/batches/describe?batch=" + n)).replace(Long.toString(n), "N"))
                .isEqualTo(unknownDescribe.replace(Long.toString(unknown), "N"));
        assertThat(withoutRequestId(apiPost("/batches/stop", "{\"batch\":" + n + "}")).replace(Long.toString(n), "N"))
                .isEqualTo(unknownStop.replace(Long.toString(unknown), "N"));
        assertThat(withoutRequestId(apiPost("/batches/rerun", "{\"batch\":" + n + ",\"scope\":\"all\"}"))
                .replace(Long.toString(n), "N")).isEqualTo(unknownRerun.replace(Long.toString(unknown), "N"));
        assertThat(withoutRequestId(apiGet("/batches/archive?batch=" + n)).replace(Long.toString(n), "N"))
                .isEqualTo(unknownArchive.replace(Long.toString(unknown), "N"));
        assertThat(ok(apiGet("/batches?limit=500")).toString()).doesNotContain("\"batch\":" + n + ",");
        assertThat(upstream()).as("no request about the batch reached Jenkins").isEmpty();
    }

    /**
     * Decision H15: the encrypted values and definitions are part of the run seal. After a draft is launched, its
     * draft-era blob put back into the run makes the run damaged: the agent gets the answer for an unknown batch and
     * nothing about it reaches Jenkins (the draft values are never shown or sent as what was launched).
     */
    @ParameterizedTest
    @ValueSource(strings = {"values_blob", "definitions_blob"})
    void aDraftBlobRestoredAfterTheLaunchMakesTheRunDamaged(String column) throws Exception {
        rule(folder + "/**", true, true, true);
        long n = store.insertBatch(new NewBatch("draft", "agent:" + token.name(), token.id(), BatchStatus.DRAFT,
                Instant.now(), null, null, null, null, null, null), List.of(new NewRun(JobName.parse(job("app")),
                JobKind.FREESTYLE, Map.of("BRANCH", "draft-value"), null)));
        String where = " FROM batch_run WHERE batch = " + n + " AND position = 1";
        String draftBlob = BatchDbTamper.literal(store, "SELECT " + column + where);
        store.launchDraft(n, Instant.now(), "password", List.of(new io.jgw.batch.RunValues(Map.of("BRANCH", "sent"),
                List.of(new ParamDefinition("BRANCH", ParamKind.STRING, "main", null, null)))));
        queued(n, 1, 881);
        assertThat(store.verifyIntegrity(n)).isTrue();
        assertThat(ok(apiGet("/batches/describe?batch=" + n)).get("runs")).hasSize(1);
        long unknown = 999_999_999L;
        String unknownDescribe = withoutRequestId(apiGet("/batches/describe?batch=" + unknown));
        String unknownStop = withoutRequestId(apiPost("/batches/stop", "{\"batch\":" + unknown + "}"));
        String unknownRerun = withoutRequestId(apiPost("/batches/rerun", "{\"batch\":" + unknown
                + ",\"scope\":\"all\"}"));
        String unknownArchive = withoutRequestId(apiGet("/batches/archive?batch=" + unknown));
        jenkins.clearRequests();

        BatchDbTamper.exec(store, "UPDATE batch_run SET " + column + " = " + draftBlob + " WHERE batch = " + n
                + " AND position = 1");
        assertThat(store.verifyIntegrity(n)).as("shown as damaged").isFalse();
        assertThatThrownBy(() -> store.values(n, 1)).isInstanceOf(io.jgw.batch.DamagedRunException.class);
        assertThat(withoutRequestId(apiGet("/batches/describe?batch=" + n)).replace(Long.toString(n), "N"))
                .isEqualTo(unknownDescribe.replace(Long.toString(unknown), "N"));
        assertThat(withoutRequestId(apiPost("/batches/stop", "{\"batch\":" + n + "}")).replace(Long.toString(n), "N"))
                .isEqualTo(unknownStop.replace(Long.toString(unknown), "N"));
        assertThat(withoutRequestId(apiPost("/batches/rerun", "{\"batch\":" + n + ",\"scope\":\"all\"}"))
                .replace(Long.toString(n), "N")).isEqualTo(unknownRerun.replace(Long.toString(unknown), "N"));
        assertThat(withoutRequestId(apiGet("/batches/archive?batch=" + n)).replace(Long.toString(n), "N"))
                .isEqualTo(unknownArchive.replace(Long.toString(unknown), "N"));
        assertThat(upstream()).as("no request about the batch reached Jenkins").isEmpty();
    }

    // ------------------------------------------------------------------------------- batches.rerun

    @Test
    void rerunReportsChangesWithoutValuesAndAcceptsThemWithTheAgentsValues() throws Exception {
        rule(folder + "/**", true, true, false);
        String app = job("app");
        List<ParamDefinition> oldDefs = List.of(new ParamDefinition("ENV", ParamKind.CHOICE, "dev",
                List.of("dev", "legacy-xyz"), null), new ParamDefinition("BRANCH", ParamKind.STRING, "main", null, null));
        long source = launched("source", List.of(new NewRun(JobName.parse(app), JobKind.FREESTYLE,
                Map.of("ENV", "legacy-xyz", "BRANCH", "secret-branch-1"), oldDefs)));
        finished(source, 1, RunStatus.FAILURE, 9);
        store.finishBatch(source, BatchStatus.FAILED, Instant.now());
        define(app, true, 871, cJson("ENV", "dev", "stage"), sJson("BRANCH", "main"));
        long before = newestBatch();

        MvcResult changed = apiPost("/batches/rerun", "{\"batch\":" + source + ",\"scope\":\"failed\"}");
        JsonNode e = error(changed, 409, "PARAMETERS_CHANGED");
        assertThat(e.get("field").asString()).isEqualTo("batch");
        assertThat(e.get("message").asString()).isEqualTo("1 change in Jenkins since batch #" + source + ".");
        assertThat(e.get("hint").asString()).contains("run 1 (" + app + "): ENV choices changed, old value missing")
                .endsWith("Repeat with acceptChanges: true and pass values for blocked parameters in 'parameters'.");
        assertThat(UiTestBase.body(changed)).doesNotContain("legacy-xyz").doesNotContain("secret-branch-1")
                .doesNotContain("stage");

        JsonNode missing = error(apiPost("/batches/rerun", "{\"batch\":" + source
                + ",\"scope\":\"failed\",\"acceptChanges\":true}"), 400, "INVALID_ARGUMENT");
        assertThat(missing.get("field").asString()).as("no element of 'parameters' passed it").isEqualTo("parameters");
        assertThat(missing.get("message").asString()).startsWith("Run 1 needs a value for ENV");
        // a value the agent passed is reported by the 0-based index of its element, like runs[i]
        JsonNode badGiven = error(apiPost("/batches/rerun", "{\"batch\":" + source + ",\"scope\":\"failed\","
                + "\"acceptChanges\":true,\"parameters\":[{\"run\":1,\"parameters\":{\"BRANCH\":\"b\"}},"
                + "{\"run\":1,\"parameters\":{\"ENV\":\"qa\"}}]}"), 400, "INVALID_ARGUMENT");
        assertThat(badGiven.get("field").asString()).isEqualTo("parameters[1].ENV");
        JsonNode unknownName = error(apiPost("/batches/rerun", "{\"batch\":" + source + ",\"scope\":\"failed\","
                + "\"acceptChanges\":true,\"parameters\":[{\"run\":1,\"parameters\":{\"ENV\":\"dev\",\"NOPE\":\"x\"}}]}"),
                400, "INVALID_ARGUMENT");
        assertThat(unknownName.get("field").asString()).isEqualTo("parameters[0].NOPE");
        JsonNode notInRerun = error(apiPost("/batches/rerun", "{\"batch\":" + source
                + ",\"scope\":\"failed\",\"acceptChanges\":true,\"parameters\":[{\"run\":2,\"parameters\":{\"ENV\":\"dev\"}}]}"),
                400, "INVALID_ARGUMENT");
        assertThat(notInRerun.get("field").asString()).isEqualTo("parameters[0].run");
        assertThat(newestBatch()).isEqualTo(before);
        assertThat(jenkins.requests("POST")).isEmpty();
        assertThat(limiter.hourlyUsage().triggers()).isZero();

        JsonNode r = ok(apiPost("/batches/rerun", "{\"batch\":" + source + ",\"scope\":\"failed\",\"acceptChanges\":true,"
                + "\"parameters\":[{\"run\":1,\"parameters\":{\"ENV\":\"stage\"}}]}"));
        long rerun = r.get("batch").asLong();
        assertThat(rerun).isNotEqualTo(source);
        awaitPosts(1);
        assertThat(postBody(jenkins.requests("POST").getFirst())).contains("ENV=stage").contains("BRANCH=secret-branch-1");
        assertThat(ok(apiGet("/batches/describe?batch=" + rerun)).get("rerunOf").asLong()).isEqualTo(source);
        assertThat(store.runs(source)).extracting(RunRecord::status).containsExactly(RunStatus.FAILURE);
        assertThat(journalRows(rerun, "batches.rerun", 1)).singleElement()
                .extracting(JournalRow::status).isEqualTo("OK");
    }

    @Test
    void aRunningBatchCanBeRerunButOnlyItsEndedRunsCountAsFailed() throws Exception {
        rule(folder + "/**", true, true, false);
        String failing = job("failing");
        String busy = job("busy");
        List<ParamDefinition> defs = List.of(new ParamDefinition("BRANCH", ParamKind.STRING, "main", null, null));
        long source = launched("source", List.of(
                new NewRun(JobName.parse(failing), JobKind.FREESTYLE, Map.of("BRANCH", "b1"), defs),
                new NewRun(JobName.parse(busy), JobKind.FREESTYLE, Map.of("BRANCH", "b2"), defs)));
        queued(source, 1, 7101);
        queued(source, 2, 7102);
        define(failing, true, 881, sJson("BRANCH", "main"));
        define(busy, true, 882, sJson("BRANCH", "main"));
        long before = newestBatch();

        JsonNode none = error(apiPost("/batches/rerun", "{\"batch\":" + source + ",\"scope\":\"failed\"}"), 400,
                "INVALID_ARGUMENT");
        assertThat(none.get("message").asString()).contains("has failed so far");
        assertThat(newestBatch()).isEqualTo(before);
        assertThat(jenkins.requests("POST")).isEmpty();
        assertThat(limiter.hourlyUsage().triggers()).isZero();

        store.updateRun(store.runs(source).getFirst().update().status(RunStatus.FAILURE).build());
        long rerun = ok(apiPost("/batches/rerun", "{\"batch\":" + source + ",\"scope\":\"failed\"}"))
                .get("batch").asLong();
        awaitPosts(1);
        assertThat(postBody(jenkins.requests("POST").getFirst())).contains("BRANCH=b1");
        assertThat(store.runs(rerun)).extracting(r -> r.job().fullName()).containsExactly(failing);
        assertThat(store.batch(rerun).orElseThrow().rerunOf()).isEqualTo(source);
        assertThat(store.batch(source).orElseThrow().finished()).as("the source goes on").isNull();

        long one = ok(apiPost("/batches/rerun", "{\"batch\":" + source + ",\"scope\":\"run\",\"run\":2}"))
                .get("batch").asLong();
        awaitPosts(2);
        assertThat(store.runs(one)).extracting(r -> r.job().fullName()).containsExactly(busy);
        assertThat(limiter.hourlyUsage().triggers()).isEqualTo(2);
    }

    @Test
    void aRerunOfAJobTheAgentMayNoLongerTriggerBecomesADraftLinkedToItsSource() throws Exception {
        rule(folder + "/**", true, false, false);
        String app = job("app");
        long source = launched("source", List.of(new NewRun(JobName.parse(app), JobKind.FREESTYLE,
                Map.of("BRANCH", "b1"), List.of(new ParamDefinition("BRANCH", ParamKind.STRING, "main", null, null)))));
        finished(source, 1, RunStatus.SUCCESS, 2);
        store.finishBatch(source, BatchStatus.SUCCESS, Instant.now());

        JsonNode e = error(apiPost("/batches/rerun", "{\"batch\":" + source + ",\"scope\":\"all\"}"), 403, "FORBIDDEN");
        assertThat(e.get("field").asString()).isEqualTo("batch");
        long draft = newestBatch();
        assertThat(e.get("hint").asString()).contains("#" + draft);
        BatchRecord d = store.batch(draft).orElseThrow();
        assertThat(d.isDraft()).isTrue();
        assertThat(d.rerunOf()).isEqualTo(source);
        assertThat(upstream()).isEmpty();
    }

    // ------------------------------------------------------------------------------- batches.stop

    @Test
    void stopNeedsTheStopRightAndTheWholeBudgetAndCancelsWhatNeverReachedJenkins() throws Exception {
        rule(folder + "/ro/**", true, true, false);
        rule(folder + "/s/**", true, true, true);
        long readOnly = launched("ro", List.of(run(folder + "/ro/app")));
        queued(readOnly, 1, 7001);
        JsonNode e = error(apiPost("/batches/stop", "{\"batch\":" + readOnly + "}"), 403, "FORBIDDEN");
        assertThat(e.get("field").asString()).isEqualTo("batch");
        assertThat(store.batch(readOnly).orElseThrow().stopRequested()).isNull();

        limits(l -> withRates(l, l.triggersPerHour(), 1));
        long two = launched("two", List.of(run(folder + "/s/app"), run(folder + "/s/lib")));
        queued(two, 1, 7002);
        queued(two, 2, 7003);
        error(apiPost("/batches/stop", "{\"batch\":" + two + "}"), 429, "RATE_LIMITED");
        assertThat(store.batch(two).orElseThrow().stopRequested()).as("nothing changed").isNull();
        assertThat(upstream()).as("no request before the budget is reserved").isEmpty();
        assertThat(limiter.hourlyUsage().stops()).isZero();

        long mixed = launched("mixed", List.of(run(folder + "/s/app"), run(folder + "/s/lib")));
        queued(mixed, 2, 7004); // run 1 never left the gateway
        JsonNode r = ok(apiPost("/batches/stop", "{\"batch\":" + mixed + "}"));
        assertThat(r.get("batch").asLong()).isEqualTo(mixed);
        assertThat(r.get("cancelled").asInt()).isEqualTo(1);
        assertThat(runOf(mixed, 1).status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(store.batch(mixed).orElseThrow().stopRequested()).isNotNull();
        assertThat(jenkins.requests("POST")).as("the queue item is gone in Jenkins: no cancel is sent").isEmpty();
        assertThat(journalRows(mixed, "batches.stop", 1)).singleElement().satisfies(row -> {
            assertThat(row.status()).isEqualTo("OK");
            assertThat(row.details()).isEqualTo(JournalRow.DetailsState.ENCRYPTED);
        });
        // a draft has nothing to stop
        long draft = store.insertBatch(new NewBatch("draft", "agent:" + token.name(), token.id(), BatchStatus.DRAFT,
                Instant.now(), null, null, null, null, null, null), List.of(new NewRun(JobName.parse(folder + "/s/app"),
                null, Map.of(), null)));
        assertThat(error(apiPost("/batches/stop", "{\"batch\":" + draft + "}"), 400, "INVALID_ARGUMENT")
                .get("field").asString()).isEqualTo("batch");
        // a second stop of the stopped batch sends nothing either
        ok(apiPost("/batches/stop", "{\"batch\":" + mixed + "}"));
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    // ------------------------------------------------------------------------------- batches.download

    @Test
    void downloadReturnsAZipOfTheVisibleBatchAndRefusesWhatItCannotServe() throws Exception {
        rule(folder + "/**", true, false, false);
        String app = job("app");
        jenkins.json(path(app) + "/api/json", "{\"_class\":\"hudson.model.FreeStyleProject\",\"fullName\":\"" + app
                + "\",\"name\":\"app\",\"buildable\":true}");
        jenkins.json(path(app) + "/41/api/json", "{\"number\":41,\"artifacts\":[]}");
        jenkins.on("GET", path(app) + "/41/consoleText", ex -> FakeJenkins.respond(ex, 200, "text/plain", "build log\n"));
        jenkins.logState(path(app) + "/41", false);
        long n = launched("dl", List.of(run(app), run(job("later"))));
        finished(n, 1, RunStatus.SUCCESS, 41);
        enable(List.of("logs.get"));
        setOperations(List.of("artifacts.download"), false);

        error(apiGet("/batches/archive?batch=" + n + "&logs=false"), 400, "INVALID_ARGUMENT");
        assertThat(error(apiGet("/batches/archive?batch=" + n + "&run=3"), 400, "INVALID_ARGUMENT").get("field")
                .asString()).isEqualTo("run");
        assertThat(upstream()).isEmpty();

        MvcResult r = apiGet("/batches/archive?batch=" + n + "&run=1");
        assertThat(r.getResponse().getStatus()).as(UiTestBase.body(r)).isEqualTo(200);
        assertThat(r.getResponse().getContentType()).startsWith("application/zip");
        assertThat(r.getResponse().getHeader("Content-Disposition")).startsWith("attachment");
        Map<String, byte[]> zip = unzip(r.getResponse().getContentAsByteArray());
        assertThat(zip.keySet()).anyMatch(k -> k.endsWith("/console.log")).anyMatch(k -> k.endsWith("/manifest.txt"));
        assertThat(zip.entrySet()).filteredOn(en -> en.getKey().endsWith("console.log")).singleElement()
                .satisfies(en -> assertThat(new String(en.getValue(), StandardCharsets.UTF_8)).isEqualTo("build log\n"));
        assertThat(jenkins.requests("POST")).isEmpty();
        assertThat(journalRows(n, "batches.download", 1)).singleElement().satisfies(row -> {
            assertThat(row.status()).isEqualTo("OK");
            assertThat(row.details()).isEqualTo(JournalRow.DetailsState.ENCRYPTED);
        });
    }

    /**
     * Decision C29, invariant 1: a parameter value that contains the Jenkins token is stored and sent as it is, but
     * the journal record and the batch page show a placeholder in its place.
     */
    @Test
    void aParameterValueWithTheJenkinsTokenIsNeitherJournaledNorShown() throws Exception {
        rule(job("app"), true, true, false);
        rule(job("ro"), true, false, false);
        define(job("app"), true, 811, sJson("BRANCH", "main"));
        JsonNode e = error(apiPost("/batches/create", "{\"runs\":[{\"job\":\"" + job("app")
                + "\",\"parameters\":{\"BRANCH\":\"x" + JENKINS_TOKEN + "\"}},{\"job\":\"" + job("ro") + "\"}]}"),
                403, "FORBIDDEN");
        long draft = newestBatch();
        assertThat(e.get("message").asString()).contains("draft #" + draft);
        // unchanged: the value is stored as it was given (a launch sends exactly it)
        assertThat(store.values(draft, 1).values()).containsEntry("BRANCH", "x" + JENKINS_TOKEN);
        // the journal record has the placeholder, in the document and everywhere else
        List<JournalRow> rows = journalRows(draft, "batches.create", 1);
        assertThat(rows).hasSize(1);
        JournalDetails d = journal.details(rows.getFirst().id());
        assertThat(d.document()).contains("(withheld: contains the Jenkins token or an agent token)")
                .contains("\"BRANCH\"").doesNotContain(JENKINS_TOKEN);
        assertThat(d.toString() + rows.getFirst()).doesNotContain(JENKINS_TOKEN);
        // and so has the page on which the administrator reviews the draft
        String html = page(adminSession(), "/batches/" + draft);
        assertThat(html).contains("(withheld: contains the Jenkins token or an agent token)").doesNotContain(JENKINS_TOKEN);
        assertThat(upstream()).as("a draft is saved without any Jenkins request").isEmpty();
    }

    @Test
    void aLogLeftOutOfTheArchiveForASecretCountsAsAWithheldResponse() throws Exception {
        rule(folder + "/**", true, false, false);
        String app = job("app");
        jenkins.json(path(app) + "/api/json", "{\"_class\":\"hudson.model.FreeStyleProject\",\"fullName\":\"" + app
                + "\",\"name\":\"app\",\"buildable\":true}");
        jenkins.json(path(app) + "/41/api/json", "{\"number\":41,\"artifacts\":[]}");
        jenkins.on("GET", path(app) + "/41/consoleText",
                ex -> FakeJenkins.respond(ex, 200, "text/plain", "guess " + JENKINS_TOKEN + "\n"));
        jenkins.logState(path(app) + "/41", false);
        long n = launched("dl", List.of(run(app)));
        finished(n, 1, RunStatus.SUCCESS, 41);
        enable(List.of("logs.get"));

        // the archive is delivered, without the log; each such file counts like a withheld response (C16)
        for (int i = 0; i < 5; i++) {
            MvcResult r = apiGet("/batches/archive?batch=" + n);
            assertThat(r.getResponse().getStatus()).as(UiTestBase.body(r)).isEqualTo(200);
            Map<String, byte[]> zip = unzip(r.getResponse().getContentAsByteArray());
            assertThat(zip.keySet()).noneMatch(k -> k.endsWith("/console.log"));
            assertThat(new String(r.getResponse().getContentAsByteArray(), StandardCharsets.ISO_8859_1))
                    .doesNotContain(JENKINS_TOKEN);
        }
        jenkins.clearRequests();
        error(apiGet("/batches/archive?batch=" + n), 429, "RATE_LIMITED");
        error(apiGet("/batches/describe?batch=" + n), 429, "RATE_LIMITED");
        assertThat(upstream()).isEmpty();
    }

    @Test
    void downloadNeverHoldsLogsOrArtifactsWhoseOwnOperationIsDisabled() throws Exception {
        rule(folder + "/**", true, false, false);
        String app = job("app");
        jenkins.json(path(app) + "/api/json", "{\"_class\":\"hudson.model.FreeStyleProject\",\"fullName\":\"" + app
                + "\",\"name\":\"app\",\"buildable\":true}");
        jenkins.json(path(app) + "/41/api/json", "{\"number\":41,\"artifacts\":[{\"relativePath\":\"out/a.txt\","
                + "\"fileName\":\"a.txt\"}]}");
        jenkins.on("GET", path(app) + "/41/consoleText", ex -> FakeJenkins.respond(ex, 200, "text/plain", "build log\n"));
        jenkins.logState(path(app) + "/41", false);
        jenkins.on("GET", path(app) + "/41/artifact/out/a.txt", ex -> FakeJenkins.respond(ex, 200,
                "application/octet-stream", "artifact"));
        long n = launched("dl", List.of(run(app)));
        finished(n, 1, RunStatus.SUCCESS, 41);
        setOperations(List.of("logs.get", "artifacts.download"), false);

        // nothing that may be returned: refused before any Jenkins request
        JsonNode logsOnly = error(apiGet("/batches/archive?batch=" + n), 400, "INVALID_ARGUMENT");
        assertThat(logsOnly.get("field").asString()).isEqualTo("logs");
        assertThat(logsOnly.get("message").asString()).contains("logs.get");
        JsonNode artifactsOnly = error(apiGet("/batches/archive?batch=" + n + "&logs=false&artifact=out/a.txt"), 400,
                "INVALID_ARGUMENT");
        assertThat(artifactsOnly.get("field").asString()).isEqualTo("artifact");
        assertThat(artifactsOnly.get("message").asString()).contains("artifacts.download");
        assertThat(upstream()).isEmpty();

        // artifacts allowed, logs not: the log is listed as skipped and never requested
        enable(List.of("artifacts.download"));
        MvcResult r = apiGet("/batches/archive?batch=" + n + "&artifact=out/a.txt");
        assertThat(r.getResponse().getStatus()).as(UiTestBase.body(r)).isEqualTo(200);
        Map<String, byte[]> zip = unzip(r.getResponse().getContentAsByteArray());
        assertThat(zip.keySet()).noneMatch(k -> k.endsWith("console.log")).anyMatch(k -> k.endsWith("artifacts/out/a.txt"));
        String manifest = zip.entrySet().stream().filter(e -> e.getKey().endsWith("manifest.txt"))
                .map(e -> new String(e.getValue(), StandardCharsets.UTF_8)).findFirst().orElseThrow();
        assertThat(manifest).contains("console.log\tlogs.get is disabled for the agent");
        assertThat(jenkins.requests()).noneMatch(x -> x.path().endsWith("/consoleText"));

        // logs allowed, artifacts not: the artifact is listed as skipped and never requested
        enable(List.of("logs.get"));
        setOperations(List.of("artifacts.download"), false);
        jenkins.clearRequests();
        MvcResult r2 = apiGet("/batches/archive?batch=" + n + "&artifact=out/a.txt");
        assertThat(r2.getResponse().getStatus()).as(UiTestBase.body(r2)).isEqualTo(200);
        Map<String, byte[]> zip2 = unzip(r2.getResponse().getContentAsByteArray());
        assertThat(zip2.keySet()).anyMatch(k -> k.endsWith("console.log")).noneMatch(k -> k.contains("/artifacts/"));
        String manifest2 = zip2.entrySet().stream().filter(e -> e.getKey().endsWith("manifest.txt"))
                .map(e -> new String(e.getValue(), StandardCharsets.UTF_8)).findFirst().orElseThrow();
        assertThat(manifest2).contains("artifacts/out/a.txt\tartifacts.download is disabled for the agent");
        assertThat(jenkins.requests()).noneMatch(x -> x.path().contains("/artifact/"))
                .noneMatch(x -> x.path().endsWith("/41/api/json"));
    }

    private static Map<String, byte[]> unzip(byte[] zip) throws IOException {
        Map<String, byte[]> out = new LinkedHashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip), StandardCharsets.UTF_8)) {
            ZipEntry e;
            while ((e = in.getNextEntry()) != null) {
                out.put(e.getName(), in.readAllBytes());
            }
        }
        return out;
    }

    // ------------------------------------------------------------------------------- policy and separation

    @Test
    void enablingEveryReadOperationNeverEnablesTheMutatingBatchOperations() throws Exception {
        setOperations(BATCH_OPERATIONS, false);
        vault.setOperationsEnabled(PASSWORD.toCharArray(), revision(), RiskClass.READ,
                OperationCatalog.all().stream().filter(d -> d.riskClass() == RiskClass.READ).map(d -> d.id()).toList(), true);
        Map<String, Boolean> state = new LinkedHashMap<>();
        for (VaultView.OperationView o : view().operations()) {
            state.put(o.id(), o.enabled());
        }
        for (String id : BATCH_OPERATIONS) {
            assertThat(state.get(id)).as(id).isEqualTo(!isMutating(id));
        }
        rule(folder + "/**", true, true, true);
        for (String[] call : List.of(new String[]{"/batches/create", "{\"runs\":[{\"job\":\"" + job("app") + "\"}]}"},
                new String[]{"/batches/rerun", "{\"batch\":1,\"scope\":\"all\"}"},
                new String[]{"/batches/stop", "{\"batch\":1}"})) {
            error(apiPost(call[0], call[1]), 403, "FORBIDDEN");
        }
        assertThat(upstream()).isEmpty();
    }

    @Test
    void theAdminSessionNeverAuthorizesTheBatchApiEvenDuringALaunchWindow() throws Exception {
        rule(folder + "/**", true, true, true);
        define(job("app"), true, 881, sJson("BRANCH", "main"));
        MockHttpSession admin = adminSession();
        assertThat(adminSessions.openLaunchWindow(admin, Duration.ofMinutes(10))).isTrue();
        long before = newestBatch();

        MvcResult create = mvc.perform(apiPostRequest("/batches/create", "{\"runs\":[{\"job\":\"" + job("app") + "\"}]}")
                .session(admin).with(csrf())).andReturn();
        error(create, 401, "UNAUTHORIZED");
        MvcResult list = mvc.perform(get("/api/v1/batches").session(admin)).andReturn();
        error(list, 401, "UNAUTHORIZED");
        assertThat(newestBatch()).isEqualTo(before);
        assertThat(upstream()).isEmpty();
        assertThat(adminSessions.launchWindowLeft(admin)).as("the window is untouched").isPresent();
    }

    @Test
    void theAgentTokenNeverWorksOnTheBatchScreensOfTheUi() throws Exception {
        rule(folder + "/**", true, true, true);
        define(job("app"), true, 891, sJson("BRANCH", "main"));
        long n = launched("ui", List.of(run(job("app"))));
        queued(n, 1, 8901);
        long before = newestBatch();
        long revision = revision();
        for (String route : List.of("/launch", "/launch-window/end", "/cart/add", "/settings/batches",
                "/batches/{number}/stop", "/batches/{number}/rerun", "/batches/{number}/launch",
                "/batches/{number}/delete", "/batches/{number}/archive", "/templates/create", "/templates/{id}/delete")) {
            MvcResult r = mvc.perform(post(route.replace("{number}", Long.toString(n)))
                    .header("Authorization", "Bearer " + token.plaintext()).with(csrf())
                    .param("job", job("app")).param("run", job("app")).param("masterPassword", PASSWORD)
                    .param("revision", Long.toString(revision))).andReturn();
            assertThat(r.getResponse().getStatus()).as(route).isEqualTo(302);
            assertThat(r.getResponse().getRedirectedUrl()).as(route).contains("/unlock");
            assertThat(r.getRequest().getSession(false)).as(route).isNull();
        }
        assertThat(newestBatch()).isEqualTo(before);
        assertThat(store.batch(n).orElseThrow().stopRequested()).isNull();
        assertThat(revision()).isEqualTo(revision);
        assertThat(upstream()).isEmpty();
    }

    @Test
    void disabledBatchOperationsAreRefusedBeforeAnythingElse() throws Exception {
        setOperations(BATCH_OPERATIONS, false);
        rule(folder + "/**", true, true, true);
        long n = launched("off", List.of(run(job("app"))));
        for (String g : List.of("/batches/params?job=" + job("app"), "/batches", "/batches/describe?batch=" + n,
                "/batches/archive?batch=" + n, "/templates")) {
            error(apiGet(g), 403, "FORBIDDEN");
        }
        error(apiPost("/batches/create", "{\"runs\":[{\"job\":\"" + job("app") + "\"}]}"), 403, "FORBIDDEN");
        error(apiPost("/batches/stop", "{\"batch\":" + n + "}"), 403, "FORBIDDEN");
        error(apiPost("/batches/rerun", "{\"batch\":" + n + ",\"scope\":\"all\"}"), 403, "FORBIDDEN");
        assertThat(upstream()).isEmpty();
        assertThat(store.batch(n).orElseThrow().stopRequested()).isNull();
        // an unknown token is refused the same way for every batch operation
        error(apiGet("jgw_" + "0".repeat(64), "/batches"), 401, "UNAUTHORIZED");
    }
}
