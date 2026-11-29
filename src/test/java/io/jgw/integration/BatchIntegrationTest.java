package io.jgw.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.batch.Actor;
import io.jgw.batch.ArchiveResult;
import io.jgw.batch.ArchiveService;
import io.jgw.batch.BatchRecord;
import io.jgw.batch.BatchStatus;
import io.jgw.batch.BatchStore;
import io.jgw.batch.BatchTracker;
import io.jgw.batch.Confirmation;
import io.jgw.batch.DraftService;
import io.jgw.batch.DriftCheck;
import io.jgw.batch.DriftReport;
import io.jgw.batch.JobBrowser;
import io.jgw.batch.LaunchForms;
import io.jgw.batch.LaunchNote;
import io.jgw.batch.LaunchPlan;
import io.jgw.batch.LaunchService;
import io.jgw.batch.ParameterMerge;
import io.jgw.batch.RerunKind;
import io.jgw.batch.RerunService;
import io.jgw.batch.RunAbility;
import io.jgw.batch.RunRecord;
import io.jgw.batch.RunStatus;
import io.jgw.batch.Selection;
import io.jgw.batch.SelectionTable;
import io.jgw.batch.StageCell;
import io.jgw.batch.StopReport;
import io.jgw.batch.StopService;
import io.jgw.core.AllowRule;
import io.jgw.core.JobName;
import io.jgw.core.Limits;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;

