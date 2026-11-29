package io.jgw.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import io.jgw.core.JobKind;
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
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/**
 * {@link BatchLauncher}, {@link LaunchService} and {@link BatchJournal} with a fake Jenkins port: outcomes become run
 * statuses, nothing is sent for a run that is not PENDING, a run left PENDING is never sent later, Jenkins-merged runs
 * are linked, and the journal record carries the outcomes.
 */
class BatchLauncherTest {

    @TempDir
    java.nio.file.Path dir;

    final TriggerPort port = new TriggerPort();
    final JobBrowserTest.CountingGate gate = new JobBrowserTest.CountingGate();
    final List<JournalEntry> journal = new CopyOnWriteArrayList<>();
    final CancellationToken cancellation = new CancellationToken();
    final BatchTestSupport.Keys keys = new BatchTestSupport.Keys();
    BatchStore store;
    BatchLauncher launcher;
    LaunchService launches;

    @BeforeEach
    void setUp() {
        store = new BatchStore(dir, keys);
        launcher = newLauncher(p -> call());
        StaticListableBeanFactory beans = new StaticListableBeanFactory(Map.of("sink", (BatchJournal.Sink) journal::add));
        launches = new LaunchService(store, launcher, new BatchJournal(store, beans.getBeanProvider(BatchJournal.Sink.class)),
                () -> snapshot(), Clock.fixed(BatchTestSupport.T0, ZoneOffset.UTC));
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    private BatchLauncher newLauncher(Function<PolicySnapshot, JenkinsCall> calls) {
        return new BatchLauncher(store, port, BatchLauncherTest::snapshot, calls, () -> gate,
                Clock.fixed(BatchTestSupport.T0.plusSeconds(1), ZoneOffset.UTC));
    }

    static PolicySnapshot snapshot() {
        return PolicySnapshot.initial();
    }

    private JenkinsCall call() {
        JenkinsEndpoint endpoint = new JenkinsEndpoint(URI.create("http://127.0.0.1:1/"), "gateway-test",
                "11aabbccddeeff00112233445566778899".toCharArray(), null, true);
        return new JenkinsCall(endpoint, Limits.defaults(), SecretScanner.none(), Instant.now().plusSeconds(30),
                cancellation, new MutationTracker());
    }

    private static LaunchPlan.Run run(String job, Map<String, String> values) {
        return new LaunchPlan.Run(JobName.parse(job), JobKind.PIPELINE, values, BatchTestSupport.definitions(), null);
    }

    private long launch(LaunchPlan.Run... runs) throws Exception {
        long n = launches.launchFromUi(LaunchPlan.of("", List.of(runs)), new Actor.Ui(Confirmation.PASSWORD));
        launcher.awaitLaunched(n);
        return n;
    }

    private Map<Integer, RunRecord> runs(long n) {
        Map<Integer, RunRecord> m = new java.util.TreeMap<>();
        store.runs(n).forEach(r -> m.put(r.position(), r));
        return m;
    }

    @Test
    void outcomesBecomeRunStatusesAndTheJournalRecordCarriesThem() throws Exception {
        port.outcomes.put("team/ok", new TriggerOutcome.Queued(11, Map.of(), List.of()));
        port.outcomes.put("team/off", new TriggerOutcome.Skipped(TriggerOutcome.SkipReason.DISABLED));
        port.outcomes.put("team/slow", new TriggerOutcome.Unknown(Map.of(), List.of()));
        port.outcomes.put("team/bad", new TriggerOutcome.Refused(GatewayException.invalidArgument("runs[3].parameters.TARGET",
                "Value is not one of the choices of 'TARGET'.")));
        port.outcomes.put("team/err", new TriggerOutcome.Failed(new GatewayException(ErrorCode.UPSTREAM_ERROR,
                "Jenkins answered with HTTP 500.", null, null)));
        long n = launch(run("team/ok", Map.of("TARGET", "prod", "MESSAGE", "SECRET-VALUE-1")), run("team/off", Map.of()),
                run("team/slow", Map.of()), run("team/bad", Map.of()), run("team/err", Map.of()));

        Map<Integer, RunRecord> r = runs(n);
        assertThat(r.get(1).status()).isEqualTo(RunStatus.QUEUED);
        assertThat(r.get(1).queueId()).isEqualTo(11L);
        assertThat(r.get(2).status()).isEqualTo(RunStatus.SKIPPED);
        assertThat(r.get(2).reason()).isEqualTo("Disabled in Jenkins");
        assertThat(r.get(3).status()).isEqualTo(RunStatus.UNKNOWN);
        assertThat(r.get(4).status()).isEqualTo(RunStatus.ERROR);
        assertThat(r.get(4).reason()).startsWith("Not sent: ");
        assertThat(r.get(5).status()).isEqualTo(RunStatus.ERROR);
        assertThat(r.values()).allMatch(RunRecord::sent);
        // every run was sent with ALL_SUPPORTED and its own field prefix, exactly once
        assertThat(port.calls).hasSize(5);
        assertThat(port.calls).extracting(c -> c.mode).containsOnly(TriggerParameters.Mode.ALL_SUPPORTED);
        assertThat(port.calls).extracting(c -> c.prefix).contains("runs[0].parameters.", "runs[4].parameters.");
        assertThat(port.calls.stream().filter(c -> c.job.equals("team/ok")).findFirst().orElseThrow().values)
                .containsEntry("TARGET", "prod");
        assertThat(port.calls).allMatch(c -> c.constraints == null);
        assertThat(gate.active.get()).isZero();
        assertThat(store.batch(n).orElseThrow().status()).as("a queued run keeps the batch running").isEqualTo(BatchStatus.RUNNING);

        assertThat(journal).hasSize(1);
        JournalEntry e = journal.getFirst();
        assertThat(e.operation()).isEqualTo("batch.launch");
        assertThat(e.source()).isEqualTo("ui");
        assertThat(e.batch()).isEqualTo(n);
        assertThat(e.job()).isEqualTo("team_ok+4_" + java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
                .format(BatchTestSupport.T0.atZone(java.time.ZoneId.systemDefault())));
        assertThat(e.error()).as("values only in the encrypted details").isNull();
        assertThat(e.sensitive().document()).contains("\"confirmedBy\":\"password\"").contains("\"outcome\":\"QUEUED\"")
                .contains("\"queueId\":11").contains("SECRET-VALUE-1").contains("\"outcome\":\"SKIPPED\"");
        assertThat(e.toString()).doesNotContain("SECRET-VALUE-1");
    }

    @Test
    void aBatchWhoseRunsAreAllFinalGetsItsStatus() throws Exception {
        port.outcomes.put("team/off", new TriggerOutcome.Skipped(TriggerOutcome.SkipReason.DISABLED));
        long n = launch(run("team/off", Map.of()));
        BatchRecord b = store.batch(n).orElseThrow();
        assertThat(b.status()).isEqualTo(BatchStatus.FAILED);
        assertThat(b.finished()).isNotNull();
        assertThat(b.confirmedBy()).isEqualTo("password");
    }

    @Test
    void runsThatJenkinsMergedAreLinkedToTheFirst() throws Exception {
        port.outcomes.put("team/ok", new TriggerOutcome.Queued(7, Map.of(), List.of()));
        long n = launch(run("team/ok", Map.of()), run("team/ok", Map.of()));
        Map<Integer, RunRecord> r = runs(n);
        assertThat(r.get(1).mergedWith()).isNull();
        assertThat(r.get(2).mergedWith()).isEqualTo(1);
        assertThat(r.get(2).queueId()).isEqualTo(7L);
    }

    @Test
    void aBusyGateOrALockedVaultSendsNothing() throws Exception {
        gate.refuse = true;
        long n = launch(run("team/ok", Map.of()));
        assertThat(runs(n).get(1).status()).isEqualTo(RunStatus.ERROR);
        assertThat(runs(n).get(1).reason()).isEqualTo(BatchLauncher.NOT_SENT_BUSY);
        assertThat(runs(n).get(1).sent()).isFalse();
        gate.refuse = false;

        cancellation.cancel(); // the vault locked before the run was sent
        long m = launch(run("team/ok", Map.of()));
        assertThat(runs(m).get(1).status()).isEqualTo(RunStatus.ERROR);
        assertThat(runs(m).get(1).reason()).isEqualTo(BatchLauncher.NOT_SENT_LOCKED);
        assertThat(port.calls).isEmpty();
    }

    @Test
    void aRunLeftPendingIsNeverSentLater() throws Exception {
        // a batch left behind by a stopped gateway: one run marked as sent, one never sent
        long n = store.insertBatch(BatchTestSupport.launched("left"), List.of(BatchTestSupport.run("team/a", "dev"),
                BatchTestSupport.run("team/b", "dev")));
        assertThat(store.markSending(n, 1)).isTrue();
        BatchLauncher fresh = newLauncher(p -> call());
        fresh.recover();
        Map<Integer, RunRecord> r = runs(n);
        assertThat(r.get(1).status()).isEqualTo(RunStatus.UNKNOWN);
        assertThat(r.get(1).reason()).isEqualTo(BatchLauncher.MAYBE_SENT_STOPPED);
        assertThat(r.get(2).status()).isEqualTo(RunStatus.ERROR);
        assertThat(r.get(2).reason()).isEqualTo(BatchLauncher.NOT_SENT_STOPPED);
        assertThat(store.batch(n).orElseThrow().status()).isEqualTo(BatchStatus.FAILED);
        assertThat(port.calls).as("recovery never sends").isEmpty();
        // and a second recovery changes nothing
        fresh.recover();
        assertThat(runs(n).get(2).status()).isEqualTo(RunStatus.ERROR);
    }

    /**
     * The vault locks right after a trigger POST, so its outcome cannot be written, and is unlocked again while the
     * launch is still ending: the recovery of that unlock skips the batch (still in flight). The outcome is written
     * once the launch has ended, and the trigger is never sent again (AGENTS.md section 2, invariant 7).
     */
    @Test
    void anOutcomeParkedByALockIsWrittenWhenTheUnlockCameBeforeTheLaunchEnded() throws Exception {
        port.outcomes.put("team/ok", new TriggerOutcome.Queued(42, Map.of(), List.of()));
        port.afterPost = () -> keys.key.set(null); // the vault locks while the POST is answered
        java.util.concurrent.atomic.AtomicBoolean skipped = new java.util.concurrent.atomic.AtomicBoolean();
        long n = launcher.launch(() -> store.insertBatch(BatchTestSupport.launched("parked"),
                List.of(BatchTestSupport.run("team/ok", "dev"))), List.of(JobName.parse("team/ok")), Map.of(), batch -> {
                    keys.key.set(BatchTestSupport.testKey(7)); // unlocked before the launch has ended
                    launcher.recover();
                    skipped.set(launcher.launching(batch) && runs(batch).get(1).status() == RunStatus.PENDING);
                });
        launcher.awaitLaunched(n);
        assertThat(skipped).as("the recovery of the unlock left the batch in flight alone").isTrue();
        long deadline = System.currentTimeMillis() + 5_000;
        while (runs(n).get(1).status() == RunStatus.PENDING && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        RunRecord r = runs(n).get(1);
        assertThat(r.status()).isEqualTo(RunStatus.QUEUED);
        assertThat(r.queueId()).isEqualTo(42L);
        assertThat(port.calls).as("exactly one trigger POST").hasSize(1);
        launcher.recover();
        assertThat(port.calls).hasSize(1);
    }

    @Test
    void aStoppedBatchSendsNothing() throws Exception {
        long n = store.insertBatch(BatchTestSupport.launched("stopped"), List.of(BatchTestSupport.run("team/a", "dev")));
        store.requestStop(n, BatchTestSupport.T0);
        assertThat(store.markSending(n, 1)).as("the store refuses to mark a run of a stopped batch").isFalse();
        assertThat(port.calls).isEmpty();
    }

    @Test
    void tooManyRunsAreRefusedBeforeAnythingIsStored() {
        List<LaunchPlan.Run> many = new ArrayList<>();
        for (int i = 0; i <= Limits.defaults().maxBatchRuns(); i++) {
            many.add(run("team/a", Map.of()));
        }
        GatewayException e = org.assertj.core.api.Assertions.catchThrowableOfType(GatewayException.class,
                () -> launches.launchFromUi(LaunchPlan.of("x", many), new Actor.Ui(Confirmation.WINDOW)));
        assertThat(e.code()).isEqualTo(ErrorCode.LIMIT_EXCEEDED);
        assertThat(e.getMessage()).isEqualTo("A batch can have at most " + Limits.defaults().maxBatchRuns() + " runs (Settings).");
        assertThat(store.search(new BatchQuery(null, null, null), 10, 0).items()).isEmpty();
        assertThat(port.calls).isEmpty();
    }

    @Test
    void storedValuesAreWhatIsSent() throws Exception {
        port.outcomes.put("team/ok", new TriggerOutcome.Queued(3, Map.of(), List.of()));
        long n = launch(run("team/ok", Map.of("TARGET", "dev", "MESSAGE", "äöü\nline")));
        assertThat(store.values(n, 1).values()).containsEntry("MESSAGE", "äöü\nline");
        assertThat(port.calls.getFirst().values).containsEntry("MESSAGE", "äöü\nline");
    }

    /** Decision H10: a run whose stored job was edited is never triggered, neither under the edited nor the real name. */
    @Test
    void aRunWhoseStoredJobWasEditedIsNeverTriggered() throws Exception {
        long n = launcher.launch(() -> {
            long number = store.insertBatch(BatchTestSupport.launched("edited"),
                    List.of(BatchTestSupport.run("team/a", "dev"), BatchTestSupport.run("team/b", "dev")));
            try {
                BatchTestSupport.sql(dir, "UPDATE batch_run SET job = 'team/forged' WHERE batch = " + number
                        + " AND position = 1");
            } catch (java.sql.SQLException e) {
                throw new IllegalStateException(e);
            }
            return number;
        }, List.of(JobName.parse("team/a"), JobName.parse("team/b")), Map.of(), number -> { });
        launcher.awaitLaunched(n);
        Map<Integer, RunRecord> r = runs(n);
        assertThat(r.get(1).status()).as("shown as damaged").isEqualTo(RunStatus.UNKNOWN);
        assertThat(r.get(1).reason()).isEqualTo(DamagedRunException.DAMAGED_REASON);
        assertThat(storedSent(n, 1)).as("not even marked as being sent").isFalse();
        assertThat(store.verifyIntegrity(n)).isFalse();
        assertThat(port.calls).extracting(Call::job).containsExactly("team/b");
    }

    /** The stored {@code sent} column of a run, read past the store. */
    private boolean storedSent(long batch, int position) throws java.sql.SQLException {
        try (java.sql.Connection c = BatchTestSupport.raw(dir); java.sql.Statement st = c.createStatement();
             java.sql.ResultSet rs = st.executeQuery("SELECT sent FROM batch_run WHERE batch = " + batch
                     + " AND position = " + position)) {
            assertThat(rs.next()).isTrue();
            return rs.getInt(1) == 1;
        }
    }

    /**
     * Decision H15: a batch number used again after the history and {@code sqlite_sequence} were edited never lets data
     * of the old batch with that number authenticate (its blobs are bound to the old batch id). An old blob swapped in
     * after the insert makes the run damaged; it gets no trigger.
     */
    @Test
    void aReusedBatchNumberNeverAuthenticatesDataOfTheOldBatch() throws Exception {
        long old = store.insertBatch(BatchTestSupport.launched("old"), List.of(BatchTestSupport.run("team/other",
                "prod")));
        byte[][] blobs = new byte[2][];
        try (java.sql.Connection c = BatchTestSupport.raw(dir); java.sql.Statement st = c.createStatement();
             java.sql.ResultSet rs = st.executeQuery("SELECT values_blob, definitions_blob FROM batch_run WHERE batch = "
                     + old)) {
            assertThat(rs.next()).isTrue();
            blobs[0] = rs.getBytes(1);
            blobs[1] = rs.getBytes(2);
        }
        // the history of the old batch is deleted and its number handed out again (only by editing the file)
        BatchTestSupport.sql(dir, "DELETE FROM batch_run WHERE batch = " + old, "DELETE FROM batch WHERE number = "
                + old, "UPDATE sqlite_sequence SET seq = " + (old - 1) + " WHERE name = 'batch'");
        long again = launcher.launch(() -> {
            long number = store.insertBatch(BatchTestSupport.launched("new"),
                    List.of(BatchTestSupport.run("team/a", "dev")));
            try (java.sql.Connection c = BatchTestSupport.raw(dir); java.sql.PreparedStatement ps = c.prepareStatement(
                    "UPDATE batch_run SET job = 'team/other', values_blob = ?, definitions_blob = ? WHERE batch = ?")) {
                ps.setBytes(1, blobs[0]);
                ps.setBytes(2, blobs[1]);
                ps.setLong(3, number);
                ps.executeUpdate();
            } catch (java.sql.SQLException e) {
                throw new IllegalStateException(e);
            }
            return number;
        }, List.of(JobName.parse("team/a")), Map.of(), number -> { });
        launcher.awaitLaunched(again);
        assertThat(again).isEqualTo(old);
        BatchStore.AuthenticatedBatch a = store.authenticatedBatch(again).orElseThrow();
        assertThat(a.jobs()).as("the old data does not authenticate").isEmpty();
        assertThat(a.damagedPositions()).containsExactly(1);
        assertThat(a.intact()).isFalse();
        RunRecord r = runs(again).get(1);
        assertThat(r.status()).isEqualTo(RunStatus.UNKNOWN);
        assertThat(r.reason()).isEqualTo(DamagedRunException.DAMAGED_REASON);
        assertThat(storedSent(again, 1)).isFalse();
        assertThat(port.calls).as("no trigger of the old job").isEmpty();
    }

    /**
     * Decision H15: an old genuine row of a reused batch number put back at a position past the end of the plan does
     * not authenticate (bound to the old batch id) and the batch has more rows than it should: that run is damaged and
     * never triggered, the planned runs still are.
     */
    @Test
    void aRunAtAPositionPastThePlanIsNeverTriggered() throws Exception {
        long old = store.insertBatch(BatchTestSupport.launched("old"), List.of(BatchTestSupport.run("team/a", "dev"),
                BatchTestSupport.run("team/other", "prod")));
        java.util.List<Object[]> rows = new ArrayList<>();
        try (java.sql.Connection c = BatchTestSupport.raw(dir); java.sql.Statement st = c.createStatement();
             java.sql.ResultSet rs = st.executeQuery("SELECT * FROM batch_run WHERE batch = " + old
                     + " AND position = 2")) {
            assertThat(rs.next()).isTrue();
            int columns = rs.getMetaData().getColumnCount();
            Object[] row = new Object[columns];
            for (int i = 0; i < columns; i++) {
                row[i] = rs.getObject(i + 1);
            }
            rows.add(row);
        }
        // the history of the old batch is deleted and its number handed out again (only by editing the file)
        BatchTestSupport.sql(dir, "DELETE FROM batch_run WHERE batch = " + old, "DELETE FROM batch WHERE number = "
                + old, "UPDATE sqlite_sequence SET seq = " + (old - 1) + " WHERE name = 'batch'");
        long again = launcher.launch(() -> {
            long number = store.insertBatch(BatchTestSupport.launched("new"),
                    List.of(BatchTestSupport.run("team/a", "dev")));
            // the old genuine row of position 2 is put back next to the planned run
            Object[] row = rows.getFirst();
            String marks = String.join(", ", java.util.Collections.nCopies(row.length, "?"));
            try (java.sql.Connection c = BatchTestSupport.raw(dir);
                 java.sql.PreparedStatement ps = c.prepareStatement("INSERT INTO batch_run VALUES (" + marks + ")")) {
                for (int i = 0; i < row.length; i++) {
                    ps.setObject(i + 1, row[i]);
                }
                ps.executeUpdate();
            } catch (java.sql.SQLException e) {
                throw new IllegalStateException(e);
            }
            return number;
        }, List.of(JobName.parse("team/a")), Map.of(), number -> { });
        launcher.awaitLaunched(again);
        assertThat(again).isEqualTo(old);
        assertThatThrownBy(() -> store.authenticatedRun(again, 2)).as("the old row does not authenticate")
                .isInstanceOf(DamagedRunException.class);
        assertThat(store.verifyIntegrity(again)).isFalse();
        Map<Integer, RunRecord> r = runs(again);
        assertThat(r).containsOnlyKeys(1, 2);
        assertThat(r.get(1).status()).as("the planned run launches").isEqualTo(RunStatus.QUEUED);
        assertThat(r.get(2).status()).isEqualTo(RunStatus.UNKNOWN);
        assertThat(r.get(2).reason()).isEqualTo(DamagedRunException.DAMAGED_REASON);
        assertThat(storedSent(again, 2)).as("not even marked as being sent").isFalse();
        assertThat(port.calls).as("only the planned job, once").extracting(Call::job).containsExactly("team/a");
    }

    // ------------------------------------------------------------------------------- send order

    private static final String P1 = "runs[0].parameters.";

    private static NewRun stored(String job, String message) {
        return new NewRun(JobName.parse(job), JobKind.PIPELINE, Map.of("TARGET", "dev", "MESSAGE", message),
                BatchTestSupport.definitions());
    }

    /** Launches stored runs with the given plan; {@code number} receives the batch number before anything is sent. */
    private long launchStored(BatchLauncher l, List<NewRun> runs, List<String> planned,
                              java.util.concurrent.atomic.AtomicLong number, java.util.function.LongConsumer whenDone)
            throws Exception {
        long n = l.launch(() -> {
            long b = store.insertBatch(BatchTestSupport.launched("order"), runs);
            number.set(b);
            return b;
        }, planned.stream().map(JobName::parse).toList(), Map.of(), whenDone);
        l.awaitLaunched(n);
        return n;
    }

    private static List<String> prefixes(List<Call> calls) {
        return calls.stream().map(Call::prefix).toList();
    }

    /**
     * Runs of one job are sent strictly by position: the first run's POST is held open, and no other run of the job
     * reaches Jenkins until it was answered (with concurrent sends the others arrive meanwhile, or before it).
     */
    @Test
    void runsOfOneJobAreSentOneAfterAnotherInBatchOrder() throws Exception {
        java.util.concurrent.CountDownLatch other = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean overtaken = new java.util.concurrent.atomic.AtomicBoolean();
        port.whilePosting = c -> {
            if (c.prefix().equals(P1)) {
                try {
                    overtaken.set(other.await(500, java.util.concurrent.TimeUnit.MILLISECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } else {
                other.countDown();
            }
        };
        long n = launch(run("team/a", Map.of("MESSAGE", "m1")), run("team/a", Map.of("MESSAGE", "m2")),
                run("team/a", Map.of("MESSAGE", "m3")), run("team/a", Map.of("MESSAGE", "m4")),
                run("team/a", Map.of("MESSAGE", "m5")));
        assertThat(overtaken).as("no later run of the job arrived while the first was held open").isFalse();
        assertThat(prefixes(port.posts)).as("sent by position, each exactly once (invariant 7)")
                .containsExactly(P1, "runs[1].parameters.", "runs[2].parameters.", "runs[3].parameters.",
                        "runs[4].parameters.");
        assertThat(port.posts).extracting(c -> c.values().get("MESSAGE")).containsExactly("m1", "m2", "m3", "m4", "m5");
        assertThat(port.maxActive).containsEntry("team/a", 1);
        assertThat(runs(n).values()).extracting(RunRecord::status).containsOnly(RunStatus.QUEUED);

        // repeated, with every POST held a little: the order never changes and no POST is sent twice
        port.whilePosting = c -> {
            try {
                Thread.sleep(2);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        for (int i = 0; i < 10; i++) {
            port.posts.clear();
            launch(run("team/a", Map.of("MESSAGE", "1")), run("team/b", Map.of()), run("team/a", Map.of("MESSAGE", "2")),
                    run("team/a", Map.of("MESSAGE", "3")), run("team/b", Map.of()), run("team/a", Map.of("MESSAGE", "4")));
            assertThat(port.posts).hasSize(6);
            assertThat(prefixes(port.posts)).doesNotHaveDuplicates();
            assertThat(port.posts.stream().filter(c -> c.job().equals("team/a")).map(Call::prefix).toList())
                    .containsExactly(P1, "runs[2].parameters.", "runs[3].parameters.", "runs[5].parameters.");
            assertThat(port.posts.stream().filter(c -> c.job().equals("team/b")).map(Call::prefix).toList())
                    .containsExactly("runs[1].parameters.", "runs[4].parameters.");
        }
        assertThat(port.maxActive).containsEntry("team/a", 1).containsEntry("team/b", 1);
    }

    /** Runs of different jobs are still sent at the same time: team/b arrives while team/a's POST is held open. */
    @Test
    void runsOfDifferentJobsAreSentAtTheSameTime() throws Exception {
        java.util.concurrent.CountDownLatch otherJob = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean together = new java.util.concurrent.atomic.AtomicBoolean();
        port.whilePosting = c -> {
            if (c.prefix().equals(P1)) {
                try {
                    together.set(otherJob.await(10, java.util.concurrent.TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } else if (c.job().equals("team/b")) {
                otherJob.countDown();
            }
        };
        long n = launch(run("team/a", Map.of("MESSAGE", "1")), run("team/b", Map.of()),
                run("team/a", Map.of("MESSAGE", "2")));
        assertThat(together).as("team/b was sent while team/a's first POST was open").isTrue();
        assertThat(port.posts.stream().filter(c -> c.job().equals("team/a")).map(Call::prefix).toList())
                .containsExactly(P1, "runs[2].parameters.");
        assertThat(port.posts).hasSize(3);
        assertThat(port.maxActive).containsEntry("team/a", 1);
        assertThat(runs(n).values()).extracting(RunRecord::status).containsOnly(RunStatus.QUEUED);
    }

    /**
     * A run in the middle of a chain that is refused before any POST (planned job differs from the stored one, skipped,
     * gate busy, gate failing unexpectedly, definition unreadable, values refused) does not hold up the later runs of
     * its job; none of the refused runs reaches Jenkins with a POST, and no other job is contacted.
     */
    @Test
    void aRefusedRunInAChainDoesNotBlockTheLaterOnes() throws Exception {
        java.util.concurrent.atomic.AtomicInteger acquires = new java.util.concurrent.atomic.AtomicInteger();
        io.jgw.core.ConcurrencyGate scripted = (download, limits, maxWait) -> {
            int i = acquires.incrementAndGet();
            if (i == 3) {
                throw new GatewayException(ErrorCode.RATE_LIMITED, "Too many concurrent operations (limit 4).", null, null);
            }
            if (i == 4) {
                throw new IllegalStateException("unexpected");
            }
            return () -> { };
        };
        BatchLauncher l = new BatchLauncher(store, port, BatchLauncherTest::snapshot, p -> call(), () -> scripted,
                Clock.fixed(BatchTestSupport.T0.plusSeconds(1), ZoneOffset.UTC));
        port.runOutcomes.put("runs[2].parameters.", new TriggerOutcome.Skipped(TriggerOutcome.SkipReason.DISABLED));
        port.failBeforePost.put("runs[5].parameters.", new GatewayException(ErrorCode.UPSTREAM_ERROR,
                "Jenkins answered with HTTP 500.", null, null));
        port.runOutcomes.put("runs[6].parameters.", new TriggerOutcome.Refused(GatewayException.invalidArgument(
                "runs[6].parameters.TARGET", "Value is not one of the choices of 'TARGET'.")));
        java.util.concurrent.atomic.AtomicLong number = new java.util.concurrent.atomic.AtomicLong();
        java.util.concurrent.atomic.AtomicInteger posted = new java.util.concurrent.atomic.AtomicInteger(-1);
        List<NewRun> rows = List.of(stored("team/a", "1"), stored("team/x", "2"), stored("team/a", "3"),
                stored("team/a", "4"), stored("team/a", "5"), stored("team/a", "6"), stored("team/a", "7"),
                stored("team/a", "8"));
        long n = launchStored(l, rows, java.util.Collections.nCopies(8, "team/a"), number,
                b -> posted.set(l.postsMaybeSent(b).orElse(-1)));

        Map<Integer, RunRecord> r = runs(n);
        assertThat(r.get(1).status()).isEqualTo(RunStatus.QUEUED);
        assertThat(r.get(2).status()).as("stored job differs from the plan").isEqualTo(RunStatus.ERROR);
        assertThat(r.get(2).reason()).isEqualTo(DamagedRunException.MESSAGE);
        assertThat(r.get(3).status()).isEqualTo(RunStatus.SKIPPED);
        assertThat(r.get(4).status()).isEqualTo(RunStatus.ERROR);
        assertThat(r.get(4).reason()).isEqualTo(BatchLauncher.NOT_SENT_BUSY);
        assertThat(r.get(5).status()).as("ended as not sent after its task failed").isEqualTo(RunStatus.ERROR);
        assertThat(r.get(5).reason()).isEqualTo(BatchLauncher.NOT_SENT_STOPPED);
        assertThat(r.get(6).status()).isEqualTo(RunStatus.ERROR);
        assertThat(r.get(6).reason()).startsWith("Not sent: ");
        assertThat(r.get(7).status()).isEqualTo(RunStatus.ERROR);
        assertThat(r.get(7).reason()).startsWith("Not sent: ");
        assertThat(r.get(8).status()).as("the last run of the chain is still sent").isEqualTo(RunStatus.QUEUED);
        assertThat(r.get(2).sent()).isFalse();
        assertThat(r.get(4).sent()).isFalse();
        assertThat(r.get(5).sent()).isFalse();

        assertThat(prefixes(port.posts)).as("POSTs only for the runs that passed every check, in order")
                .containsExactly(P1, "runs[7].parameters.");
        assertThat(posted).hasValue(2);
        assertThat(port.calls).extracting(Call::job).containsOnly("team/a");
        assertThat(prefixes(port.calls)).as("no request at all for the mismatch and the refused gate slots")
                .containsExactly(P1, "runs[2].parameters.", "runs[5].parameters.", "runs[6].parameters.",
                        "runs[7].parameters.");
    }

    /** A stop requested while the first run of a chain is being sent: the later runs are cancelled, nothing more sent. */
    @Test
    void aStopDuringAChainSendsNothingMore() throws Exception {
        java.util.concurrent.atomic.AtomicLong number = new java.util.concurrent.atomic.AtomicLong();
        port.whilePosting = c -> {
            if (c.prefix().equals(P1)) {
                assertThat(store.requestStop(number.get(), BatchTestSupport.T0)).isTrue();
            }
        };
        long n = launchStored(launcher, List.of(stored("team/a", "1"), stored("team/a", "2"), stored("team/a", "3")),
                List.of("team/a", "team/a", "team/a"), number, b -> { });
        Map<Integer, RunRecord> r = runs(n);
        assertThat(r.get(1).status()).isEqualTo(RunStatus.QUEUED);
        for (int p : List.of(2, 3)) {
            assertThat(r.get(p).status()).isEqualTo(RunStatus.CANCELLED);
            assertThat(r.get(p).reason()).isEqualTo("Not sent: the batch was stopped.");
            assertThat(r.get(p).sent()).isFalse();
        }
        assertThat(prefixes(port.posts)).containsExactly(P1);
        assertThat(port.calls).hasSize(1);
    }

    /**
     * The vault locks while the first run of a chain is being sent: the later runs are never sent (not after the unlock
     * either), the first keeps its queue id, and its POST is not sent again.
     */
    @Test
    void aVaultLockDuringAChainSendsNothingMore() throws Exception {
        port.outcomes.put("team/a", new TriggerOutcome.Queued(42, Map.of(), List.of()));
        port.whilePosting = c -> {
            keys.key.set(null);
            cancellation.cancel();
        };
        java.util.concurrent.atomic.AtomicLong number = new java.util.concurrent.atomic.AtomicLong();
        long n = launchStored(launcher, List.of(stored("team/a", "1"), stored("team/a", "2"), stored("team/a", "3")),
                List.of("team/a", "team/a", "team/a"), number, b -> { });
        assertThat(prefixes(port.posts)).containsExactly(P1);
        assertThat(port.calls).hasSize(1);

        keys.key.set(BatchTestSupport.testKey(7));
        launcher.recover();
        long deadline = System.currentTimeMillis() + 5_000;
        while (runs(n).values().stream().anyMatch(x -> x.status() == RunStatus.PENDING)
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        Map<Integer, RunRecord> r = runs(n);
        assertThat(r.get(1).status()).isEqualTo(RunStatus.QUEUED);
        assertThat(r.get(1).queueId()).isEqualTo(42L);
        for (int p : List.of(2, 3)) {
            assertThat(r.get(p).status()).isEqualTo(RunStatus.ERROR);
            assertThat(r.get(p).reason()).isEqualTo(BatchLauncher.NOT_SENT_LOCKED);
            assertThat(r.get(p).sent()).isFalse();
        }
        launcher.recover();
        assertThat(port.posts).as("exactly one trigger POST").hasSize(1);
    }

    /** One recorded trigger call. */
    record Call(String job, Map<String, String> values, Map<String, List<String>> constraints,
                TriggerParameters.Mode mode, String prefix) {
    }

    /**
     * A Jenkins port that only launches: outcome per run (by field prefix), else per job (default Queued 1). As the real
     * port, it sends no POST for a skipped or refused run; {@link #posts} lists the POSTs in the order they were sent.
     */
    static final class TriggerPort implements JenkinsPort {
        final Map<String, TriggerOutcome> outcomes = new ConcurrentHashMap<>();
        /** Outcome of one run, by field prefix ({@code runs[i].parameters.}); wins over {@link #outcomes}. */
        final Map<String, TriggerOutcome> runOutcomes = new ConcurrentHashMap<>();
        /** Failure of one run before any POST (definition unreadable), by field prefix. */
        final Map<String, GatewayException> failBeforePost = new ConcurrentHashMap<>();
        final List<Call> calls = new CopyOnWriteArrayList<>();
        /** Every POST sent, in the order it was sent. */
        final List<Call> posts = new CopyOnWriteArrayList<>();
        /** The Jenkins base URL of every POST in {@link #posts}, in the same order. */
        final List<String> postUrls = new CopyOnWriteArrayList<>();
        /** POSTs of a job in flight now, and the most seen at once. */
        final Map<String, java.util.concurrent.atomic.AtomicInteger> active = new ConcurrentHashMap<>();
        final Map<String, Integer> maxActive = new ConcurrentHashMap<>();
        volatile Runnable afterPost = () -> { };
        /** Runs while a POST is held open (before Jenkins "answers"). */
        volatile java.util.function.Consumer<Call> whilePosting = c -> { };
        /**
         * As the real port: the values are checked against {@link BatchTestSupport#definitions()} and the constraints
         * before any POST, and a failure is a {@link TriggerOutcome.Refused} without a POST.
         */
        volatile boolean checkConstraints;

        @Override
        public TriggerOutcome trigger(JenkinsCall c, JobName job, Map<String, String> values,
                                      Map<String, List<String>> constraintsOrNull, TriggerParameters.Mode mode,
                                      String fieldPrefix) {
            c.cancellation().throwIfCancelled();
            Call call = new Call(job.fullName(), Map.copyOf(values), constraintsOrNull, mode, fieldPrefix);
            calls.add(call);
            GatewayException before = failBeforePost.get(fieldPrefix);
            if (before != null) {
                throw before;
            }
            if (checkConstraints) {
                try {
                    TriggerParameters.check(BatchTestSupport.definitions(), values, constraintsOrNull, mode, fieldPrefix);
                } catch (GatewayException e) {
                    return new TriggerOutcome.Refused(e);
                }
            }
            TriggerOutcome outcome = runOutcomes.getOrDefault(fieldPrefix,
                    outcomes.getOrDefault(job.fullName(), new TriggerOutcome.Queued(1, Map.of(), List.of())));
            if (outcome instanceof TriggerOutcome.Skipped || outcome instanceof TriggerOutcome.Refused) {
                return outcome;
            }
            java.util.concurrent.atomic.AtomicInteger now = active.computeIfAbsent(job.fullName(),
                    k -> new java.util.concurrent.atomic.AtomicInteger());
            int n = now.incrementAndGet();
            maxActive.merge(job.fullName(), n, Math::max);
            try {
                posts.add(call);
                postUrls.add(c.endpoint().baseUrl().toString());
                c.mutations().markSent();
                whilePosting.accept(call);
                afterPost.run();
            } finally {
                now.decrementAndGet();
            }
            return outcome;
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
            throw new UnsupportedOperationException();
        }

        @Override
        public MutationOutcome stopBuild(JenkinsCall c, JobName job, int number) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<List<String>> artifacts(JenkinsCall c, JobName job, int number) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ArtifactStream openArtifact(JenkinsCall c, JobName job, int number, String relativePath) {
            throw new UnsupportedOperationException();
        }

        @Override
        public LogStream openConsole(JenkinsCall c, JobName job, int number) {
            throw new UnsupportedOperationException();
        }

        @Override
        public StageLog stageLog(JenkinsCall c, JobName job, int number, String nodeId, int maxBytes) {
            throw new UnsupportedOperationException();
        }
    }
}
