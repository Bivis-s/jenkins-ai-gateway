package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.batch.BatchRecord;
import io.jgw.batch.BatchStatus;
import io.jgw.batch.RunRecord;
import io.jgw.batch.RunStatus;
import io.jgw.batch.SelectionTable;
import io.jgw.jenkins.FakeJenkins;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * Decision H10: the job column of a run is plain text, authenticated only together with the run's encrypted data. For
 * every agent batch operation and the admin UI's archive, the job name that is checked against the allowlist, the one
 * that is shown and the one that Jenkins is asked about are one value, authenticated in one read.
 *
 * <p>The tests edit the job column of a run before <b>every</b> store call of the request, following a bit pattern
 * (bit {@code i} set: the edited name before call {@code i}, else the genuine one), over every pattern of the first
 * calls. So whatever the order of the reads inside a request, the column changes between any two of them. Expected:
 * the outcome is decided by the first read alone, a response never holds a name that did not authenticate, a batch
 * whose genuine job is hidden from the agent is answered exactly like a batch that does not exist, and the fake Jenkins
 * receives no request naming the hidden job or the name that did not authenticate.
 */
class BatchJobConsistencyTest extends BatchStackTestBase {

    private static final long UNKNOWN = 999_999_999L;
    private static final int BITS = 5;

    private ColumnEdit edit;

    @AfterEach
    void removeEdit() {
        ReflectionTestUtils.invokeMethod(store, "beforeEachTransaction", (Runnable) null);
    }

    /** Sets the job column of every run of a batch before each store call of the test thread. */
    private final class ColumnEdit implements Runnable {
        private final Thread owner = Thread.currentThread();
        private final long batch;
        private final String genuine;
        private final String edited;
        private int pattern;
        private int calls;

        ColumnEdit(long batch, String genuine, String edited) {
            this.batch = batch;
            this.genuine = genuine;
            this.edited = edited;
        }

        void start(int pattern) {
            this.pattern = pattern;
            this.calls = 0;
            ReflectionTestUtils.invokeMethod(store, "beforeEachTransaction", this);
        }

        void stop() throws Exception {
            ReflectionTestUtils.invokeMethod(store, "beforeEachTransaction", (Runnable) null);
            set(genuine);
        }

