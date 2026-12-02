package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.batch.BatchQuery;
import io.jgw.batch.BatchRecord;
import io.jgw.batch.BatchStatus;
import io.jgw.batch.BatchStore;
import io.jgw.batch.NewBatch;
import io.jgw.batch.NewRun;
import io.jgw.batch.RerunKind;
import io.jgw.batch.RunRecord;
import io.jgw.batch.RunStatus;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.ParamDefinition;
import io.jgw.core.ParamKind;
import io.jgw.history.JournalFilter;
import io.jgw.history.JournalQueryService;
import io.jgw.history.JournalRow;
import io.jgw.jenkins.FakeJenkins;
import io.jgw.vault.JenkinsConnectionUpdate;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * The Batches screen, reruns, deletion and drafts in the admin UI (decisions H10, H11): a rerun is always a new batch
 * and never touches its source; without changes in Jenkins it needs only a confirmation, otherwise the launch form
 * shows every change next to its field; refused actions never reach Jenkins; deletion is journaled and leaves Jenkins
 * alone; a draft's stored values are never sent when they no longer fit.
 */
class UiRerunTest extends UiTestBase {

    private static final Pattern FORM_KEY = Pattern.compile("name=\"formKey\" value=\"([0-9a-f]+)\"");
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    BatchStore store;
    @Autowired
    JournalQueryService journal;

    private FakeJenkins jenkins;
    private MockHttpSession admin;

