package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.batch.ArchiveService;
import io.jgw.batch.BatchStatus;
import io.jgw.batch.BatchStore;
import io.jgw.batch.NewBatch;
import io.jgw.batch.NewRun;
import io.jgw.batch.RunRecord;
import io.jgw.batch.RunStatus;
import io.jgw.batch.SelectionTable;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.history.JournalFilter;
import io.jgw.history.JournalQueryService;
import io.jgw.history.JournalRow;
import io.jgw.jenkins.FakeJenkins;
import io.jgw.vault.JenkinsConnectionUpdate;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MvcResult;

/**
 * Downloading logs and artifacts of a batch from the admin UI: the selection table (escaped, CSP-clean, logs selected
 * by default, unavailable runs without checkboxes), the zip with one journal record per download, a changed artifact
 * list refused before any download, a log with a secret left out, a redirect outside the build's artifacts refused,
 * and the archive only for an admin session (never a bearer token).
 */
class UiBatchDownloadTest extends UiTestBase {

    private static final String APP_PATH = "/job/dl/job/app";
    private static final String HOSTILE_PATH = "<script>alert(1)</script>.txt";
    private static final byte[] JAR = "jar \u0000 bytes".getBytes(StandardCharsets.UTF_8);

    @Autowired
    BatchStore store;
    @Autowired
    ArchiveService archives;
    @Autowired
    JournalQueryService journal;

    private FakeJenkins jenkins;
    private MockHttpSession admin;

