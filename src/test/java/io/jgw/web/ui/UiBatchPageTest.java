package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.batch.BatchStatus;
import io.jgw.batch.BatchStore;
import io.jgw.batch.BatchTracker;
import io.jgw.batch.NewBatch;
import io.jgw.batch.NewRun;
import io.jgw.batch.RunRecord;
import io.jgw.batch.RunStatus;
import io.jgw.core.AllowRule;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.history.JournalFilter;
import io.jgw.history.JournalQueryService;
import io.jgw.history.JournalRow;
import io.jgw.jenkins.FakeJenkins;
import io.jgw.vault.JenkinsConnectionUpdate;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MvcResult;

/**
 * The batch page (decisions H3, H8, H9): the page and its polled grid read only the batch store, polling stops when
 * the batch is finished, Jenkins text is escaped, links to Jenkins open in a new tab, the agent visibility is shown,
 * a stop needs the master password (or the launch window) and sends each cancel once, the stage log is read only for
 * a node of the run's build, and the poll interval is a session-only setting.
 */
class UiBatchPageTest extends UiTestBase {

    private static final String APP = "track/app";
    private static final String APP_PATH = "/job/track/job/app";
    private static final String HOSTILE_WHY = "Waiting <script>alert(1)</script>";
    private static final String HOSTILE_STAGE = "<img src=x onerror=alert(1)>";

    @Autowired
    BatchStore store;
    @Autowired
    BatchTracker tracker;
    @Autowired
    JournalQueryService journal;

    private FakeJenkins jenkins;
    private MockHttpSession admin;

