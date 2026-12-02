package io.jgw.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import io.jgw.core.ArtifactStream;
import io.jgw.core.BuildInfo;
import io.jgw.core.CancellationToken;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JenkinsCall;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.JenkinsPort;
import io.jgw.core.JobDefinition;
import io.jgw.core.JobIndex;
import io.jgw.core.JobItem;
import io.jgw.core.JobName;
import io.jgw.core.JournalEntry;
import io.jgw.core.Limits;
import io.jgw.core.LogStream;
import io.jgw.core.MutationOutcome;
import io.jgw.core.MutationTracker;
import io.jgw.core.PolicySnapshot;
import io.jgw.core.QueueItemState;
import io.jgw.core.SecretScanner;
import io.jgw.core.StageInfo;
import io.jgw.core.StageLog;
import io.jgw.core.TriggerOutcome;
import io.jgw.core.TriggerParameters;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/**
 * {@link ArchiveService} with a fake Jenkins port: the archive layout, the manifest written last, merged runs in one
 * folder, artifacts requested only from Jenkins' own list of the same build, unsafe paths, the size limits ("first
 * hit wins" before a file, abort while streaming a file of unknown size), logs with secrets left out, the time limit,
 * a vault lock, the download slot, builds gone from Jenkins, the selection table and the journal record.
 */
class ArchiveServiceTest {

    static final String TOKEN = "11aabbccddeeff00112233445566778899";
    static final Instant NOW = Instant.parse("2030-01-02T03:04:05.678Z");

    @TempDir
    Path dir;

    final FakePort port = new FakePort();
    final RecordingGate gate = new RecordingGate();
    final AtomicReference<Limits> limits = new AtomicReference<>(Limits.defaults());
    final AtomicReference<Instant> deadline = new AtomicReference<>();
    final CancellationToken cancellation = new CancellationToken();
    final List<JournalEntry> journal = new CopyOnWriteArrayList<>();
    BatchStore store;
    ArchiveService service;
    BatchJournal batchJournal;