    @BeforeEach
    void setUp() throws Exception {
        jenkins = FakeJenkins.http()
                .json("/whoAmI/api/json", "{\"name\":\"gateway-test\",\"authenticated\":true}")
                .json(APP_PATH + "/api/json", "{\"_class\":\"org.jenkinsci.plugins.workflow.job.WorkflowJob\","
                        + "\"fullName\":\"dl/app\",\"name\":\"app\",\"buildable\":true,\"builds\":[]}")
                .json(APP_PATH + "/41/api/json", "{\"number\":41,\"artifacts\":["
                        + "{\"relativePath\":\"out/app.jar\",\"fileName\":\"app.jar\"},"
                        + "{\"relativePath\":\"" + HOSTILE_PATH + "\",\"fileName\":\"x.txt\"}]}")
                .on("GET", APP_PATH + "/41/consoleText", ex -> FakeJenkins.respond(ex, 200, "text/plain", "build log\n"))
                .logState(APP_PATH + "/41", false)
                .on("GET", APP_PATH + "/41/artifact/out/app.jar", ex -> {
                    ex.sendResponseHeaders(200, JAR.length);
                    try (OutputStream out = ex.getResponseBody()) {
                        out.write(JAR);
                    }
                });
        admin = adminSession();
        connect(jenkins.baseUrl() + "/");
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

    /** A launched batch: run 1 dl/app #41, run 2 dl/gone #7 (unknown to Jenkins), run 3 without a build. */
    private long batch() {
        long n = store.insertBatch(new NewBatch("nightly <b>x</b>", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING,
                        Instant.now(), Instant.now(), null, null, null, null, "password"),
                List.of(run("dl/app"), run("dl/gone"), run("dl/new")));
        finished(n, 1, 41);
        finished(n, 2, 7);
        return n;
    }

    private static NewRun run(String job) {
        return new NewRun(JobName.parse(job), JobKind.PIPELINE, Map.of(), List.of());
    }

    private void finished(long n, int position, int build) {
        assertThat(store.markSending(n, position)).isTrue();
        store.updateRun(run(n, position).update().status(RunStatus.QUEUED).queueId(900L + position)
                .queued(Instant.now()).build());
        store.updateRun(run(n, position).update().status(RunStatus.SUCCESS).build(build).started(Instant.now())
                .finished(Instant.now()).build());
    }

    private RunRecord run(long n, int position) {
        return store.runs(n).stream().filter(r -> r.position() == position).findFirst().orElseThrow();
    }

    private static String flat(String html) {
        return html.replaceAll("\\s+", " ");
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

    private List<JournalRow> downloads(long n) {
        return journal.search(JournalFilter.all().withBatch(n), 50, 0).rows().stream()
                .filter(r -> r.operation().equals("batch.download")).toList();
    }

    // ------------------------------------------------------------------------------- page

    @Test
    void theTableIsEscapedSelectsLogsAndGreysOutUnavailableRuns() throws Exception {
        long n = batch();
        String batchPage = flat(page(admin, "/batches/" + n));
        assertThat(batchPage).contains("id=\"download-link\" href=\"/batches/" + n + "/download\"");

        String html = page(admin, "/batches/" + n + "/download");
        assertCspClean(html, "download page");
        String f = flat(html);
        assertThat(html).doesNotContain("<script>alert").contains("&lt;script&gt;alert(1)&lt;/script&gt;.txt")
                .doesNotContain("<b>x</b>");
        assertThat(f).contains("action=\"/batches/" + n + "/archive\"").contains("name=\"fp\"")
                .contains("Logs only").contains("All artifacts").contains("Everything").contains("Clear")
                .contains("Download zip");
        assertThat(f).containsPattern("<input [^>]*value=\"1\\.log\"[^>]*checked=\"checked\">")
                .containsPattern("<input [^>]*value=\"1\\.0\"[^>]*>").containsPattern("<input [^>]*value=\"1\\.1\"[^>]*>")
                .doesNotContainPattern("<input [^>]*value=\"1\\.[01]\"[^>]*checked");
        assertThat(f).doesNotContain("value=\"2.log\"").doesNotContain("value=\"3.log\"")
                .contains("no longer in Jenkins").contains("no build");
        assertThat(f).contains("href=\"" + jenkins.baseUrl() + "/job/dl/job/app/41/\" target=\"_blank\" "
                + "rel=\"noopener noreferrer\"");
        assertThat(f).doesNotContain(" bytes<").as("no sizes in the table");
        assertThat(run(n, 2).buildGone()).as("a 404 marks the build gone").isTrue();
        assertThat(jenkins.requests("POST")).isEmpty();
        assertThat(jenkins.requests()).noneMatch(r -> r.path().contains("/artifact/") || r.path().contains("consoleText"));
    }

    /**
     * AGENTS.md section 8: a refusal for rejected credentials links its cause to the Jenkins connection settings. The
     * download page lists a run whose artifacts cannot be read as "log only" and the archive lists such a file as
     * skipped in its manifest, so only the stage log shows this refusal as a page; the download's message is checked
     * directly.
     */
    @Test
    void rejectedCredentialsLinkToTheJenkinsConnectionSettings() throws Exception {
        long n = batch();
        jenkins.on("GET", APP_PATH + "/41/api/json", ex -> FakeJenkins.respond(ex, 401, "text/html", "denied"));
        jenkins.clearRequests();
        UiMessage refused = BatchDownloadController.message(new io.jgw.core.GatewayException(
                io.jgw.core.ErrorCode.UPSTREAM_AUTH, "Jenkins answered 401.", null, null));
        assertThat(refused).isEqualTo(new UiMessage("Jenkins rejected the gateway's credentials.",
                "Jenkins rejected the gateway's credentials", "/settings/jenkins#jenkins-settings"));

        MvcResult log = mvc.perform(get("/batches/" + n + "/runs/1/stage-log").param("stage", "6").session(admin))
                .andReturn();
        assertThat(log.getResponse().getStatus()).isEqualTo(502);
        String logHtml = body(log);
        assertCspClean(logHtml, "stage log refused");
        assertThat(flat(logHtml)).contains("role=\"status\">" + UiCredentialsRejectedTest.LINK + "</div>")
                .doesNotContain("Settings →");
        assertLinksToSetting(admin, logHtml, "/settings/jenkins", "jenkins-settings");
        assertThat(jenkins.requests("POST")).isEmpty();
        assertThat(jenkins.requests()).noneMatch(q -> q.path().contains("/artifact/") || q.path().contains("consoleText"));
    }

    @Test
    void unknownBatchesAndDraftsHaveNothingToDownload() throws Exception {
        MvcResult unknown = mvc.perform(get("/batches/999999/download").session(admin)).andReturn();
        assertThat(unknown.getResponse().getStatus()).isEqualTo(404);
        assertCspClean(body(unknown), "unknown");

        long draft = store.insertBatch(new NewBatch("d", BatchStore.AGENT_SOURCE_PREFIX + "t1", "t1", BatchStatus.DRAFT,
                Instant.now(), null, null, null, null, null, null), List.of(run("dl/app")));
        MvcResult r = mvc.perform(get("/batches/" + draft + "/download").session(admin)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(303);
        assertThat(flat(page(admin, "/batches/" + draft))).doesNotContain("download-link");
        assertThat(jenkins.requests()).isEmpty();
    }

    /** Decision H10: a batch whose stored job name was edited is not downloaded; Jenkins is not asked anything. */
    @Test
    void aBatchThatFailsTheIntegrityCheckHasNothingToDownload() throws Exception {
        long n = batch();
        SelectionTable t = archives.table(n);
        Path db = (Path) ReflectionTestUtils.invokeMethod(ReflectionTestUtils.getField(store, "db"), "file");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement st = c.createStatement()) {
            st.execute("PRAGMA busy_timeout = 5000");
            assertThat(st.executeUpdate("UPDATE batch_run SET job = 'dl/other' WHERE batch = " + n
                    + " AND position = 1")).isEqualTo(1);
        }
        jenkins.clearRequests();

        MvcResult page = mvc.perform(get("/batches/" + n + "/download").session(admin)).andReturn();
        assertThat(page.getResponse().getStatus()).isEqualTo(303);
        assertThat(page.getResponse().getRedirectedUrl()).isEqualTo("/batches/" + n);
        assertThat((String) page.getFlashMap().get("warning")).contains("failed the integrity check");
        MvcResult archive = mvc.perform(post("/batches/" + n + "/archive").session(admin).with(csrf())
                .param("fp", t.fingerprint()).param("c", "1.log")).andReturn();
        assertThat(archive.getResponse().getStatus()).isEqualTo(303);
        assertThat(archive.getResponse().getContentType()).isNotEqualTo("application/zip");
        assertThat(jenkins.requests()).isEmpty();
        assertThat(downloads(n)).isEmpty();
    }

    // ------------------------------------------------------------------------------- archive

    @Test
    void theArchiveHasTheSelectedFilesAndOneJournalRecord() throws Exception {
        long n = batch();
        SelectionTable t = archives.table(n);
        int jar = t.paths().indexOf("out/app.jar");
        jenkins.clearRequests();

        MvcResult r = mvc.perform(post("/batches/" + n + "/archive").session(admin).with(csrf())
                .param("fp", t.fingerprint()).param("c", "1.log", "1." + jar, "2.log", "3.log", "1.99", "7.log"))
                .andReturn();

        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        assertThat(r.getResponse().getContentType()).isEqualTo("application/zip");
        String root = "batch-" + n + "_nightly__b_x__b_";
        assertThat(r.getResponse().getHeader("Content-Disposition")).isEqualTo("attachment; filename=\"" + root + ".zip\"");
        assertThat(r.getResponse().getHeader("Cache-Control")).isEqualTo("no-store");
        Map<String, byte[]> zip = unzip(r.getResponse().getContentAsByteArray());
        assertThat(zip.keySet()).containsExactly(root + "/dl__app/#41/console.log",
                root + "/dl__app/#41/artifacts/out/app.jar", root + "/manifest.txt");
        assertThat(zip.get(root + "/dl__app/#41/artifacts/out/app.jar")).isEqualTo(JAR);
        assertThat(new String(zip.get(root + "/dl__app/#41/console.log"), StandardCharsets.UTF_8)).isEqualTo("build log\n");
        assertThat(jenkins.requests("POST")).isEmpty();
        assertThat(jenkins.requests()).noneMatch(x -> x.path().contains("/dl/job/gone/") || x.path().contains("/dl/job/new/"))
                .noneMatch(x -> x.path().contains("script"));

        List<JournalRow> rows = downloads(n);
        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst().source()).isEqualTo("ui");
        assertThat(rows.getFirst().status()).isEqualTo("OK");
    }

    @Test
    void theJavaScriptRowShortcutSelectsTheWholeRow() throws Exception {
        long n = batch();
        SelectionTable t = archives.table(n);
        MvcResult r = mvc.perform(post("/batches/" + n + "/archive").session(admin).with(csrf())
                .param("fp", t.fingerprint()).param("row", "log")).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        assertThat(unzip(r.getResponse().getContentAsByteArray()).keySet())
                .anyMatch(k -> k.endsWith("/dl__app/#41/console.log")).noneMatch(k -> k.contains("artifacts/"));
    }

    @Test
    void aChangedArtifactListIsRefusedBeforeAnyDownload() throws Exception {
        long n = batch();
        jenkins.clearRequests();
        MvcResult r = mvc.perform(post("/batches/" + n + "/archive").session(admin).with(csrf())
                .param("fp", "0".repeat(24)).param("c", "1.log", "1.0")).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(409);
        String html = body(r);
        assertCspClean(html, "changed");
        assertThat(html).contains("The artifacts in Jenkins changed since the table was shown.");
        assertThat(jenkins.requests()).noneMatch(x -> x.path().contains("/artifact/") || x.path().contains("consoleText"));
        assertThat(downloads(n)).isEmpty();
    }

    @Test
    void anEmptySelectionIsRefused() throws Exception {
        long n = batch();
        SelectionTable t = archives.table(n);
        jenkins.clearRequests();
        MvcResult r = mvc.perform(post("/batches/" + n + "/archive").session(admin).with(csrf())
                .param("fp", t.fingerprint()).param("c", "2.log", "3.log", "9.0")).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(r)).contains("Select at least one file.");
        assertThat(jenkins.requests()).noneMatch(x -> x.path().contains("/artifact/") || x.path().contains("consoleText"));
    }