        @Override
        public void run() {
            if (Thread.currentThread() != owner) {
                return;
            }
            int i = calls++;
            try {
                set(((pattern >> (i % BITS)) & 1) == 1 ? edited : genuine);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        private void set(String job) throws Exception {
            BatchDbTamper.exec(store, "UPDATE batch_run SET job = '" + job + "' WHERE batch = " + batch);
        }
    }

    // ------------------------------------------------------------------------------- fixtures

    private String allowed() {
        return folder + "/vis/app";
    }

    private String hidden() {
        return folder + "/hid/app";
    }

    /** Both jobs exist in the fake Jenkins with build #5, distinguishable logs and no artifacts. */
    private void jobs() {
        for (String job : List.of(allowed(), hidden())) {
            define(job, true, 931);
            jenkins.json(path(job) + "/5/api/json", "{\"number\":5,\"artifacts\":[]}");
            String log = job.equals(hidden()) ? "HIDDEN-JOB-LOG\n" : "allowed job log\n";
            jenkins.on("GET", path(job) + "/5/consoleText", ex -> FakeJenkins.respond(ex, 200, "text/plain", log));
            jenkins.logState(path(job) + "/5", false);
        }
        rule(folder + "/vis/**", true, true, true);
        enable(List.of("logs.get"));
    }

    /** A finished batch from the UI with one run of {@code job}, build #5. */
    private long finishedBatch(String job) {
        long n = launched("consistency", List.of(run(job)));
        finished(n, 1, RunStatus.SUCCESS, 5);
        store.finishBatch(n, BatchStatus.SUCCESS, Instant.now());
        return n;
    }

    private void assertNoRequestNames(String job) {
        assertThat(jenkins.requests()).as("requests naming " + job).noneMatch(r -> r.path().contains(path(job)));
    }

    private static Map<String, String> unzip(byte[] zip) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip), StandardCharsets.UTF_8)) {
            ZipEntry e;
            while ((e = in.getNextEntry()) != null) {
                out.put(e.getName(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    private boolean listed(long n) throws Exception {
        JsonNode list = ok(apiGet("/batches?limit=500"));
        for (JsonNode b : list.get("batches")) {
            if (b.get("batch").asLong() == n) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------------------- the agent

    /** The genuine job is hidden, the edited one allowed: every operation answers as for an unknown batch. */
    @Test
    void aBatchOfAHiddenJobStaysUnknownToTheAgentWhateverTheColumnSaysBetweenReads() throws Exception {
        jobs();
        long n = finishedBatch(hidden());
        long before = newestBatch();
        String unknownDescribe = withoutRequestId(apiGet("/batches/describe?batch=" + UNKNOWN));
        String unknownArchive = withoutRequestId(apiGet("/batches/archive?batch=" + UNKNOWN));
        String unknownStop = withoutRequestId(apiPost("/batches/stop", "{\"batch\":" + UNKNOWN + "}"));
        String unknownRerun = withoutRequestId(apiPost("/batches/rerun", "{\"batch\":" + UNKNOWN
                + ",\"scope\":\"all\"}"));
        jenkins.clearRequests();
        edit = new ColumnEdit(n, hidden(), allowed());

        for (int pattern = 0; pattern < 1 << BITS; pattern++) {
            String p = "pattern " + Integer.toBinaryString(pattern);
            edit.start(pattern);
            MvcResult describe = apiGet("/batches/describe?batch=" + n);
            edit.start(pattern);
            MvcResult archive = apiGet("/batches/archive?batch=" + n);
            edit.start(pattern);
            MvcResult stop = apiPost("/batches/stop", "{\"batch\":" + n + "}");
            edit.start(pattern);
            MvcResult rerun = apiPost("/batches/rerun", "{\"batch\":" + n + ",\"scope\":\"all\"}");
            edit.start(pattern);
            boolean inList = listed(n);
            edit.stop();

            error(describe, 404, "NOT_FOUND");
            assertThat(withoutRequestId(describe)).as(p).isEqualTo(unknownDescribe);
            assertThat(withoutRequestId(archive)).as(p).isEqualTo(unknownArchive);
            assertThat(withoutRequestId(stop)).as(p).isEqualTo(unknownStop);
            assertThat(withoutRequestId(rerun)).as(p).isEqualTo(unknownRerun);
            assertThat(inList).as(p).isFalse();
        }
        assertThat(jenkins.requests()).as("no request of any kind").isEmpty();
        assertThat(store.batch(n).orElseThrow().stopRequested()).isNull();
        assertThat(newestBatch()).as("no rerun or draft was stored").isEqualTo(before);
    }

    /**
     * The genuine job is allowed, the edited one hidden: the agent gets the batch exactly when the first read saw the
     * genuine name (and then only that name, its log and its builds), else the answer for an unknown batch.
     */
    @Test
    void aBatchOfAnAllowedJobNeverShowsOrFetchesAnEditedHiddenName() throws Exception {
        jobs();
        long n = finishedBatch(allowed());
        String unknownDescribe = withoutRequestId(apiGet("/batches/describe?batch=" + UNKNOWN));
        String unknownArchive = withoutRequestId(apiGet("/batches/archive?batch=" + UNKNOWN));
        String unknownStop = withoutRequestId(apiPost("/batches/stop", "{\"batch\":" + UNKNOWN + "}"));
        jenkins.clearRequests();
        edit = new ColumnEdit(n, allowed(), hidden());

        for (int pattern = 0; pattern < 1 << BITS; pattern++) {
            String p = "pattern " + Integer.toBinaryString(pattern);
            boolean firstReadGenuine = (pattern & 1) == 0;
            edit.start(pattern);
            MvcResult describe = apiGet("/batches/describe?batch=" + n);
            edit.start(pattern);
            MvcResult archive = apiGet("/batches/archive?batch=" + n + "&logs=true");
            edit.start(pattern);
            MvcResult stop = apiPost("/batches/stop", "{\"batch\":" + n + "}");
            edit.start(pattern);
            listed(n);
            edit.stop();

            for (MvcResult r : List.of(describe, archive, stop)) {
                assertThat(r.getResponse().getContentAsString(StandardCharsets.UTF_8)).as(p)
                        .doesNotContain(hidden()).doesNotContain("HIDDEN-JOB-LOG");
            }
            if (firstReadGenuine) {
                JsonNode d = ok(describe);
                assertThat(d.get("runs")).singleElement()
                        .satisfies(run -> assertThat(run.get("job").asString()).isEqualTo(allowed()));
                assertThat(archive.getResponse().getStatus()).as(p).isEqualTo(200);
                Map<String, String> zip = unzip(archive.getResponse().getContentAsByteArray());
                String folder = allowed().replace("/", "__") + "/#5/console.log";
                assertThat(zip).as(p).hasEntrySatisfying(zip.keySet().stream().filter(k -> k.endsWith(folder))
                        .findFirst().orElseThrow(), log -> assertThat(log).isEqualTo("allowed job log\n"));
                assertThat(zip.keySet()).as(p).allMatch(k -> k.endsWith("/manifest.txt") || k.endsWith(folder));
                // a finished batch: nothing to stop (a later read inside the stop may find the run damaged)
                assertThat(ok(stop).get("batch").asLong()).isEqualTo(n);
            } else {
                assertThat(withoutRequestId(describe)).as(p).isEqualTo(unknownDescribe);
                assertThat(withoutRequestId(archive)).as(p).isEqualTo(unknownArchive);
                assertThat(withoutRequestId(stop)).as(p).isEqualTo(unknownStop);
            }
        }
        assertNoRequestNames(hidden());
        assertThat(jenkins.requests()).as("only the genuine job's build is read").allSatisfy(r -> {
            assertThat(r.method()).isIn("GET", "HEAD");
            assertThat(r.path()).isIn(path(allowed()) + "/api/json", path(allowed()) + "/5/api/json",
                    path(allowed()) + "/5/consoleText", path(allowed()) + "/5/logText/progressiveText");
        });
        assertThat(jenkins.requests("POST")).isEmpty();
        assertThat(store.runs(n)).extracting(RunRecord::status).containsExactly(RunStatus.SUCCESS);
    }

    /** A rerun triggers only the genuine job, and only when its first read saw it; the new batch names only it. */
    @Test
    void aRerunTriggersOnlyTheJobThatAuthenticatedInItsRead() throws Exception {
        jobs();
        long n = finishedBatch(allowed());
        String unknownRerun = withoutRequestId(apiPost("/batches/rerun", "{\"batch\":" + UNKNOWN
                + ",\"scope\":\"all\"}"));
        jenkins.clearRequests();
        edit = new ColumnEdit(n, allowed(), hidden());
        int launched = 0;
        for (int pattern = 0; pattern < 1 << 3; pattern++) {
            String p = "pattern " + Integer.toBinaryString(pattern);
            long before = newestBatch();
            edit.start(pattern);
            MvcResult rerun = apiPost("/batches/rerun", "{\"batch\":" + n + ",\"scope\":\"all\"}");
            edit.stop();
            assertThat(rerun.getResponse().getContentAsString(StandardCharsets.UTF_8)).as(p).doesNotContain(hidden());
            if ((pattern & 1) == 0) {
                JsonNode r = ok(rerun);
                long created = r.get("batch").asLong();
                launched++;
                assertThat(r.get("runs")).singleElement()
                        .satisfies(run -> assertThat(run.get("job").asString()).isEqualTo(allowed()));
                assertThat(store.runs(created)).extracting(x -> x.job().fullName()).containsExactly(allowed());
                assertThat(store.batch(created).map(BatchRecord::rerunOf)).contains(n);
            } else {
                assertThat(withoutRequestId(rerun)).as(p).isEqualTo(unknownRerun);
                assertThat(newestBatch()).as(p + ": nothing stored").isEqualTo(before);
            }
        }
        awaitPosts(launched);
        assertNoRequestNames(hidden());
        assertThat(jenkins.requests("POST")).allSatisfy(r -> assertThat(r.path())
                .isIn(path(allowed()) + "/build", path(allowed()) + "/buildWithParameters"));
        assertThat(jenkins.requests()).allSatisfy(r -> assertThat(r.path())
                .satisfiesAnyOf(x -> assertThat(x).startsWith(path(allowed()) + "/"),
                        x -> assertThat(x).startsWith("/queue/")));
    }

    /** Every poll of a wait is a new read, checked again before anything of it is returned. */
    @Test
    void everyPollOfAWaitIsCheckedAgain() throws Exception {
        jobs();
        long n = launched("waiting", List.of(run(allowed())));
        String unknownDescribe = withoutRequestId(apiGet("/batches/describe?batch=" + UNKNOWN));
        jenkins.clearRequests();
        edit = new ColumnEdit(n, allowed(), hidden());

        edit.start(0);
        MvcResult genuine = apiGet("/batches/describe?batch=" + n + "&waitSeconds=2");
        edit.start(0b11110);
        MvcResult editedLater = apiGet("/batches/describe?batch=" + n + "&waitSeconds=2");
        edit.start(0b11111);
        MvcResult editedFirst = apiGet("/batches/describe?batch=" + n + "&waitSeconds=2");
        edit.stop();

        JsonNode g = ok(genuine);
        assertThat(g.get("waitedSeconds").asLong()).isGreaterThanOrEqualTo(1);
        assertThat(g.get("runs")).singleElement()
                .satisfies(run -> assertThat(run.get("job").asString()).isEqualTo(allowed()));
        assertThat(withoutRequestId(editedLater)).as("a later poll that does not authenticate ends the wait")
                .isEqualTo(unknownDescribe);
        assertThat(withoutRequestId(editedFirst)).isEqualTo(unknownDescribe);
        assertNoRequestNames(hidden());
    }

    // ------------------------------------------------------------------------------- the admin UI's archive

    /**
     * The administrator's archive is built from one read: it holds the logs of the job that authenticated in it, or
     * the batch is refused as damaged; it never holds the log of a name that did not authenticate. (The UI request
     * makes other store calls before that read, so which pattern gives which outcome is not fixed here; both occur.)
     */
    @Test
    void theAdminArchiveReadsOnlyTheJobThatAuthenticatedInItsRead() throws Exception {
        jobs();
        MockHttpSession admin = adminSession();
        for (boolean genuineHidden : List.of(true, false)) {
            String genuineJob = genuineHidden ? hidden() : allowed();
            String editedJob = genuineHidden ? allowed() : hidden();
            long n = finishedBatch(genuineJob);
            String fp = SelectionTable.fingerprint(List.of());
            jenkins.clearRequests();
            edit = new ColumnEdit(n, genuineJob, editedJob);
            int zips = 0;
            int refusals = 0;
            for (int pattern = 0; pattern < 1 << BITS; pattern++) {
                String p = genuineJob + ", pattern " + Integer.toBinaryString(pattern);
                edit.start(pattern);
                MvcResult r = mvc.perform(post("/batches/" + n + "/archive").session(admin).with(csrf())
                        .param("fp", fp).param("c", "1.log")).andReturn();
                edit.stop();
                if (r.getResponse().getStatus() == 200) {
                    zips++;
                    assertThat(r.getResponse().getStatus()).as(p).isEqualTo(200);
                    Map<String, String> zip = unzip(r.getResponse().getContentAsByteArray());
                    String log = genuineJob.replace("/", "__") + "/#5/console.log";
                    assertThat(zip.keySet()).as(p).allMatch(k -> k.endsWith("/manifest.txt") || k.endsWith(log));
                    assertThat(zip.keySet()).as(p).anyMatch(k -> k.endsWith(log));
                    assertThat(String.join("", zip.values())).as(p).doesNotContain(editedJob)
                            .contains(genuineHidden ? "HIDDEN-JOB-LOG" : "allowed job log");
                } else {
                    refusals++;
                    assertThat(r.getResponse().getStatus()).as(p + ": refused as damaged").isEqualTo(303);
                    assertThat(r.getResponse().getContentType()).isNotEqualTo("application/zip");
                }
                if (pattern == 0) {
                    assertThat(r.getResponse().getStatus()).as("never edited").isEqualTo(200);
                }
            }
            assertThat(zips).isPositive();
            assertThat(refusals).isPositive();
            assertNoRequestNames(editedJob);
            assertThat(jenkins.requests()).allSatisfy(x -> assertThat(x.path())
                    .isIn(path(genuineJob) + "/api/json", path(genuineJob) + "/5/api/json",
                            path(genuineJob) + "/5/consoleText", path(genuineJob) + "/5/logText/progressiveText"));
        }
    }
}
