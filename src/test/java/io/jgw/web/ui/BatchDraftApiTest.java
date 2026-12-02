package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.batch.BatchRecord;
import io.jgw.batch.BatchStatus;
import io.jgw.batch.LaunchService;
import io.jgw.batch.NewTemplate;
import io.jgw.core.AllowRule;
import io.jgw.core.HourlyBudget;
import io.jgw.core.JobName;
import io.jgw.core.Limits;
import io.jgw.history.JournalRow;
import io.jgw.jenkins.FakeJenkins;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

/**
 * {@code batches.draft} against the full application (decision C26): the agent saves a batch as a draft for the
 * administrator on purpose. Nothing is ever sent to Jenkins by the operation (no POST, at most GETs of the job
 * definitions), every refusal stores nothing, the hourly trigger window is never used, and the administrator sees the
 * draft as sent for review and launches it with the usual confirmation. The drafts of decision C23 are unchanged.
 * Acceptance criterion 16 (with {@code BatchStoreTest#theDraftLimitOfATokenHoldsUnderConcurrentInserts} for concurrent
 * calls).
 */
class BatchDraftApiTest extends BatchStackTestBase {

    private static final String DRAFT = "/batches/draft";

    private long firstOwn;

    @BeforeEach
    void enableDraft() {
        enable(List.of("batches.draft"));
        jenkins.clearRequests();
        resetAttemptLimiter();
        firstOwn = newestBatch() + 1;
    }

    /**
     * Deletes the drafts this test left: the store is shared with the other test classes of the same application
     * context, and the Batches screen lists drafts first, so many leftover drafts would push their batches off page 1.
     */
    @AfterEach
    void deleteOwnDrafts() {
        for (long n = firstOwn; n <= newestBatch(); n++) {
            store.batch(n).filter(BatchRecord::isDraft).ifPresent(b -> store.deleteBatch(b.number()));
        }
    }

    private static String runs(String... runs) {
        return "{\"runs\":[" + String.join(",", runs) + "]}";
    }

    private String spec(String name) {
        return "{\"job\":\"" + job(name) + "\"}";
    }

    private String spec(String name, String parameter, String value) {
        return "{\"job\":\"" + job(name) + "\",\"parameters\":{\"" + parameter + "\":\"" + value + "\"}}";
    }

    /** No POST ever reached the fake Jenkins; every request it got (if any) was a GET. */
    private void assertNothingSent() throws InterruptedException {
        Thread.sleep(150); // a background send would show now
        assertThat(jenkins.requests("POST")).as("batches.draft never sends anything").isEmpty();
        assertThat(upstream()).allSatisfy(r -> assertThat(r.method()).isEqualTo("GET"));
    }

    private void assertNothingStored(long before) {
        assertThat(newestBatch()).as("nothing stored").isEqualTo(before);
    }

    // ------------------------------------------------------------------------------- success