    @Test
    void aLogWithTheJenkinsTokenIsLeftOut() throws Exception {
        jenkins.on("GET", APP_PATH + "/41/consoleText",
                ex -> FakeJenkins.respond(ex, 200, "text/plain", "echo " + JENKINS_TOKEN + "\n"));
        long n = batch();
        SelectionTable t = archives.table(n);
        MvcResult r = mvc.perform(post("/batches/" + n + "/archive").session(admin).with(csrf())
                .param("fp", t.fingerprint()).param("c", "1.log")).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        byte[] bytes = r.getResponse().getContentAsByteArray();
        assertThat(new String(bytes, StandardCharsets.ISO_8859_1)).doesNotContain(JENKINS_TOKEN);
        Map<String, byte[]> zip = unzip(bytes);
        assertThat(zip.keySet()).noneMatch(k -> k.endsWith("console.log"));
        String manifest = zip.entrySet().stream().filter(e -> e.getKey().endsWith("manifest.txt"))
                .map(e -> new String(e.getValue(), StandardCharsets.UTF_8)).findFirst().orElseThrow();
        assertThat(manifest).contains("dl__app/#41/console.log\tsecret detected").doesNotContain(JENKINS_TOKEN);
    }

    @Test
    void aRedirectOutsideTheBuildsArtifactsIsNotFollowed() throws Exception {
        try (FakeJenkins storage = FakeJenkins.http()) {
            storage.on("GET", "/bucket/app.jar", ex -> FakeJenkins.respond(ex, 200, "application/octet-stream", "x"));
            jenkins.on("GET", APP_PATH + "/41/artifact/out/app.jar", ex -> FakeJenkins.respond(ex, 302, "text/plain", "",
                    "Location", storage.baseUrl() + "/bucket/app.jar"));
            long n = batch();
            SelectionTable t = archives.table(n);
            MvcResult r = mvc.perform(post("/batches/" + n + "/archive").session(admin).with(csrf())
                    .param("fp", t.fingerprint()).param("c", "1." + t.paths().indexOf("out/app.jar"))).andReturn();
            assertThat(r.getResponse().getStatus()).isEqualTo(200);
            Map<String, byte[]> zip = unzip(r.getResponse().getContentAsByteArray());
            assertThat(zip.keySet()).noneMatch(k -> k.contains("app.jar"));
            String manifest = new String(zip.values().stream().reduce((a, b) -> b).orElseThrow(), StandardCharsets.UTF_8);
            assertThat(manifest).contains("dl__app/#41/artifacts/out/app.jar\terror")
                    .doesNotContain(storage.baseUrl()).doesNotContain("127.0.0.1");
            assertThat(storage.requests()).isEmpty();
        }
    }