    @BeforeEach
    void setUp() throws Exception {
        jenkins = FakeJenkins.http().json("/whoAmI/api/json", "{\"name\":\"gateway-test\",\"authenticated\":true}")
                .json("/job/track/api/json", "{\"_class\":\"com.cloudbees.hudson.plugins.folder.Folder\","
                        + "\"fullName\":\"track\",\"name\":\"track\",\"jobs\":[]}")
                .json(APP_PATH + "/api/json", "{\"_class\":\"org.jenkinsci.plugins.workflow.job.WorkflowJob\","
                        + "\"fullName\":\"track/app\",\"name\":\"app\",\"buildable\":true,\"builds\":[]}");
        admin = adminSession();
        connect(jenkins.baseUrl() + "/");
        setWindow(0);
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            ensureUnlocked();
            connect(fakeJenkinsUrl());
            store.setPollInterval(BatchStore.DEFAULT_POLL_INTERVAL_SECONDS);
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

    /** A launched batch with one QUEUED run of {@value #APP} (queue item {@code queueId}). */
    private long queuedBatch(long queueId) {
        long n = store.insertBatch(new NewBatch("nightly <b>bold</b>", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING,
                        Instant.now(), Instant.now(), null, null, null, null, "password"),
                List.of(new NewRun(JobName.parse(APP), JobKind.PIPELINE, Map.of("BRANCH", "<i>main</i>"), List.of())));
        assertThat(store.markSending(n, 1)).isTrue();
        store.updateRun(run(n).update().status(RunStatus.QUEUED).queueId(queueId).queued(Instant.now()).build());
        return n;
    }

    private RunRecord run(long n) {
        return store.runs(n).getFirst();
    }

    private String queueItem(long id, String extra) {
        return "{\"id\":" + id + ",\"task\":{\"url\":\"" + jenkins.baseUrl() + APP_PATH + "/\"}" + extra + "}";
    }

    private static String flat(String html) {
        return html.replaceAll("\\s+", " ");
    }

    private List<JournalRow> journalRows(long batch, String operation, int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        List<JournalRow> rows;
        do {
            rows = journal.search(JournalFilter.all().withBatch(batch), 50, 0).rows().stream()
                    .filter(r -> r.operation().equals(operation)).toList();
            if (rows.size() >= expected) {
                return rows;
            }
            Thread.sleep(25);
        } while (System.currentTimeMillis() < deadline);
        return rows;
    }

    // ------------------------------------------------------------------------------- page and grid

    @Test
    void thePageShowsTheTrackedStateEscapedAndPollsOnlyTheStore() throws Exception {
        long n = queuedBatch(501);
        jenkins.json("/queue/item/501/api/json", queueItem(501, ",\"why\":\"" + HOSTILE_WHY.replace("\"", "\\\"") + "\""));
        assertThat(tracker.pollNow(n)).isTrue();
        assertThat(run(n).queueWhy()).isEqualTo(HOSTILE_WHY);
        assertThat(jenkins.requests("POST")).isEmpty();

        jenkins.clearRequests();
        String html = page(admin, "/batches/" + n);
        assertCspClean(html, "batch page");
        String f = flat(html);
        assertThat(html).doesNotContain(HOSTILE_WHY).contains("Waiting &lt;script&gt;alert(1)&lt;/script&gt;")
                .doesNotContain("<b>bold</b>").doesNotContain("<i>main</i>").contains("&lt;i&gt;main&lt;/i&gt;");
        assertThat(f).contains("hx-get=\"/batches/" + n + "/grid?state=L---\"").contains("hx-trigger=\"every 10s\"")
                .contains("hx-swap=\"outerHTML\"");
        assertThat(f).contains("Hidden from agent:").contains("track/app").contains("(no read)");
        assertThat(f).contains("Stop batch").contains("action=\"/batches/" + n + "/stop\"")
                .contains("name=\"masterPassword\"");
        assertThat(f).contains("Rerun ▾").doesNotContain("Save as template");
        assertThat(f).as("a running batch can be downloaded").contains("id=\"download-link\"");
        assertThat(f).as("the job name is plain text, not a link to the job")
                .doesNotContain("href=\"" + jenkins.baseUrl() + "/job/track/job/app/\"")
                .contains("<span class=\"mono\">track/app</span>");

        String grid = page(admin, "/batches/" + n + "/grid");
        assertCspClean(grid, "grid");
        assertThat(grid).contains("id=\"batch-grid\"").contains("every 10s");
        assertThat(jenkins.requests()).as("page and grid read only the batch store").isEmpty();
    }

    @Test
    void aRunningPipelineShowsStagesBuildLinksAndAStageLogLink() throws Exception {
        long n = queuedBatch(502);
        jenkins.json("/queue/item/502/api/json", queueItem(502, ",\"executable\":{\"number\":5}"));
        long start = System.currentTimeMillis() - 30_000;
        jenkins.json(APP_PATH + "/5/api/json", "{\"number\":5,\"building\":true,\"timestamp\":" + start
                + ",\"duration\":0,\"estimatedDuration\":60000}");
        jenkins.json(APP_PATH + "/5/wfapi/describe", "{\"id\":\"5\",\"status\":\"IN_PROGRESS\",\"stages\":[{\"id\":\"6\","
                + "\"name\":\"" + HOSTILE_STAGE + "\",\"status\":\"SUCCESS\",\"startTimeMillis\":" + start
                + ",\"durationMillis\":1000}]}");
        assertThat(tracker.pollNow(n)).isTrue();
        assertThat(run(n).status()).isEqualTo(RunStatus.RUNNING);
        assertThat(run(n).build()).isEqualTo(5);

        String html = page(admin, "/batches/" + n);
        assertCspClean(html, "batch page");
        String f = flat(html);
        assertThat(html).doesNotContain(HOSTILE_STAGE).contains("&lt;img src=x onerror=alert(1)&gt;");
        assertThat(f).contains("<a href=\"" + jenkins.baseUrl() + "/job/track/job/app/5/\" target=\"_blank\" "
                        + "rel=\"noopener noreferrer\" class=\"fw-semibold\">#5 ↗</a>")
                .contains("<a href=\"" + jenkins.baseUrl() + "/job/track/job/app/5/console\" target=\"_blank\" "
                        + "rel=\"noopener noreferrer\" class=\"text-muted\">Console ↗</a>")
                .contains("href=\"/batches/" + n + "/runs/1/stage-log?stage=6\"");
        assertThat(f).as("the job name is plain text, not a link to the job")
                .doesNotContain("href=\"" + jenkins.baseUrl() + "/job/track/job/app/\"")
                .contains("<span class=\"mono\">track/app</span>");
        assertThat(runRow(f, 1)).as("a run with stages shows no note").doesNotContain("No stages");

        // the stage log: read from Jenkins for a node of this build only, escaped
        jenkins.json(APP_PATH + "/5/execution/node/6/wfapi/describe", "{\"id\":\"6\",\"stageFlowNodes\":[{\"id\":\"7\"}]}");
        jenkins.json(APP_PATH + "/5/execution/node/7/wfapi/log",
                "{\"text\":\"compiling <script>x</script>\\n\",\"hasMore\":false}");
        jenkins.clearRequests();
        String log = page(admin, "/batches/" + n + "/runs/1/stage-log?stage=6");
        assertCspClean(log, "stage log");
        assertThat(log).contains("compiling &lt;script&gt;x&lt;/script&gt;").doesNotContain("<script>x");
        assertThat(jenkins.requests("POST")).isEmpty();

        jenkins.clearRequests();
        for (String bad : List.of("../6", "firstFailed", "6/../x")) {
            MvcResult r = mvc.perform(get("/batches/" + n + "/runs/1/stage-log").param("stage", bad).session(admin))
                    .andReturn();
            assertThat(r.getResponse().getStatus()).as(bad).isEqualTo(404);
            assertCspClean(body(r), bad);
        }
        assertThat(jenkins.requests()).as("refused before any Jenkins request").isEmpty();
        MvcResult other = mvc.perform(get("/batches/" + n + "/runs/9/stage-log").param("stage", "6").session(admin))
                .andReturn();
        assertThat(other.getResponse().getStatus()).isEqualTo(404);
    }

    @Test
    void pollingStopsWhenTheBatchIsFinished() throws Exception {
        long n = queuedBatch(503);
        store.updateRun(run(n).update().status(RunStatus.SUCCESS).finished(Instant.now()).build());
        assertThat(store.finishBatch(n, BatchStatus.SUCCESS, Instant.now())).isTrue();
        String grid = page(admin, "/batches/" + n + "/grid");
        assertThat(grid).doesNotContain("hx-get").doesNotContain("hx-trigger");
        String html = page(admin, "/batches/" + n);
        assertThat(html).doesNotContain("hx-trigger=\"every").doesNotContain("Stop batch");
        assertThat(mvc.perform(get("/batches/999999/grid").session(admin)).andReturn().getResponse().getStatus())
                .isEqualTo(404);
    }

    @Test
    void theHeaderIsReloadedOnceWhenTheBatchStateChanges() throws Exception {
        long n = queuedBatch(506);
        jenkins.clearRequests();
        assertThat(flat(page(admin, "/batches/" + n))).contains("hx-get=\"/batches/" + n + "/grid?state=L---\"");
        MvcResult same = mvc.perform(get("/batches/" + n + "/grid").param("state", "L---").session(admin)).andReturn();
        assertThat(same.getResponse().getHeader("HX-Refresh")).as("unchanged: only the grid is swapped").isNull();

        store.updateRun(run(n).update().status(RunStatus.SUCCESS).finished(Instant.now()).build());
        assertThat(store.finishBatch(n, BatchStatus.SUCCESS, Instant.now())).isTrue();
        MvcResult finished = mvc.perform(get("/batches/" + n + "/grid").param("state", "L---").session(admin))
                .andReturn();
        assertThat(finished.getResponse().getStatus()).isEqualTo(200);
        assertThat(finished.getResponse().getHeader("HX-Refresh")).as("finished: one full reload").isEqualTo("true");
        assertThat(body(finished)).doesNotContain("hx-trigger");
        // the reloaded page shows the buttons of a finished batch
        String page = flat(page(admin, "/batches/" + n));
        assertThat(page).doesNotContain("Stop batch").contains("Rerun").contains("id=\"save-template\"");
        MvcResult current = mvc.perform(get("/batches/" + n + "/grid").param("state", "L--F").session(admin))
                .andReturn();
        assertThat(current.getResponse().getHeader("HX-Refresh")).isNull();
        assertThat(jenkins.requests()).as("polling reads only the batch store").isEmpty();
    }

    /** The run row {@code p} of the grid in flattened html: from its {@code <tr>} up to its detail row. */
    private static String runRow(String flatHtml, int p) {
        int start = flatHtml.indexOf("<tr id=\"run-" + p + "\"");
        assertThat(start).as("row of run " + p).isNotNegative();
        int end = flatHtml.indexOf("<tr id=\"run-detail-" + p + "\"", start);
        assertThat(end).as("detail row of run " + p + " right after its row").isGreaterThan(start);
        assertThat(flatHtml.substring(start, end)).as("nothing but the row of run " + p).containsOnlyOnce("<tr ");
        return flatHtml.substring(start, end);
    }

    /** The detail row of run {@code p} in flattened html: up to the next run row or the end of the grid table. */
    private static String detailRow(String flatHtml, int p) {
        int start = flatHtml.indexOf("<tr id=\"run-detail-" + p + "\"");
        assertThat(start).as("detail row of run " + p).isNotNegative();
        int next = flatHtml.indexOf("<tr id=\"run-" + (p + 1) + "\"", start);
        int end = next >= 0 ? next : flatHtml.indexOf("</table> </div>", start);
        assertThat(end).as("end of the detail row of run " + p).isGreaterThan(start);
        return flatHtml.substring(start, end);
    }

    /** The toggle of the detail row of run {@code p}, as rendered (collapsed; app.js restores the open ones). */
    private static String toggle(int p) {
        return "<button type=\"button\" class=\"btn btn-link btn-sm p-0 align-baseline run-toggle\" id=\"run-toggle-"
                + p + "\" aria-controls=\"run-detail-" + p + "\" aria-expanded=\"false\" aria-label=\"Details of run "
                + p + "\">Details</button>";
    }

    /**
     * The details of each run are a row of the grid right under the run's row, so the poll, which replaces the grid,
     * updates both from the same read with no out-of-band fragments; the detail rows are rendered open (shown without
     * JavaScript, collapsed by app.js), and there is no separate "Runs" section any more.
     */
    @Test
    void aPollUpdatesTheRunDetailsTogetherWithTheGrid() throws Exception {
        long n = queuedBatch(508);
        String page = flat(page(admin, "/batches/" + n));
        assertThat(page).doesNotContain("hx-swap-oob").doesNotContain(">Runs</h2>").doesNotContain("id=\"run-details\"")
                .doesNotContain("id=\"details-1\"").doesNotContain("run-state-").doesNotContain("run-body-");
        assertThat(runRow(page, 1)).contains(toggle(1)).contains("<span class=\"badge text-bg-primary\">QUEUED</span>");
        assertThat(detailRow(page, 1)).startsWith("<tr id=\"run-detail-1\" class=\"run-detail\"> <td colspan=\"4\">")
                .doesNotContain("hidden").doesNotContain("data-open")
                .contains("<td class=\"mono text-break-all\">BRANCH</td>").contains("&lt;i&gt;main&lt;/i&gt;")
                .contains("Queue item 508").contains("scope=run&amp;run=1\">Rerun</a>");

        store.updateRun(run(n).update().status(RunStatus.RUNNING).build(9).started(Instant.now()).build());
        jenkins.clearRequests();
        String poll = page(admin, "/batches/" + n + "/grid?state=L---");
        assertCspClean(poll, "poll");
        String f = flat(poll).strip();
        assertThat(f).as("the answer is the grid alone").startsWith("<div id=\"batch-grid\"").endsWith("</div>")
                .containsOnlyOnce("id=\"batch-grid\"").doesNotContain("hx-swap-oob")
                .doesNotContain("run-state-").doesNotContain("run-body-");
        assertThat(runRow(f, 1)).contains(toggle(1)).contains("<span class=\"badge text-bg-primary\">RUNNING</span>")
                .doesNotContain("QUEUED");
        assertThat(detailRow(f, 1)).startsWith("<tr id=\"run-detail-1\" class=\"run-detail\"> <td colspan=\"4\">")
                .contains("&lt;i&gt;main&lt;/i&gt;").contains("Queue item 508")
                .contains("scope=run&amp;run=1\">Rerun</a>");
        assertThat(jenkins.requests()).as("polling reads only the batch store").isEmpty();
    }

    /**
     * Each run state in its row and its detail row: queued, running, finished (pipeline, freestyle, unknown kind),
     * skipped and error. A finished run with a build but no stages and no reason gets a note instead of an empty stage
     * cell; job names are never links, while build and console links are.
     */
    @Test
    void everyRunStateShowsItsDetailRowUnderItsRow() throws Exception {
        String base = jenkins.baseUrl();
        long n = store.insertBatch(new NewBatch("states", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING,
                        Instant.now(), Instant.now(), null, null, null, null, "password"),
                List.of(new NewRun(JobName.parse(APP), JobKind.PIPELINE, Map.of("BRANCH", "<i>main</i>"), List.of()),
                        new NewRun(JobName.parse(APP), JobKind.PIPELINE, Map.of("N", "v2"), List.of()),
                        new NewRun(JobName.parse(APP), JobKind.PIPELINE, Map.of("N", "v3"), List.of()),
                        new NewRun(JobName.parse(APP), JobKind.FREESTYLE, Map.of(), List.of()),
                        new NewRun(JobName.parse(APP), null, Map.of("N", "v5"), List.of()),
                        new NewRun(JobName.parse(APP), JobKind.FREESTYLE, Map.of("N", "v6"), List.of()),
                        new NewRun(JobName.parse(APP), JobKind.FREESTYLE, Map.of("N", "v7"), List.of())));
        Instant now = Instant.now();
        for (int p = 1; p <= 5; p++) {
            assertThat(store.markSending(n, p)).isTrue();
            RunRecord r = store.runs(n).get(p - 1);
            store.updateRun(r.update().status(RunStatus.QUEUED).queueId(700L + p).queued(now).build());
        }
        store.updateRun(store.runs(n).get(0).update().queueWhy("Waiting for <b>executor</b>").build());
        store.updateRun(store.runs(n).get(1).update().status(RunStatus.RUNNING).build(7).started(now).build());
        store.updateRun(store.runs(n).get(2).update().status(RunStatus.SUCCESS).build(8).started(now).finished(now)
                .tests(new io.jgw.core.TestSummary(10, 1, 2)).build());
        store.updateRun(store.runs(n).get(3).update().status(RunStatus.FAILURE).build(9).started(now).finished(now)
                .build());
        store.updateRun(store.runs(n).get(4).update().status(RunStatus.SUCCESS).build(10).started(now).finished(now)
                .build());
        store.updateRun(store.runs(n).get(5).update().status(RunStatus.SKIPPED).reason("Disabled in Jenkins")
                .finished(now).build());
        store.updateRun(store.runs(n).get(6).update().status(RunStatus.ERROR).reason("Jenkins answered 500")
                .finished(now).build());
        jenkins.clearRequests();

        String html = page(admin, "/batches/" + n);
        assertCspClean(html, "batch page with every run state");
        String poll = page(admin, "/batches/" + n + "/grid?state=L---");
        assertCspClean(poll, "poll with every run state");
        for (String f : List.of(flat(html), flat(poll))) {
            assertThat(f).doesNotContain("hx-swap-oob").doesNotContain(">Runs</h2>")
                    .doesNotContain("href=\"" + base + "/job/track/job/app/\"");
            for (int p = 1; p <= 7; p++) {
                assertThat(runRow(f, p)).as("run " + p).contains(toggle(p))
                        .contains("<span class=\"mono\">track/app</span>");
                assertThat(detailRow(f, p)).as("run " + p)
                        .startsWith("<tr id=\"run-detail-" + p + "\" class=\"run-detail\"> <td colspan=\"4\">")
                        .doesNotContain("hidden").contains("scope=run&amp;run=" + p + "\">Rerun</a>");
            }
            // queued: the queue reason in the row, values and queue item in the details
            assertThat(runRow(f, 1)).contains(">QUEUED</span>").contains("Waiting for &lt;b&gt;executor&lt;/b&gt;")
                    .doesNotContain("No stages").doesNotContain("href=");
            assertThat(detailRow(f, 1)).contains("&lt;i&gt;main&lt;/i&gt;").contains("Queue item 701")
                    .doesNotContain("Tests:");
            // running: build and console links, no note while it runs
            assertThat(runRow(f, 2)).contains(">RUNNING</span>")
                    .contains("<a href=\"" + base + "/job/track/job/app/7/\" target=\"_blank\" "
                            + "rel=\"noopener noreferrer\" class=\"fw-semibold\">#7 ↗</a>")
                    .contains("<a href=\"" + base + "/job/track/job/app/7/console\" target=\"_blank\" "
                            + "rel=\"noopener noreferrer\" class=\"text-muted\">Console ↗</a>")
                    .doesNotContain("No stages");
            assertThat(detailRow(f, 2)).contains(">v2</td>").contains("Queue item 702");
            // finished pipeline without stages; freestyle; unknown kind
            assertThat(runRow(f, 3)).contains(">SUCCESS</span>").contains("#8 ↗")
                    .contains("<span class=\"text-muted fst-italic\" id=\"run-no-stages-3\">No stages reported by "
                            + "Jenkins</span>");
            assertThat(detailRow(f, 3)).contains(">v3</td>").contains("Tests: 10 total, 1 failed, 2 skipped")
                    .contains("Queue item 703");
            assertThat(runRow(f, 4)).contains(">FAILURE</span>")
                    .contains("<span class=\"text-muted fst-italic\" id=\"run-no-stages-4\">No stages (freestyle job)"
                            + "</span>");
            assertThat(detailRow(f, 4)).contains("No parameters.").contains("Queue item 704");
            assertThat(runRow(f, 5)).contains("id=\"run-no-stages-5\">No stages reported by Jenkins</span>");
            assertThat(detailRow(f, 5)).contains(">v5</td>");
            // skipped and error: the reason in the row and the details, no build, no note, no link to Jenkins
            assertThat(runRow(f, 6)).contains(">SKIPPED</span>").contains("Disabled in Jenkins")
                    .doesNotContain("No stages").doesNotContain("href=");
            assertThat(detailRow(f, 6)).contains(">v6</td>").contains("Skipped: Disabled in Jenkins")
                    .doesNotContain("Queue item");
            assertThat(runRow(f, 7)).contains(">ERROR</span>").contains("Jenkins answered 500")
                    .doesNotContain("No stages").doesNotContain("href=");
            assertThat(detailRow(f, 7)).contains(">v7</td>").contains("Error: Jenkins answered 500");
        }
        assertThat(jenkins.requests()).as("page and poll read only the batch store").isEmpty();
    }

    /** A damaged run gets one neutral reason: the damaged data cannot tell whether Jenkins has a build of it. */
    @Test
    void aDamagedRunShowsTheNeutralReasonOnThePageAndInThePoll() throws Exception {
        long n = store.insertBatch(new NewBatch("never sent", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING,
                        Instant.now(), Instant.now(), null, null, null, null, "password"),
                List.of(new NewRun(JobName.parse(APP), JobKind.PIPELINE, Map.of("SECRET_NAME", "stored-value"),
                        List.of())));
        BatchDbTamper.exec(store, "UPDATE batch_run SET job = 'track/other' WHERE batch = " + n);
        String text = io.jgw.batch.DamagedRunException.DAMAGED_REASON;
        assertThat(text).contains("cannot tell whether Jenkins has a build").doesNotContain("no longer follows");
        String rawPage = page(admin, "/batches/" + n);
        String rawPoll = page(admin, "/batches/" + n + "/grid");
        assertCspClean(rawPage, "damaged run page");
        assertCspClean(rawPoll, "damaged run poll");
        for (String html : List.of(flat(rawPage), flat(rawPoll))) {
            assertThat(runRow(html, 1)).contains(toggle(1)).contains("id=\"run-damaged-1\"")
                    .contains("<span class=\"mono\">track/other</span>").contains(text)
                    .doesNotContain("href=").doesNotContain("No stages");
            assertThat(detailRow(html, 1)).contains("Note: " + text)
                    .contains("The stored data of this run failed the integrity check; its values are not shown.")
                    .doesNotContain("SECRET_NAME").doesNotContain("stored-value").doesNotContain("No parameters.")
                    .doesNotContain("Rerun</a>");
            assertThat(html).doesNotContain("stored-value");
        }
        assertThat(jenkins.requests()).isEmpty();
    }

    @Test
    void batchPagesNeedASession() throws Exception {
        long n = queuedBatch(504);
        for (String path : List.of("/batches/" + n, "/batches/" + n + "/grid",
                "/batches/" + n + "/runs/1/stage-log?stage=6")) {
            MvcResult r = mvc.perform(get(path)).andReturn();
            assertThat(r.getResponse().getStatus()).as(path).isEqualTo(302);
            assertThat(r.getResponse().getRedirectedUrl()).as(path).contains("/unlock");
        }
        assertThat(jenkins.requests()).isEmpty();
    }

    // ------------------------------------------------------------------------------- stop

    @Test
    void aStopNeedsTheMasterPasswordAndCancelsTheQueueItemOnce() throws Exception {
        long n = queuedBatch(505);
        AtomicBoolean cancelled = new AtomicBoolean();
        jenkins.on("GET", "/queue/item/505/api/json", ex -> FakeJenkins.respond(ex, 200, "application/json",
                queueItem(505, cancelled.get() ? ",\"cancelled\":true" : ",\"why\":\"w\"")));
        jenkins.on("POST", "/queue/cancelItem", ex -> {
            cancelled.set(true);
            FakeJenkins.respond(ex, 204, null, "");
        });

        MvcResult missing = mvc.perform(post("/batches/" + n + "/stop").session(admin).with(csrf())).andReturn();
        assertThat(missing.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(missing)).contains(BatchesController.STOP_PASSWORD_REQUIRED);
        assertCspClean(body(missing), "stop refused");
        MvcResult wrong = mvc.perform(post("/batches/" + n + "/stop").session(admin).with(csrf())
                .param("masterPassword", "not the password")).andReturn();
        assertThat(wrong.getResponse().getStatus()).isEqualTo(403);
        MvcResult noCsrf = mvc.perform(post("/batches/" + n + "/stop").session(admin)
                .param("masterPassword", PASSWORD)).andReturn();
        assertThat(noCsrf.getResponse().getStatus()).isEqualTo(403);
        assertThat(jenkins.requests()).as("a refused stop never reaches Jenkins").isEmpty();
        assertThat(store.batch(n).orElseThrow().stopRequested()).isNull();
        assertThat(store.batch(n).orElseThrow().status()).isEqualTo(BatchStatus.RUNNING);

        resetAttemptLimiter();
        MvcResult ok = mvc.perform(post("/batches/" + n + "/stop").session(admin).with(csrf())
                .param("masterPassword", PASSWORD)).andReturn();
        assertThat(ok.getResponse().getStatus()).isEqualTo(303);
        assertThat(ok.getResponse().getRedirectedUrl()).isEqualTo("/batches/" + n);
        assertThat(ok.getFlashMap().get("notice")).isEqualTo("Batch #" + n + " stopped: 1 run cancelled.");
        List<FakeJenkins.Recorded> posts = jenkins.requests("POST");
        assertThat(posts).hasSize(1);
        assertThat(posts.getFirst().path()).isEqualTo("/queue/cancelItem");
        assertThat(posts.getFirst().query()).isEqualTo("id=505");
        assertThat(run(n).status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(store.batch(n).orElseThrow().status()).isEqualTo(BatchStatus.ABORTED);

        // again: nothing is sent twice
        MvcResult again = mvc.perform(post("/batches/" + n + "/stop").session(admin).with(csrf())
                .param("masterPassword", PASSWORD)).andReturn();
        assertThat(again.getResponse().getStatus()).isEqualTo(303);
        tracker.pollNow(n);
        assertThat(jenkins.requests("POST")).hasSize(1);
        List<JournalRow> rows = journalRows(n, "batch.stop", 2);
        assertThat(rows).hasSize(2).allMatch(r -> r.source().equals("ui"));
    }

    /**
     * Decision H10: the job column is plain text and authenticated only with the encrypted run data. An edited job name
     * must not make the page claim that the agent sees the batch, nor offer rights on the edited name.
     */
    @Test
    void aBatchWhoseStoredJobWasEditedIsShownDamagedAndNeverAsVisibleToTheAgent() throws Exception {
        String forged = "track/visible";
        vault.addRule(PASSWORD.toCharArray(), revision(), AllowRule.of(forged, true, false, false));
        try {
            long n = queuedBatch(507);
            String intact = flat(page(admin, "/batches/" + n));
            assertThat(intact).contains("Hidden from agent:").contains("id=\"grant-hidden\"")
                    .doesNotContain("id=\"batch-damaged\"").doesNotContain("run-damaged-");

            Path db = (Path) ReflectionTestUtils.invokeMethod(ReflectionTestUtils.getField(store, "db"), "file");
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
                 Statement st = c.createStatement()) {
                st.execute("PRAGMA busy_timeout = 5000");
                assertThat(st.executeUpdate("UPDATE batch_run SET job = '" + forged + "' WHERE batch = " + n
                        + " AND position = 1")).isEqualTo(1);
            }
            assertThat(run(n).job().fullName()).isEqualTo(forged);

            String html = page(admin, "/batches/" + n);
            assertCspClean(html, "damaged batch page");
            String f = flat(html);
            assertThat(f).contains("id=\"batch-damaged\"").contains("failed the integrity check")
                    .contains("Stored data damaged: hidden from agent").contains("id=\"run-damaged-1\"")
                    .doesNotContain("Visible to agent").doesNotContain("id=\"grant-hidden\"");
            assertThat(page(admin, "/batches/" + n + "/grid")).contains("id=\"run-damaged-1\"");
            // a damaged batch offers no button that the server can only refuse; its only active run is damaged, so
            // there is nothing a stop could act on either
            assertThat(f).doesNotContain("id=\"rerun-actions\"").doesNotContain("Rerun ▾")
                    .doesNotContain("id=\"download-link\"").doesNotContain("id=\"save-template\"")
                    .doesNotContain("id=\"stop-form\"").doesNotContain("Stop batch");

            // no rights are offered on the edited job name, also not with the master password
            MvcResult grantPage = mvc.perform(get("/agent/access/grant").param("batch", Long.toString(n)).session(admin))
                    .andReturn();
            assertThat(grantPage.getResponse().getStatus()).isEqualTo(400);
            assertThat(grantPage.getResponse().getContentAsString()).contains("failed the integrity check")
                    .doesNotContain("name=\"masterPassword\"");
            long revision = revision();
            MvcResult grant = mvc.perform(post("/agent/access/grant").session(admin).with(csrf())
                    .param("batch", Long.toString(n)).param("need", "read").param("option", "exact")
                    .param("key", "x").param("revision", Long.toString(revision)).param("masterPassword", PASSWORD))
                    .andReturn();
            assertThat(grant.getResponse().getStatus()).isEqualTo(400);
            assertThat(grant.getResponse().getContentAsString()).contains("failed the integrity check");
            assertThat(revision()).as("no rule was added").isEqualTo(revision);
            assertThat(jenkins.requests()).isEmpty();
        } finally {
            vault.deleteRule(PASSWORD.toCharArray(), revision(), forged);
        }
    }

    /**
     * The buttons are hidden on a damaged batch, but the server still refuses every such request on its
     * own; a stop is still offered (and works) while a run that passes the check can be stopped; the stage log of a
     * damaged run is never read from Jenkins.
     */
    @Test
    void aDamagedBatchRefusesItsActionsOnTheServerAndStillStopsItsGenuineRuns() throws Exception {
        long n = store.insertBatch(new NewBatch("mixed", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING,
                        Instant.now(), Instant.now(), null, null, null, null, "password"),
                List.of(new NewRun(JobName.parse(APP), JobKind.PIPELINE, Map.of(), List.of()),
                        new NewRun(JobName.parse(APP), JobKind.PIPELINE, Map.of(), List.of())));
        for (int p = 1; p <= 2; p++) {
            assertThat(store.markSending(n, p)).isTrue();
            RunRecord r = store.runs(n).get(p - 1);
            store.updateRun(r.update().status(RunStatus.QUEUED).queueId(600L + p).queued(Instant.now()).build());
        }
        RunRecord first = store.runs(n).getFirst();
        store.updateRun(first.update().status(RunStatus.RUNNING).build(5).started(Instant.now()).build());
        BatchDbTamper.exec(store, "UPDATE batch_run SET job = 'track/forged' WHERE batch = " + n + " AND position = 1");
        jenkins.clearRequests();

        String f = flat(page(admin, "/batches/" + n));
        assertThat(f).contains("id=\"batch-damaged\"").contains("id=\"stop-form\"")
                .doesNotContain("id=\"rerun-actions\"").doesNotContain("id=\"download-link\"")
                .doesNotContain("id=\"save-template\"");

        // the server refuses what the page no longer offers
        MvcResult rerun = mvc.perform(post("/batches/" + n + "/rerun").session(admin).with(csrf())
                .param("scope", "all").param("masterPassword", PASSWORD)).andReturn();
        assertThat(rerun.getResponse().getStatus()).isEqualTo(303);
        assertThat((String) rerun.getFlashMap().get("warning")).contains("failed the integrity check");
        MvcResult download = mvc.perform(get("/batches/" + n + "/download").session(admin)).andReturn();
        assertThat((String) download.getFlashMap().get("warning")).contains("failed the integrity check");
        MvcResult archive = mvc.perform(post("/batches/" + n + "/archive").session(admin).with(csrf())
                .param("c", "2.log")).andReturn();
        assertThat(archive.getResponse().getStatus()).isEqualTo(303);
        assertThat((String) archive.getFlashMap().get("warning")).contains("failed the integrity check");
        MvcResult asTemplate = mvc.perform(get("/templates/new").param("batch", Long.toString(n)).session(admin))
                .andReturn();
        assertThat(asTemplate.getResponse().getStatus()).isEqualTo(400);
        assertThat(asTemplate.getResponse().getContentAsString()).contains("failed the integrity check");
        MvcResult log = mvc.perform(get("/batches/" + n + "/runs/1/stage-log").param("stage", "6").session(admin))
                .andReturn();
        assertThat(log.getResponse().getStatus()).isEqualTo(404);
        assertThat(log.getResponse().getContentAsString()).contains("failed the integrity check")
                .doesNotContain("track/forged");
        assertThat(jenkins.requests()).as("nothing reached Jenkins").isEmpty();

        // the stop acts on the genuine queued run only
        jenkins.json("/queue/item/602/api/json", queueItem(602, ",\"why\":\"w\""));
        jenkins.on("POST", "/queue/cancelItem", ex -> FakeJenkins.respond(ex, 204, null, ""));
        resetAttemptLimiter();
        MvcResult stop = mvc.perform(post("/batches/" + n + "/stop").session(admin).with(csrf())
                .param("masterPassword", PASSWORD)).andReturn();
        assertThat(stop.getResponse().getStatus()).isEqualTo(303);
        List<FakeJenkins.Recorded> posts = jenkins.requests("POST");
        assertThat(posts).hasSize(1);
        assertThat(posts.getFirst().query()).isEqualTo("id=602");
        assertThat(jenkins.requests()).noneMatch(r -> r.path().contains("forged") || r.path().contains("/5/")
                || r.path().contains("601"));
        assertThat((String) stop.getFlashMap().get("warning")).isNotNull();
    }

    /**
     * Decision H10: the search of the Batches list matches the plain-text job column, so a batch found through an
     * edited job name is marked damaged in the list (the same check as its page), never shown as a genuine match.
     */
    @Test
    void theBatchesListShowsTheCreationTimeAsItsSecondColumn() throws Exception {
        String job = "created/app" + System.nanoTime();
        Instant old = Instant.parse("2020-03-04T05:06:07.890Z");
        long past = store.insertBatch(new NewBatch("old one", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING,
                old, old, null, null, null, null, "password"),
                List.of(new NewRun(JobName.parse(job), JobKind.PIPELINE, Map.of(), List.of())));
        Instant now = Instant.now();
        long recent = store.insertBatch(new NewBatch("new one", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING,
                now, now, null, null, null, null, "password"),
                List.of(new NewRun(JobName.parse(job), JobKind.PIPELINE, Map.of(), List.of())));

        String html = page(admin, "/batches?q=" + job);
        assertCspClean(html, "batches list");
        String f = flat(html);
        assertThat(f).contains("<thead><tr><th>#</th><th>Created (UTC)</th><th>Name</th><th>Status</th><th>Source</th>"
                + "<th>Duration</th> <th>Runs</th></tr></thead>");
        assertThat(f).as("another year: the year is shown, seconds only in the title")
                .contains("<a href=\"/batches/" + past + "\">#" + past + "</a></td> <td class=\"text-nowrap\">"
                        + "<time datetime=\"2020-03-04T05:06:07Z\" title=\"2020-03-04 05:06:07 UTC\">4 Mar 2020 05:06</time>"
                        + "</td> <td class=\"text-break-all\"><a href=\"/batches/" + past + "\">old one</a>");
        UiFormat fmt = UiFormat.INSTANCE;
        assertThat(f).as("this year: no year")
                .contains("<time datetime=\"" + fmt.isoTime(now) + "\" title=\"" + fmt.time(now) + "\">"
                        + fmt.shortTime(now) + "</time>")
                .contains("<a href=\"/batches/" + recent + "\">new one</a>");
        assertThat(fmt.shortTime(now)).doesNotContain(Integer.toString(now.atZone(java.time.ZoneOffset.UTC).getYear()));
        assertThat(jenkins.requests()).isEmpty();
    }

    @Test
    void theBatchesListMarksABatchFoundThroughAnEditedJobNameAsDamaged() throws Exception {
        String forged = "search/forged" + System.nanoTime();
        long intact = store.insertBatch(new NewBatch("intact", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING,
                Instant.now(), Instant.now(), null, null, null, null, "password"),
                List.of(new NewRun(JobName.parse(forged), JobKind.PIPELINE, Map.of(), List.of())));
        long n = store.insertBatch(new NewBatch("edited", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING,
                Instant.now(), Instant.now(), null, null, null, null, "password"),
                List.of(new NewRun(JobName.parse(APP), JobKind.PIPELINE, Map.of(), List.of())));
        String before = flat(page(admin, "/batches?q=" + forged));
        assertThat(before).contains("href=\"/batches/" + intact + "\"").doesNotContain("href=\"/batches/" + n + "\"")
                .doesNotContain("batch-damaged-");

        BatchDbTamper.exec(store, "UPDATE batch_run SET job = '" + forged + "' WHERE batch = " + n);
        String html = page(admin, "/batches?q=" + forged);
        assertCspClean(html, "batches list with a damaged batch");
        String f = flat(html);
        assertThat(f).contains("href=\"/batches/" + n + "\"").contains("id=\"batch-damaged-" + n + "\"")
                .doesNotContain("id=\"batch-damaged-" + intact + "\"");
        assertThat(flat(page(admin, "/batches"))).contains("id=\"batch-damaged-" + n + "\"");
        assertThat(jenkins.requests()).isEmpty();
    }

    /**
     * Decision H15: an edited batch row (here the queue id of a run and the batch's own status) is shown as damaged,
     * offers no action that reaches Jenkins, and can still be deleted from the history, even while it looks running.
     */
    @Test
    void aBatchWithAnEditedBatchRowIsShownDamagedAndCanBeDeleted() throws Exception {
        long n = store.insertBatch(new NewBatch("sealed", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING,
                Instant.now(), Instant.now(), null, null, null, null, "password"),
                List.of(new NewRun(JobName.parse(APP), JobKind.PIPELINE, Map.of(), List.of())));
        assertThat(store.markSending(n, 1)).isTrue();
        store.updateRun(store.runs(n).getFirst().update().status(RunStatus.QUEUED).queueId(611L)
                .queued(Instant.now()).build());
        BatchDbTamper.exec(store, "UPDATE batch_run SET queue_id = 612 WHERE batch = " + n,
                "UPDATE batch SET status = 'SUCCESS', finished_ms = 1 WHERE number = " + n);
        jenkins.clearRequests();

        String html = page(admin, "/batches/" + n);
        assertCspClean(html, "batch with an edited batch row");
        String f = flat(html);
        assertThat(f).contains("id=\"batch-damaged\"").contains("failed the integrity check")
                .doesNotContain("id=\"rerun-actions\"").doesNotContain("id=\"download-link\"")
                .doesNotContain("612").doesNotContain("611");
        assertThat(flat(page(admin, "/batches"))).contains("id=\"batch-damaged-" + n + "\"");

        MvcResult delete = mvc.perform(post("/batches/" + n + "/delete").session(admin).with(csrf())).andReturn();
        assertThat(delete.getResponse().getStatus()).isEqualTo(303);
        assertThat(delete.getResponse().getRedirectedUrl()).isEqualTo("/batches");
        assertThat(store.authenticatedBatch(n)).as("deleted").isEmpty();
        assertThat(jenkins.requests()).as("nothing reached Jenkins").isEmpty();
    }

    @Test
    void aStopOfAnUnknownBatchSendsNothing() throws Exception {
        MvcResult r = mvc.perform(post("/batches/999999/stop").session(admin).with(csrf())
                .param("masterPassword", PASSWORD)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(404);
        assertThat(jenkins.requests()).isEmpty();
    }

    // ------------------------------------------------------------------------------- settings

    @Test
    void thePollIntervalIsASessionSettingWithinBounds() throws Exception {
        String html = page(admin, "/settings/batches");
        assertCspClean(html, "settings batches");
        assertThat(html).contains("Poll interval").contains("href=\"/settings/batches\"");
        MvcResult saved = mvc.perform(post("/settings/batches").session(admin).with(csrf())
                .param("pollIntervalSeconds", "5")).andReturn();
        assertThat(saved.getResponse().getStatus()).isEqualTo(302);
        assertThat(store.pollIntervalSeconds()).isEqualTo(5);
        long n = queuedBatch(506);
        assertThat(page(admin, "/batches/" + n + "/grid")).contains("every 5s");
        for (String bad : List.of("2", "31", "abc", "", "-1")) {
            MvcResult r = mvc.perform(post("/settings/batches").session(admin).with(csrf())
                    .param("pollIntervalSeconds", bad)).andReturn();
            assertThat(r.getFlashMap().get("warning")).as(bad).isNotNull();
            assertThat(store.pollIntervalSeconds()).as(bad).isEqualTo(5);
        }
        for (String poll : List.of("2", "31", "abc", "")) {
            MvcResult r = mvc.perform(post("/settings/batches").session(admin).with(csrf())
                    .param("pollIntervalSeconds", poll).param("delayThresholdRuns", "10")
                    .param("defaultDelaySeconds", "60")).andReturn();
            assertThat(String.valueOf(r.getFlashMap().get("warning"))).as("the message names the setting: " + poll)
                    .contains("\"Poll interval\"").doesNotContain("The poll interval");
            assertThat(store.pollIntervalSeconds()).as("nothing is saved: " + poll).isEqualTo(5);
        }
        MvcResult noCsrf = mvc.perform(post("/settings/batches").session(admin).param("pollIntervalSeconds", "7"))
                .andReturn();
        assertThat(noCsrf.getResponse().getStatus()).isEqualTo(403);
        assertThat(store.pollIntervalSeconds()).isEqualTo(5);
        long deadline = System.currentTimeMillis() + 10_000;
        while (journal.search(JournalFilter.all().withOperation("admin.settings.batches"), 50, 0).rows().isEmpty()
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
        assertThat(journal.search(JournalFilter.all().withOperation("admin.settings.batches"), 50, 0).rows())
                .isNotEmpty();
    }

    /** The delay defaults of the launch form: link targets, bounds, all-or-nothing saving, CSRF. */
    @Test
    void theDelayDefaultsAreSavedWithTheFormWithinBounds() throws Exception {
        String html = page(admin, "/settings/batches");
        assertCspClean(html, "settings batches");
        assertThat(html).contains("id=\"delay-threshold\"").contains("id=\"default-delay\"")
                .contains("name=\"delayThresholdRuns\"").contains("name=\"defaultDelaySeconds\"")
                .contains("value=\"10\"").contains("value=\"60\"");
        assertThat(html.replaceAll("\\s+", " ")).contains("opens with \"Delay between runs\" ticked")
                .contains("These are suggestions, not limits.");
        MvcResult saved = mvc.perform(post("/settings/batches").session(admin).with(csrf())
                .param("pollIntervalSeconds", "6").param("delayThresholdRuns", "2")
                .param("defaultDelaySeconds", "3600")).andReturn();
        assertThat(saved.getResponse().getStatus()).isEqualTo(302);
        assertThat(saved.getFlashMap().get("warning")).isNull();
        assertThat(saved.getFlashMap().get("notice")).isEqualTo("Batches are now checked every 6 seconds. A delay of "
                + "3600 seconds between runs is suggested for batches with at least 2 runs.");
        assertThat(store.pollIntervalSeconds()).isEqualTo(6);
        assertThat(store.delayDefaults()).isEqualTo(new io.jgw.batch.DelayDefaults(2, 3600));
        assertThat(page(admin, "/settings/batches")).contains("value=\"2\"").contains("value=\"3600\"");
        String[][] bad = {{"1", "60"}, {"1001", "60"}, {"abc", "60"}, {"", "60"}, {"10", "0"}, {"10", "3601"},
                {"10", "1.5"}, {"10", ""}};
        for (String[] b : bad) {
            MvcResult r = mvc.perform(post("/settings/batches").session(admin).with(csrf())
                    .param("pollIntervalSeconds", "9").param("delayThresholdRuns", b[0])
                    .param("defaultDelaySeconds", b[1])).andReturn();
            String what = b[0] + "/" + b[1];
            assertThat(r.getFlashMap().get("warning")).as(what).isNotNull();
            assertThat(String.valueOf(r.getFlashMap().get("warning"))).as("the message names the setting: " + what)
                    .contains(b[0].equals("10") ? "\"Suggested delay\"" : "\"Suggest a delay for batches with at least\"");
            assertThat(store.pollIntervalSeconds()).as("nothing is saved: " + what).isEqualTo(6);
            assertThat(store.delayDefaults()).as(what).isEqualTo(new io.jgw.batch.DelayDefaults(2, 3600));
        }
        for (String poll : List.of("2", "31", "abc", "")) {
            MvcResult r = mvc.perform(post("/settings/batches").session(admin).with(csrf())
                    .param("pollIntervalSeconds", poll).param("delayThresholdRuns", "10")
                    .param("defaultDelaySeconds", "60")).andReturn();
            assertThat(String.valueOf(r.getFlashMap().get("warning"))).as("the message names the setting: " + poll)
                    .contains("\"Poll interval\"").doesNotContain("The poll interval");
            assertThat(store.pollIntervalSeconds()).as("nothing is saved: " + poll).isEqualTo(6);
        }
        MvcResult noCsrf = mvc.perform(post("/settings/batches").session(admin).param("pollIntervalSeconds", "7")
                .param("delayThresholdRuns", "20").param("defaultDelaySeconds", "30")).andReturn();
        assertThat(noCsrf.getResponse().getStatus()).isEqualTo(403);
        assertThat(store.delayDefaults()).isEqualTo(new io.jgw.batch.DelayDefaults(2, 3600));
        MvcResult pollOnly = mvc.perform(post("/settings/batches").session(admin).with(csrf())
                .param("pollIntervalSeconds", "8")).andReturn();
        assertThat(pollOnly.getFlashMap().get("warning")).isNull();
        assertThat(store.pollIntervalSeconds()).isEqualTo(8);
        assertThat(store.delayDefaults()).as("a form without the fields keeps them")
                .isEqualTo(new io.jgw.batch.DelayDefaults(2, 3600));
    }

    /**
     * Settings, Batches explains itself (AGENTS.md section 8): every field has its label, its scope badges (each one
     * applies to the agent and to the UI), a compact range next to it, one short visible sentence and a "?" help with
     * the rest; the delay part says what the delay is for and that both values are suggestions, not limits, before the
     * fields. The input ids that other pages link to are unchanged.
     */
    @Test
    void theBatchSettingsPageNamesExplainsAndScopesEveryField() throws Exception {
        String html = page(admin, "/settings/batches");
        String flat = html.replaceAll("\\s+", " ");
        assertThat(flat).doesNotContain("Propose a delay").doesNotContain("Default delay")
                .contains("Applies to: <span class=\"badge text-bg-secondary\">agent</span>")
                .contains("<span class=\"badge text-bg-info\">UI</span>");
        String[][] fields = {
                {"poll-interval", "Poll interval", "(from 3 to 30)", "How often the gateway asks Jenkins about the runs "
                        + "of unfinished batches.", "yours and the agent's"},
                {"delay-threshold", "Suggest a delay for batches with at least", "(from 2 to 1000)",
                        "A launch form with at least this many runs opens with \"Delay between runs\" ticked.",
                        "batchDelay.recommendedFromRuns"},
                {"default-delay", "Suggested delay", "(from 1 to 3600)", "The pause after each run that is suggested "
                        + "for these batches.", "batchDelay.recommendedSeconds"}};
        for (String[] f : fields) {
            String id = f[0];
            int start = flat.indexOf("<label for=\"" + id + "\"");
            int end = flat.indexOf("id=\"" + id + "-text\"");
            assertThat(start).as(id).isNotNegative();
            assertThat(end).as(id).isGreaterThan(start);
            String field = flat.substring(start, flat.indexOf("</p>", end));
            assertThat(field).as(id)
                    .contains("<label for=\"" + id + "\" class=\"form-label mb-0\">" + f[1] + "</label>")
                    .contains("<span class=\"visually-hidden\">Applies to:</span>")
                    .contains("scope-agent\">agent</span>").contains("scope-ui\">UI</span>")
                    .contains("<details class=\"help\" id=\"help-" + id + "\">")
                    .contains("<summary aria-label=\"Help: " + f[1] + "\">?</summary>")
                    .contains("id=\"" + id + "\"").contains(f[2]).contains(f[3])
                    .doesNotContain(" title=");
            String help = field.replaceAll("(?s).*<div class=\"help-body small\">(.*?)</div>.*", "$1");
            assertThat(help.replaceAll("<[^>]+>", "").strip()).as(id + " help").isNotEmpty().contains(f[4]);
        }
        int purpose = flat.indexOf("sent one by one in batch order, with a pause after each, instead of all at once");
        int notLimits = flat.indexOf("These are suggestions, not limits.");
        assertThat(purpose).isPositive();
        assertThat(notLimits).isGreaterThan(purpose).isLessThan(flat.indexOf("<label for=\"delay-threshold\""));
        assertThat(flat).contains("You and the agent can each choose another delay or none.");
        // the visible text stays short: the details are only inside the "?" helps
        String outsideHelp = flat.replaceAll("<details class=\"help\".*?</details>", "");
        assertThat(outsideHelp).doesNotContain("Concurrent operations").doesNotContain("vault is locked")
                .doesNotContain("recommendedFromRuns").doesNotContain("recommendedSeconds");
        assertLinksToSetting(admin, html, "/settings", "limit-maxConcurrentOperations");
        assertAnchorLinksResolve(admin, html);
        assertThat(html.split("action=\"/settings/batches\"", -1)).as("one form").hasSize(2);
        assertThat(html.split(">Save</button>", -1)).as("one Save button").hasSize(2);
    }
}