    @Test
    void withTriggerRightsTheBatchIsSavedAsADraftForReviewAndNothingIsSent() throws Exception {
        rule(folder + "/**", true, true, true);
        define(job("app"), true, 901, sJson("BRANCH", "main"));
        define(job("lib"), true, 902, cJson("ENV", "dev", "prod"));
        define(job("off"), false, 903, sJson("BRANCH", "main"));
        long before = newestBatch();

        MvcResult call = apiPost(DRAFT, "{\"name\":\"check me\",\"runs\":[" + spec("app", "BRANCH", "review-77") + ","
                + spec("lib") + "," + spec("gone", "X", "y") + "," + spec("off", "BRANCH", "x") + "]}");
        JsonNode r = ok(call);
        long n = r.get("batch").asLong();
        assertThat(n).isGreaterThan(before);
        assertThat(newestBatch()).isEqualTo(n);
        assertThat(r.get("name").asString()).isEqualTo("check me");
        assertThat(r.get("status").asString()).isEqualTo("DRAFT");
        assertThat(r.get("runs")).hasSize(4);
        assertThat(r.get("runs").get(0).get("position").asInt()).isEqualTo(1);
        assertThat(r.get("runs").get(0).get("job").asString()).isEqualTo(job("app"));
        assertThat(r.get("runs").get(0).get("status").asString()).isEqualTo("PENDING");
        assertThat(r.get("runs").get(0).get("skipReason").isNull()).isTrue();
        assertThat(r.get("runs").get(1).get("skipReason").isNull()).isTrue();
        assertThat(r.get("runs").get(2).get("skipReason").asString()).contains("does not know this job");
        assertThat(r.get("runs").get(3).get("skipReason").asString()).contains("disabled");
        assertThat(r.get("delaySeconds").isNull()).isTrue();
        assertThat(r.get("template").isNull()).isTrue();
        assertThat(r.get("hint").asString()).contains("Nothing was sent to Jenkins").contains("#" + n)
                .contains("gateway UI");
        assertThat(body(call)).as("no parameter value in the answer").doesNotContain("review-77");
        assertNothingSent();
        assertThat(upstream()).as("only the job definitions are read").allSatisfy(
                req -> assertThat(req.path()).endsWith("/api/json"));
        assertThat(limiter.hourlyUsage().triggers()).as("no hourly trigger entry").isZero();

        BatchRecord b = store.batch(n).orElseThrow();
        assertThat(b.status()).isEqualTo(BatchStatus.DRAFT);
        assertThat(b.isDraft()).isTrue();
        assertThat(b.isForReview()).isTrue();
        assertThat(b.confirmedBy()).isEqualTo(LaunchService.FOR_REVIEW);
        assertThat(b.source()).isEqualTo("agent:" + token.name());
        assertThat(b.sourceTokenId()).isEqualTo(token.id());
        // the values as the agent passed them (like every draft); unknown and disabled jobs keep none
        assertThat(store.values(n, 1).values()).isEqualTo(Map.of("BRANCH", "review-77"));
        assertThat(store.values(n, 2).values()).isEmpty();
        assertThat(store.values(n, 3).values()).isEmpty();
        assertThat(store.values(n, 4).values()).isEmpty();
        assertThat(store.countDrafts(token.id())).isEqualTo(1);

        // one journal record of the call, with the batch number and the draft document in the encrypted details
        List<JournalRow> rows = journalRows(n, "batches.draft", 1);
        assertThat(rows).as("one record per call").singleElement().satisfies(row -> {
            assertThat(row.status()).isEqualTo("OK");
            assertThat(row.source()).isEqualTo("agent:" + token.name());
            assertThat(row.batch()).isEqualTo(n);
            assertThat(row.details()).isEqualTo(JournalRow.DetailsState.ENCRYPTED);
            assertThat(row.toString()).doesNotContain("review-77");
        });
        assertThat(journal.details(rows.getFirst().id()).document()).contains("\"event\":\"batch.draft\"")
                .contains("\"forReview\":true").contains("review-77");
        assertThat(journalRows(n, "batch.launch", 0)).isEmpty();

        // the agent sees its draft like any other batch it may read, without values
        MvcResult get = apiGet("/batches/describe?batch=" + n);
        JsonNode got = ok(get);
        assertThat(got.get("status").asString()).isEqualTo("DRAFT");
        assertThat(got.get("source").asString()).isEqualTo("agent");
        assertThat(got.get("startedAt").isNull()).isTrue();
        assertThat(got.get("runs").get(0).get("waitingToBeSent").asBoolean()).isFalse();
        assertThat(body(get)).doesNotContain("review-77").doesNotContain(LaunchService.FOR_REVIEW + "\"")
                .as("the review marker is never presented as a confirmation").doesNotContain("confirm");
        String listed = ok(apiGet("/batches?status=DRAFT&limit=500")).toString();
        assertThat(listed).contains("\"batch\":" + n).doesNotContain("\"" + LaunchService.FOR_REVIEW + "\"")
                .doesNotContain("confirm");

        // the agent cannot launch, rerun, stop or download the draft
        assertThat(error(apiPost("/batches/rerun", "{\"batch\":" + n + ",\"scope\":\"all\"}"), 400, "INVALID_ARGUMENT")
                .get("field").asString()).isEqualTo("batch");
        assertThat(error(apiPost("/batches/stop", "{\"batch\":" + n + "}"), 400, "INVALID_ARGUMENT")
                .get("field").asString()).isEqualTo("batch");
        assertThat(error(apiGet("/batches/archive?batch=" + n), 400, "INVALID_ARGUMENT").get("field").asString())
                .isEqualTo("batch");
        MvcResult launch = mvc.perform(post("/batches/" + n + "/launch")
                .header("Authorization", "Bearer " + token.plaintext()).with(csrf())
                .param("masterPassword", PASSWORD)).andReturn();
        assertThat(launch.getResponse().getStatus()).isEqualTo(302);
        assertThat(launch.getResponse().getRedirectedUrl()).contains("/unlock");
        assertThat(store.batch(n).orElseThrow().isDraft()).isTrue();
        assertThat(store.batch(n).orElseThrow().stopRequested()).isNull();
        assertNothingSent();
    }