/**
 * Batch launches against the real test Jenkins: the batch behaviour (decisions H4-H11) that needs a real Jenkins
 * (queue, executors, stage history, parameter definitions changed in Jenkins, console logs and artifacts).
 *
 * <p>Admin UI actions are driven through the same services the UI controllers call ({@link LaunchForms},
 * {@link LaunchService}, {@link StopService}, {@link RerunService}, {@link DraftService}, {@link ArchiveService},
 * {@link JobBrowser}); every launch, stop and draft launch is confirmed with the master password first, exactly as
 * {@code LaunchConfirmation} does. The controllers themselves (routes, CSRF, sessions, launch window) are covered by
 * the MockMvc tests in {@code io.jgw.web.ui}. The agent talks to the gateway over HTTP only ({@link AgentClient}).
 *
 * <p>The methods form one ordered story and share state; build numbers are discovered, never assumed. The allowlist
 * changes only in the last two methods.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class BatchIntegrationTest extends IntegrationTestBase {

    static final String FREESTYLE = "demo/freestyle-batch";
    static final String PASSWORD_JOB = "demo/freestyle-params";
    static final String PIPELINE = "demo/pipeline-stages";
    static final String DISABLED = "demo/disabled-job";
    static final String UNSUPPORTED = "demo/unsupported-params";
    static final String LONG = "demo/long-running";
    static final String SERIAL = "demo/serial";
    static final String DRIFT = "demo/drift-params";
    static final String BIG_LOG = "demo/big-log";
    static final Duration FINISH = Duration.ofMinutes(3);
    static final Pattern DRAFT_NUMBER = Pattern.compile("draft #(\\d+)");

    static GatewayInstance gw;
    static AgentClient agent;
    static BatchStore store;
    static LaunchForms forms;
    static LaunchService launches;
    static BatchTracker tracker;
    static StopService stops;
    static RerunService reruns;
    static DraftService drafts;
    static ArchiveService archives;
    static JobBrowser browser;
    static String stamp;

    /** The mixed UI batch (freestyle x2 with a per-run value, pipeline, disabled job), reused by later tests. */
    static long mixedBatch;
    static long freestyleBuild1;
    static long freestyleBuild2;
    static long pipelineBuild;
    static String greetingA;
    static String greetingB;

    @BeforeAll
    static void startGateway() {
        gw = GatewayInstance.startFresh();
        gw.jenkins();
        gw.rules(AllowRule.of("demo/**", true, true, true));
        gw.enableAllOperations();
        store = gw.bean(BatchStore.class);
        forms = gw.bean(LaunchForms.class);
        launches = gw.bean(LaunchService.class);
        tracker = gw.bean(BatchTracker.class);
        stops = gw.bean(StopService.class);
        reruns = gw.bean(RerunService.class);
        drafts = gw.bean(DraftService.class);
        archives = gw.bean(ArchiveService.class);
        browser = gw.bean(JobBrowser.class);
        store.setPollInterval(BatchStore.MIN_POLL_INTERVAL_SECONDS);
        agent = agent(gw, "batch-agent");
        stamp = Long.toString(Instant.now().toEpochMilli());
    }

    @AfterAll
    static void stopGateway() {
        if (gw != null) {
            gw.close();
            GatewayInstance.deleteQuietly(gw.dataDir);
        }
    }

    // ================================================================================================ behaviour

    /** Jobs with parameters the gateway cannot send offer no Run / Add to batch and name the parameters. */
    @Test
    @Order(1)
    void jobsWithUnsupportedParametersCannotBeLaunched() {
        JobBrowser.FolderView demo = browser.folder(Optional.of(JobName.parse("demo")), false);

        RunAbility blocked = row(demo, UNSUPPORTED).ability();
        assertThat(blocked.kind()).isEqualTo(RunAbility.Kind.BLOCKED);
        assertThat(blocked.launchable()).isFalse();
        assertThat(blocked.reason()).contains("DEPLOY_CREDENTIALS (credentials)", "UPLOAD (file)", "not supported");

        RunAbility password = row(demo, PASSWORD_JOB).ability();
        assertThat(password.kind()).isEqualTo(RunAbility.Kind.BLOCKED);
        assertThat(password.reason()).contains("SECRET_PW (password)");

        assertThat(row(demo, DISABLED).ability().kind()).isEqualTo(RunAbility.Kind.DISABLED_WARN);
        assertThat(row(demo, DISABLED).ability().launchable()).isTrue();
        assertThat(row(demo, FREESTYLE).ability().kind()).isEqualTo(RunAbility.Kind.RUNNABLE);

        // the launch form skips the run without any request to Jenkins, and the agent gets UNSUPPORTED_OBJECT
        LaunchForms.Prepared p = forms.prepare(List.of(JobName.parse(UNSUPPORTED)));
        assertThat(p.runs().getFirst().skip()).contains("DEPLOY_CREDENTIALS", "UPLOAD", "will be skipped");
        long next = JenkinsDirect.nextBuildNumber(UNSUPPORTED);
        agent.post("/batches/create", Map.of("runs", List.of(Map.of("job", UNSUPPORTED)))).error("UNSUPPORTED_OBJECT");
        assertThat(JenkinsDirect.nextBuildNumber(UNSUPPORTED)).isEqualTo(next);
        assertThat(JenkinsDirect.queuedTaskUrls()).noneMatch(u -> u.contains("/job/unsupported-params/"));
    }

    /**
     * A batch of freestyle x2 (the second run with its own value), a pipeline and a disabled job gives two
     * different builds with different values, the disabled run SKIPPED and the batch PARTIAL.
     */
    @Test
    @Order(2)
    void uiBatchWithAPerRunValueAndADisabledJobEndsPartial() {
        greetingA = "batch-a-" + stamp;
        greetingB = "batch-b-" + stamp;
        Form form = Form.of(FREESTYLE, FREESTYLE, PIPELINE, DISABLED)
                .value("GREETING", 1, greetingA)
                .override("GREETING", 2, greetingB);
        assertThat(form.prepared.runs().get(3).disabled()).isTrue();
        long nextDisabled = JenkinsDirect.nextBuildNumber(DISABLED);
        mixedBatch = launchUi("mixed batch " + stamp, form);

        BatchRecord b = awaitFinished(mixedBatch);
        List<RunRecord> runs = store.runs(mixedBatch);
        assertThat(runs).extracting(RunRecord::status)
                .containsExactly(RunStatus.SUCCESS, RunStatus.SUCCESS, RunStatus.SUCCESS, RunStatus.SKIPPED);
        assertThat(b.status()).isEqualTo(BatchStatus.PARTIAL);
        freestyleBuild1 = runs.get(0).build();
        freestyleBuild2 = runs.get(1).build();
        pipelineBuild = runs.get(2).build();
        assertThat(freestyleBuild1).isNotEqualTo(freestyleBuild2);
        assertThat(runs.get(0).mergedWith()).isNull();
        assertThat(runs.get(1).mergedWith()).isNull();
        assertThat(runs.get(3).build()).isNull();
        // The run's "sent" mark is set before its job definition is read (it means "may have been sent"), so it stays
        // set here. SKIPPED with this reason comes only from the definition read, before any POST (a POST refused with
        // 409 would end as ERROR; JenkinsPortTriggerTest.skipsWithoutAnyPost); Jenkins shows no build and no queue item.
        assertThat(runs.get(3).reason()).isEqualTo("Disabled in Jenkins");
        assertThat(JenkinsDirect.nextBuildNumber(DISABLED)).as("a disabled job is never triggered").isEqualTo(nextDisabled);
        assertThat(JenkinsDirect.queuedTaskUrls()).noneMatch(u -> u.contains("/job/disabled-job/"));

        // the values Jenkins actually received
        assertThat(JenkinsDirect.buildParameters(FREESTYLE, freestyleBuild1)).containsEntry("GREETING", greetingA)
                .containsEntry("TARGET", "dev").containsEntry("FLAG", "false");
        assertThat(JenkinsDirect.buildParameters(FREESTYLE, freestyleBuild2)).containsEntry("GREETING", greetingB);

        // the agent sees the same batch (it may read every job of it)
        JsonNode g = agent.get("/batches/describe", "batch", mixedBatch).result();
        assertThat(g.path("status").asString()).isEqualTo("PARTIAL");
        assertThat(g.path("source").asString()).isEqualTo("ui");
        assertThat(g.path("runs").get(0).path("build").asLong()).isEqualTo(freestyleBuild1);
        assertThat(g.path("runs").get(3).path("status").asString()).isEqualTo("SKIPPED");
        assertThat(g.toString()).doesNotContain(greetingA).doesNotContain(greetingB); // values are never shown
    }

    /**
     * The stage grid is updated by background tracking (no page reload), and a stage of
     * {@code demo/long-running} that runs much longer than in its recent builds gets the slow mark.
     */
    @Test
    @Order(3)
    void stageGridIsTrackedAndASlowStageIsMarked() {
        // stage history: completed short builds (the snapshot has some; other test classes may have aborted builds)
        for (int i = 0; i < 3; i++) {
            JenkinsDirect.buildAndWait(LONG, "SLEEP_SECONDS=1", Duration.ofMinutes(2));
        }
        long n = launchUi("slow stage " + stamp, Form.of(LONG).value("SLEEP_SECONDS", 1, "100"));
        try {
            List<Long> seen = new ArrayList<>();
            StageCell slow = null;
            Instant until = Instant.now().plusSeconds(150);
            while (slow == null) {
                assertThat(Instant.now()).as("no slow mark; durations seen %s", seen).isBefore(until);
                tracker.pollNow(n);
                RunRecord r = store.runs(n).getFirst();
                assertThat(r.status()).as("run %s", r).isIn(RunStatus.PENDING, RunStatus.QUEUED, RunStatus.RUNNING);
                for (StageCell c : r.stages()) {
                    if (c.name().equals("Wait") && "IN_PROGRESS".equals(c.status())) {
                        if (seen.isEmpty() || seen.getLast() != c.durationMs()) {
                            seen.add(c.durationMs());
                        }
                        if (c.slow()) {
                            slow = c;
                        } else {
                            assertThat(c.durationMs()).as("not slow before median + 60 s").isLessThan(75_000);
                        }
                    }
                }
                JenkinsDirect.pause(2000);
            }
            assertThat(seen).as("the stored stage duration grows while the build runs").hasSizeGreaterThanOrEqualTo(3);
            assertThat(slow.medianMs()).isNotNull().isLessThan(30_000L);
            assertThat(slow.durationMs()).isGreaterThan(slow.medianMs() + 60_000);

            JsonNode g = agent.get("/batches/describe", "batch", n).result();
            JsonNode stage = g.path("runs").get(0).path("stages").get(0);
            assertThat(stage.path("name").asString()).isEqualTo("Wait");
            assertThat(stage.path("slow").asBoolean()).as(g.toString()).isTrue();
        } finally {
            stops.stop(n, confirmWithPassword());
            awaitFinished(n);
        }
    }

    /**
     * Stop batch stops the running build and removes the waiting ones from the Jenkins queue
     * ({@code demo/serial} runs one build at a time); no build of the batch starts afterwards, and a queue item that the
     * batch did not create is left alone.
     */
    @Test
    @Order(4)
    void stopBatchCancelsQueuedRunsAndStopsTheRunningBuild() {
        long foreign = JenkinsDirect.enqueueWithParameters(SERIAL, "SLEEP_SECONDS=7", 600);
        long n = -1;
        try {
            Form form = Form.of(SERIAL, SERIAL, SERIAL).value("SLEEP_SECONDS", 1, "120")
                    .override("SLEEP_SECONDS", 2, "121").override("SLEEP_SECONDS", 3, "122");
            n = launchUi("stop test " + stamp, form);
            // BatchLauncher sends the runs in parallel, so Jenkins may queue them in any order and any one of them may
            // get the executor first (integration/jenkins/API-NOTES.md, "Queue items while a build ... runs")
            List<RunRecord> before = awaitRuns(n, rs -> rs.stream().filter(r -> r.status() == RunStatus.RUNNING
                    && r.build() != null).count() == 1 && rs.stream().filter(r -> r.status() == RunStatus.QUEUED
                    && r.queueWhy() != null).count() == 2, Duration.ofMinutes(2), "one run running, two waiting");
            RunRecord first = before.stream().filter(r -> r.status() == RunStatus.RUNNING).findFirst().orElseThrow();
            List<RunRecord> waiting = before.stream().filter(r -> r.status() == RunStatus.QUEUED).toList();
            long running = first.build();
            long q2 = waiting.get(0).queueId();
            long q3 = waiting.get(1).queueId();
            assertThat(List.of(q2, q3)).doesNotContain(foreign);
            assertThat(JenkinsDirect.queuedIds()).contains(q2, q3, foreign);

            StopReport report = stops.stop(n, confirmWithPassword());
            assertThat(report.firstRequest()).isTrue();
            assertThat(report.stopRequested()).containsExactly(first.position());
            assertThat(report.cancelled()).containsExactlyInAnyOrder(waiting.get(0).position(), waiting.get(1).position());

            BatchRecord b = awaitFinished(n);
            assertThat(b.status()).isEqualTo(BatchStatus.ABORTED);
            List<RunRecord> after = store.runs(n);
            for (RunRecord r : after) {
                assertThat(r.status()).as("run %d", r.position())
                        .isEqualTo(r.position() == first.position() ? RunStatus.ABORTED : RunStatus.CANCELLED);
            }
            assertThat(JenkinsDirect.result(SERIAL, running)).isEqualTo("ABORTED");

            // nothing of the batch starts later; the foreign item is still waiting
            JenkinsDirect.pause(10_000);
            List<Long> queued = JenkinsDirect.queuedIds();
            assertThat(queued).doesNotContain(q2, q3).contains(foreign);
            assertThat(JenkinsDirect.nextBuildNumber(SERIAL)).isEqualTo(running + 1);
            assertThat(JenkinsDirect.buildQueueIds(SERIAL).values()).doesNotContain(q2, q3);
        } finally {
            JenkinsDirect.cancelQueueItem(foreign);
            if (n > 0 && store.batch(n).map(x -> x.finished() == null).orElse(false)) {
                stops.stop(n, confirmWithPassword());
            }
        }
    }

    /**
     * After the default, the choices, an added and a removed parameter change in Jenkins, the rerun reports every kind
     * of change (decision H11), refuses to launch while an old choice is gone, and launches with the old values where
     * they are still valid.
     */
    @Test
    @Order(5)
    void rerunReportsEveryParameterChangeAndKeepsValidOldValues() {
        String greeting = "drift-" + stamp;
        Form form = Form.of(DRIFT, DRIFT).value("GREETING", 1, greeting).value("TARGET", 1, "staging")
                .override("TARGET", 2, "prod").value("OLD", 1, "old-sent").value("FLAG", 1, "true");
        long source = launchUi("drift source " + stamp, form);
        assertThat(awaitFinished(source).status()).isEqualTo(BatchStatus.SUCCESS);

        JenkinsDirect.script(DRIFT_CHANGE);
        try {
            RerunService.RerunSelection selection = reruns.select(source, RerunKind.CHANGES, null);
            DriftReport drift = reruns.currentDrift(selection);
            assertThat(drift.isEmpty()).isFalse();
            assertThat(drift.blocksLaunch()).isTrue();

            DriftCheck.RunDrift run1 = drift.run(1).orElseThrow();
            DriftCheck.RunDrift run2 = drift.run(2).orElseThrow();
            assertThat(run1.fate()).isEqualTo(DriftCheck.Fate.OK);
            assertThat(kind(run1, "GREETING")).isEqualTo(DriftCheck.Kind.DEFAULT_CHANGED);
            assertThat(run1.changesOf("GREETING").getFirst().caption()).contains("howdy", "hello");
            assertThat(kind(run1, "TARGET")).isEqualTo(DriftCheck.Kind.CHOICES_CHANGED_LOST);
            assertThat(run1.changesOf("TARGET").getFirst().caption()).contains("staging", "no longer a choice");
            assertThat(kind(run1, "OLD")).isEqualTo(DriftCheck.Kind.REMOVED);
            assertThat(run1.changesOf("OLD").getFirst().caption()).contains("Removed in Jenkins", "old-sent");
            assertThat(kind(run1, "ADDED_LATER")).isEqualTo(DriftCheck.Kind.ADDED);
            assertThat(run1.changesOf("FLAG")).isEmpty();
            assertThat(run1.proposed()).containsEntry("GREETING", greeting).containsEntry("FLAG", "true")
                    .containsEntry("ADDED_LATER", "fresh").doesNotContainKey("OLD").doesNotContainKey("TARGET");

            assertThat(kind(run2, "TARGET")).isEqualTo(DriftCheck.Kind.CHOICES_CHANGED_KEPT);
            DriftCheck.ParamChange choices = run2.changesOf("TARGET").getFirst();
            assertThat(choices.choicesAdded()).containsExactly("qa");
            assertThat(choices.choicesRemoved()).containsExactly("staging");
            assertThat(run2.proposed()).containsEntry("TARGET", "prod").containsEntry("GREETING", greeting);

            // the form starts with the proposals; the lost choice must be picked before anything is launched
            LaunchForms.Prepared prepared = forms.prepare(selection.jobs());
            Map<Integer, Map<String, String>> proposed = new LinkedHashMap<>();
            for (int i = 0; i < drift.runs().size(); i++) {
                proposed.put(i + 1, drift.runs().get(i).proposed());
            }
            Form rerun = new Form(prepared, LaunchForms.prefill(prepared.form(), proposed));
            assertThatThrownBy(() -> forms.plan(prepared, rerun.values(), ""))
                    .isInstanceOf(LaunchForms.InvalidValuesException.class);
            rerun.override("TARGET", 1, "qa");
            LaunchPlan plan = forms.plan(prepared, rerun.values(), "");
            LaunchPlan rerunPlan = new LaunchPlan(plan.name(), plan.runs(), source, RerunKind.CHANGES, null, null);
            long n = launches.launchFromUi(rerunPlan, confirmWithPassword(), LaunchNote.rerun(RerunService.note(drift,
                    RerunKind.CHANGES, selection.positions(), rerunPlan, List.of())));

            BatchRecord b = awaitFinished(n);
            assertThat(b.status()).isEqualTo(BatchStatus.SUCCESS);
            assertThat(b.rerunOf()).isEqualTo(source);
            List<RunRecord> runs = store.runs(n);
            Map<String, String> p1 = JenkinsDirect.buildParameters(DRIFT, runs.get(0).build());
            Map<String, String> p2 = JenkinsDirect.buildParameters(DRIFT, runs.get(1).build());
            assertThat(p1).containsEntry("GREETING", greeting).containsEntry("TARGET", "qa").containsEntry("FLAG", "true")
                    .containsEntry("ADDED_LATER", "fresh").doesNotContainKey("OLD");
            assertThat(p2).containsEntry("GREETING", greeting).containsEntry("TARGET", "prod")
                    .containsEntry("ADDED_LATER", "fresh").doesNotContainKey("OLD");
        } finally {
            JenkinsDirect.script(DRIFT_RESTORE);
        }
        assertThat(JenkinsDirect.json(JenkinsDirect.jobPath(DRIFT) + "/api/json?"
                + JenkinsDirect.tree("property[parameterDefinitions[name]]")).toString())
                .contains("\"OLD\"").doesNotContain("ADDED_LATER");
    }

    /**
     * Archive layout with Jenkins build numbers, the same {@code relativePath} of two runs kept apart, a
     * limit overflow listed in {@code manifest.txt}, and the big log complete.
     */
    @Test
    @Order(6)
    void archiveKeepsRunsApartListsSkippedFilesAndHasCompleteLogs() throws Exception {
        SelectionTable table = archives.table(mixedBatch);
        assertThat(table.column(1).build()).isEqualTo((int) freestyleBuild1);
        assertThat(table.column(2).build()).isEqualTo((int) freestyleBuild2);
        assertThat(table.column(1).available()).isTrue();
        assertThat(table.paths()).contains("out/result.txt", "out/nested/data.bin", "build/app.txt");

        BatchRecord mixed = store.batch(mixedBatch).orElseThrow();
        Zip zip = archive(mixedBatch, everything(table, 4));
        String root = ArchiveService.rootName(mixed) + "/";
        String fs1 = root + "demo__freestyle-batch/#" + freestyleBuild1 + "/";
        String fs2 = root + "demo__freestyle-batch/#" + freestyleBuild2 + "/";
        String ps = root + "demo__pipeline-stages/#" + pipelineBuild + "/";
        assertThat(zip.result.aborted()).isFalse();
        assertThat(zip.entries.keySet()).allMatch(name -> name.startsWith(root) && !name.contains(".."))
                .contains(fs1 + "console.log", fs1 + "artifacts/out/result.txt", fs1 + "artifacts/out/nested/data.bin",
                        fs2 + "console.log", fs2 + "artifacts/out/result.txt", ps + "console.log",
                        ps + "artifacts/build/app.txt");
        assertThat(zip.text(fs1 + "artifacts/out/result.txt")).contains("greeting=" + greetingA)
                .contains("build=" + freestyleBuild1);
        assertThat(zip.text(fs2 + "artifacts/out/result.txt")).contains("greeting=" + greetingB)
                .contains("build=" + freestyleBuild2);
        assertThat(zip.entries.get(fs1 + "artifacts/out/nested/data.bin")).isEqualTo(dataBin());
        assertThat(zip.entries.get(fs1 + "console.log"))
                .isEqualTo(JenkinsDirect.consoleText(FREESTYLE, freestyleBuild1));
        assertThat(zip.lastName()).isEqualTo(root + "manifest.txt");
        String manifest = zip.text(root + "manifest.txt");
        assertThat(manifest).contains("Batch #" + mixedBatch, "demo__freestyle-batch/#" + freestyleBuild1
                + "/artifacts/out/result.txt", "no build in Jenkins");

        // a batch with the 1 MiB log of big-log after a small freestyle run
        Form form = Form.of(FREESTYLE, BIG_LOG).value("SIZE_MB", 2, "1");
        long n = launchUi("archive " + stamp, form);
        assertThat(awaitFinished(n).status()).isEqualTo(BatchStatus.SUCCESS);
        List<RunRecord> runs = store.runs(n);
        long bigBuild = runs.get(1).build();
        String bigLog = ArchiveService.rootName(store.batch(n).orElseThrow()) + "/demo__big-log/#" + bigBuild
                + "/console.log";
        SelectionTable t2 = archives.table(n);

        Zip complete = archive(n, everything(t2, 2));
        byte[] expected = JenkinsDirect.consoleText(BIG_LOG, bigBuild);
        assertThat(expected.length).isGreaterThan(1_000_000);
        assertThat(complete.entries.get(bigLog)).as("the complete big log").isEqualTo(expected);

        Limits saved = gw.admin.view().limits();
        try {
            gw.limits(withArchiveMaxBytes(saved, Limits.MIB));
            Zip limited = archive(n, everything(t2, 2));
            assertThat(limited.result.aborted()).isFalse();
            assertThat(limited.result.skipped()).containsKey(ArchiveResult.SkipReason.ARCHIVE_LIMIT);
            assertThat(limited.entries).doesNotContainKey(bigLog);
            assertThat(limited.text(ArchiveService.rootName(store.batch(n).orElseThrow()) + "/manifest.txt"))
                    .containsPattern("demo__big-log/#" + bigBuild + "/console\\.log\\s+archive size limit");
        } finally {
            gw.limits(saved);
        }
    }

    /**
     * An agent with trigger rights on part of the jobs gets FORBIDDEN naming a draft, nothing reaches
     * Jenkins, and the draft is launched from the admin UI with the master password.
     */
    @Test
    @Order(7)
    void agentWithoutAllTriggerRightsGetsADraftThatTheUiLaunches() {
        gw.rules(AllowRule.of(FREESTYLE, true, true, false), AllowRule.of(PIPELINE, true, false, false));
        long nextFreestyle = JenkinsDirect.nextBuildNumber(FREESTYLE);
        long nextPipeline = JenkinsDirect.nextBuildNumber(PIPELINE);
        String greeting = "draft-" + stamp;

        AgentClient.Resp r = agent.post("/batches/create", Map.of("name", "agent draft " + stamp, "runs", List.of(
                Map.of("job", FREESTYLE, "parameters", Map.of("GREETING", greeting)), Map.of("job", PIPELINE))));
        JsonNode error = r.error("FORBIDDEN");
        Matcher m = DRAFT_NUMBER.matcher(error.path("message").asString());
        assertThat(m.find()).as(error.toString()).isTrue();
        long draft = Long.parseLong(m.group(1));
        assertThat(error.path("hint").asString()).contains("#" + draft);

        // no request reached Jenkins: no build, no queue item
        assertThat(JenkinsDirect.nextBuildNumber(FREESTYLE)).isEqualTo(nextFreestyle);
        assertThat(JenkinsDirect.nextBuildNumber(PIPELINE)).isEqualTo(nextPipeline);
        assertThat(JenkinsDirect.queuedTaskUrls()).noneMatch(u -> u.contains("/job/freestyle-batch/")
                || u.contains("/job/pipeline-stages/"));
        BatchRecord stored = store.batch(draft).orElseThrow();
        assertThat(stored.isDraft()).isTrue();
        assertThat(stored.fromAgent()).isTrue();
        assertThat(store.runs(draft)).allMatch(run -> !run.sent());
        assertThat(agent.get("/batches/describe", "batch", draft).result().path("status").asString()).isEqualTo("DRAFT");

        // the administrator launches it with the master password
        DraftService.Outcome outcome = drafts.launchOnce(draft, confirmWithPassword());
        assertThat(outcome).isEqualTo(new DraftService.Launched(draft));
        BatchRecord b = awaitFinished(draft);
        assertThat(b.status()).isEqualTo(BatchStatus.SUCCESS);
        assertThat(b.confirmedBy()).isEqualTo(Confirmation.PASSWORD.label());
        List<RunRecord> runs = store.runs(draft);
        assertThat(JenkinsDirect.buildParameters(FREESTYLE, runs.get(0).build())).containsEntry("GREETING", greeting);
        assertThat(runs.get(1).build()).isNotNull();
    }

    /** The agent cannot see a UI batch with a job outside its allowlist; the answer equals "no such batch". */
    @Test
    @Order(8)
    void agentCannotSeeABatchWithAJobOutsideItsAllowlist() {
        gw.rules(AllowRule.of(FREESTYLE, true, true, true));
        long unknown = 9_000_000L;

        AgentClient.Resp hidden = agent.get("/batches/describe", "batch", mixedBatch);
        AgentClient.Resp missing = agent.get("/batches/describe", "batch", unknown);
        assertSameRefusal(hidden, missing);

        AgentClient.Resp hiddenArchive = agent.get("/batches/archive", "batch", mixedBatch);
        AgentClient.Resp missingArchive = agent.get("/batches/archive", "batch", unknown);
        assertSameRefusal(hiddenArchive, missingArchive);

        JsonNode list = agent.get("/batches", "limit", 500).result().path("batches");
        List<Long> numbers = new ArrayList<>();
        list.forEach(x -> numbers.add(x.path("batch").asLong()));
        assertThat(numbers).doesNotContain(mixedBatch);

        // a batch of allowed jobs only is visible
        long visible = launchUi("visible " + stamp, Form.of(FREESTYLE));
        assertThat(agent.get("/batches/describe", "batch", visible).status()).isEqualTo(200);
        awaitFinished(visible);
        JsonNode again = agent.get("/batches", "limit", 500).result().path("batches");
        List<Long> after = new ArrayList<>();
        again.forEach(x -> after.add(x.path("batch").asLong()));
        assertThat(after).contains(visible).doesNotContain(mixedBatch);
    }

    /**
     * The stop race measured live (decision H7, H9): many short freestyle builds that run one at a time, stopped about a
     * second after the launch. Jenkins answers 500 to a cancel of an item that has just left the queue; such a run is
     * normally stopped as a build in the same pass, and otherwise (its build did not appear within the bounded re-read)
     * by the next tracking pass; every cancel goes out before any build is stopped. What is asserted is what the code
     * guarantees: every build of the batch either started before the stop was requested (it may have ended normally or
     * been aborted) or got its stop; a build that started during the stop and was stopped in the same pass either was
     * aborted or ended before the stop returned; only a run that the stop left to tracking may have a build that
     * started or ended later; nothing of the batch is in the queue or running once the batch is finished; every
     * cancel and stop is marked as sent once, before its request, and a later pass sends nothing more.
     */
    @Test
    @Order(9)
    void aStopDuringShortBuildsLeavesNoBuildOfTheBatchRunningOrStartingLater() {
        int runs = Limits.DEFAULT_MAX_BATCH_RUNS;
        String[] jobs = new String[runs];
        Arrays.fill(jobs, FREESTYLE);
        Form form = Form.of(jobs).value("GREETING", 1, "race-" + stamp + "-1");
        for (int p = 2; p <= runs; p++) {
            form.override("GREETING", p, "race-" + stamp + "-" + p); // distinct values: Jenkins merges none of them
        }
        long next = JenkinsDirect.nextBuildNumber(FREESTYLE);
        Instant launched = Instant.now();
        long n = launchUi("stop race " + stamp, form);
        // the items wait out Jenkins' quiet period; stop half a second after the first build started
        while (JenkinsDirect.nextBuildNumber(FREESTYLE) == next) {
            assertThat(Instant.now()).as("no build of batch #%d started", n).isBefore(launched.plusSeconds(60));
            JenkinsDirect.pause(50);
        }
        JenkinsDirect.pause(500);

        StopReport report = stops.stop(n, confirmWithPassword());
        Instant stopReturned = Instant.now();
        Instant stopRequested = store.batch(n).orElseThrow().stopRequested();
        assertThat(report.firstRequest()).isTrue();
        Map<Integer, RunRecord> atReturn = new LinkedHashMap<>();
        store.runs(n).forEach(r -> atReturn.put(r.position(), r));
        for (int p : report.stillTracked()) {
            // left to tracking only after its one cancel went out (Jenkins had not created its build yet)
            assertThat(atReturn.get(p).cancelSent()).as("run %d left to tracking without its cancel", p).isTrue();
        }

        BatchRecord b = awaitFinished(n);
        assertThat(b.status()).isEqualTo(BatchStatus.ABORTED);
        JenkinsDirect.pause(5_000);

        List<RunRecord> after = store.runs(n);
        assertThat(after).as("every run is final").allMatch(r -> r.status().terminal());
        Map<Long, Integer> positionByQueueId = new LinkedHashMap<>();
        after.forEach(r -> positionByQueueId.put(r.queueId(), r.position()));
        assertThat(JenkinsDirect.queuedIds()).as("queue after the stop").doesNotContainAnyElementsOf(positionByQueueId.keySet());
        int startedDuringStop = 0;
        int endedBeforeTheStopReachedThem = 0;
        int leftToTracking = report.stillTracked().size();
        int batchBuilds = 0;
        for (Map.Entry<Long, Long> e : JenkinsDirect.buildQueueIds(FREESTYLE).entrySet()) {
            Integer position = positionByQueueId.get(e.getValue());
            if (e.getKey() < next || position == null) {
                continue;
            }
            batchBuilds++;
            JsonNode build = JenkinsDirect.json(JenkinsDirect.jobPath(FREESTYLE) + "/" + e.getKey() + "/api/json?"
                    + JenkinsDirect.tree("timestamp,duration,result,building"));
            Instant started = Instant.ofEpochMilli(build.path("timestamp").asLong());
            Instant ended = started.plusMillis(build.path("duration").asLong());
            String result = build.path("result").asString();
            RunRecord run = after.get(position - 1);
            assertThat(build.path("building").asBoolean()).as("build #%d still running", e.getKey()).isFalse();
            assertThat(run.build()).as("run %d follows build #%d", position, e.getKey()).isEqualTo(e.getKey().intValue());
            if (started.isBefore(stopRequested)) {
                continue; // started before the stop: it may have ended normally or been aborted
            }
            startedDuringStop++;
            assertThat(run.cancelSent()).as("run %d (build #%d) got no cancel", position, e.getKey()).isTrue();
            assertThat(run.stopSent()).as("run %d (build #%d) left the queue during the stop and got no stop", position,
                    e.getKey()).isTrue();
            if (report.stillTracked().contains(position)) {
                continue; // stopped by a later tracking pass: it may have started or ended after the stop returned
            }
            assertThat(started).as("build #%d (run %d) started after the stop returned", e.getKey(), position)
                    .isBefore(stopReturned);
            if (!"ABORTED".equals(result)) {
                endedBeforeTheStopReachedThem++;
                assertThat(ended).as("build #%d (run %d) ended %s after the stop returned", e.getKey(), position, result)
                        .isBeforeOrEqualTo(stopReturned);
            }
        }
        // a further pass over the finished batch sends nothing: the stored marks are final
        tracker.pollNow(n);
        assertThat(store.runs(n)).as("unchanged by a further pass").isEqualTo(after);
        String counts = String.format("batch #%d: %d builds, %d started during the stop, %d of them ended before the "
                + "stop reached them, %d left to tracking; %s", n, batchBuilds, startedDuringStop,
                endedBeforeTheStopReachedThem, leftToTracking, report.summary());
        assertThat(batchBuilds).as("builds of the batch (%s)", counts).isBetween(1, runs);
        assertThat(endedBeforeTheStopReachedThem).as(counts).isLessThanOrEqualTo(startedDuringStop);
    }

    // ================================================================================================ helpers

    static final String DRIFT_CHANGE = """
            import hudson.model.*
            import jenkins.model.Jenkins
            def job = Jenkins.get().getItemByFullName('demo/drift-params', FreeStyleProject)
            job.removeProperty(ParametersDefinitionProperty)
            job.addProperty(new ParametersDefinitionProperty([
                    new StringParameterDefinition('GREETING', 'howdy', 'Greeting word'),
                    new ChoiceParameterDefinition('TARGET', ['dev', 'prod', 'qa'] as String[], 'Deployment target'),
                    new BooleanParameterDefinition('FLAG', false, 'A boolean flag'),
                    new StringParameterDefinition('ADDED_LATER', 'fresh', 'A parameter added after the first batch'),
            ]))
            job.save()
            println 'jgw-ok'
            """;

    /** The definitions of {@code jgw-provision.groovy}. */
    static final String DRIFT_RESTORE = """
            import hudson.model.*
            import jenkins.model.Jenkins
            def job = Jenkins.get().getItemByFullName('demo/drift-params', FreeStyleProject)
            job.removeProperty(ParametersDefinitionProperty)
            job.addProperty(new ParametersDefinitionProperty([
                    new StringParameterDefinition('GREETING', 'hello', 'Greeting word'),
                    new ChoiceParameterDefinition('TARGET', ['dev', 'staging', 'prod'] as String[], 'Deployment target'),
                    new StringParameterDefinition('OLD', 'old-default', 'A parameter that the tests remove'),
                    new BooleanParameterDefinition('FLAG', false, 'A boolean flag'),
            ]))
            job.save()
            println 'jgw-ok'
            """;

    /** What {@code LaunchConfirmation} does with a typed master password: the vault checks it. */
    static Actor.Ui confirmWithPassword() {
        gw.admin.verifyMasterPassword(GatewayInstance.pw());
        return new Actor.Ui(Confirmation.PASSWORD);
    }

    static long launchUi(String name, Form form) {
        LaunchPlan plan = forms.plan(form.prepared, form.values(), name);
        return launches.launchFromUi(plan, confirmWithPassword());
    }

    static BatchRecord awaitFinished(long batch) {
        Instant until = Instant.now().plus(FINISH);
        while (true) {
            tracker.pollNow(batch);
            BatchRecord b = store.batch(batch).orElseThrow();
            if (b.finished() != null) {
                return b;
            }
            assertThat(Instant.now()).as("batch #%d did not finish: %s", batch, store.runs(batch)).isBefore(until);
            JenkinsDirect.pause(1000);
        }
    }

    static List<RunRecord> awaitRuns(long batch, Predicate<List<RunRecord>> condition, Duration timeout, String what) {
        Instant until = Instant.now().plus(timeout);
        while (true) {
            tracker.pollNow(batch);
            List<RunRecord> runs = store.runs(batch);
            if (condition.test(runs)) {
                return runs;
            }
            assertThat(Instant.now()).as("batch #%d: %s; runs %s", batch, what, runs).isBefore(until);
            JenkinsDirect.pause(1000);
        }
    }

    static JobBrowser.Row row(JobBrowser.FolderView view, String fullName) {
        return view.rows().stream().filter(r -> r.item().fullName().fullName().equals(fullName)).findFirst()
                .orElseThrow(() -> new AssertionError(fullName + " not listed"));
    }

    static DriftCheck.Kind kind(DriftCheck.RunDrift run, String parameter) {
        List<DriftCheck.ParamChange> changes = run.changesOf(parameter);
        assertThat(changes).as("%s of run %d: %s", parameter, run.position(), run.changes()).hasSize(1);
        return changes.getFirst().kind();
    }

    static void assertSameRefusal(AgentClient.Resp hidden, AgentClient.Resp missing) {
        assertThat(hidden.status()).as(hidden.toString()).isEqualTo(404).isEqualTo(missing.status());
        JsonNode h = hidden.error("NOT_FOUND");
        JsonNode m = missing.error("NOT_FOUND");
        for (String field : List.of("code", "message", "field", "hint")) {
            assertThat(h.path(field)).as("%s of %s vs %s", field, hidden, missing).isEqualTo(m.path(field));
        }
    }

    static Selection everything(SelectionTable table, int runs) {
        List<Selection.Pick> picks = new ArrayList<>();
        for (int p = 1; p <= runs; p++) {
            picks.add(new Selection.Pick(p, true, table.paths()));
        }
        return new Selection(picks);
    }

    static Zip archive(long batch, Selection selection) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ArchiveResult result = archives.write(batch, selection, out, ArchiveService.DownloadSlot.ACQUIRE);
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(out.toByteArray()))) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                assertThat(entries).as("duplicate entry %s", e.getName()).doesNotContainKey(e.getName());
                entries.put(e.getName(), zin.readAllBytes());
            }
        }
        return new Zip(result, entries);
    }

    /** {@code out/nested/data.bin}: 0x00..0xFF repeated 16 times. */
    static byte[] dataBin() {
        byte[] b = new byte[4096];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) (i % 256);
        }
        return b;
    }

    static Limits withArchiveMaxBytes(Limits l, long archiveMaxBytes) {
        return new Limits(l.connectTimeoutSeconds(), l.operationTimeoutSeconds(), l.triggersPerHour(),
                l.stopsPerHour(), l.maxConcurrentOperations(), l.maxConcurrentDownloads(), l.logChunkBytes(),
                l.logScanBytes(), l.artifactMaxBytes(), l.artifactDownloadTimeoutSeconds(), l.pageSize(),
                l.maxBatchRuns(), l.draftsPerToken(), archiveMaxBytes, l.archiveDownloadTimeoutSeconds());
    }

    /** An unpacked archive. */
    record Zip(ArchiveResult result, Map<String, byte[]> entries) {
        String text(String name) {
            byte[] b = entries.get(name);
            assertThat(b).as("entry %s in %s", name, entries.keySet()).isNotNull();
            return new String(b, StandardCharsets.UTF_8);
        }

        String lastName() {
            return new ArrayList<>(entries.keySet()).getLast();
        }
    }

    /** The launch form as the admin UI posts it: field values by field id and per-run overrides. */
    static final class Form {
        final LaunchForms.Prepared prepared;
        final Map<String, String> fields;
        final Map<String, Map<Integer, String>> overrides = new LinkedHashMap<>();

        Form(LaunchForms.Prepared prepared, ParameterMerge.FormValues start) {
            this.prepared = prepared;
            this.fields = new LinkedHashMap<>(start.fields());
            start.overrides().forEach((k, v) -> overrides.put(k, new LinkedHashMap<>(v)));
        }

        /** The form of these jobs, read from Jenkins, with the initial values (the Jenkins defaults). */
        static Form of(String... jobs) {
            LaunchForms.Prepared p = forms.prepare(Arrays.stream(jobs).map(JobName::parse).toList());
            return new Form(p, ParameterMerge.initialValues(p.form()));
        }

        ParameterMerge.Field field(String parameter, int position) {
            return prepared.form().fields().stream().filter(f -> f.def().name().equals(parameter)
                    && f.runs().stream().anyMatch(r -> r.position() == position)).findFirst()
                    .orElseThrow(() -> new AssertionError("no field " + parameter + " for run " + position));
        }

        /** Sets the value of the field that covers run {@code position}. */
        Form value(String parameter, int position, String value) {
            fields.put(field(parameter, position).id(), value);
            return this;
        }

        /** Sets a per-run value. */
        Form override(String parameter, int position, String value) {
            overrides.computeIfAbsent(field(parameter, position).id(), k -> new LinkedHashMap<>()).put(position, value);
            return this;
        }

        ParameterMerge.FormValues values() {
            return new ParameterMerge.FormValues(fields, overrides);
        }
    }
}