    @BeforeEach
    void setUp() {
        store = new BatchStore(dir, new BatchTestSupport.Keys());
        service = new ArchiveService(store, port,
                () -> new PolicySnapshot(1, Set.of(), io.jgw.core.Allowlist.empty(), limits.get()),
                (snapshot, budget) -> call(snapshot, budget), () -> gate, Clock.fixed(NOW, ZoneOffset.UTC));
        StaticListableBeanFactory beans = new StaticListableBeanFactory(Map.of("sink", (BatchJournal.Sink) journal::add));
        batchJournal = new BatchJournal(store, beans.getBeanProvider(BatchJournal.Sink.class));
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    private JenkinsCall call(PolicySnapshot snapshot, Duration budget) {
        port.budgets.add(budget);
        JenkinsEndpoint endpoint = new JenkinsEndpoint(URI.create("http://127.0.0.1:1/"), "gateway-test",
                TOKEN.toCharArray(), null, true);
        Instant d = deadline.get() != null ? deadline.get() : Instant.now().plus(budget);
        return new JenkinsCall(endpoint, snapshot.limits(), new SecretScanner(List.of(TOKEN.toCharArray()), List.of()),
                d, cancellation, new MutationTracker());
    }

    private static Limits limits(long artifactMax, long archiveMax) {
        Limits d = Limits.defaults();
        return new Limits(d.connectTimeoutSeconds(), d.operationTimeoutSeconds(), d.triggersPerHour(), d.stopsPerHour(),
                d.maxConcurrentOperations(), d.maxConcurrentDownloads(), d.logChunkBytes(), d.logScanBytes(),
                artifactMax, d.artifactDownloadTimeoutSeconds(), d.pageSize(), d.maxBatchRuns(), d.draftsPerToken(),
                archiveMax, d.archiveDownloadTimeoutSeconds());
    }

    // ------------------------------------------------------------------------------- fixtures

    /** A launched batch named {@code name}; {@code builds[i]} is the build of run i+1 (0: no build). */
    private long batch(String name, Object... jobAndBuild) {
        List<NewRun> runs = new ArrayList<>();
        for (int i = 0; i < jobAndBuild.length; i += 2) {
            runs.add(BatchTestSupport.run((String) jobAndBuild[i], "dev"));
        }
        long n = store.insertBatch(BatchTestSupport.launched(name), runs);
        for (int i = 0; i < jobAndBuild.length; i += 2) {
            int build = (Integer) jobAndBuild[i + 1];
            if (build > 0) {
                setBuild(n, i / 2 + 1, build, null);
            }
        }
        return n;
    }

    private void setBuild(long n, int position, int build, Integer mergedWith) {
        assertThat(store.markSending(n, position)).isTrue();
        long queueId = mergedWith == null ? 100 + position : 100 + mergedWith;
        store.updateRun(run(n, position).update().status(RunStatus.QUEUED).queueId(queueId).mergedWith(mergedWith)
                .queued(BatchTestSupport.T0).build());
        store.updateRun(run(n, position).update().status(RunStatus.SUCCESS).build(build)
                .started(BatchTestSupport.T0).finished(BatchTestSupport.T0.plusSeconds(60)).build());
    }

    private RunRecord run(long n, int position) {
        return store.runs(n).stream().filter(r -> r.position() == position).findFirst().orElseThrow();
    }

    /** The zip entries in order, name to content. */
    private static LinkedHashMap<String, byte[]> unzip(byte[] zip) throws IOException {
        LinkedHashMap<String, byte[]> out = new LinkedHashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip), StandardCharsets.UTF_8)) {
            ZipEntry e;
            while ((e = in.getNextEntry()) != null) {
                out.put(e.getName(), in.readAllBytes());
            }
        }
        return out;
    }

    private static String text(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    private record Written(ArchiveResult result, LinkedHashMap<String, byte[]> entries, byte[] raw) {
        String manifest() {
            return entries.entrySet().stream().filter(e -> e.getKey().endsWith("/manifest.txt"))
                    .map(e -> text(e.getValue())).findFirst().orElseThrow();
        }
    }

    private Written write(long n, Selection s) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ArchiveResult r = service.write(n, s, out, ArchiveService.DownloadSlot.ACQUIRE);
        return new Written(r, unzip(out.toByteArray()), out.toByteArray());
    }

    private static Selection pick(int position, boolean log, String... artifacts) {
        return new Selection(List.of(new Selection.Pick(position, log, List.of(artifacts))));
    }

    // ------------------------------------------------------------------------------- layout

    @Test
    void theArchiveHasOneRootFolderAndTheManifestLast() throws IOException {
        long n = batch("Nightly 2030-01-01T23:54:00", "team/app", 41, "team/lib", 7);
        port.build("team/app", 41).log("app log\n").artifact("out/app.jar", "jar-bytes").artifact("reports/x.xml", "x");
        port.build("team/lib", 7).log("lib log\n").artifact("out/app.jar", "other-jar");

        Written w = write(n, new Selection(List.of(new Selection.Pick(1, true, List.of("out/app.jar", "reports/x.xml")),
                new Selection.Pick(2, true, List.of("out/app.jar")))));

        String root = "batch-" + n + "_Nightly_2030-01-01T23-54-00/";
        assertThat(w.entries().keySet()).containsExactly(
                root + "team__app/#41/console.log",
                root + "team__app/#41/artifacts/out/app.jar",
                root + "team__app/#41/artifacts/reports/x.xml",
                root + "team__lib/#7/console.log",
                root + "team__lib/#7/artifacts/out/app.jar",
                root + "manifest.txt");
        assertThat(text(w.entries().get(root + "team__app/#41/artifacts/out/app.jar"))).isEqualTo("jar-bytes");
        assertThat(text(w.entries().get(root + "team__lib/#7/artifacts/out/app.jar")))
                .as("the same relativePath of two runs is not overwritten").isEqualTo("other-jar");
        assertThat(text(w.entries().get(root + "team__lib/#7/console.log"))).isEqualTo("lib log\n");
        assertThat(w.manifest()).isEqualTo("Batch #" + n + ": Nightly 2030-01-01T23:54:00\n"
                + "Downloaded: 2030-01-02T03:04:05Z (UTC)\n\n"
                + "Files (5):\n"
                + "  team__app/#41/console.log\t8 bytes\n"
                + "  team__app/#41/artifacts/out/app.jar\t9 bytes\n"
                + "  team__app/#41/artifacts/reports/x.xml\t1 bytes\n"
                + "  team__lib/#7/console.log\t8 bytes\n"
                + "  team__lib/#7/artifacts/out/app.jar\t9 bytes\n\n"
                + "Skipped (0):\n  (none)\n");
        assertThat(w.result()).isEqualTo(new ArchiveResult(5, 35, Map.of(), false, null, null));
        assertThat(port.budgets).containsExactly(Limits.defaults().archiveDownloadTimeout());
        assertThat(port.mutations()).isEmpty();
    }

    @Test
    void mergedRunsShareTheFolderOfTheirBuild() throws IOException {
        long n = batch("m", "team/app", 41, "team/app", 0);
        setBuild(n, 2, 41, 1);
        port.build("team/app", 41).log("log").artifact("a.txt", "a");

        Written w = write(n, new Selection(List.of(new Selection.Pick(1, true, List.of()),
                new Selection.Pick(2, true, List.of("a.txt")))));

        assertThat(w.entries().keySet()).containsExactly("batch-" + n + "_m/team__app/#41/console.log",
                "batch-" + n + "_m/team__app/#41/artifacts/a.txt", "batch-" + n + "_m/manifest.txt");
        assertThat(port.calls.stream().filter(c -> c.startsWith("console")).count()).as("two passes, once").isEqualTo(2);
    }

    @Test
    void runsWithoutBuildAreListedAsSkipped() throws IOException {
        long n = batch("b", "team/app", 41, "team/new", 0);
        port.build("team/app", 41).log("log");

        Written w = write(n, Selection.uniform(true, List.of("x.bin"), List.of(1, 2)));

        assertThat(w.manifest()).contains("run 2 (team/new)/console.log\tno build in Jenkins")
                .contains("run 2 (team/new)/artifacts/x.bin\tno build in Jenkins")
                .contains("team__app/#41/artifacts/x.bin\tnot an artifact of this build");
        assertThat(w.result().skipped()).containsEntry(ArchiveResult.SkipReason.NO_BUILD, 2)
                .containsEntry(ArchiveResult.SkipReason.NOT_IN_BUILD, 1);
        assertThat(port.calls).noneMatch(c -> c.contains("team/new"));
    }

    // ------------------------------------------------------------------------------- invariant 8

    @Test
    void onlyPathsFromJenkinsListOfTheSameBuildAreRequested() throws IOException {
        long n = batch("b", "team/app", 41, "team/lib", 7);
        port.build("team/app", 41).log("l").artifact("only/app.txt", "a");
        port.build("team/lib", 7).log("l").artifact("only/lib.txt", "b");

        Written w = write(n, new Selection(List.of(
                new Selection.Pick(1, false, List.of("only/lib.txt", "../../../etc/passwd", "only/app.txt")))));

        assertThat(port.calls).filteredOn(c -> c.startsWith("open "))
                .containsExactly("open team/app#41 only/app.txt");
        assertThat(w.result().skipped()).containsEntry(ArchiveResult.SkipReason.NOT_IN_BUILD, 2);
        assertThat(w.entries().keySet()).noneMatch(k -> k.contains("passwd") || k.contains("lib.txt"));
    }

    @Test
    void unsafePathsFromJenkinsAreSkippedWithoutRequest() throws IOException {
        List<String> unsafe = List.of("../escape.txt", "a/../../b", "/abs.txt", "a//b", "./a", "C:/win.txt",
                "a\\..\\b", "line\nbreak", "bidi\u202Etxt.exe", "a/./b", "tail/");
        long n = batch("b", "team/app", 41);
        FakePort.Build b = port.build("team/app", 41).log("l").artifact("ok/fine.txt", "ok");
        unsafe.forEach(p -> b.artifact(p, "evil"));

        List<String> wanted = new ArrayList<>(unsafe);
        wanted.add("ok/fine.txt");
        Written w = write(n, pick(1, false, wanted.toArray(String[]::new)));

        assertThat(port.calls).filteredOn(c -> c.startsWith("open ")).containsExactly("open team/app#41 ok/fine.txt");
        assertThat(w.result().skipped()).containsEntry(ArchiveResult.SkipReason.UNSAFE_PATH, unsafe.size());
        String root = "batch-" + n + "_b/";
        assertThat(w.entries().keySet()).allMatch(k -> k.startsWith(root) && !k.contains("..") && !k.contains("\\"));
        assertThat(w.manifest()).contains("line?break\tunsafe path").contains("bidi?txt.exe\tunsafe path")
                .doesNotContain("\u202E");
    }

    @Test
    void namesAreSafe() {
        assertThat(ArchiveService.safeName("Nightly 2030-01-01T23:54:00")).isEqualTo("Nightly_2030-01-01T23-54-00");
        assertThat(ArchiveService.safeName("../../x/\u0000\u202Eé")).isEqualTo(".._.._x____");
        assertThat(ArchiveService.safeName("")).isEqualTo("batch");
        assertThat(ArchiveService.safeName("a".repeat(500))).hasSize(ArchiveService.MAX_SAFE_NAME);
        assertThat(ArchiveService.jobFolder(JobName.parse("team/sub/app"))).isEqualTo("team__sub__app");
        assertThat(ArchiveService.jobFolder(JobName.parse("team/a:b*c"))).isEqualTo("team__a_b_c");
        assertThat(ArchiveService.safePath("a/b.txt")).isTrue();
        assertThat(ArchiveService.safePath("a b/c:d.txt")).as("colon after the first segment").isTrue();
        assertThat(ArchiveService.safePath("..")).isFalse();
        assertThat(ArchiveService.safePath("")).isFalse();
        assertThat(ArchiveService.safePath("c:x")).isFalse();
        assertThat(ArchiveService.printable("a\tb\u2028c")).isEqualTo("a?b?c");
    }

    // ------------------------------------------------------------------------------- limits

    @Test
    void aKnownSizeOverALimitIsSkippedAndTheSmallerLimitIsNamed() throws IOException {
        limits.set(limits(Limits.MIB, 2 * Limits.MIB + 5));
        long n = batch("b", "team/app", 41);
        port.build("team/app", 41).log("0123456789")
                .artifact("big.bin", new byte[Limits.MIB + 1])
                .artifact("one.bin", new byte[Limits.MIB])
                .artifact("two.bin", new byte[Limits.MIB])
                .artifact("small.bin", new byte[1]);

        Written w = write(n, pick(1, true, "big.bin", "one.bin", "two.bin", "small.bin"));

        // log 10 + one.bin 1 MiB; two.bin (1 MiB) > what is left (1 MiB - 5): the archive limit is hit first
        assertThat(w.manifest()).contains("artifacts/big.bin\tartifact size limit")
                .contains("artifacts/two.bin\tarchive size limit")
                .contains("artifacts/small.bin\t1 bytes");
        assertThat(w.result().skipped()).containsOnly(Map.entry(ArchiveResult.SkipReason.ARTIFACT_LIMIT, 1),
                Map.entry(ArchiveResult.SkipReason.ARCHIVE_LIMIT, 1));
        assertThat(w.result().bytes()).isEqualTo(10 + Limits.MIB + 1);
        assertThat(port.fullyRead).doesNotContain("big.bin", "two.bin");
    }

    @Test
    void anUnknownSizeOverTheLimitAbortsWithoutManifest() throws IOException {
        limits.set(limits(Limits.MIB, 16 * Limits.MIB));
        long n = batch("b", "team/app", 41);
        port.build("team/app", 41).log("log").artifact("stream.bin", new byte[Limits.MIB + 1]).unknownLength("stream.bin");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThatThrownBy(() -> service.write(n, pick(1, true, "stream.bin"), out, ArchiveService.DownloadSlot.ACQUIRE))
                .isInstanceOfSatisfying(ArchiveService.Aborted.class, a -> {
                    assertThat(a.result().aborted()).isTrue();
                    assertThat(a.result().abortCode()).isEqualTo(ErrorCode.LIMIT_EXCEEDED);
                    assertThat(a.result().abortReason()).contains("artifact size limit");
                });
        assertThat(text(out.toByteArray())).doesNotContain("manifest.txt");
        assertThat(port.closed).contains("stream.bin");
        assertThat(gate.active).hasValue(0);
    }

    @Test
    void anUnknownSizeWithinTheLimitIsWritten() throws IOException {
        long n = batch("b", "team/app", 41);
        port.build("team/app", 41).artifact("s.bin", "streamed").unknownLength("s.bin");
        Written w = write(n, pick(1, false, "s.bin"));
        assertThat(w.manifest()).contains("artifacts/s.bin\t8 bytes");
    }

    @Test
    void anIncompleteTransferAborts() {
        long n = batch("b", "team/app", 41);
        port.build("team/app", 41).artifact("short.bin", "abc").declaredLength("short.bin", 10);
        assertThatThrownBy(() -> service.write(n, pick(1, false, "short.bin"), new ByteArrayOutputStream(),
                ArchiveService.DownloadSlot.ACQUIRE))
                .isInstanceOfSatisfying(ArchiveService.Aborted.class,
                        a -> assertThat(a.result().abortCode()).isEqualTo(ErrorCode.UPSTREAM_ERROR));
    }

    @Test
    void aLogLargerThanWhatIsLeftIsSkipped() throws IOException {
        limits.set(limits(Limits.MIB, Limits.MIB));
        long n = batch("b", "team/app", 41, "team/lib", 7);
        port.build("team/app", 41).artifact("a.bin", new byte[Limits.MIB - 5]);
        port.build("team/lib", 7).log("0123456789");

        Written w = write(n, new Selection(List.of(new Selection.Pick(1, false, List.of("a.bin")),
                new Selection.Pick(2, true, List.of()))));

        assertThat(w.manifest()).contains("team__lib/#7/console.log\tarchive size limit");
        assertThat(port.calls).filteredOn(c -> c.equals("console team/lib#7")).hasSize(1);
    }

    @Test
    void theTimeLimitAbortsTheDownload() {
        deadline.set(Instant.now().minusSeconds(1));
        long n = batch("b", "team/app", 41);
        port.build("team/app", 41).log("log");
        assertThatThrownBy(() -> service.write(n, pick(1, true), new ByteArrayOutputStream(),
                ArchiveService.DownloadSlot.ACQUIRE))
                .isInstanceOfSatisfying(ArchiveService.Aborted.class,
                        a -> assertThat(a.result().abortCode()).isEqualTo(ErrorCode.TIMEOUT));
        assertThat(port.calls).isEmpty();
    }

    @Test
    void aVaultLockAbortsTheDownload() {
        long n = batch("b", "team/app", 41, "team/lib", 7);
        port.build("team/app", 41).log("log");
        port.build("team/lib", 7).log("log");
        port.onConsole = () -> cancellation.cancel(ErrorCode.VAULT_LOCKED);
        assertThatThrownBy(() -> service.write(n, Selection.uniform(true, List.of(), List.of(1, 2)),
                new ByteArrayOutputStream(), ArchiveService.DownloadSlot.ACQUIRE))
                .isInstanceOfSatisfying(ArchiveService.Aborted.class,
                        a -> assertThat(a.result().abortCode()).isEqualTo(ErrorCode.VAULT_LOCKED));
        assertThat(port.calls).noneMatch(c -> c.contains("team/lib"));
    }

    // ------------------------------------------------------------------------------- secrets (invariant 9)

    @Test
    void aLogWithASecretIsLeftOutWithoutDetails() throws IOException {
        long n = batch("b", "team/app", 41, "team/lib", 7);
        port.build("team/app", 41).log("x".repeat(200_000) + "token " + TOKEN + " end").artifact("a.txt", "a");
        port.build("team/lib", 7).log("clean");

        Written w = write(n, Selection.uniform(true, List.of("a.txt"), List.of(1, 2)));

        assertThat(w.manifest()).contains("team__app/#41/console.log\tsecret detected")
                .contains("team__lib/#7/console.log\t5 bytes");
        assertThat(text(w.raw())).doesNotContain(TOKEN);
        assertThat(w.entries().keySet()).noneMatch(k -> k.endsWith("team__app/#41/console.log"));
        assertThat(w.entries().keySet()).anyMatch(k -> k.endsWith("team__app/#41/artifacts/a.txt"));
        assertThat(w.result().skipped()).containsOnly(Map.entry(ArchiveResult.SkipReason.SECRET, 1),
                Map.entry(ArchiveResult.SkipReason.NOT_IN_BUILD, 1)); // team/lib has no a.txt
        assertThat(port.calls).filteredOn(c -> c.equals("console team/app#41")).as("no second pass").hasSize(1);
    }

    @Test
    void aSecretReportedByThePortIsLeftOut() throws IOException {
        long n = batch("b", "team/app", 41);
        port.build("team/app", 41).log("abc").secretOnRead();
        Written w = write(n, pick(1, true));
        assertThat(w.manifest()).contains("console.log\tsecret detected");
    }

    @Test
    void aSecretThatAppearsInTheSecondReadAbortsAndIsNotWritten() {
        long n = batch("b", "team/app", 41);
        port.build("team/app", 41).log("clean part 1 " + "y".repeat(40)).secondLog("clean part 1 " + TOKEN);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThatThrownBy(() -> service.write(n, pick(1, true), out, ArchiveService.DownloadSlot.ACQUIRE))
                .isInstanceOfSatisfying(ArchiveService.Aborted.class,
                        a -> assertThat(a.result().abortCode()).isEqualTo(ErrorCode.UPSTREAM_ERROR));
        assertThat(text(out.toByteArray())).doesNotContain(TOKEN).doesNotContain("manifest.txt");
    }

    @Test
    void secretsInNamesNeverReachTheArchiveOrTheManifest() throws IOException {
        long n = batch("nightly " + TOKEN, "team/app", 41);
        port.build("team/app", 41).log("log").artifact("out/" + TOKEN + ".txt", "x").artifact("ok.txt", "y");

        Written w = write(n, pick(1, true, "out/" + TOKEN + ".txt", "ok.txt"));

        assertThat(w.entries().keySet()).as("the batch name is left out of the folder name")
                .allMatch(k -> k.startsWith("batch-" + n + "/"))
                .containsExactly("batch-" + n + "/team__app/#41/console.log",
                        "batch-" + n + "/team__app/#41/artifacts/ok.txt", "batch-" + n + "/manifest.txt");
        assertThat(text(w.raw())).doesNotContain(TOKEN);
        assertThat(w.manifest()).doesNotContain(TOKEN)
                .startsWith("Batch #" + n + ": " + ArchiveService.NAME_WITHHELD + "\n")
                .contains("  " + ArchiveService.NAME_WITHHELD + "\tsecret detected\n")
                .contains("team__app/#41/artifacts/ok.txt\t1 bytes");
        assertThat(w.result().skipped()).containsOnly(Map.entry(ArchiveResult.SkipReason.SECRET, 1));
        assertThat(port.calls).as("an artifact whose name holds a secret is never requested")
                .noneMatch(c -> c.contains(TOKEN));
        assertThat(ArchiveService.fileName(store.batch(n).orElseThrow(), new SecretScanner(
                List.of(TOKEN.toCharArray()), List.of()))).isEqualTo("batch-" + n + ".zip");
    }

    @Test
    void disabledLogsAndArtifactsAreListedAndNeverRequested() throws IOException {
        long n = batch("b", "team/app", 41);
        port.build("team/app", 41).log("log").artifact("a.txt", "a");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ArchiveResult r = service.write(store.authenticatedBatch(n).orElseThrow(), pick(1, true, "a.txt"), out,
                ArchiveService.DownloadSlot.HELD_BY_CALLER, false, false);
        Written w = new Written(r, unzip(out.toByteArray()), out.toByteArray());
        assertThat(w.entries().keySet()).containsExactly("batch-" + n + "_b/manifest.txt");
        assertThat(w.manifest()).contains("run 1 (team/app)/console.log\tlogs.get is disabled for the agent")
                .contains("run 1 (team/app)/artifacts/a.txt\tartifacts.download is disabled for the agent");
        assertThat(r.skipped()).containsOnly(Map.entry(ArchiveResult.SkipReason.LOGS_DISABLED, 1),
                Map.entry(ArchiveResult.SkipReason.ARTIFACTS_DISABLED, 1));
        assertThat(port.calls).isEmpty();
    }

    @Test
    void artifactsAreNotScanned() throws IOException {
        long n = batch("b", "team/app", 41);
        port.build("team/app", 41).artifact("bin.dat", "contains " + TOKEN);
        Written w = write(n, pick(1, false, "bin.dat"));
        assertThat(w.entries().keySet()).anyMatch(k -> k.endsWith("artifacts/bin.dat"));
    }

    @Test
    void aGrowingLogIsCutAtTheCountedLength() throws IOException {
        long n = batch("b", "team/app", 41);
        port.build("team/app", 41).log("first").secondLog("first and more");
        Written w = write(n, pick(1, true));
        assertThat(text(w.entries().get("batch-" + n + "_b/team__app/#41/console.log"))).isEqualTo("first");
    }

    @Test
    void ofARunningBuildTheEndOfTheLogIsHeldBackAndAFinishedOneIsComplete() throws IOException {
        long n = batch("b", "team/app", 41, "team/lib", 7);
        String safe = "compiling\n".repeat(20) + "TOKEN=";
        int hold = new SecretScanner(List.of(TOKEN.toCharArray()), List.of()).holdBackBytes();
        String finished = "lib log\nlast line without newline " + TOKEN.substring(0, 20);
        for (int k = 1; k < TOKEN.length(); k++) {
            port.builds.clear(); // fresh read counters
            port.build("team/app", 41).log(safe + TOKEN.substring(0, k)).secondLog(safe + TOKEN + "\nmore\n").running();
            port.build("team/lib", 7).log(finished);
            Written w = write(n, new Selection(List.of(new Selection.Pick(1, true, List.of()),
                    new Selection.Pick(2, true, List.of()))));
            byte[] running = w.entries().get("batch-" + n + "_b/team__app/#41/console.log");
            assertThat(running).as("cut after " + k).hasSize(safe.length() + k - hold);
            assertThat(safe).as("cut after " + k).startsWith(text(running));
            assertThat(text(w.entries().get("batch-" + n + "_b/team__lib/#7/console.log"))).isEqualTo(finished);
            assertThat(w.manifest()).contains("team__app/#41/console.log\t" + running.length + " bytes");
        }
    }

    @Test
    void aRunningLogShorterThanTheHoldBackIsAnEmptyFile() throws IOException {
        long n = batch("b", "team/app", 41);
        port.build("team/app", 41).log("tick").running();
        Written w = write(n, pick(1, true));
        assertThat(w.entries().get("batch-" + n + "_b/team__app/#41/console.log")).isEmpty();
        assertThat(port.builds.get("team/app#41").consoleReads.get()).as("no second read").isEqualTo(1);
    }

    // ------------------------------------------------------------------------------- gone builds

    @Test
    void aBuildGoneFromJenkinsIsMarkedAndSkipped() throws IOException {
        long n = batch("b", "team/app", 41, "team/lib", 7);
        port.build("team/lib", 7).log("l");

        Written w = write(n, Selection.uniform(true, List.of(), List.of(1, 2)));

        assertThat(w.manifest()).contains("team__app/#41/console.log\tno longer in Jenkins");
        assertThat(run(n, 1).buildGone()).isTrue();
        assertThat(run(n, 2).buildGone()).isFalse();

        port.calls.clear();
        Written again = write(n, Selection.uniform(true, List.of("x"), List.of(1)));
        assertThat(again.manifest()).contains("run 1 (team/app)/console.log\tno longer in Jenkins");
        assertThat(port.calls).as("a gone build is not asked again").isEmpty();
        assertThat(service.table(n).column(1).state()).isEqualTo(SelectionTable.State.GONE);
    }

    @Test
    void anEmptyArtifactListMarksTheBuildGone() throws IOException {
        long n = batch("b", "team/app", 41);
        Written w = write(n, pick(1, true, "a.txt"));
        assertThat(w.result().skipped()).containsExactly(Map.entry(ArchiveResult.SkipReason.GONE, 2));
        assertThat(run(n, 1).buildGone()).isTrue();
        assertThat(port.calls).containsExactly("artifacts team/app#41");
    }

    @Test
    void otherJenkinsErrorsSkipTheFileAsError() throws IOException {
        long n = batch("b", "team/app", 41);
        port.build("team/app", 41).log("l").artifact("a.txt", "a").failOpen("a.txt");
        Written w = write(n, pick(1, true, "a.txt"));
        assertThat(w.manifest()).contains("artifacts/a.txt\terror");
        assertThat(w.manifest()).doesNotContain("503").doesNotContain("127.0.0.1");
        assertThat(run(n, 1).buildGone()).isFalse();
    }

    // ------------------------------------------------------------------------------- slots and refusals

    @Test
    void theUiTakesOneDownloadSlotAndTheAgentPathNone() throws IOException {
        long n = batch("b", "team/app", 41);
        port.build("team/app", 41).log("l");
        write(n, pick(1, true));
        assertThat(gate.downloads).hasValue(1);
        assertThat(gate.active).hasValue(0);

        service.write(n, pick(1, true), new ByteArrayOutputStream(), ArchiveService.DownloadSlot.HELD_BY_CALLER);
        assertThat(gate.downloads).hasValue(1);
        assertThat(gate.acquired).hasValue(1);
    }

    @Test
    void aBatchThatFailsTheIntegrityCheckIsRefusedWithoutAnyJenkinsRequest() throws Exception {
        long n = batch("b", "team/app", 41, "team/lib", 7);
        port.build("team/app", 41).log("l").artifact("a.txt", "a");
        // decision H10: an edited job name is not trusted, so its build is never asked for
        BatchTestSupport.sql(dir, "UPDATE batch_run SET job = 'team/lib' WHERE batch = " + n + " AND position = 1");
        assertThatThrownBy(() -> service.table(n)).isInstanceOfSatisfying(GatewayException.class, e -> {
            assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
            assertThat(e.getMessage()).isEqualTo(ArchiveService.DAMAGED);
        });
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (ArchiveService.DownloadSlot rule : ArchiveService.DownloadSlot.values()) {
            assertThatThrownBy(() -> service.write(n, pick(1, true, "a.txt"), out, rule))
                    .isInstanceOfSatisfying(GatewayException.class,
                            e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT));
        }
        assertThat(out.size()).isZero();
        assertThat(port.calls).isEmpty();
        assertThat(gate.acquired).hasValue(0);
        assertThat(gate.downloads).hasValue(0);
    }

    /**
     * The archive is written from the one read made when it starts: an edit of the batch file after that (here while
     * the first log is being read, and before every later store call) changes neither which builds are read nor the
     * names in the archive.
     */
    @Test
    void anEditAfterTheStartOfADownloadDoesNotChangeWhichJobsAreRead() throws Exception {
        long n = batch("b", "team/app", 41, "team/lib", 7);
        port.build("team/app", 41).log("app log\n");
        port.build("team/lib", 7).log("lib log\n");
        port.build("team/hidden", 7).log("hidden log\n");
        Runnable forge = () -> {
            try {
                BatchTestSupport.sql(dir, "UPDATE batch_run SET job = 'team/hidden' WHERE batch = " + n
                        + " AND position = 2");
            } catch (java.sql.SQLException e) {
                throw new IllegalStateException(e);
            }
        };
        port.onConsole = forge;
        try {
            // the agent's form: the read checked by the caller is the one written
            BatchStore.AuthenticatedBatch read = store.authenticatedBatch(n).orElseThrow();
            store.beforeEachTransaction(forge);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            service.write(read, new Selection(List.of(new Selection.Pick(1, true, List.of()),
                    new Selection.Pick(2, true, List.of()))), out, ArchiveService.DownloadSlot.ACQUIRE, true, true);
            assertThat(unzip(out.toByteArray()).keySet()).containsExactly("batch-" + n + "_b/team__app/#41/console.log",
                    "batch-" + n + "_b/team__lib/#7/console.log", "batch-" + n + "_b/manifest.txt");
            assertThat(port.calls).filteredOn(c -> !c.startsWith("artifacts"))
                    .containsExactly("console team/app#41", "console team/app#41", "console team/lib#7",
                            "console team/lib#7");
            assertThat(port.calls).noneMatch(c -> c.contains("team/hidden"));
        } finally {
            store.beforeEachTransaction(null);
            port.onConsole = null;
        }

        // the file now holds the edited row: the admin UI's download refuses the batch before any request
        port.calls.clear();
        assertThatThrownBy(() -> service.table(n)).isInstanceOfSatisfying(GatewayException.class,
                e -> assertThat(e.getMessage()).isEqualTo(ArchiveService.DAMAGED));
        assertThat(port.calls).isEmpty();
    }

    /** The admin UI writes the archive from the read its selection table was built from. */
    @Test
    void theAdminArchiveIsWrittenFromTheReadOfItsSelectionTable() throws Exception {
        long n = batch("b", "team/app", 41);
        port.build("team/app", 41).log("app log\n");
        port.build("team/hidden", 41).log("hidden log\n");
        SelectionTable table = service.table(n);
        BatchTestSupport.sql(dir, "UPDATE batch_run SET job = 'team/hidden' WHERE batch = " + n);
        port.calls.clear();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        service.write(table, pick(1, true), out, ArchiveService.DownloadSlot.ACQUIRE);
        assertThat(port.calls).containsExactly("console team/app#41", "console team/app#41");
        assertThat(unzip(out.toByteArray()).keySet()).contains("batch-" + n + "_b/team__app/#41/console.log");
    }

    @Test
    void noFreeSlotRefusesBeforeAnyByte() {
        long n = batch("b", "team/app", 41);
        gate.refuse = true;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThatThrownBy(() -> service.write(n, pick(1, true), out, ArchiveService.DownloadSlot.ACQUIRE))
                .isInstanceOfSatisfying(GatewayException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.RATE_LIMITED));
        assertThat(out.size()).isZero();
        assertThat(port.calls).isEmpty();
    }

    @Test
    void invalidRequestsAreRefusedBeforeAnyByte() {
        long n = batch("b", "team/app", 41);
        long draft = store.insertBatch(BatchTestSupport.draft("d", BatchTestSupport.TOKEN_ID),
                List.of(BatchTestSupport.draftRun("team/app")));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThatThrownBy(() -> service.write(999, pick(1, true), out, ArchiveService.DownloadSlot.ACQUIRE))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND));
        assertThatThrownBy(() -> service.write(draft, pick(1, true), out, ArchiveService.DownloadSlot.ACQUIRE))
                .isInstanceOfSatisfying(GatewayException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT));
        assertThatThrownBy(() -> service.write(n, new Selection(List.of()), out, ArchiveService.DownloadSlot.ACQUIRE))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.field()).isEqualTo("selection"));
        assertThatThrownBy(() -> service.write(n, pick(2, true), out, ArchiveService.DownloadSlot.ACQUIRE))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.field()).isEqualTo("run"));
        assertThatThrownBy(() -> service.table(draft)).isInstanceOf(GatewayException.class);
        assertThat(out.size()).isZero();
        assertThat(port.calls).isEmpty();
        assertThat(gate.acquired).hasValue(0);
    }

    @Test
    void aClosedBrowserConnectionAborts() {
        long n = batch("b", "team/app", 41);
        port.build("team/app", 41).log("l".repeat(100_000));
        OutputStream broken = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("Broken pipe");
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                throw new IOException("Broken pipe");
            }
        };
        assertThatThrownBy(() -> service.write(n, pick(1, true), broken, ArchiveService.DownloadSlot.ACQUIRE))
                .isInstanceOfSatisfying(ArchiveService.Aborted.class,
                        a -> assertThat(a.result().abortReason()).contains("browser"));
        assertThat(gate.active).hasValue(0);
    }

    // ------------------------------------------------------------------------------- table

    @Test
    void theTableHasEveryRunAndTheUnionOfPaths() {
        long n = batch("b", "team/app", 41, "team/lib", 7, "team/new", 0, "team/app", 0);
        setBuild(n, 4, 41, 1);
        port.build("team/app", 41).artifact("z.txt", "z").artifact("a/b.txt", "b");
        port.build("team/lib", 7).artifact("a/b.txt", "b2");

        SelectionTable t = service.table(n);

        assertThat(t.paths()).containsExactly("a/b.txt", "z.txt");
        assertThat(t.columns()).extracting(SelectionTable.Column::position).containsExactly(1, 2, 3);
        assertThat(t.column(1).mergedPositions()).containsExactly(4);
        assertThat(t.column(1).has("z.txt")).isTrue();
        assertThat(t.column(2).has("z.txt")).isFalse();
        assertThat(t.column(3).state()).isEqualTo(SelectionTable.State.NO_BUILD);
        assertThat(t.hasAvailable()).isTrue();
        assertThat(t.fingerprint()).isEqualTo(SelectionTable.fingerprint(List.of("a/b.txt", "z.txt")))
                .isNotEqualTo(SelectionTable.fingerprint(List.of("a/b.txt")))
                .isNotEqualTo(SelectionTable.fingerprint(List.of("a/b.txtz.txt")));
        assertThat(gate.acquired).hasValue(1);
        assertThat(gate.downloads).hasValue(0);
        assertThat(port.calls).containsExactlyInAnyOrder("artifacts team/app#41", "artifacts team/lib#7");
    }

    @Test
    void anUnreadableListLeavesOnlyTheLog() {
        long n = batch("b", "team/app", 41);
        port.build("team/app", 41).artifact("a.txt", "a").failList();
        SelectionTable t = service.table(n);
        assertThat(t.column(1).available()).isTrue();
        assertThat(t.column(1).artifactsListed()).isFalse();
        assertThat(t.paths()).isEmpty();
    }

    // ------------------------------------------------------------------------------- journal

    @Test
    void oneJournalRecordPerDownload() throws IOException {
        long n = batch("b", "team/app", 41);
        port.build("team/app", 41).log("x " + TOKEN).artifact("a.txt", "abc");
        Written w = write(n, pick(1, true, "a.txt", "missing.txt"));
        batchJournal.downloaded(store.batch(n).orElseThrow(), w.result(), System.nanoTime());

        assertThat(journal).hasSize(1);
        JournalEntry e = journal.getFirst();
        assertThat(e.operation()).isEqualTo(BatchJournal.DOWNLOAD);
        assertThat(e.source()).isEqualTo(JournalEntry.SOURCE_UI);
        assertThat(e.batch()).isEqualTo(n);
        assertThat(e.status()).isNull();
        JsonNode d = JsonMapper.builder().build().readTree(e.sensitive().document());
        assertThat(d.get("files").asInt()).isEqualTo(1);
        assertThat(d.get("bytes").asLong()).isEqualTo(3);
        assertThat(d.get("skipped").get("secret detected").asInt()).isEqualTo(1);
        assertThat(d.get("skipped").get("not an artifact of this build").asInt()).isEqualTo(1);
        assertThat(d.get("aborted").asBoolean()).isFalse();
        assertThat(e.sensitive().document()).doesNotContain(TOKEN);

        batchJournal.downloaded(store.batch(n).orElseThrow(), new ArchiveResult(0, 0, Map.of(), true,
                ErrorCode.TIMEOUT, "The archive download time limit was reached."), System.nanoTime());
        assertThat(journal.get(1).status()).isEqualTo(ErrorCode.TIMEOUT);
        assertThat(journal.get(1).error()).contains("time limit");
    }

    // ------------------------------------------------------------------------------- fakes

    /** Counts slots; download slots separately. */
    static final class RecordingGate implements io.jgw.core.ConcurrencyGate {
        final AtomicInteger active = new AtomicInteger();
        final AtomicInteger acquired = new AtomicInteger();
        final AtomicInteger downloads = new AtomicInteger();
        volatile boolean refuse;

        @Override
        public Slot acquire(boolean download, Limits limits, Duration maxWait) {
            if (refuse) {
                throw new GatewayException(ErrorCode.RATE_LIMITED, "Too many concurrent downloads (limit 2).", null, null);
            }
            acquired.incrementAndGet();
            if (download) {
                downloads.incrementAndGet();
            }
            active.incrementAndGet();
            AtomicInteger once = new AtomicInteger();
            return () -> {
                if (once.getAndIncrement() == 0) {
                    active.decrementAndGet();
                }
            };
        }
    }

    /** Builds with logs and artifacts; every call is recorded. */
    static final class FakePort implements JenkinsPort {
        final Map<String, Build> builds = new ConcurrentHashMap<>();
        final List<String> calls = new CopyOnWriteArrayList<>();
        final List<Duration> budgets = new CopyOnWriteArrayList<>();
        final List<String> fullyRead = new CopyOnWriteArrayList<>();
        final List<String> closed = new CopyOnWriteArrayList<>();
        volatile Runnable onConsole;

        static final class Build {
            String log;
            String secondLog;
            boolean secretOnRead;
            boolean running;
            boolean failList;
            final Map<String, byte[]> artifacts = new LinkedHashMap<>();
            final Map<String, Long> lengths = new LinkedHashMap<>();
            final Set<String> failOpen = ConcurrentHashMap.newKeySet();
            final AtomicInteger consoleReads = new AtomicInteger();

            Build log(String text) {
                log = text;
                return this;
            }

            Build secondLog(String text) {
                secondLog = text;
                return this;
            }

            /** Jenkins reports the log as still being written. */
            Build running() {
                running = true;
                return this;
            }

            Build secretOnRead() {
                secretOnRead = true;
                return this;
            }

            Build failList() {
                failList = true;
                return this;
            }

            Build artifact(String path, String content) {
                return artifact(path, content.getBytes(StandardCharsets.UTF_8));
            }

            Build artifact(String path, byte[] content) {
                artifacts.put(path, content);
                return this;
            }

            Build unknownLength(String path) {
                lengths.put(path, -1L);
                return this;
            }

            Build declaredLength(String path, long length) {
                lengths.put(path, length);
                return this;
            }

            Build failOpen(String path) {
                failOpen.add(path);
                return this;
            }
        }

        Build build(String job, int number) {
            return builds.computeIfAbsent(job + "#" + number, k -> new Build());
        }

        List<String> mutations() {
            return calls.stream().filter(c -> c.startsWith("trigger") || c.startsWith("stop") || c.startsWith("cancel"))
                    .toList();
        }

        private InputStream tracked(String path, byte[] content) {
            return new ByteArrayInputStream(content) {
                @Override
                public synchronized int read(byte[] b, int off, int len) {
                    int n = super.read(b, off, len);
                    if (n == -1) {
                        fullyRead.add(path);
                    }
                    return n;
                }

                @Override
                public void close() {
                    closed.add(path);
                }
            };
        }

        @Override
        public Optional<List<String>> artifacts(JenkinsCall c, JobName job, int number) {
            calls.add("artifacts " + job.fullName() + "#" + number);
            Build b = builds.get(job.fullName() + "#" + number);
            if (b != null && b.failList) {
                throw new GatewayException(ErrorCode.UPSTREAM_ERROR, "Jenkins answered with HTTP 503.", null, null);
            }
            return b == null ? Optional.empty() : Optional.of(List.copyOf(b.artifacts.keySet()));
        }

        @Override
        public ArtifactStream openArtifact(JenkinsCall c, JobName job, int number, String relativePath) {
            calls.add("open " + job.fullName() + "#" + number + " " + relativePath);
            Build b = builds.get(job.fullName() + "#" + number);
            if (b == null || !b.artifacts.containsKey(relativePath)) {
                throw new GatewayException(ErrorCode.NOT_FOUND, "Not found.", null, null);
            }
            if (b.failOpen.contains(relativePath)) {
                throw new GatewayException(ErrorCode.UPSTREAM_ERROR, "Jenkins answered with HTTP 503.", null, null);
            }
            byte[] content = b.artifacts.get(relativePath);
            long length = b.lengths.getOrDefault(relativePath, (long) content.length);
            return new ArtifactStream(length, tracked(relativePath, content));
        }

        @Override
        public LogStream openConsole(JenkinsCall c, JobName job, int number) {
            calls.add("console " + job.fullName() + "#" + number);
            if (onConsole != null) {
                onConsole.run();
            }
            Build b = builds.get(job.fullName() + "#" + number);
            if (b == null || b.log == null) {
                throw new GatewayException(ErrorCode.NOT_FOUND, "Not found.", null, null);
            }
            int read = b.consoleReads.incrementAndGet();
            String text = read > 1 && b.secondLog != null ? b.secondLog : b.log;
            InputStream in = new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
            if (b.secretOnRead) {
                in = new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw new LogStream.SecretFound();
                    }
                };
            }
            return new LogStream(in, b.running);
        }

        @Override
        public QueueItemState queueItem(JenkinsCall c, long queueId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public OptionalInt buildByQueueId(JenkinsCall c, JobName job, long queueId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<BuildInfo> build(JenkinsCall c, JobName job, int number) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<List<StageInfo>> stages(JenkinsCall c, JobName job, int number) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Map<String, List<Long>> recentStageDurations(JenkinsCall c, JobName job, int completedRuns) {
            throw new UnsupportedOperationException();
        }

        @Override
        public MutationOutcome cancelQueueItem(JenkinsCall c, long queueId, JobName expectedJob) {
            calls.add("cancel " + queueId);
            throw new AssertionError("a download never cancels");
        }

        @Override
        public MutationOutcome stopBuild(JenkinsCall c, JobName job, int number) {
            calls.add("stop " + job.fullName());
            throw new AssertionError("a download never stops a build");
        }

        @Override
        public TriggerOutcome trigger(JenkinsCall c, JobName job, Map<String, String> values,
                                      Map<String, List<String>> constraintsOrNull, TriggerParameters.Mode mode,
                                      String fieldPrefix) {
            calls.add("trigger " + job.fullName());
            throw new AssertionError("a download never triggers");
        }

        @Override
        public List<JobItem> children(JenkinsCall c, Optional<JobName> folder) {
            throw new UnsupportedOperationException();
        }

        @Override
        public JobIndex index(JenkinsCall c) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<JobDefinition> definition(JenkinsCall c, JobName job) {
            throw new UnsupportedOperationException();
        }

        @Override
        public StageLog stageLog(JenkinsCall c, JobName job, int number, String nodeId, int maxBytes) {
            throw new UnsupportedOperationException();
        }
    }
}