    @Test
    void theReadRightAloneIsEnoughAndConstraintsOfARuleWithoutTriggerDoNotApply() throws Exception {
        // a rule with read only grants no trigger, so it has no parameter restrictions to apply (decision C26)
        rule(new AllowRule(folder + "/**", true, false, false, Map.of("ENV", List.of("dev")), ""));
        define(job("app"), true, 911, cJson("ENV", "dev", "prod"));

        JsonNode r = ok(apiPost(DRAFT, runs(spec("app", "ENV", "prod"))));
        long n = r.get("batch").asLong();
        assertThat(store.values(n, 1).values()).isEqualTo(Map.of("ENV", "prod"));
        assertThat(store.batch(n).orElseThrow().isForReview()).isTrue();
        assertNothingSent();
        // the same batch is refused by batches.create, which saves an unchecked draft instead (decision C23 unchanged)
        JsonNode refused = error(apiPost("/batches/create", runs(spec("app", "ENV", "prod"))), 403, "FORBIDDEN");
        assertThat(refused.get("message").asString()).contains("saved as draft #" + (n + 1));
        assertThat(store.batch(n + 1).orElseThrow().isForReview()).isFalse();
        assertThat(store.batch(n + 1).orElseThrow().confirmedBy()).isNull();
        assertNothingSent();
    }

    @Test
    void aTemplateIsUsedOnlyWhenVisibleAndIntactAndTheBatchHasExactlyItsJobs() throws Exception {
        rule(folder + "/**", true, true, false);
        define(job("app"), true, 921, sJson("BRANCH", "main"));
        define(job("lib"), true, 922, sJson("BRANCH", "main"));
        long shown = store.insertTemplate(new NewTemplate("Review " + folder, null,
                List.of(JobName.parse(job("app")), JobName.parse(job("lib"))), null, null, Instant.now()));
        long hidden = store.insertTemplate(new NewTemplate("Hidden " + folder, null,
                List.of(JobName.parse(job("app")), JobName.parse(folder + "z/secret")), null, null, Instant.now()));
        long before = newestBatch();

        MvcResult a = apiPost(DRAFT, "{\"template\":" + hidden + "}");
        MvcResult b = apiPost(DRAFT, "{\"template\":999999999}");
        assertThat(error(a, 404, "NOT_FOUND").get("field").asString()).isEqualTo("template");
        assertThat(withoutRequestId(a)).as("no oracle about the hidden job").isEqualTo(withoutRequestId(b));
        error(apiPost(DRAFT, "{\"template\":" + shown + ",\"runs\":[" + spec("app") + "]}"), 400, "INVALID_ARGUMENT");
        error(apiPost(DRAFT, "{\"template\":" + shown + ",\"runs\":[{},{},{}]}"), 400, "INVALID_ARGUMENT");
        assertNothingStored(before);
        assertThat(upstream()).as("refused before Jenkins").isEmpty();

        JsonNode r = ok(apiPost(DRAFT, "{\"template\":" + shown + ",\"runs\":[{\"parameters\":{\"BRANCH\":\"tpl\"}}]}"));
        long n = r.get("batch").asLong();
        assertThat(r.get("template").asString()).isEqualTo("Review " + folder);
        assertThat(r.get("name").asString()).startsWith("Review " + folder);
        BatchRecord d = store.batch(n).orElseThrow();
        assertThat(d.templateId()).isEqualTo(shown);
        assertThat(store.values(n, 1).values()).isEqualTo(Map.of("BRANCH", "tpl"));
        assertThat(store.values(n, 2).values()).isEmpty();

        // a template whose stored data was edited is answered like an unknown one
        BatchDbTamper.exec(store, "UPDATE template_item SET job = '" + job("lib") + "' WHERE template = " + shown
                + " AND position = 1");
        long after = newestBatch();
        MvcResult damaged = apiPost(DRAFT, "{\"template\":" + shown + "}");
        error(damaged, 404, "NOT_FOUND");
        assertThat(withoutRequestId(damaged)).isEqualTo(withoutRequestId(apiPost(DRAFT, "{\"template\":999999999}")));
        assertNothingStored(after);
        assertNothingSent();
    }