    // ------------------------------------------------------------------------------- access

    @Test
    void theArchiveNeedsAnAdminSessionNeverABearerToken() throws Exception {
        long n = batch();
        SelectionTable t = archives.table(n);
        jenkins.clearRequests();
        List<MvcResult> refused = new ArrayList<>();
        refused.add(mvc.perform(post("/batches/" + n + "/archive").with(csrf()).param("fp", t.fingerprint())
                .param("c", "1.log")).andReturn());
        refused.add(mvc.perform(post("/batches/" + n + "/archive").with(csrf())
                .header("Authorization", "Bearer jgw_" + "0".repeat(43)).param("fp", t.fingerprint())
                .param("c", "1.log")).andReturn());
        for (MvcResult r : refused) {
            assertThat(r.getResponse().getStatus()).isEqualTo(302);
            assertThat(r.getResponse().getRedirectedUrl()).contains("/unlock");
        }
        MvcResult noCsrf = mvc.perform(post("/batches/" + n + "/archive").session(admin).param("fp", t.fingerprint())
                .param("c", "1.log")).andReturn();
        assertThat(noCsrf.getResponse().getStatus()).isEqualTo(403);
        MvcResult page = mvc.perform(get("/batches/" + n + "/download")).andReturn();
        assertThat(page.getResponse().getStatus()).isEqualTo(302);
        assertThat(jenkins.requests()).isEmpty();
        assertThat(downloads(n)).isEmpty();
    }
}