    @BeforeEach
    void setUp() throws Exception {
        jenkins = FakeJenkins.http().json("/whoAmI/api/json", "{\"name\":\"gateway-test\",\"authenticated\":true}");
        admin = adminSession();
        connect(jenkins.baseUrl() + "/");
        setWindow(0);
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            ensureUnlocked();
            connect(fakeJenkinsUrl());
        } finally {
            jenkins.close();
        }
    }

    private void connect(String url) {
        vault.updateJenkinsConnection(PASSWORD.toCharArray(), revision(),
                new JenkinsConnectionUpdate(url, "gateway-test", JENKINS_TOKEN.toCharArray(), null, true));
    }

    private void setWindow(int minutes) {
        vault.updateLimits(PASSWORD.toCharArray(), revision(), view().limits(), minutes);
    }

    // ------------------------------------------------------------------------------- fixtures

    static ParamDefinition string(String name, String def) {
        return new ParamDefinition(name, ParamKind.STRING, def, null, null);
    }

    static ParamDefinition choice(String name, String def, String... choices) {
        return new ParamDefinition(name, ParamKind.CHOICE, def, List.of(choices), null);
    }

    static ParamDefinition bool(String name, String def) {
        return new ParamDefinition(name, ParamKind.BOOLEAN, def, null, null);
    }

    static String sJson(String name, String def) {
        return "{\"_class\":\"hudson.model.StringParameterDefinition\",\"name\":\"" + name
                + "\",\"defaultParameterValue\":{\"value\":\"" + def + "\"}}";
    }

    static String cJson(String name, String... choices) {
        return "{\"_class\":\"hudson.model.ChoiceParameterDefinition\",\"name\":\"" + name
                + "\",\"defaultParameterValue\":{\"value\":\"" + choices[0] + "\"},\"choices\":[\""
                + String.join("\",\"", choices) + "\"]}";
    }

    static String bJson(String name, boolean def) {
        return "{\"_class\":\"hudson.model.BooleanParameterDefinition\",\"name\":\"" + name
                + "\",\"defaultParameterValue\":{\"value\":" + def + "}}";
    }

    static String pwJson(String name) {
        return "{\"_class\":\"hudson.model.PasswordParameterDefinition\",\"name\":\"" + name + "\"}";
    }

    private static String path(String job) {
        StringBuilder b = new StringBuilder();
        for (String s : job.split("/")) {
            b.append("/job/").append(s);
        }
        return b.toString();
    }

    /** Defines {@code job} in the fake Jenkins with these parameter definitions (JSON objects). */
    private void define(String job, boolean buildable, String... params) {
        String name = job.substring(job.lastIndexOf('/') + 1);
        jenkins.json(path(job) + "/api/json", "{\"_class\":\"hudson.model.FreeStyleProject\",\"fullName\":\"" + job
                + "\",\"name\":\"" + name + "\",\"buildable\":" + buildable + ",\"property\":[{\"_class\":"
                + "\"hudson.model.ParametersDefinitionProperty\",\"parameterDefinitions\":[" + String.join(",", params)
                + "]}]}");
        jenkins.queueOnPost(path(job) + "/buildWithParameters", 900 + SEQ.incrementAndGet());
    }

    private static String unique(String prefix) {
        return prefix + SEQ.incrementAndGet();
    }

    /** A finished batch launched from the UI; each run ends with its status. */
    private long finishedBatch(String name, List<NewRun> runs, List<RunStatus> statuses) {
        Instant t = Instant.now().minusSeconds(600);
        long n = store.insertBatch(new NewBatch(name, BatchStore.UI_SOURCE, null, BatchStatus.RUNNING, t, t, null, null,
                null, null, "password"), runs);
        for (int i = 0; i < statuses.size(); i++) {
            RunRecord r = store.runs(n).get(i);
            if (statuses.get(i).isBuildResult()) {
                assertThat(store.markSending(n, r.position())).isTrue();
                store.updateRun(r.update().status(RunStatus.QUEUED).queueId(10_000L + n * 10 + i).build());
                r = store.runs(n).get(i);
            }
            store.updateRun(r.update().status(statuses.get(i)).finished(t.plusSeconds(60)).build());
        }
        store.finishBatch(n, BatchStatus.PARTIAL, t.plusSeconds(120));
        return n;
    }

    private long finishedBatch(String job, List<ParamDefinition> defs, Map<String, String> values, RunStatus status) {
        return finishedBatch("source", List.of(new NewRun(JobName.parse(job), JobKind.FREESTYLE, values, defs)),
                List.of(status));
    }

    private static String flat(String html) {
        return html.replaceAll("\\s+", " ");
    }

    /** Thymeleaf's text escaping. */
    private static String escaped(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private static String formKey(String html) {
        Matcher m = FORM_KEY.matcher(html);
        assertThat(m.find()).as("form key").isTrue();
        return m.group(1);
    }

    private Optional<JournalRow> journalRow(long batch, String operation) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        do {
            Optional<JournalRow> row = journal.search(JournalFilter.all().withBatch(batch), 50, 0).rows().stream()
                    .filter(r -> r.operation().equals(operation)).findFirst();
            if (row.isPresent()) {
                return row;
            }
            Thread.sleep(25);
        } while (System.currentTimeMillis() < deadline);
        return Optional.empty();
    }

    private void awaitPosts(int count) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (jenkins.requests("POST").size() < count && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
        Thread.sleep(200);
        assertThat(jenkins.requests("POST")).hasSize(count);
    }

    private long redirectedBatch(MvcResult r) {
        assertThat(r.getResponse().getStatus()).as("redirect to the batch page").isEqualTo(303);
        String location = r.getResponse().getRedirectedUrl();
        assertThat(location).startsWith("/batches/");
        return Long.parseLong(location.substring("/batches/".length()));
    }

    private int batchCount() {
        return store.search(BatchQuery.ALL, 1000, 0).items().size();
    }

    // ------------------------------------------------------------------------------- Batches screen

    @Test
    void theBatchesScreenListsDraftsFirstWithSourceSummaryAndFilters() throws Exception {
        String job = unique("list/app");
        long done = finishedBatch("<b>nightly</b> " + job, List.of(
                new NewRun(JobName.parse(job), JobKind.FREESTYLE, Map.of(), List.of()),
                new NewRun(JobName.parse(job), JobKind.FREESTYLE, Map.of(), List.of()),
                new NewRun(JobName.parse(job), JobKind.FREESTYLE, Map.of(), List.of())),
                List.of(RunStatus.SUCCESS, RunStatus.FAILURE, RunStatus.SKIPPED));
        long draft = store.insertBatch(new NewBatch("draft " + job, "agent:ci-bot", "tok-x", BatchStatus.DRAFT,
                Instant.now(), null, null, null, null, null, null),
                List.of(new NewRun(JobName.parse(job), JobKind.FREESTYLE, Map.of(), null)));

        String html = page(admin, "/batches");
        assertCspClean(html, "/batches");
        String f = flat(html);
        assertThat(f).contains("href=\"/batches\"").contains("class=\"nav-link active\"");
        assertThat(f.indexOf("href=\"/batches/" + draft + "\"")).as("drafts first").isPositive()
                .isLessThan(f.indexOf("href=\"/batches/" + done + "\""));
        assertThat(f).contains("batch-draft").contains("Agent: ci-bot").contains("1 ✓ · 1 ✗ · 1 skipped");
        // the runs of a draft are stored as PENDING, but nothing was launched: never shown as running
        String draftRow = f.substring(f.indexOf("href=\"/batches/" + draft + "\""));
        draftRow = draftRow.substring(0, draftRow.indexOf("</tr>"));
        assertThat(draftRow).contains("1 not launched").doesNotContain("running").contains(">DRAFT<");
        assertThat(html).doesNotContain("<b>nightly</b>").contains("&lt;b&gt;nightly&lt;/b&gt;");

        String agentOnly = flat(page(admin, "/batches?source=agent&q=" + job));
        assertThat(agentOnly).contains("href=\"/batches/" + draft + "\"").doesNotContain("href=\"/batches/" + done + "\"");
        String byStatus = flat(page(admin, "/batches?status=PARTIAL&q=" + job));
        assertThat(byStatus).contains("href=\"/batches/" + done + "\"").doesNotContain("href=\"/batches/" + draft + "\"");
        assertThat(flat(page(admin, "/batches?q=no-such-batch-anywhere"))).contains("No batches.");
        assertThat(jenkins.requests()).as("the list reads only the store").isEmpty();
    }

    // ------------------------------------------------------------------------------- rerun without changes

    @Test
    void anUnchangedRerunNeedsTheConfirmationAndCreatesANewBatch() throws Exception {
        String job = unique("same/app");
        define(job, true, sJson("BRANCH", "main"));
        long source = finishedBatch(job, List.of(string("BRANCH", "main")), Map.of("BRANCH", "release"),
                RunStatus.FAILURE);
        String batchPage = flat(page(admin, "/batches/" + source));
        assertThat(batchPage).contains("Rerun ▾").contains("Rerun failed").contains("Rerun with changes")
                .contains("scope=run&amp;run=1").contains("id=\"delete-form\"");

        String confirm = flat(page(admin, "/batches/" + source + "/rerun?scope=failed"));
        assertCspClean(confirm, "rerun confirm");
        assertThat(confirm).contains("id=\"rerun-form\"").contains("Nothing changed in Jenkins").contains(job)
                .contains("name=\"rerunRun\" value=\"1\"").doesNotContain("id=\"rerun-running\"");
        assertThat(jenkins.requests("POST")).isEmpty();

        int before = batchCount();
        MvcResult none = mvc.perform(post("/batches/" + source + "/rerun").session(admin).with(csrf())
                .param("scope", "failed")).andReturn();
        assertThat(none.getResponse().getStatus()).isEqualTo(400);
        MvcResult wrong = mvc.perform(post("/batches/" + source + "/rerun").session(admin).with(csrf())
                .param("scope", "failed").param("masterPassword", "not the password")).andReturn();
        assertThat(wrong.getResponse().getStatus()).isEqualTo(403);
        Thread.sleep(200);
        assertThat(jenkins.requests("POST")).isEmpty();
        assertThat(batchCount()).isEqualTo(before);

        long rerun = redirectedBatch(mvc.perform(post("/batches/" + source + "/rerun").session(admin).with(csrf())
                .param("scope", "failed").param("rerunRun", "1").param("masterPassword", PASSWORD)).andReturn());
        assertThat(rerun).isNotEqualTo(source);
        awaitPosts(1);
        assertThat(new String(jenkins.requests("POST").getFirst().body(), StandardCharsets.UTF_8))
                .isEqualTo("BRANCH=release");
        BatchRecord b = store.batch(rerun).orElseThrow();
        assertThat(b.rerunOf()).isEqualTo(source);
        assertThat(b.rerunKind()).isEqualTo(RerunKind.FAILED);
        BatchRecord src = store.batch(source).orElseThrow();
        assertThat(src.finished()).as("the source is never modified").isNotNull();
        assertThat(store.runs(source)).singleElement().extracting(RunRecord::status).isEqualTo(RunStatus.FAILURE);

        JournalRow row = journalRow(rerun, "batch.rerun").orElseThrow();
        assertThat(row.status()).isEqualTo("OK");
        assertThat(journal.details(row.id()).document()).contains("\"sourceBatch\":" + source)
                .contains("\"kind\":\"failed\"").contains("\"changes\":[]");
        assertThat(flat(page(admin, "/batches/" + rerun))).contains("rerun of").contains("href=\"/batches/" + source + "\"");
    }

    /** A running batch with one QUEUED run per job; its queue items are unknown to the fake Jenkins. */
    private long runningBatch(String... jobs) {
        List<NewRun> runs = java.util.Arrays.stream(jobs).map(j -> new NewRun(JobName.parse(j), JobKind.FREESTYLE,
                Map.of("BRANCH", "release"), List.of(string("BRANCH", "main")))).toList();
        long n = store.insertBatch(new NewBatch("running", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING,
                Instant.now(), Instant.now(), null, null, null, null, "password"), runs);
        for (RunRecord r : store.runs(n)) {
            assertThat(store.markSending(n, r.position())).isTrue();
            store.updateRun(r.update().status(RunStatus.QUEUED).queueId(50_000L + n * 10 + r.position()).build());
        }
        return n;
    }

    private void end(long batch, int position, RunStatus status) {
        store.updateRun(store.runs(batch).get(position - 1).update().status(status).finished(Instant.now()).build());
    }

    private void finishIfRunning(long batch) {
        store.runs(batch).stream().filter(r -> !r.status().terminal())
                .forEach(r -> end(batch, r.position(), RunStatus.UNKNOWN));
        store.finishBatch(batch, BatchStatus.PARTIAL, Instant.now());
    }

    @Test
    void aRunningBatchCanBeRerunAndGoesOnUnchanged() throws Exception {
        String job = unique("busy/app");
        define(job, true, sJson("BRANCH", "main"));
        long running = runningBatch(job);
        try {
            assertThat(flat(page(admin, "/batches/" + running))).contains("Rerun ▾").contains("Rerun failed")
                    .contains("scope=run&amp;run=1").contains("Stop batch").doesNotContain("id=\"delete-form\"");
            assertThat(page(admin, "/batches/" + running + "/rerun")).contains("id=\"rerun-form\"")
                    .contains("id=\"rerun-running\"");
            assertThat(page(admin, "/launch?rerun=" + running + "&scope=changes")).contains("id=\"rerun-running\"");

            MvcResult none = mvc.perform(get("/batches/" + running + "/rerun?scope=failed").session(admin)).andReturn();
            assertThat(none.getResponse().getStatus()).isEqualTo(303);
            assertThat(none.getFlashMap().get("warning").toString()).contains("has failed so far");
            MvcResult noPassword = mvc.perform(post("/batches/" + running + "/rerun").session(admin).with(csrf())
                    .param("scope", "all")).andReturn();
            assertThat(noPassword.getResponse().getStatus()).isEqualTo(400);
            Thread.sleep(200);
            assertThat(jenkins.requests("POST")).isEmpty();

            BatchRecord before = store.batch(running).orElseThrow();
            long rerun = redirectedBatch(mvc.perform(post("/batches/" + running + "/rerun").session(admin).with(csrf())
                    .param("scope", "all").param("masterPassword", PASSWORD)).andReturn());
            assertThat(rerun).isNotEqualTo(running);
            awaitPosts(1);
            assertThat(new String(jenkins.requests("POST").getFirst().body(), StandardCharsets.UTF_8))
                    .isEqualTo("BRANCH=release");
            assertThat(store.batch(rerun).orElseThrow().rerunOf()).isEqualTo(running);
            assertThat(store.batch(running)).as("the source is never modified").contains(before);
        } finally {
            finishIfRunning(running);
        }
    }

    @Test
    void aRerunOfFailedRunsLaunchesOnlyTheRunsThatWereShown() throws Exception {
        String first = unique("busy/app");
        String second = unique("busy/app");
        String third = unique("busy/app");
        for (String job : List.of(first, second, third)) {
            define(job, true, sJson("BRANCH", "main"));
        }
        long running = runningBatch(first, second, third);
        try {
            end(running, 1, RunStatus.FAILURE);
            String confirm = flat(page(admin, "/batches/" + running + "/rerun?scope=failed"));
            assertThat(confirm).contains("name=\"rerunRun\" value=\"1\"").contains(first).doesNotContain(second)
                    .doesNotContain(third);

            end(running, 2, RunStatus.FAILURE); // fails after the confirmation was shown
            int before = batchCount();
            for (String[] shown : List.of(new String[]{"1"}, new String[0])) {
                var request = post("/batches/" + running + "/rerun").session(admin).with(csrf())
                        .param("scope", "failed").param("masterPassword", PASSWORD);
                MvcResult stale = mvc.perform(shown.length == 0 ? request : request.param("rerunRun", shown))
                        .andReturn();
                assertThat(stale.getResponse().getStatus()).isEqualTo(303);
                assertThat(stale.getResponse().getRedirectedUrl())
                        .isEqualTo("/batches/" + running + "/rerun?scope=failed");
                assertThat(stale.getFlashMap().get("warning").toString()).contains("Nothing was launched");
            }
            Thread.sleep(200);
            assertThat(jenkins.requests("POST")).isEmpty();
            assertThat(batchCount()).isEqualTo(before);

            long rerun = redirectedBatch(mvc.perform(post("/batches/" + running + "/rerun").session(admin).with(csrf())
                    .param("scope", "failed").param("rerunRun", "1", "2").param("masterPassword", PASSWORD))
                    .andReturn());
            awaitPosts(2);
            assertThat(store.runs(rerun)).extracting(r -> r.job().fullName()).containsExactly(first, second);
        } finally {
            finishIfRunning(running);
        }
    }

    @Test
    void draftBatchesOfferNoRerunAndAreRefused() throws Exception {
        String job = unique("busy/app");
        long draft = store.insertBatch(new NewBatch("d", "agent:ci-bot", "tok-y", BatchStatus.DRAFT, Instant.now(), null,
                null, null, null, null, null), List.of(new NewRun(JobName.parse(job), JobKind.FREESTYLE, Map.of(), null)));
        assertThat(page(admin, "/batches/" + draft)).doesNotContain("Rerun ▾");
        MvcResult d = mvc.perform(get("/launch?rerun=" + draft).session(admin)).andReturn();
        assertThat(d.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(d)).contains("draft");
        assertThat(mvc.perform(get("/launch?rerun=999999").session(admin)).andReturn().getResponse().getStatus())
                .isEqualTo(404);
        Thread.sleep(200);
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    // ------------------------------------------------------------------------------- rerun with changes

    /** One row per kind of change: old definitions, stored values, current Jenkins parameters, caption, CSS class. */
    static Stream<Arguments> driftRows() {
        return Stream.of(
                Arguments.of("added", List.of(string("A", "x")), Map.of("A", "1"),
                        new String[] {sJson("A", "x"), sJson("NEWP", "n")}, "New parameter", "drift-added"),
                Arguments.of("removed", List.of(string("A", "x"), string("OLD", "")), Map.of("A", "1", "OLD", "gone"),
                        new String[] {sJson("A", "x")}, "OLD: Removed in Jenkins (was: gone)", "drift-removed"),
                Arguments.of("default", List.of(string("A", "main")), Map.of("A", "main"),
                        new String[] {sJson("A", "develop")}, "Default is now “develop” (was “main”)", "drift-default"),
                Arguments.of("choicesKept", List.of(choice("T", "dev", "dev", "prod", "old")), Map.of("T", "prod"),
                        new String[] {cJson("T", "dev", "prod", "stage")}, "Choices changed: +stage, −old", "drift-changed"),
                Arguments.of("choicesLost", List.of(choice("T", "dev", "dev", "prod")), Map.of("T", "prod"),
                        new String[] {cJson("T", "dev", "stage")}, "“prod” is no longer a choice — pick a value",
                        "drift-blocking"),
                Arguments.of("typeKept", List.of(string("T", "dev")), Map.of("T", "prod"),
                        new String[] {cJson("T", "dev", "prod")}, "Type changed: string → choice", "drift-changed"),
                Arguments.of("typeReplaced", List.of(string("D", "no")), Map.of("D", "yes"),
                        new String[] {bJson("D", false)},
                        "Type changed: string → boolean, old value “yes” replaced by default", "drift-changed"),
                Arguments.of("unsupported", List.of(string("A", "x")), Map.of("A", "1"),
                        new String[] {sJson("A", "x"), pwJson("SECRET")}, "Can't run: SECRET (password) is not supported",
                        "drift-blocking"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("driftRows")
    void theFormMarksEachChange(String row, List<ParamDefinition> old, Map<String, String> values, String[] now,
                                String caption, String css) throws Exception {
        String job = unique("drift/" + row);
        define(job, true, now);
        long source = finishedBatch(job, old, values, RunStatus.FAILURE);

        MvcResult r = mvc.perform(get("/batches/" + source + "/rerun").param("scope", "all").session(admin)).andReturn();
        assertThat(r.getResponse().getStatus()).as("a changed job goes to the form").isEqualTo(303);
        assertThat(r.getResponse().getRedirectedUrl()).isEqualTo("/launch?rerun=" + source + "&scope=all");
        String html = page(admin, r.getResponse().getRedirectedUrl());
        assertCspClean(html, row);
        String f = flat(html);
        assertThat(f).contains("id=\"drift-summary\"").contains("in Jenkins since batch #" + source)
                .contains(escaped(caption)).contains(css);
        assertThat(f).contains("name=\"rerunOf\" value=\"" + source + "\"").contains("name=\"rerunKind\" value=\"all\"")
                .contains("name=\"rerunRun\" value=\"1\"");
        switch (row) {
            case "default" -> assertThat(f).contains("data-set-value=\"develop\"").contains("Use new default");
            case "choicesLost" -> assertThat(f).contains("— pick a value —");
            case "unsupported" -> assertThat(f).contains("will be skipped");
            case "removed" -> {
                // decision H11: shown struck through with the old value, linked from the summary, and no form control
                assertThat(f).contains("href=\"#removed-1\"")
                        .contains("<del class=\"mono fw-semibold text-break-all\">OLD</del>")
                        .contains("<del class=\"text-break-all pre-wrap\">gone</del>");
                int at = f.indexOf("id=\"removed-1\"");
                assertThat(at).isPositive();
                String block = f.substring(at, f.indexOf("Not sent:", at));
                assertThat(block).doesNotContain("<input").doesNotContain("<select").doesNotContain("<textarea")
                        .doesNotContain("name=");
                assertThat(f).doesNotContain(":OLD\"");
            }
            default -> {
            }
        }
        assertThat(jenkins.requests("POST")).as("showing the form sends nothing").isEmpty();
    }

    @Test
    void missingAndDisabledJobsAreShownAsSkipped() throws Exception {
        String gone = unique("drift/gone");
        String off = unique("drift/off");
        define(off, false, sJson("A", "x"));
        long source = finishedBatch("two", List.of(
                new NewRun(JobName.parse(gone), JobKind.FREESTYLE, Map.of("A", "1"), List.of(string("A", "x"))),
                new NewRun(JobName.parse(off), JobKind.FREESTYLE, Map.of("A", "1"), List.of(string("A", "x")))),
                List.of(RunStatus.FAILURE, RunStatus.FAILURE));
        String f = flat(page(admin, "/launch?rerun=" + source + "&scope=all"));
        assertThat(f).contains("2 changes in Jenkins since batch #" + source).contains("Not found in Jenkins")
                .contains("Disabled in Jenkins");
    }

    @Test
    void aLostChoiceBlocksTheLaunchUntilAValueIsPickedAndTheJournalSaysWhatWasDone() throws Exception {
        String job = unique("drift/pick");
        define(job, true, cJson("T", "dev", "stage"), sJson("NEWP", "n"));
        long source = finishedBatch(job, List.of(choice("T", "dev", "dev", "prod"), string("OLD", "")),
                Map.of("T", "prod", "OLD", "x"), RunStatus.FAILURE);
        String html = page(admin, "/launch?rerun=" + source + "&scope=changes");
        String key = formKey(html);
        String t = "v.j:" + job + ":T";
        String n = "v.j:" + job + ":NEWP";
        MockHttpServletRequestBuilder blank = post("/launch").session(admin).with(csrf()).param("source", "rerun")
                .param("run", job).param("formKey", key).param("rerunOf", Long.toString(source))
                .param("rerunKind", "changes").param("rerunRun", "1").param(t, "").param(n, "n")
                .param("masterPassword", PASSWORD);
        MvcResult refused = mvc.perform(blank).andReturn();
        assertThat(refused.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(refused)).contains("Nothing was launched").contains("id=\"drift-summary\"");
        Thread.sleep(200);
        assertThat(jenkins.requests("POST")).isEmpty();

        // the posted runs must be the source's runs
        MvcResult forged = mvc.perform(post("/launch").session(admin).with(csrf()).param("source", "rerun")
                .param("run", "drift/other").param("formKey", key).param("rerunOf", Long.toString(source))
                .param("rerunKind", "changes").param("rerunRun", "1").param("masterPassword", PASSWORD)).andReturn();
        assertThat(forged.getResponse().getStatus()).isEqualTo(400);
        Thread.sleep(100);
        assertThat(jenkins.requests()).noneMatch(x -> x.path().contains("drift/job/other"));

        long rerun = redirectedBatch(mvc.perform(post("/launch").session(admin).with(csrf()).param("source", "rerun")
                .param("run", job).param("formKey", key).param("rerunOf", Long.toString(source))
                .param("rerunKind", "changes").param("rerunRun", "1").param(t, "stage").param(n, "n")
                .param("v.j:" + job + ":OLD", "forged") // a removed parameter is never sent, even when posted
                .param("masterPassword", PASSWORD)).andReturn());
        awaitPosts(1);
        assertThat(new String(jenkins.requests("POST").getFirst().body(), StandardCharsets.UTF_8))
                .contains("T=stage").contains("NEWP=n").doesNotContain("OLD");
        assertThat(store.batch(rerun).orElseThrow().rerunKind()).isEqualTo(RerunKind.CHANGES);
        String doc = journal.details(journalRow(rerun, "batch.rerun").orElseThrow().id()).document();
        assertThat(doc).contains("\"kind\":\"changes\"")
                .contains("\"parameter\":\"T\",\"change\":\"choicesChangedLost\",\"action\":\"overridden\"")
                .contains("\"parameter\":\"NEWP\",\"change\":\"added\",\"action\":\"defaultUsed\"")
                .contains("\"parameter\":\"OLD\",\"change\":\"removed\",\"action\":\"notSent\"");
        assertThat(journal.search(JournalFilter.all().withBatch(rerun), 50, 0).rows())
                .noneMatch(x -> x.operation().equals("batch.launch"));
    }

    @Test
    void aRerunWithChangesCanRemoveRuns() throws Exception {
        String job = unique("drift/many");
        define(job, true, sJson("A", "x"));
        List<ParamDefinition> defs = List.of(string("A", "x"));
        long source = finishedBatch("three", List.of(
                new NewRun(JobName.parse(job), JobKind.FREESTYLE, Map.of("A", "1"), defs),
                new NewRun(JobName.parse(job), JobKind.FREESTYLE, Map.of("A", "2"), defs),
                new NewRun(JobName.parse(job), JobKind.FREESTYLE, Map.of("A", "3"), defs)),
                List.of(RunStatus.SUCCESS, RunStatus.FAILURE, RunStatus.FAILURE));
        String f = flat(page(admin, "/launch?rerun=" + source + "&scope=changes"));
        assertThat(f).contains("Nothing changed in Jenkins").contains("drop=2").contains("Remove");
        String reduced = page(admin, "/launch?rerun=" + source + "&scope=changes&drop=2");
        assertThat(flat(reduced)).contains("1 run removed").contains("name=\"rerunRun\" value=\"1\"")
                .contains("name=\"rerunRun\" value=\"3\"").doesNotContain("name=\"rerunRun\" value=\"2\"");
        assertThat(flat(reduced)).as("the shared field keeps the other run's value as a per-run value")
                .contains("used by " + job + " ×2").contains("1 custom").contains("name=\"o.2.s:A\"");
        long rerun = redirectedBatch(mvc.perform(post("/launch").session(admin).with(csrf()).param("source", "rerun")
                .param("run", job, job).param("formKey", formKey(reduced)).param("rerunOf", Long.toString(source))
                .param("rerunKind", "changes").param("rerunRun", "1", "3").param("v.s:A", "1")
                .param("o.2.s:A", "3").param("masterPassword", PASSWORD)).andReturn());
        awaitPosts(2);
        assertThat(store.runs(rerun)).hasSize(2);
        assertThat(journal.details(journalRow(rerun, "batch.rerun").orElseThrow().id()).document())
                .contains("\"sourcePosition\":2,\"job\":\"" + job + "\",\"action\":\"runRemoved\"");
        assertThat(store.runs(source)).hasSize(3);
    }

    // ------------------------------------------------------------------------------- delete

    @Test
    void deleteRemovesAFinishedBatchJournalsItAndLeavesJenkinsAlone() throws Exception {
        String job = unique("del/app");
        long done = finishedBatch(job, List.of(), Map.of(), RunStatus.SUCCESS);
        long running = store.insertBatch(new NewBatch("running", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING,
                Instant.now(), Instant.now(), null, null, null, null, "password"),
                List.of(new NewRun(JobName.parse(job), JobKind.FREESTYLE, Map.of(), List.of())));

        MvcResult refused = mvc.perform(post("/batches/" + running + "/delete").session(admin).with(csrf())).andReturn();
        assertThat(refused.getResponse().getStatus()).isEqualTo(303);
        assertThat(refused.getFlashMap().get("warning").toString()).contains("still running");
        assertThat(store.batch(running)).isPresent();

        MvcResult ok = mvc.perform(post("/batches/" + done + "/delete").session(admin).with(csrf())).andReturn();
        assertThat(ok.getResponse().getStatus()).isEqualTo(303);
        assertThat(ok.getResponse().getRedirectedUrl()).isEqualTo("/batches");
        assertThat(store.batch(done)).isEmpty();
        assertThat(mvc.perform(post("/batches/" + done + "/delete").session(admin).with(csrf())).andReturn()
                .getResponse().getStatus()).isEqualTo(404);
        JournalRow row = journalRow(done, "batch.delete").orElseThrow();
        assertThat(row.source()).isEqualTo("ui");
        // the journal keeps the records of the deleted batch, without a link to a page that no longer exists
        String gone = flat(page(admin, "/history?batch=" + done));
        assertThat(gone).contains("#" + done + " (deleted)").doesNotContain("href=\"/batches/" + done + "\"");
        assertThat(journal.search(JournalFilter.all().withBatch(running), 50, 0).rows())
                .noneMatch(x -> x.operation().equals("batch.delete") && x.status().equals("OK"));
        assertThat(jenkins.requests()).as("deleting never contacts Jenkins").isEmpty();
        // without a session the route redirects to unlock
        MvcResult anonymous = mvc.perform(post("/batches/" + running + "/delete").with(csrf())).andReturn();
        assertThat(anonymous.getResponse().getStatus()).isEqualTo(302);
        assertThat(store.batch(running)).isPresent();
    }

    // ------------------------------------------------------------------------------- drafts

    private long draftOf(String job, Map<String, String> values) {
        return store.insertBatch(new NewBatch("agent <i>draft</i>", "agent:ci-bot", "tok-" + SEQ.incrementAndGet(),
                BatchStatus.DRAFT, Instant.now(), null, null, null, null, null, null),
                List.of(new NewRun(JobName.parse(job), JobKind.FREESTYLE, values, null)));
    }

    @Test
    void launchOnceSendsTheStoredValuesWhenTheyFit() throws Exception {
        String job = unique("draft/ok");
        define(job, true, cJson("T", "dev", "prod"), sJson("B", "main"));
        long d = draftOf(job, Map.of("T", "prod"));
        String f = flat(page(admin, "/batches/" + d));
        assertCspClean(f, "draft page");
        assertThat(f).contains("id=\"draft-panel\"").contains("Agent has no trigger right on:").contains(job)
                .contains("Launch once").contains("/agent/access/grant?batch=" + d).doesNotContain("<i>draft</i>");

        MvcResult none = mvc.perform(post("/batches/" + d + "/launch").session(admin).with(csrf())).andReturn();
        assertThat(none.getResponse().getStatus()).isEqualTo(400);
        Thread.sleep(200);
        assertThat(jenkins.requests("POST")).isEmpty();
        assertThat(store.batch(d).orElseThrow().isDraft()).isTrue();

        MvcResult ok = mvc.perform(post("/batches/" + d + "/launch").session(admin).with(csrf())
                .param("masterPassword", PASSWORD)).andReturn();
        assertThat(redirectedBatch(ok)).isEqualTo(d);
        awaitPosts(1);
        assertThat(new String(jenkins.requests("POST").getFirst().body(), StandardCharsets.UTF_8)).contains("T=prod").contains("B=main");
        BatchRecord b = store.batch(d).orElseThrow();
        assertThat(b.isDraft()).isFalse();
        assertThat(b.confirmedBy()).isEqualTo("password");
        assertThat(journal.details(journalRow(d, "batch.launch").orElseThrow().id()).document())
                .contains("\"draft\":true").contains("\"draftSource\":\"agent:ci-bot\"");
    }

    @Test
    void theDraftPanelShowsEveryRunWithTheAgentsValuesBeforeLaunchOnce() throws Exception {
        String job = unique("draft/show");
        String other = unique("draft/other");
        long d = store.insertBatch(new NewBatch("d", "agent:ci-bot", "tok-" + SEQ.incrementAndGet(), BatchStatus.DRAFT,
                        Instant.now(), null, null, null, null, null, null),
                List.of(new NewRun(JobName.parse(job), JobKind.FREESTYLE,
                                Map.of("TARGET", "<script>alert(1)</script>", "BRANCH", "release-7", "HIDDEN",
                                        "main\u202Etxt\u200B"), null),
                        new NewRun(JobName.parse(other), JobKind.FREESTYLE, Map.of(), null)));
        jenkins.clearRequests();
        String html = page(admin, "/batches/" + d);
        assertCspClean(html, "draft page");
        String f = flat(html);
        int values = f.indexOf("id=\"draft-values\"");
        int form = f.indexOf("id=\"draft-form\"");
        assertThat(values).as("values listed").isPositive();
        assertThat(values).as("before the Launch once form").isLessThan(form);
        String panel = f.substring(values, form);
        assertThat(panel).as("expanded, not inside a collapsed block").doesNotContain("<details");
        assertThat(panel).contains("The agent chose these parameter values")
                .contains("id=\"draft-run-1\"").contains(job).contains("TARGET").contains("BRANCH")
                .contains("release-7").contains("&lt;script&gt;alert(1)&lt;/script&gt;")
                .contains("id=\"draft-run-2\"").contains(other).contains("Jenkins uses the job's defaults");
        assertThat(html).doesNotContain("<script>alert(1)</script>");
        assertThat(panel).as("characters that hide or reorder text are written out").contains("main&lt;U+202E&gt;txt&lt;U+200B&gt;");
        assertThat(html).doesNotContain("\u202E").doesNotContain("\u200B");
        assertThat(jenkins.requests()).as("the page reads only the batch store").isEmpty();
    }

    /** A damaged draft offers no launch; the backend refuses one anyway and nothing reaches Jenkins. */
    @Test
    void aDamagedDraftOffersNoLaunchAndALaunchIsRefused() throws Exception {
        String job = unique("draft/damaged");
        define(job, true, cJson("T", "dev", "prod"));
        long d = draftOf(job, Map.of("T", "prod"));
        assertThat(flat(page(admin, "/batches/" + d))).contains("id=\"draft-form\"").contains("Launch once")
                .doesNotContain("id=\"draft-damaged\"");
        BatchDbTamper.exec(store, "UPDATE batch_run SET job = '" + job + "x' WHERE batch = " + d);

        String html = page(admin, "/batches/" + d);
        assertCspClean(html, "damaged draft page");
        String f = flat(html);
        assertThat(f).contains("id=\"draft-damaged\"").contains("id=\"batch-damaged\"")
                .doesNotContain("id=\"draft-form\"").doesNotContain("Launch once")
                .doesNotContain("action=\"/batches/" + d + "/launch\"").contains("id=\"delete-form\"");

        jenkins.clearRequests();
        MvcResult r = mvc.perform(post("/batches/" + d + "/launch").session(admin).with(csrf())
                .param("masterPassword", PASSWORD)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(303);
        assertThat(r.getFlashMap().get("warning").toString()).contains("failed the integrity check");
        Thread.sleep(200);
        assertThat(jenkins.requests()).as("refused before any Jenkins request").isEmpty();
        assertThat(store.batch(d).orElseThrow().isDraft()).isTrue();
    }

    @Test
    void launchOnceNeverSendsValuesThatNoLongerFitAndOpensTheForm() throws Exception {
        String job = unique("draft/bad");
        define(job, true, cJson("T", "dev", "stage"));
        long d = draftOf(job, Map.of("T", "prod", "GONE", "x"));
        setWindow(10);
        MvcResult r = mvc.perform(post("/batches/" + d + "/launch").session(admin).with(csrf())
                .param("masterPassword", PASSWORD)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(303);
        assertThat(r.getResponse().getRedirectedUrl()).isEqualTo("/launch?draft=" + d);
        Thread.sleep(200);
        assertThat(jenkins.requests("POST")).isEmpty();
        assertThat(store.batch(d).orElseThrow().isDraft()).isTrue();

        String html = page(admin, "/launch?draft=" + d);
        String f = flat(html);
        assertThat(f).contains("id=\"draft-problems\"").contains(job + " (run 1)").contains("name=\"draft\" value=\"" + d + "\"")
                .contains("Agent: ci-bot");
        assertThat(f).doesNotContain("value=\"x\"");
        long launched = redirectedBatch(mvc.perform(post("/launch").session(admin).with(csrf()).param("source", "draft")
                .param("run", job).param("formKey", formKey(html)).param("draft", Long.toString(d))
                .param("v.j:" + job + ":T", "stage")).andReturn()); // the launch window confirms it
        assertThat(launched).isEqualTo(d);
        awaitPosts(1);
        assertThat(new String(jenkins.requests("POST").getFirst().body(), StandardCharsets.UTF_8)).isEqualTo("T=stage");
        assertThat(store.batch(d).orElseThrow().confirmedBy()).isEqualTo("window");
        // launching it again is refused: it is no longer a draft
        MvcResult again = mvc.perform(post("/batches/" + d + "/launch").session(admin).with(csrf())
                .param("masterPassword", PASSWORD)).andReturn();
        assertThat(again.getResponse().getStatus()).isEqualTo(303);
        assertThat(again.getFlashMap().get("warning").toString()).contains("not a draft");
        Thread.sleep(200);
        assertThat(jenkins.requests("POST")).hasSize(1);
    }
}