    @Test
    void theDelayIsStoredWithTheDraftAndAnInvalidOneStoresNothing() throws Exception {
        rule(folder + "/**", true, true, false);
        define(job("app"), true, 931, sJson("BRANCH", "main"));
        JsonNode r = ok(apiPost(DRAFT, "{\"runs\":[" + spec("app") + "," + spec("app") + "],\"delaySeconds\":120}"));
        assertThat(r.get("delaySeconds").asInt()).isEqualTo(120);
        assertThat(store.batch(r.get("batch").asLong()).orElseThrow().delaySeconds()).isEqualTo(120);
        JsonNode none = ok(apiPost(DRAFT, "{\"runs\":[" + spec("app") + "],\"delaySeconds\":null}"));
        assertThat(store.batch(none.get("batch").asLong()).orElseThrow().delaySeconds()).isNull();

        long before = newestBatch();
        jenkins.clearRequests();
        for (String bad : List.of("0", "3601", "\"60\"", "1.5")) {
            JsonNode e = error(apiPost(DRAFT, "{\"runs\":[" + spec("app") + "],\"delaySeconds\":" + bad + "}"), 400,
                    "INVALID_ARGUMENT");
            assertThat(e.get("field").asString()).as(bad).isEqualTo("delaySeconds");
        }
        assertNothingStored(before);
        assertThat(upstream()).isEmpty();
        assertNothingSent();
    }

    // ------------------------------------------------------------------------------- switches and tokens

    @Test
    void aDisabledOperationIsRefusedBeforeAnythingElse() throws Exception {
        rule(folder + "/**", true, true, false);
        define(job("app"), true, 941, sJson("BRANCH", "main"));
        setOperations(List.of("batches.draft"), false);
        long before = newestBatch();
        MvcResult r = apiPost(DRAFT, runs(spec("app")));
        JsonNode e = error(r, 403, "FORBIDDEN");
        assertThat(body(r)).contains("batches.draft");
        assertThat(e.get("field").isNull() || !e.get("field").asString().startsWith("runs")).isTrue();
        assertNothingStored(before);
        assertThat(upstream()).as("the fake Jenkins is untouched").isEmpty();
    }

    @Test
    void draftsOnlyModeSavesDraftsWhileBatchesCreateStaysRefused() throws Exception {
        rule(folder + "/**", true, true, false);
        define(job("app"), true, 951, sJson("BRANCH", "main"));
        setOperations(List.of("batches.create", "batches.rerun"), false);
        long before = newestBatch();

        error(apiPost("/batches/create", runs(spec("app"))), 403, "FORBIDDEN");
        assertNothingStored(before);
        assertThat(upstream()).isEmpty();

        JsonNode r = ok(apiPost(DRAFT, runs(spec("app", "BRANCH", "only-draft"))));
        long n = r.get("batch").asLong();
        assertThat(n).isGreaterThan(before);
        assertThat(store.batch(n).orElseThrow().isForReview()).isTrue();
        error(apiPost("/batches/create", runs(spec("app"))), 403, "FORBIDDEN");
        assertThat(newestBatch()).as("the refused create stored nothing").isEqualTo(n);
        assertNothingSent();
    }

    @Test
    void noOrAnInvalidTokenIsUnauthorized() throws Exception {
        rule(folder + "/**", true, true, false);
        long before = newestBatch();
        error(mvc.perform(apiPostRequest(DRAFT, runs(spec("app")))).andReturn(), 401, "UNAUTHORIZED");
        error(mvc.perform(apiPostRequest(DRAFT, runs(spec("app"))).header("Authorization", "Bearer jgw_" + "0".repeat(64)))
                .andReturn(), 401, "UNAUTHORIZED");
        error(mvc.perform(apiPostRequest(DRAFT, runs(spec("app"))).header("Authorization", "Basic "
                + token.plaintext())).andReturn(), 401, "UNAUTHORIZED");
        assertNothingStored(before);
        assertThat(upstream()).isEmpty();
    }

    // ------------------------------------------------------------------------------- rights

    @Test
    void aJobWithoutReadIsRefusedLikeAnUnknownJobAndNothingIsStored() throws Exception {
        rule(folder + "/vis/**", true, true, false);
        rule(folder + "/vis/excluded", false, false, false);
        define(folder + "/vis/app", true, 961, sJson("BRANCH", "main"));
        define(folder + "/hid/app", true, 962, sJson("BRANCH", "main"));
        define(folder + "/vis/excluded", true, 963, sJson("BRANCH", "main"));
        String visible = "{\"job\":\"" + folder + "/vis/app\"}";
        long before = newestBatch();

        MvcResult hidden = apiPost(DRAFT, runs(visible, "{\"job\":\"" + folder + "/hid/app\"}"));
        MvcResult unknown = apiPost(DRAFT, runs(visible, "{\"job\":\"" + folder + "/hid/none\"}"));
        MvcResult excluded = apiPost(DRAFT, runs(visible, "{\"job\":\"" + folder + "/vis/excluded\"}"));
        JsonNode e = error(hidden, 403, "FORBIDDEN");
        assertThat(e.get("field").asString()).isEqualTo("runs[1].job");
        assertThat(e.get("message").asString()).doesNotContain("draft");
        assertThat(withoutRequestId(hidden).replace(folder + "/hid/app", "J"))
                .as("the same answer as for a job that does not exist")
                .isEqualTo(withoutRequestId(unknown).replace(folder + "/hid/none", "J"));
        assertThat(withoutRequestId(excluded).replace(folder + "/vis/excluded", "J"))
                .isEqualTo(withoutRequestId(unknown).replace(folder + "/hid/none", "J"));
        assertNothingStored(before);
        assertThat(store.countDrafts(token.id())).as("no C23 fallback draft").isZero();
        assertThat(upstream()).as("refused before any Jenkins request").isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"../x", "a/../b", "a//b", "./a", "/a", "a/", "a\\\\b", ""})
    void invalidJobNamesAreRefusedByTheSchema(String name) throws Exception {
        rule(folder + "/**", true, true, false);
        long before = newestBatch();
        JsonNode e = error(apiPost(DRAFT, runs("{\"job\":\"" + name + "\"}")), 400, "INVALID_ARGUMENT");
        assertThat(e.get("field").asString()).startsWith("runs[0]");
        assertNothingStored(before);
        assertThat(upstream()).isEmpty();
    }

    // ------------------------------------------------------------------------------- request shape

    @Test
    void theJsonBodyIsCheckedExactlyLikeThatOfAMutatingOperation() throws Exception {
        rule(folder + "/**", true, true, false);
        define(job("app"), true, 971, sJson("BRANCH", "main"));
        String app = spec("app");
        long before = newestBatch();

        assertThat(error(apiPost(DRAFT, "{\"runs\":[" + app + "],\"waitForStartSeconds\":5}"), 400, "INVALID_ARGUMENT")
                .get("field").asString()).as("no waitForStartSeconds").isEqualTo("waitForStartSeconds");
        assertThat(error(apiPost(DRAFT, "{\"runs\":[" + app + "],\"draft\":true}"), 400, "INVALID_ARGUMENT")
                .get("field").asString()).isEqualTo("draft");
        assertThat(error(apiPost(DRAFT, "{\"runs\":[" + app + "],\"runs\":[" + app + "]}"), 400, "INVALID_ARGUMENT")
                .get("field").asString()).as("duplicate key").isEqualTo("runs");
        assertThat(error(apiPost(DRAFT, "{\"runs\":[{\"job\":\"" + job("app") + "\",\"job\":\"" + job("x") + "\"}]}"),
                400, "INVALID_ARGUMENT").get("message").asString()).contains("Duplicate");
        assertThat(error(apiPost(DRAFT, "{\"runs\":\"" + job("app") + "\"}"), 400, "INVALID_ARGUMENT")
                .get("field").asString()).isEqualTo("runs");
        error(apiPost(DRAFT, "{\"runs\":[" + app + "],\"name\":7}"), 400, "INVALID_ARGUMENT");
        error(apiPost(DRAFT, "{\"runs\":[" + app + "],\"template\":\"3\"}"), 400, "INVALID_ARGUMENT");
        error(apiPost(DRAFT, "{\"runs\":[" + app + "],\"name\":\"" + "n".repeat(121) + "\"}"), 400, "INVALID_ARGUMENT");
        error(apiPost(DRAFT, "{\"runs\":[{\"job\":\"" + job("app") + "\",\"parameters\":{\"BRANCH\":5}}]}"), 400,
                "INVALID_ARGUMENT");
        error(apiPost(DRAFT, "{\"runs\":[{\"job\":\"" + job("app") + "\",\"run\":1}]}"), 400, "INVALID_ARGUMENT");
        error(apiPost(DRAFT, "{}"), 400, "INVALID_ARGUMENT");
        error(apiPost(DRAFT, "[]"), 400, "INVALID_ARGUMENT");
        error(apiPost(DRAFT, "{\"runs\":[" + app + "]"), 400, "INVALID_ARGUMENT");

        // body over 64 KiB
        String big = "{\"runs\":[" + app + "],\"name\":\"" + "x".repeat(Limits.JSON_BODY_MAX_BYTES) + "\"}";
        error(apiPost(DRAFT, big), 413, "LIMIT_EXCEEDED");
        // nesting deeper than 16
        String deep = "{\"runs\":[" + app + "],\"name\":" + "[".repeat(Limits.JSON_MAX_DEPTH) + "]".repeat(Limits.JSON_MAX_DEPTH) + "}";
        assertThat(error(apiPost(DRAFT, deep), 400, "INVALID_ARGUMENT").get("message").asString()).contains("nested");
        // not JSON, and query parameters on the POST
        MvcResult text = mvc.perform(MockMvcRequestBuilders.post("/api/v1" + DRAFT).header("Host", HOST)
                .header("Authorization", "Bearer " + token.plaintext()).contentType(MediaType.TEXT_PLAIN)
                .content(runs(app).getBytes(StandardCharsets.UTF_8))).andReturn();
        assertThat(error(text, 400, "INVALID_ARGUMENT").get("field").asString()).isEqualTo("Content-Type");
        assertThat(error(apiPost(DRAFT + "?name=x", runs(app)), 400, "INVALID_ARGUMENT").get("field").asString())
                .isEqualTo("name");

        // the wrong method is the 405 of this operation; a GET with query parameters is not accepted either
        for (String target : List.of(DRAFT, DRAFT + "?runs=" + job("app"), DRAFT + "?job=" + job("app"))) {
            MvcResult get = apiGet(target);
            JsonNode e = error(get, 405, "INVALID_ARGUMENT");
            assertThat(e.get("field").asString()).isEqualTo("method");
            assertThat(get.getResponse().getHeader("Allow")).as(target).isEqualTo("POST");
        }
        assertNothingStored(before);
        assertThat(upstream()).as("refused before Jenkins").isEmpty();
    }

    // ------------------------------------------------------------------------------- values against Jenkins

    @Test
    void valuesAreCheckedAgainstTheJobDefinitionAndTheTriggerRulesConstraints() throws Exception {
        rule(new AllowRule(folder + "/**", true, true, false, Map.of("ENV", List.of("dev")), ""));
        define(job("app"), true, 981, cJson("ENV", "dev", "prod"));
        define(job("secretive"), true, 982, pwJson("DEPLOY_PASSWORD"));
        define(job("reserved"), true, 983, sJson("token", "x"));
        jenkins.json(path(job("dir")) + "/api/json", "{\"_class\":\"com.cloudbees.hudson.plugins.folder.Folder\","
                + "\"fullName\":\"" + job("dir") + "\",\"name\":\"dir\",\"jobs\":[]}");
        long before = newestBatch();

        assertThat(error(apiPost(DRAFT, runs(spec("app", "ENV", "qa"))), 400, "INVALID_ARGUMENT").get("field")
                .asString()).isEqualTo("runs[0].parameters.ENV");
        assertThat(error(apiPost(DRAFT, runs(spec("app"), spec("app", "NOPE", "x"))), 400, "INVALID_ARGUMENT")
                .get("field").asString()).isEqualTo("runs[1].parameters.NOPE");
        JsonNode constrained = error(apiPost(DRAFT, runs(spec("app", "ENV", "prod"))), 403, "FORBIDDEN");
        assertThat(constrained.get("field").asString()).isEqualTo("runs[0].parameters.ENV");
        assertThat(constrained.get("message").asString()).doesNotContain("draft");
        assertThat(error(apiPost(DRAFT, runs(spec("app"), spec("dir"))), 422, "UNSUPPORTED_OBJECT").get("field")
                .asString()).isEqualTo("runs[1].job");
        assertThat(error(apiPost(DRAFT, runs(spec("secretive"))), 422, "UNSUPPORTED_OBJECT").get("message").asString())
                .contains("DEPLOY_PASSWORD");
        error(apiPost(DRAFT, runs(spec("reserved"))), 422, "UNSUPPORTED_OBJECT");
        assertNothingStored(before);
        assertThat(store.countDrafts(token.id())).isZero();
        assertNothingSent();

        long n = ok(apiPost(DRAFT, runs(spec("app", "ENV", "dev")))).get("batch").asLong();
        assertThat(n).isGreaterThan(before);
        assertThat(newestBatch()).isEqualTo(n);
        assertNothingSent();
    }

    // ------------------------------------------------------------------------------- limits

    @Test
    void runsInOneBatchAndTheDraftsPerTokenAreCheckedBeforeAnythingIsStored() throws Exception {
        rule(job("app"), true, true, false);
        rule(job("ro"), true, false, false);
        define(job("app"), true, 991, sJson("BRANCH", "main"));
        define(job("ro"), true, 992, sJson("BRANCH", "main"));
        limits(l -> withBatchLimits(l, 2, 2));
        long before = newestBatch();

        JsonNode big = error(apiPost(DRAFT, runs(spec("app"), spec("app"), spec("app"))), 413, "LIMIT_EXCEEDED");
        assertThat(big.get("field").asString()).isEqualTo("runs");
        assertNothingStored(before);
        assertThat(upstream()).isEmpty();

        // the same per-token counter as the drafts of decision C23
        error(apiPost("/batches/create", runs(spec("ro"))), 403, "FORBIDDEN");
        ok(apiPost(DRAFT, runs(spec("app"))));
        assertThat(store.countDrafts(token.id())).isEqualTo(2);
        long full = newestBatch();
        jenkins.clearRequests();
        JsonNode e = error(apiPost(DRAFT, runs(spec("app"))), 413, "LIMIT_EXCEEDED");
        assertThat(e.get("field").asString()).isEqualTo("runs");
        assertThat(e.get("message").asString()).contains("2 drafts").doesNotContain("Not allowed");
        assertThat(e.get("hint").asString()).contains("launch or delete");
        assertNothingStored(full);
        assertThat(upstream()).as("refused before any definition is read").isEmpty();

        // deleting a draft in the UI makes room again
        MockHttpSession admin = adminSession();
        MvcResult deleted = mvc.perform(post("/batches/" + full + "/delete").session(admin).with(csrf())).andReturn();
        assertThat(deleted.getResponse().getStatus()).isBetween(300, 399);
        ok(apiPost(DRAFT, runs(spec("app"))));
        assertNothingSent();
    }

    @Test
    void theHourlyTriggerWindowIsNeitherUsedNorABarrier() throws Exception {
        rule(folder + "/**", true, true, false);
        define(job("app"), true, 1001, sJson("BRANCH", "main"));
        limits(l -> withRates(l, 1, l.stopsPerHour()));
        limiter.reserve(HourlyBudget.Kind.TRIGGER, 1, view().limits()); // the window is exhausted
        assertThat(limiter.hourlyUsage().triggers()).isEqualTo(1);

        error(apiPost("/batches/create", runs(spec("app"))), 429, "RATE_LIMITED");
        JsonNode r = ok(apiPost(DRAFT, runs(spec("app"), spec("app"))));
        assertThat(store.batch(r.get("batch").asLong()).orElseThrow().isDraft()).isTrue();
        assertThat(limiter.hourlyUsage().triggers()).as("nothing taken, nothing given back").isEqualTo(1);
        assertNothingSent();
    }

    @Test
    void theConcurrencyLimitAppliesAsForAnyCall() throws Exception {
        rule(folder + "/**", true, true, false);
        define(job("app"), true, 1011, sJson("BRANCH", "main"));
        limits(l -> new Limits(l.connectTimeoutSeconds(), l.operationTimeoutSeconds(), l.triggersPerHour(),
                l.stopsPerHour(), 1, 1, l.logChunkBytes(), l.logScanBytes(), l.artifactMaxBytes(),
                l.artifactDownloadTimeoutSeconds(), l.pageSize(), l.maxBatchRuns(), l.draftsPerToken(),
                l.archiveMaxBytes(), l.archiveDownloadTimeoutSeconds()));
        long before = newestBatch();
        try (var _ = limiter.acquire(false, view().limits(), Duration.ZERO)) {
            error(apiPost(DRAFT, runs(spec("app"))), 429, "RATE_LIMITED");
        }
        assertNothingStored(before);
        assertThat(upstream()).isEmpty();
        ok(apiPost(DRAFT, runs(spec("app"))));
    }

    // ------------------------------------------------------------------------------- admin UI

    @Test
    void theAdminSeesADraftSentForReviewAndLaunchesItWithTheUsualConfirmation() throws Exception {
        rule(folder + "/**", true, false, false); // read only: the agent could not launch it itself
        define(job("app"), true, 1021, sJson("BRANCH", "main"));
        long n = ok(apiPost(DRAFT, runs(spec("app", "BRANCH", "reviewed-1")))).get("batch").asLong();
        rule(job("ro"), true, false, false);
        define(job("ro"), true, 1022, sJson("BRANCH", "main"));
        error(apiPost("/batches/create", runs(spec("ro", "BRANCH", "refused-1"))), 403, "FORBIDDEN");
        long refused = newestBatch();
        MockHttpSession admin = adminSession();

        String page = page(admin, "/batches/" + n).replaceAll("\\s+", " ");
        assertCspClean(page, "review draft page");
        assertThat(page).as("nothing was confirmed: the review marker is not a confirmation")
                .doesNotContain("confirmed by").doesNotContain("id=\"batch-confirmed-by\"");
        assertThat(page).contains("id=\"draft-panel\"").contains("id=\"draft-reason-review\"")
                .doesNotContain("id=\"draft-reason-refused\"")
                .contains("Sent for review by agent <span class=\"mono text-break-all\">" + token.name() + "</span>")
                .contains("Agent has no trigger right on:").contains("id=\"draft-authority\"")
                .contains("gives the agent no rights").contains("The agent chose these parameter values")
                .contains("reviewed-1").contains("Launch once")
                .contains("/agent/access/grant?batch=" + n);
        assertThat(page(admin, "/agent/access/grant?batch=" + n)).contains("read and trigger rights to launch it");

        String old = page(admin, "/batches/" + refused).replaceAll("\\s+", " ");
        assertThat(old).contains("id=\"draft-reason-refused\"").doesNotContain("id=\"draft-reason-review\"")
                .contains("The agent saved this batch without launching it.").contains("Agent has no trigger right on:")
                .contains("id=\"draft-authority\"").contains("The agent chose these parameter values");

        String list = page(admin, "/batches?source=agent").replaceAll("\\s+", " ");
        assertThat(list).contains("id=\"batch-review-" + n + "\"").doesNotContain("id=\"batch-refused-" + n + "\"")
                .contains("id=\"batch-refused-" + refused + "\"").doesNotContain("id=\"batch-review-" + refused + "\"");
        assertThat(list).as("both draft markers are badges, distinct from each other")
                .contains("<span class=\"badge text-bg-info\" id=\"batch-review-" + n + "\"")
                .contains("<span class=\"badge text-bg-secondary\" id=\"batch-refused-" + refused + "\"");
        assertThat(jenkins.requests("POST")).isEmpty();

        // Launch once with the master password: the admin's authority, the stored values
        MvcResult noPassword = mvc.perform(post("/batches/" + n + "/launch").session(admin).with(csrf())).andReturn();
        assertThat(noPassword.getResponse().getStatus()).isEqualTo(400);
        Thread.sleep(150);
        assertThat(jenkins.requests("POST")).isEmpty();
        MvcResult launched = mvc.perform(post("/batches/" + n + "/launch").session(admin).with(csrf())
                .param("masterPassword", PASSWORD)).andReturn();
        assertThat(launched.getResponse().getStatus()).isBetween(300, 399);
        awaitPosts(1);
        assertThat(new String(jenkins.requests("POST").getFirst().body(), StandardCharsets.UTF_8))
                .isEqualTo("BRANCH=reviewed-1");
        BatchRecord b = store.batch(n).orElseThrow();
        assertThat(b.isDraft()).isFalse();
        assertThat(b.isForReview()).isFalse();
        assertThat(b.confirmedBy()).isEqualTo("password");
        assertThat(page(admin, "/batches/" + n).replaceAll("\\s+", " "))
                .contains("confirmed by <span id=\"batch-confirmed-by\">password</span>");
        assertThat(journal.details(journalRows(n, "batch.launch", 1).getFirst().id()).document())
                .contains("\"draft\":true").contains("\"draftSource\":\"agent:" + token.name() + "\"");
        assertThat(limiter.hourlyUsage().triggers()).as("a UI launch takes no agent budget").isZero();
    }
}
