package io.jgw.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.jgw.core.AgentPrincipal;
import io.jgw.core.Allowlist;
import io.jgw.core.ArtifactStream;
import io.jgw.core.BuildInfo;
import io.jgw.core.CancellationToken;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.HourlyBudget;
import io.jgw.core.JenkinsCall;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.JenkinsPort;
import io.jgw.core.JobDefinition;
import io.jgw.core.JobIndex;
import io.jgw.core.JobItem;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.JournalEntry;
import io.jgw.core.JournalNotes;
import io.jgw.core.Limits;
import io.jgw.core.LogStream;
import io.jgw.core.MutationOutcome;
import io.jgw.core.MutationTracker;
import io.jgw.core.PolicySnapshot;
import io.jgw.core.QueueItemState;
import io.jgw.core.SecretScanner;
import io.jgw.core.StageInfo;
import io.jgw.core.StageLog;
import io.jgw.core.TestSummary;
import io.jgw.core.TriggerOutcome;
import io.jgw.core.TriggerParameters;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/**
 * {@link BatchTracker}, {@link StopService} and {@link BatchCompletion} with a fake Jenkins port: queue items become
 * builds and results, a forgotten queue item is found by its queue id, everything unknown becomes UNKNOWN, merged
 * runs mirror their owner, exactly one {@code batch.finished} record is written, nothing is asked while the vault is
 * locked, and a stop cancels, stops and skips exactly as decision H9 says, never sending a request twice.
 */
class BatchTrackerTest {

    static final Instant NOW = BatchTestSupport.T0.plusSeconds(600);

    @TempDir
    Path dir;

    final FakePort port = new FakePort();
    final JobBrowserTest.CountingGate gate = new JobBrowserTest.CountingGate();
    final List<JournalEntry> journal = new CopyOnWriteArrayList<>();
    final AtomicBoolean locked = new AtomicBoolean();
    final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    /** Pauses the tracker asked for (no real waiting in these tests). */
    final List<Duration> pauses = new CopyOnWriteArrayList<>();
    BatchStore store;
    BatchTracker tracker;
    StopService stops;

    @BeforeEach
    void setUp() {
        store = new BatchStore(dir, new BatchTestSupport.Keys());
        StaticListableBeanFactory beans = new StaticListableBeanFactory(Map.of("sink", (BatchJournal.Sink) journal::add));
        BatchJournal batchJournal = new BatchJournal(store, beans.getBeanProvider(BatchJournal.Sink.class));
        BatchCompletion completion = new BatchCompletion(store, batchJournal, clock);
        tracker = new BatchTracker(store, port, this::snapshot, s -> call(), () -> gate, completion, clock, false,
                pauses::add);
        stops = new StopService(store, tracker, batchJournal, completion, clock);
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    private PolicySnapshot snapshot() {
        if (locked.get()) {
            throw GatewayException.vaultLocked();
        }
        return PolicySnapshot.initial();
    }

    private JenkinsCall call() {
        if (locked.get()) {
            throw GatewayException.vaultLocked();
        }
        JenkinsEndpoint endpoint = new JenkinsEndpoint(URI.create("http://127.0.0.1:1/"), "gateway-test",
                "11aabbccddeeff00112233445566778899".toCharArray(), null, true);
        return new JenkinsCall(endpoint, Limits.defaults(), SecretScanner.none(), Instant.now().plusSeconds(30),
                new CancellationToken(), new MutationTracker());
    }

    // ------------------------------------------------------------------------------- fixtures

    /** A launched batch whose runs are QUEUED with the given queue ids (0: PENDING and not sent). */
    private long batch(Object... jobAndQueueId) {
        List<NewRun> runs = new java.util.ArrayList<>();
        for (int i = 0; i < jobAndQueueId.length; i += 2) {
            runs.add(BatchTestSupport.run((String) jobAndQueueId[i], "dev"));
        }
        long n = store.insertBatch(BatchTestSupport.launched("b"), runs);
        for (int i = 0; i < jobAndQueueId.length; i += 2) {
            long q = ((Number) jobAndQueueId[i + 1]).longValue();
            if (q > 0) {
                int position = i / 2 + 1;
                assertThat(store.markSending(n, position)).isTrue();
                store.updateRun(run(n, position).update().status(RunStatus.QUEUED).queueId(q)
                        .queued(BatchTestSupport.T0).build());
            }
        }
        return n;
    }

    private RunRecord run(long n, int position) {
        return store.runs(n).stream().filter(r -> r.position() == position).findFirst().orElseThrow();
    }

    private static Optional<JobName> job(String name) {
        return Optional.of(JobName.parse(name));
    }

    private static BuildInfo building(int number) {
        return new BuildInfo(number, null, true, BatchTestSupport.T0.plusSeconds(10), 0, 60_000, null);
    }

    private static BuildInfo done(int number, String result) {
        return new BuildInfo(number, result, false, BatchTestSupport.T0.plusSeconds(10), 30_000, 60_000,
                new TestSummary(10, 1, 2));
    }

    private List<JournalEntry> finishedRecords() {
        return journal.stream().filter(e -> e.operation().equals(BatchJournal.FINISHED)).toList();
    }

    // ------------------------------------------------------------------------------- tracking

    @Test
    void aQueuedRunBecomesRunningThenFinishedAndTheBatchIsFinishedOnce() {
        long n = batch("team/app", 11);
        port.queue.put(11L, new QueueItemState(QueueItemState.State.WAITING, "Waiting for next available executor",
                null, job("team/app")));
        tracker.tick();
        assertThat(run(n, 1).status()).isEqualTo(RunStatus.QUEUED);
        assertThat(run(n, 1).queueWhy()).isEqualTo("Waiting for next available executor");

        port.queue.put(11L, new QueueItemState(QueueItemState.State.STARTED, null, 5, job("team/app")));
        port.builds.put("team/app#5", building(5));
        port.stages.put("team/app#5", List.of(new StageInfo("6", "Build", "SUCCESS", BatchTestSupport.T0, 40_000),
                new StageInfo("12", "Test", "IN_PROGRESS", BatchTestSupport.T0.plusSeconds(40), 1000)));
        port.history.put("team/app", Map.of("Test", List.of(100_000L, 120_000L, 110_000L)));
        tracker.tick();
        RunRecord running = run(n, 1);
        assertThat(running.status()).isEqualTo(RunStatus.RUNNING);
        assertThat(running.build()).isEqualTo(5);
        assertThat(running.queueWhy()).isNull();
        assertThat(running.estimatedMs()).isEqualTo(60_000L);
        assertThat(running.stages()).extracting(StageCell::name).containsExactly("Build", "Test");
        // "Test" has run 560 s; the median of earlier builds is 110 s: slower than usual
        StageCell test = running.stages().get(1);
        assertThat(test.slow()).isTrue();
        assertThat(test.medianMs()).isEqualTo(110_000L);
        assertThat(running.stages().get(0).slow()).isFalse();
        assertThat(store.batch(n).orElseThrow().finished()).isNull();

        port.builds.put("team/app#5", done(5, "FAILURE"));
        port.stages.put("team/app#5", List.of(new StageInfo("6", "Build", "SUCCESS", BatchTestSupport.T0, 40_000)));
        tracker.tick();
        RunRecord finished = run(n, 1);
        assertThat(finished.status()).isEqualTo(RunStatus.FAILURE);
        assertThat(finished.tests()).isEqualTo(new TestSummary(10, 1, 2));
        assertThat(finished.finished()).isEqualTo(BatchTestSupport.T0.plusSeconds(40));
        BatchRecord b = store.batch(n).orElseThrow();
        assertThat(b.status()).isEqualTo(BatchStatus.FAILED);
        assertThat(b.finished()).isEqualTo(BatchTestSupport.T0.plusSeconds(40));
        assertThat(finishedRecords()).hasSize(1);
        assertThat(finishedRecords().getFirst().source()).isEqualTo(JournalEntry.SOURCE_GATEWAY);
        assertThat(finishedRecords().getFirst().batch()).isEqualTo(n);
        // the history was read once (cached), and the per-poll requests were not journaled
        assertThat(port.calls.stream().filter(c -> c.startsWith("history")).count()).isEqualTo(1);
        assertThat(journal).hasSize(1);

        int before = port.calls.size();
        tracker.tick();
        tracker.pollNow(n);
        assertThat(port.calls).hasSize(before);
        assertThat(finishedRecords()).hasSize(1);
        assertThat(port.mutations()).isEmpty();
    }

    @Test
    void aForgottenQueueItemIsFoundByItsQueueIdOrBecomesUnknown() {
        long n = batch("team/a", 21, "team/b", 22);
        port.queue.put(21L, new QueueItemState(QueueItemState.State.GONE, null, null, Optional.empty()));
        port.queue.put(22L, new QueueItemState(QueueItemState.State.GONE, null, null, Optional.empty()));
        port.byQueueId.put("team/a/21", 7);
        port.builds.put("team/a#7", building(7));
        tracker.tick();
        assertThat(run(n, 1).status()).isEqualTo(RunStatus.RUNNING);
        assertThat(run(n, 1).build()).isEqualTo(7);
        assertThat(run(n, 2).status()).isEqualTo(RunStatus.UNKNOWN);
        assertThat(run(n, 2).reason()).isEqualTo(BatchTracker.LOST_QUEUE);
        assertThat(port.calls).contains("byQueueId team/a 21", "byQueueId team/b 22");
        assertThat(port.mutations()).isEmpty();
    }

    @Test
    void aQueueItemOfAnotherJobIsNeverFollowedOrCancelled() {
        long n = batch("team/app", 31);
        port.queue.put(31L, new QueueItemState(QueueItemState.State.STARTED, null, 9, job("other/job")));
        tracker.tick();
        assertThat(run(n, 1).status()).isEqualTo(RunStatus.UNKNOWN);
        assertThat(run(n, 1).reason()).isEqualTo(BatchTracker.OTHER_JOB);
        assertThat(run(n, 1).build()).isNull();
        assertThat(port.calls).noneMatch(c -> c.startsWith("build "));

        long m = batch("team/app", 32);
        port.queue.put(32L, new QueueItemState(QueueItemState.State.WAITING, "x", null, Optional.empty()));
        tracker.tick();
        assertThat(run(m, 1).status()).as("unresolvable job").isEqualTo(RunStatus.UNKNOWN);
    }

    @Test
    void aBuildThatJenkinsNoLongerHasBecomesUnknown() {
        long n = batch("team/app", 41);
        port.queue.put(41L, new QueueItemState(QueueItemState.State.STARTED, null, 3, job("team/app")));
        tracker.tick();
        RunRecord r = run(n, 1);
        assertThat(r.status()).isEqualTo(RunStatus.UNKNOWN);
        assertThat(r.buildGone()).isTrue();
        assertThat(r.build()).isEqualTo(3);
        assertThat(store.batch(n).orElseThrow().finished()).isNotNull();
    }

    @Test
    void anUndocumentedResultBecomesUnknown() {
        assertThat(BatchTracker.resultStatus("SUCCESS")).isEqualTo(RunStatus.SUCCESS);
        assertThat(BatchTracker.resultStatus("NOT_BUILT")).isEqualTo(RunStatus.NOT_BUILT);
        assertThat(BatchTracker.resultStatus("CANCELLED")).isEqualTo(RunStatus.UNKNOWN);
        assertThat(BatchTracker.resultStatus("weird")).isEqualTo(RunStatus.UNKNOWN);
    }

    @Test
    void mergedRunsMirrorTheirOwner() {
        long n = batch("team/app", 51, "team/app", 51);
        store.updateRun(run(n, 2).update().mergedWith(1).build());
        port.queue.put(51L, new QueueItemState(QueueItemState.State.STARTED, null, 4, job("team/app")));
        port.builds.put("team/app#4", done(4, "SUCCESS"));
        tracker.tick();
        assertThat(run(n, 1).status()).isEqualTo(RunStatus.SUCCESS);
        assertThat(run(n, 2).status()).isEqualTo(RunStatus.SUCCESS);
        assertThat(run(n, 2).build()).isEqualTo(4);
        assertThat(run(n, 2).mergedWith()).isEqualTo(1);
        // the queue item was read once: the merged run is not tracked on its own
        assertThat(port.calls.stream().filter(c -> c.equals("queue 51")).count()).isEqualTo(1);
        assertThat(store.batch(n).orElseThrow().status()).isEqualTo(BatchStatus.SUCCESS);
        assertThat(finishedRecords()).hasSize(1);
    }

    @Test
    void nothingIsAskedWhileTheVaultIsLockedAndTrackingResumesAfterwards() {
        long n = batch("team/app", 61);
        port.queue.put(61L, new QueueItemState(QueueItemState.State.STARTED, null, 2, job("team/app")));
        port.builds.put("team/app#2", done(2, "SUCCESS"));
        locked.set(true);
        tracker.onLock();
        tracker.tick();
        assertThat(tracker.pollNow(n)).isFalse();
        assertThat(port.calls).isEmpty();
        assertThat(gate.acquired.get()).isZero();
        assertThat(run(n, 1).status()).isEqualTo(RunStatus.QUEUED);

        locked.set(false);
        tracker.tick();
        assertThat(run(n, 1).status()).isEqualTo(RunStatus.SUCCESS);
    }

    @Test
    void oneTickHoldsOneConcurrencySlotAndNoFreeSlotMeansNoRequest() {
        long a = batch("team/a", 71);
        long b = batch("team/b", 72);
        port.queue.put(71L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/a")));
        port.queue.put(72L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/b")));
        tracker.tick();
        assertThat(gate.acquired.get()).isEqualTo(1);
        assertThat(gate.active.get()).isZero();
        assertThat(run(a, 1).queueWhy()).isEqualTo("w");
        assertThat(run(b, 1).queueWhy()).isEqualTo("w");

        gate.refuse = true;
        int before = port.calls.size();
        tracker.tick();
        assertThat(port.calls).hasSize(before);
    }

    @Test
    void nothingToTrackTakesNoSlot() {
        tracker.tick();
        assertThat(gate.acquired.get()).isZero();
        assertThat(port.calls).isEmpty();
    }

    @Test
    void jenkinsFailuresKeepTheStoredState() {
        long n = batch("team/app", 81);
        port.failQueue = true;
        tracker.tick();
        assertThat(run(n, 1).status()).isEqualTo(RunStatus.QUEUED);
        assertThat(store.batch(n).orElseThrow().finished()).isNull();
    }

    // ------------------------------------------------------------------------------- stop

    @Test
    void stopHandlesEveryRunStateAndSendsEachRequestOnce() {
        long n = batch("team/pending", 0, "team/queued", 91, "team/running", 92, "team/done", 93);
        port.queue.put(91L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/queued")));
        port.queue.put(92L, new QueueItemState(QueueItemState.State.STARTED, null, 8, job("team/running")));
        port.queue.put(93L, new QueueItemState(QueueItemState.State.STARTED, null, 3, job("team/done")));
        port.builds.put("team/running#8", building(8));
        port.builds.put("team/done#3", done(3, "SUCCESS"));
        tracker.tick();
        assertThat(run(n, 3).status()).isEqualTo(RunStatus.RUNNING);
        assertThat(run(n, 4).status()).isEqualTo(RunStatus.SUCCESS);

        StopReport report = stops.stop(n, new Actor.Ui(Confirmation.PASSWORD));

        assertThat(report.firstRequest()).isTrue();
        assertThat(report.cancelled()).containsExactly(1, 2);
        assertThat(report.stopRequested()).containsExactly(3);
        assertThat(report.alreadyFinished()).containsExactly(4);
        assertThat(report.stillTracked()).isEmpty();
        assertThat(port.mutations()).containsExactly("cancel 91 team/queued", "stop team/running#8");
        assertThat(run(n, 1).status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(run(n, 1).reason()).isEqualTo(StopService.NOT_SENT);
        assertThat(run(n, 1).sent()).isFalse();
        assertThat(run(n, 2).status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(run(n, 2).reason()).isEqualTo(BatchTracker.CANCELLED_BY_STOP);
        assertThat(run(n, 3).stopSent()).isTrue();
        assertThat(run(n, 4).status()).isEqualTo(RunStatus.SUCCESS);
        assertThat(store.batch(n).orElseThrow().status()).isEqualTo(BatchStatus.ABORTED);
        // the PENDING run can never be sent now
        assertThat(store.markSending(n, 1)).isFalse();

        // Jenkins aborts the build; tracking finishes the batch: ABORTED, one record
        port.builds.put("team/running#8", done(8, "ABORTED"));
        tracker.tick();
        tracker.tick();
        assertThat(run(n, 3).status()).isEqualTo(RunStatus.ABORTED);
        assertThat(store.batch(n).orElseThrow().status()).isEqualTo(BatchStatus.ABORTED);
        assertThat(store.batch(n).orElseThrow().finished()).isNotNull();
        assertThat(finishedRecords()).hasSize(1);

        // a second stop sends nothing and says the batch had finished
        StopReport again = stops.stop(n, new Actor.Ui(Confirmation.WINDOW));
        assertThat(again.firstRequest()).isFalse();
        assertThat(port.mutations()).hasSize(2);
        assertThat(journal.stream().filter(e -> e.operation().equals(BatchJournal.STOP)).toList()).hasSize(2)
                .allMatch(e -> e.source().equals(JournalEntry.SOURCE_UI) && e.batch() == n);
    }

    @Test
    void aQueuedRunThatAlreadyStartedGetsNoCancelButAStop() {
        long n = batch("team/app", 102);
        port.queue.put(102L, new QueueItemState(QueueItemState.State.STARTED, null, 13, job("team/app")));
        port.builds.put("team/app#13", building(13));
        StopReport report = stops.stop(n, new Actor.Ui(Confirmation.PASSWORD));
        assertThat(port.mutations()).containsExactly("stop team/app#13");
        assertThat(report.stopRequested()).containsExactly(1);
    }

    @Test
    void aRunThatLeftTheQueueBetweenTheCheckAndTheCancelIsStopped() {
        long n = batch("team/app", 101);
        // waiting when checked, but Jenkins starts it before the cancel arrives
        port.queue.put(101L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/app")));
        port.startsWhileCancelling.put(101L, 12);
        port.builds.put("team/app#12", building(12));

        StopReport report = stops.stop(n, new Actor.Ui(Confirmation.PASSWORD));

        assertThat(port.mutations()).containsExactly("cancel 101 team/app", "stop team/app#12");
        assertThat(report.stopRequested()).containsExactly(1);
        RunRecord r = run(n, 1);
        assertThat(r.status()).isEqualTo(RunStatus.RUNNING);
        assertThat(r.cancelSent()).isTrue();
        assertThat(r.stopSent()).isTrue();
        tracker.tick();
        assertThat(port.mutations()).hasSize(2);
    }

    @Test
    void aCancelAnsweredAsLeftWhileTheItemStillWaitsIsNotSentAgainAndTheBuildIsStoppedOnceItStarts() {
        long n = batch("team/app", 105);
        port.queue.put(105L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/app")));
        port.cancelFailsButStillWaits.add(105L);

        StopReport report = stops.stop(n, new Actor.Ui(Confirmation.PASSWORD));

        assertThat(port.mutations()).containsExactly("cancel 105 team/app");
        assertThat(report.stillTracked()).containsExactly(1);
        assertThat(run(n, 1).status()).isEqualTo(RunStatus.QUEUED);
        assertThat(run(n, 1).cancelSent()).isTrue();
        // still waiting: no second cancel, on any later tick
        tracker.tick();
        tracker.tick();
        assertThat(port.mutations()).containsExactly("cancel 105 team/app");
        assertThat(port.calls).as("the port is asked to cancel once").filteredOn(c -> c.startsWith("cancel? "))
                .hasSize(1);
        // it starts after all: exactly one stop
        port.queue.put(105L, new QueueItemState(QueueItemState.State.STARTED, null, 21, job("team/app")));
        port.builds.put("team/app#21", building(21));
        tracker.tick();
        tracker.tick();
        assertThat(port.mutations()).containsExactly("cancel 105 team/app", "stop team/app#21");
        assertThat(run(n, 1).status()).isEqualTo(RunStatus.RUNNING);
        assertThat(run(n, 1).stopSent()).isTrue();
    }

    /**
     * Maintainer decision (H7): a queue cancel answered "already left the queue" (404, 422 or the measured 500) is not
     * counted against the agent's hourly stop budget: the entry reserved for that run is given back. A cancel that was
     * accepted is counted.
     */
    @Test
    void anAgentsCancelAnsweredAsAlreadyLeftGivesItsHourlyStopEntryBack() {
        long n = batch("team/app", 108, "team/lib", 109);
        port.queue.put(108L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/app")));
        port.queue.put(109L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/lib")));
        port.cancelledByOthersWhileCancelling.add(108L);
        RecordingBudget budget = new RecordingBudget();
        Actor.Agent agent = new Actor.Agent(new AgentPrincipal("ci-bot", "tok-1"), "req-1", Allowlist.empty(),
                budget, new JournalNotes(), new MutationTracker());

        StopReport report = stops.stopForAgent(n, agent, Limits.defaults());

        assertThat(port.mutations()).containsExactly("cancel 108 team/app", "cancel 109 team/lib");
        assertThat(run(n, 1).status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(run(n, 2).status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(report.stillTracked()).isEmpty();
        assertThat(budget.reserved).containsExactly(HourlyBudget.Kind.STOP + " 2");
        assertThat(budget.refunded).as("the run whose cancel was answered 'already left' is given back").isEqualTo(1);
        assertThat(budget.held()).as("only the accepted cancel is counted").isEqualTo(1);
    }

    /** An hourly budget that records what was reserved and given back. */
    static final class RecordingBudget implements HourlyBudget {
        final List<String> reserved = new CopyOnWriteArrayList<>();
        int held;
        int refunded;

        @Override
        public Reservation reserve(Kind kind, int count, Limits limits) {
            reserved.add(kind + " " + count);
            held += count;
            return new Reservation() {
                @Override
                public void refund(int c) {
                    int r = Math.min(c, held);
                    held -= r;
                    refunded += r;
                }

                @Override
                public int held() {
                    return held;
                }
            };
        }

        int held() {
            return held;
        }
    }

    @Test
    void aCancelRefusedWhileTheItemStillWaitsIsLoggedWithoutDetails() {
        long n = batch("team/app", 106);
        port.queue.put(106L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/app")));
        port.cancelFailsButStillWaits.add(106L);
        ListAppender<ILoggingEvent> logged = capture();
        try {
            stops.stop(n, new Actor.Ui(Confirmation.PASSWORD));
            tracker.tick();
        } finally {
            release(logged);
        }
        assertThat(port.mutations()).containsExactly("cancel 106 team/app");
        assertThat(logged.list).as("later passes send no cancel and log nothing").hasSize(1);
        ILoggingEvent e = logged.list.getFirst();
        assertThat(e.getLevel()).isEqualTo(Level.WARN);
        assertThat(e.getFormattedMessage()).isEqualTo("Tracking batch #" + n + " (run 1) failed: UPSTREAM_ERROR. "
                + "The stored state is kept.");
        assertThat(e.getThrowableProxy()).isNull();
    }

    @Test
    void aCancelForAnItemThatReallyLeftTheQueueIsNotLogged() {
        long n = batch("team/app", 107);
        port.queue.put(107L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/app")));
        port.startsWhileCancelling.put(107L, 14);
        port.builds.put("team/app#14", building(14));
        ListAppender<ILoggingEvent> logged = capture();
        try {
            stops.stop(n, new Actor.Ui(Confirmation.PASSWORD));
        } finally {
            release(logged);
        }
        assertThat(port.mutations()).containsExactly("cancel 107 team/app", "stop team/app#14");
        assertThat(logged.list).isEmpty();
    }

    @Test
    void anItemThatLeftTheQueueWithoutABuildIsReadAgainAndItsBuildStoppedInTheSamePass() {
        long n = batch("team/app", 181);
        port.queue.put(181L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/app")));
        // the cancel lands just after an executor took the item: 500, and Jenkins has not created build #40 yet
        port.startsWhileCancelling.put(181L, 40);
        port.leftReads.put(181L, 3); // the read after the cancel and two more reads show the item without a build
        port.builds.put("team/app#40", building(40));

        StopReport report = stops.stop(n, new Actor.Ui(Confirmation.PASSWORD));

        assertThat(port.mutations()).containsExactly("cancel 181 team/app", "stop team/app#40");
        assertThat(report.stopRequested()).containsExactly(1);
        assertThat(report.stillTracked()).isEmpty();
        assertThat(port.calls.stream().filter(c -> c.equals("queue 181")).count()).isEqualTo(4);
        assertThat(pauses).hasSize(3).containsOnly(BatchTracker.LEFT_REREAD_PAUSE);
        RunRecord r = run(n, 1);
        assertThat(r.status()).isEqualTo(RunStatus.RUNNING);
        assertThat(r.build()).isEqualTo(40);
        assertThat(r.cancelSent()).isTrue();
        assertThat(r.stopSent()).isTrue();
        tracker.tick();
        tracker.tick();
        assertThat(port.mutations()).hasSize(2);
    }

    @Test
    void anItemWhoseBuildDoesNotAppearWithinTheBoundIsStoppedByTheNextPassOnce() {
        long n = batch("team/app", 182);
        port.queue.put(182L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/app")));
        port.startsWhileCancelling.put(182L, 41);
        port.leftReads.put(182L, 1 + BatchTracker.LEFT_REREADS); // every read of the stop pass
        port.builds.put("team/app#41", building(41));

        StopReport report = stops.stop(n, new Actor.Ui(Confirmation.PASSWORD));

        assertThat(port.mutations()).containsExactly("cancel 182 team/app");
        assertThat(report.stillTracked()).containsExactly(1);
        assertThat(report.stopRequested()).isEmpty();
        assertThat(port.calls.stream().filter(c -> c.equals("queue 182")).count())
                .isEqualTo(1 + BatchTracker.LEFT_REREADS);
        assertThat(pauses).hasSize(BatchTracker.LEFT_REREADS);
        RunRecord waiting = run(n, 1);
        assertThat(waiting.status()).isEqualTo(RunStatus.QUEUED);
        assertThat(waiting.cancelSent()).isTrue();
        assertThat(waiting.stopSent()).isFalse();
        assertThat(store.batch(n).orElseThrow().finished()).isNull();

        // the next tracking pass sees build #41: exactly one stop, no second cancel, no further waiting
        tracker.tick();
        assertThat(port.mutations()).containsExactly("cancel 182 team/app", "stop team/app#41");
        assertThat(pauses).hasSize(BatchTracker.LEFT_REREADS);
        assertThat(run(n, 1).stopSent()).isTrue();
        port.builds.put("team/app#41", done(41, "ABORTED"));
        tracker.tick();
        tracker.tick();
        assertThat(port.mutations()).containsExactly("cancel 182 team/app", "stop team/app#41");
        assertThat(port.calls).filteredOn(c -> c.startsWith("cancel? ")).hasSize(1);
        assertThat(store.batch(n).orElseThrow().status()).isEqualTo(BatchStatus.ABORTED);
    }

    /**
     * Several runs whose items left the queue without a build: the re-reads of one pass share
     * {@link BatchTracker#LEFT_REREAD_BUDGET}, so the batch lock is not held for one second per run; the runs beyond the
     * budget are stopped by later passes, each exactly once and never cancelled twice.
     */
    @Test
    void theReReadsOfItemsThatLeftTheQueueAreBoundedPerPassAndEveryRunIsStillStoppedOnce() {
        int runs = 4;
        long n = batch("team/a", 191, "team/b", 192, "team/c", 193, "team/d", 194);
        for (int i = 0; i < runs; i++) {
            long q = 191 + i;
            String job = "team/" + (char) ('a' + i);
            port.queue.put(q, new QueueItemState(QueueItemState.State.WAITING, "w", null, job(job)));
            port.startsWhileCancelling.put(q, 50 + i);
            port.leftReads.put(q, 1 + BatchTracker.LEFT_REREADS); // left without a build for a whole run's bound
            port.builds.put(job + "#" + (50 + i), building(50 + i));
        }

        StopReport report = stops.stop(n, new Actor.Ui(Confirmation.PASSWORD));

        assertThat(BatchTracker.LEFT_REREAD_BUDGET).isLessThan(runs * BatchTracker.LEFT_REREADS);
        assertThat(pauses).as("the pauses of the stop pass are bounded by the shared budget")
                .hasSize(BatchTracker.LEFT_REREAD_BUDGET).containsOnly(BatchTracker.LEFT_REREAD_PAUSE);
        assertThat(port.calls).filteredOn(c -> c.startsWith("queue ")).as("one read per run plus the budget")
                .hasSize(runs + BatchTracker.LEFT_REREAD_BUDGET);
        assertThat(port.mutations()).filteredOn(c -> c.startsWith("cancel ")).hasSize(runs);
        assertThat(port.mutations()).filteredOn(c -> c.startsWith("stop ")).isEmpty();
        assertThat(report.stillTracked()).hasSize(runs);

        for (int pass = 0; pass < 5; pass++) {
            int before = pauses.size();
            tracker.tick();
            assertThat(pauses.size() - before).as("pass " + pass).isLessThanOrEqualTo(BatchTracker.LEFT_REREAD_BUDGET);
        }
        List<String> mutations = port.mutations();
        for (int i = 0; i < runs; i++) {
            String job = "team/" + (char) ('a' + i);
            assertThat(mutations).as(job).containsOnlyOnce("cancel " + (191 + i) + " " + job,
                    "stop " + job + "#" + (50 + i));
            assertThat(run(n, i + 1).stopSent()).isTrue();
        }
        assertThat(mutations).hasSize(2 * runs);
        assertThat(port.calls).filteredOn(c -> c.startsWith("cancel? ")).as("never a second cancel").hasSize(runs);
    }

    @Test
    void anItemThatLeftTheQueueWithoutABuildIsNotWaitedForOutsideAStop() {
        long n = batch("team/app", 183);
        port.queue.put(183L, new QueueItemState(QueueItemState.State.STARTED, null, 42, job("team/app")));
        port.leftReads.put(183L, 1);
        port.builds.put("team/app#42", building(42));
        tracker.tick();
        assertThat(run(n, 1).status()).isEqualTo(RunStatus.QUEUED);
        assertThat(run(n, 1).queueWhy()).isNull();
        assertThat(pauses).isEmpty();
        assertThat(port.calls).containsExactly("queue 183");
        tracker.tick();
        assertThat(run(n, 1).status()).isEqualTo(RunStatus.RUNNING);
        assertThat(port.mutations()).isEmpty();
    }

    private static ListAppender<ILoggingEvent> capture() {
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        ((Logger) LoggerFactory.getLogger(BatchTracker.class)).addAppender(appender);
        return appender;
    }

    private static void release(ListAppender<ILoggingEvent> appender) {
        ((Logger) LoggerFactory.getLogger(BatchTracker.class)).detachAppender(appender);
    }

    @Test
    void everyCancelIsSentOldestQueueItemFirstBeforeAnyBuildIsStopped() {
        // a running build first, then queued runs waiting for its executor (DisableConcurrentBuilds); Jenkins gives a
        // free executor to the oldest waiting item, which here is the item of the later run
        long n = batch("team/app", 171, "team/app", 175, "team/app", 173);
        port.queue.put(171L, new QueueItemState(QueueItemState.State.STARTED, null, 30, job("team/app")));
        port.queue.put(175L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/app")));
        port.queue.put(173L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/app")));
        port.builds.put("team/app#30", building(30));
        tracker.tick();
        assertThat(run(n, 1).status()).isEqualTo(RunStatus.RUNNING);
        // run 3 left the queue between its check and its cancel (it got the executor of another build)
        port.startsWhileCancelling.put(173L, 31);
        port.builds.put("team/app#31", building(31));

        StopReport report = stops.stop(n, new Actor.Ui(Confirmation.PASSWORD));

        assertThat(port.mutations()).containsExactly("cancel 173 team/app", "cancel 175 team/app",
                "stop team/app#30", "stop team/app#31");
        assertThat(report.cancelled()).containsExactly(2);
        assertThat(report.stopRequested()).containsExactly(1, 3);
        assertThat(report.stillTracked()).isEmpty();
        tracker.tick();
        assertThat(port.mutations()).hasSize(4);
    }

    @Test
    void aStoppedBatchWhoseRunsShowUpLaterIsStoppedByTracking() {
        long n = batch("team/app", 111);
        port.failQueue = true; // Jenkins unreachable during the stop
        StopReport report = stops.stop(n, new Actor.Ui(Confirmation.PASSWORD));
        assertThat(report.stillTracked()).containsExactly(1);
        assertThat(run(n, 1).cancelSent()).isTrue();
        // the cancel failed; the run starts anyway and tracking stops the build once
        port.failQueue = false;
        port.queue.put(111L, new QueueItemState(QueueItemState.State.STARTED, null, 6, job("team/app")));
        port.builds.put("team/app#6", building(6));
        tracker.tick();
        tracker.tick();
        assertThat(port.mutations()).containsExactly("stop team/app#6");
        assertThat(run(n, 1).stopSent()).isTrue();
    }

    @Test
    void aCancelForAnotherJobIsNotSentAndTheRunBecomesUnknown() {
        long n = batch("team/app", 121);
        port.queue.put(121L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("other/job")));
        StopReport report = stops.stop(n, new Actor.Ui(Confirmation.PASSWORD));
        assertThat(port.mutations()).isEmpty();
        assertThat(port.calls).contains("cancel? 121 team/app");
        assertThat(run(n, 1).status()).isEqualTo(RunStatus.UNKNOWN);
        assertThat(report.alreadyFinished()).containsExactly(1);
    }

    @Test
    void damagedRunsAreNeverCancelledOrStopped() throws Exception {
        long n = batch("team/a", 131, "team/b", 132);
        BatchTestSupport.sql(dir, "UPDATE batch_run SET values_blob = (SELECT values_blob FROM batch_run WHERE batch = "
                + n + " AND position = 2) WHERE batch = " + n + " AND position = 1");
        port.queue.put(131L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/a")));
        port.queue.put(132L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/b")));
        StopReport report = stops.stop(n, new Actor.Ui(Confirmation.PASSWORD));
        assertThat(report.damaged()).containsExactly(1);
        assertThat(report.cancelled()).containsExactly(2);
        assertThat(port.mutations()).containsExactly("cancel 132 team/b");
        tracker.tick();
        assertThat(port.mutations()).containsExactly("cancel 132 team/b");
        // the swapped blob fails the run's seal (H15): the stored row is never written, so no cancel is recorded
        try (java.sql.Connection c = BatchTestSupport.raw(dir); java.sql.Statement st = c.createStatement();
             java.sql.ResultSet rs = st.executeQuery("SELECT cancel_sent, status FROM batch_run WHERE batch = " + n
                     + " AND position = 1")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isZero();
            assertThat(rs.getString(2)).isEqualTo("QUEUED");
        }
        assertThat(port.calls).as("no request of any kind for the damaged run").noneMatch(c -> c.contains("131"));
        assertThat(run(n, 1).status()).isEqualTo(RunStatus.UNKNOWN);
        assertThat(run(n, 1).reason()).isEqualTo(BatchTracker.DAMAGED);
    }

    // ------------------------------------------------------------------------------- edited job names (H7, H10)

    /** Edits the plain-text job column of a run like someone with write access to {@code batches.db}. */
    private void forge(long n, int position, String job) {
        try {
            BatchTestSupport.sql(dir, "UPDATE batch_run SET job = '" + job + "' WHERE batch = " + n
                    + " AND position = " + position);
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private void assertNoRequestMentions(String... parts) {
        for (String part : parts) {
            assertThat(port.calls).as("requests naming " + part).noneMatch(c -> c.contains(part));
        }
    }

    /** The run is shown as damaged: UNKNOWN, no queue item or build that a request could use (decision H15). */
    private void assertDamaged(long n, int position) {
        RunRecord r = run(n, position);
        assertThat(r.status()).isEqualTo(RunStatus.UNKNOWN);
        assertThat(r.reason()).isEqualTo(BatchTracker.DAMAGED);
        assertThat(r.queueId()).isNull();
        assertThat(r.build()).isNull();
        assertThat(store.verifyIntegrity(n)).as("the batch shows as damaged").isFalse();
    }

    /** An integer column of a run as stored, read past the store. */
    private long stored(long n, int position, String column) {
        try (java.sql.Connection c = BatchTestSupport.raw(dir); java.sql.Statement st = c.createStatement();
             java.sql.ResultSet rs = st.executeQuery("SELECT " + column + " FROM batch_run WHERE batch = " + n
                     + " AND position = " + position)) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aJobEditedWhileQueuedGetsNoRequestWhileTheOtherRunsAreTracked() {
        long n = batch("team/a", 301, "team/b", 302);
        port.queue.put(301L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/a")));
        port.queue.put(302L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/b")));
        forge(n, 1, "team/forged");
        tracker.tick();
        assertNoRequestMentions("301", "team/forged", "team/a");
        assertThat(port.calls).containsExactly("queue 302");
        assertDamaged(n, 1);
        assertThat(run(n, 2).queueWhy()).isEqualTo("w");

        // later passes send nothing for it either
        port.calls.clear();
        tracker.tick();
        tracker.pollNow(n);
        assertNoRequestMentions("301", "team/forged", "team/a");

        // the other run ends: the batch ends without claiming a result for the damaged run, and the journal record
        // marks it damaged instead of naming the edited job
        port.queue.put(302L, new QueueItemState(QueueItemState.State.STARTED, null, 4, job("team/b")));
        port.builds.put("team/b#4", done(4, "SUCCESS"));
        tracker.tick();
        BatchRecord b = store.batch(n).orElseThrow();
        assertThat(b.finished()).isNotNull();
        assertThat(b.status()).isEqualTo(BatchStatus.PARTIAL);
        assertThat(finishedRecords()).hasSize(1);
        String document = finishedRecords().getFirst().sensitive().document();
        assertThat(document).contains("\"damaged\":true").contains("\"job\":\"team/b\"")
                .doesNotContain("team/forged").doesNotContain("team/a");
        assertThat(port.mutations()).isEmpty();
    }

    @Test
    void aJobEditedWhileRunningGetsNoRequestAndTheStopReachesOnlyTheOtherRuns() {
        long n = batch("team/a", 311, "team/b", 312);
        port.queue.put(311L, new QueueItemState(QueueItemState.State.STARTED, null, 5, job("team/a")));
        port.queue.put(312L, new QueueItemState(QueueItemState.State.STARTED, null, 6, job("team/b")));
        port.builds.put("team/a#5", building(5));
        port.builds.put("team/b#6", building(6));
        port.builds.put("team/forged#5", building(5));
        tracker.tick();
        assertThat(run(n, 1).status()).isEqualTo(RunStatus.RUNNING);
        assertThat(run(n, 2).status()).isEqualTo(RunStatus.RUNNING);

        forge(n, 1, "team/forged");
        port.calls.clear();
        tracker.tick();
        assertNoRequestMentions("team/forged", "team/a");
        assertThat(port.calls).contains("build team/b#6");
        assertDamaged(n, 1);

        StopReport report = stops.stop(n, new Actor.Ui(Confirmation.PASSWORD));
        assertThat(port.mutations()).containsExactly("stop team/b#6");
        assertThat(report.stopRequested()).containsExactly(2);
        assertNoRequestMentions("team/forged", "team/a");
        tracker.tick();
        assertThat(port.mutations()).containsExactly("stop team/b#6");
    }

    @Test
    void aJobEditedBeforeAStopGetsNoCancelWhileTheOtherRunsAreCancelledAndStopped() {
        long n = batch("team/a", 321, "team/b", 322, "team/c", 323);
        port.queue.put(321L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/a")));
        port.queue.put(322L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/b")));
        port.queue.put(323L, new QueueItemState(QueueItemState.State.STARTED, null, 7, job("team/c")));
        port.builds.put("team/c#7", building(7));
        tracker.tick();
        assertThat(run(n, 3).status()).isEqualTo(RunStatus.RUNNING);

        forge(n, 1, "team/x");
        port.calls.clear();
        StopReport report = stops.stop(n, new Actor.Ui(Confirmation.PASSWORD));
        assertThat(port.mutations()).containsExactly("cancel 322 team/b", "stop team/c#7");
        assertNoRequestMentions("321", "team/x", "team/a");
        assertThat(report.damaged()).containsExactly(1);
        assertThat(report.cancelled()).containsExactly(2);
        assertThat(report.stopRequested()).containsExactly(3);
        assertThat(stored(n, 1, "cancel_sent")).as("no cancel was sent or recorded").isZero();
        assertDamaged(n, 1);
        // the stop record lists the damaged run by position only
        String stopDocument = journal.stream().filter(e -> e.operation().equals(BatchJournal.STOP)).findFirst()
                .orElseThrow().sensitive().document();
        assertThat(stopDocument).contains("\"damaged\":[{\"position\":1}]").doesNotContain("team/x");

        port.calls.clear();
        tracker.tick();
        assertNoRequestMentions("321", "team/x", "team/a");
    }

    /** A row edited after the pass checked it is caught before the next request of the same pass uses it. */
    @Test
    void aJobEditedDuringAPassIsCaughtBeforeTheNextRequest() {
        long n = batch("team/a", 331);
        port.queue.put(331L, new QueueItemState(QueueItemState.State.STARTED, null, 9, job("team/a")));
        port.builds.put("team/a#9", building(9));
        port.builds.put("team/forged#9", building(9));
        port.onQueueRead.put(331L, () -> forge(n, 1, "team/forged"));
        tracker.tick();
        assertThat(port.calls).containsExactly("queue 331");
        assertDamaged(n, 1);
    }

    /** The same for a stop: the edit lands between the queue read and the stop of the build. */
    @Test
    void aJobEditedDuringAStopIsNeverStopped() {
        long n = batch("team/a", 341);
        port.queue.put(341L, new QueueItemState(QueueItemState.State.STARTED, null, 3, job("team/a")));
        port.builds.put("team/a#3", building(3));
        port.builds.put("team/forged#3", building(3));
        port.onQueueRead.put(341L, () -> forge(n, 1, "team/forged"));
        stops.stop(n, new Actor.Ui(Confirmation.PASSWORD));
        assertThat(port.mutations()).isEmpty();
        // the cancel check (no POST: the item had left the queue) still named the genuine job, then the edit landed
        assertThat(port.calls).containsExactly("cancel? 341 team/a", "queue 341");
        assertDamaged(n, 1);
    }

    /**
     * A run that tracking already ended as damaged stays damaged in a later stop: the stop report and its journal
     * record list it by position only, never under its stored name and never as "already finished".
     */
    @Test
    void aRunAlreadyEndedAsDamagedIsReportedAsDamagedByALaterStop() throws Exception {
        long n = batch("team/a", 351, "team/b", 352);
        port.queue.put(351L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/a")));
        port.queue.put(352L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/b")));
        forge(n, 1, "team/forged");
        tracker.tick();
        assertDamaged(n, 1);
        assertThat(store.batch(n).orElseThrow().finished()).isNull();

        port.calls.clear();
        StopReport report = stops.stop(n, new Actor.Ui(Confirmation.PASSWORD));
        assertThat(report.damaged()).containsExactly(1);
        assertThat(report.alreadyFinished()).isEmpty();
        assertThat(report.cancelled()).containsExactly(2);
        assertThat(report.jobs()).containsOnlyKeys(2);
        assertThat(port.mutations()).containsExactly("cancel 352 team/b");
        assertNoRequestMentions("351", "team/forged", "team/a");
        String stopDocument = journal.stream().filter(e -> e.operation().equals(BatchJournal.STOP)).findFirst()
                .orElseThrow().sensitive().document();
        tools.jackson.databind.JsonNode d = tools.jackson.databind.json.JsonMapper.builder().build()
                .readTree(stopDocument);
        assertThat(d.get("alreadyFinished")).isEmpty();
        assertThat(d.get("damaged").toString()).isEqualTo("[{\"position\":1}]");
        assertThat(d.get("cancelled").toString()).isEqualTo("[{\"position\":2,\"job\":\"team/b\"}]");
        assertThat(stopDocument).doesNotContain("team/forged").doesNotContain("team/a\"");
    }

    // ------------------------------------------------------------------------------- edited tracking data (H15)

    /** Queue ids swapped between two runs: neither run is followed, cancelled or stopped by the swapped id. */
    @Test
    void queueIdsSwappedBetweenRunsGetNoRequest() throws Exception {
        long n = batch("team/a", 401, "team/b", 402, "team/c", 403);
        BatchTestSupport.sql(dir, "UPDATE batch_run SET queue_id = CASE position WHEN 1 THEN 402 ELSE 401 END"
                + " WHERE batch = " + n + " AND position IN (1, 2)");
        for (long q = 401; q <= 403; q++) {
            port.queue.put(q, new QueueItemState(QueueItemState.State.WAITING, "w", null,
                    job("team/" + (char) ('a' + q - 401))));
        }
        tracker.tick();
        StopReport report = stops.stop(n, new Actor.Ui(Confirmation.PASSWORD));
        tracker.tick();
        assertNoRequestMentions("401", "402", "team/a", "team/b");
        assertThat(port.mutations()).containsExactly("cancel 403 team/c");
        assertThat(report.damaged()).containsExactly(1, 2);
        assertDamaged(n, 1);
        assertDamaged(n, 2);
        assertThat(stored(n, 1, "cancel_sent") + stored(n, 2, "cancel_sent")).isZero();
    }

    /** An arbitrary queue id or build number of a run makes it damaged; no request ever uses the stored value. */
    @ParameterizedTest
    @ValueSource(strings = {"queue_id = 999", "queue_id = NULL", "build_number = 98", "build_number = 7",
            "status = 'SUCCESS'", "stop_sent = 1", "reason = 'forged'"})
    void anEditedTrackingFieldMakesTheRunDamagedAndGetsNoRequest(String edit) throws Exception {
        long n = batch("team/a", 411, "team/b", 412);
        port.queue.put(411L, new QueueItemState(QueueItemState.State.STARTED, null, 6, job("team/a")));
        port.queue.put(412L, new QueueItemState(QueueItemState.State.STARTED, null, 7, job("team/b")));
        port.builds.put("team/a#6", building(6));
        port.builds.put("team/b#7", building(7));
        tracker.tick();
        assertThat(run(n, 1).status()).isEqualTo(RunStatus.RUNNING);
        BatchTestSupport.sql(dir, "UPDATE batch_run SET " + edit + " WHERE batch = " + n + " AND position = 1");
        port.calls.clear();
        tracker.tick();
        StopReport report = stops.stop(n, new Actor.Ui(Confirmation.PASSWORD));
        assertNoRequestMentions("411", "team/a", "999", "#98");
        assertThat(port.mutations()).containsExactly("stop team/b#7");
        assertThat(report.damaged()).containsExactly(1);
        assertDamaged(n, 1);
    }

    /** A missing last row or an added row makes the batch damaged; it never ends as a success. */
    @ParameterizedTest
    @ValueSource(strings = {"DELETE FROM batch_run WHERE batch = {n} AND position = 3",
            "INSERT INTO batch_run (batch, position, job, status, sent, queue_id, values_blob, seal) SELECT batch, 4,"
                    + " job, status, sent, 424, values_blob, seal FROM batch_run WHERE batch = {n} AND position = 3"})
    void aMissingOrAddedRowMakesTheBatchDamaged(String edit) throws Exception {
        long n = batch("team/a", 421, "team/b", 422, "team/c", 423);
        BatchTestSupport.sql(dir, edit.replace("{n}", Long.toString(n)));
        assertThat(store.verifyIntegrity(n)).isFalse();
        for (long q = 421; q <= 424; q++) {
            port.queue.put(q, new QueueItemState(QueueItemState.State.STARTED, null, (int) q - 400, job("team/a")));
        }
        port.builds.put("team/a#21", done(21, "SUCCESS"));
        port.builds.put("team/b#22", done(22, "SUCCESS"));
        port.builds.put("team/c#23", done(23, "SUCCESS"));
        port.builds.put("team/a#24", done(24, "SUCCESS"));
        tracker.tick();
        tracker.tick();
        assertNoRequestMentions("424", "#24");
        assertThat(store.runs(n)).filteredOn(r -> r.position() == 4)
                .allSatisfy(r -> assertThat(r.reason()).isEqualTo(BatchTracker.DAMAGED));
        assertThat(store.batch(n).orElseThrow().status()).as("a damaged batch never claims success")
                .isNotEqualTo(BatchStatus.SUCCESS);
    }

    /** The batch row is sealed: an edited batch row stops all tracking of the batch and is shown as damaged. */
    @ParameterizedTest
    @ValueSource(strings = {"status = 'SUCCESS'", "stop_requested_ms = 1", "run_count = 3", "name = 'forged'",
            "batch_id = zeroblob(16)"})
    void anEditedBatchRowStopsAllRequestsForTheBatch(String edit) throws Exception {
        long n = batch("team/a", 431, "team/b", 432);
        BatchTestSupport.sql(dir, "UPDATE batch SET " + edit + " WHERE number = " + n);
        port.queue.put(431L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/a")));
        port.queue.put(432L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/b")));
        tracker.tick();
        assertThat(store.verifyIntegrity(n)).isFalse();
        assertThat(port.calls).as("no request for any run of the batch").isEmpty();
        assertThat(store.authenticatedBatch(n).orElseThrow().headerIntact()).isFalse();
    }

    /** The finish record of a damaged run carries neither the stored job nor the stored build number. */
    @Test
    void theFinishRecordOfADamagedRunHasNoJobAndNoBuildNumber() throws Exception {
        long n = batch("team/a", 361, "team/b", 362);
        port.queue.put(361L, new QueueItemState(QueueItemState.State.STARTED, null, 5, job("team/a")));
        port.builds.put("team/a#5", done(5, "SUCCESS"));
        port.queue.put(362L, new QueueItemState(QueueItemState.State.WAITING, "w", null, job("team/b")));
        tracker.tick();
        assertThat(run(n, 1).status()).isEqualTo(RunStatus.SUCCESS);
        BatchTestSupport.sql(dir, "UPDATE batch_run SET job = 'team/forged', build_number = 98 WHERE batch = " + n
                + " AND position = 1");

        port.queue.put(362L, new QueueItemState(QueueItemState.State.STARTED, null, 4, job("team/b")));
        port.builds.put("team/b#4", done(4, "SUCCESS"));
        tracker.tick();
        assertThat(finishedRecords()).hasSize(1);
        tools.jackson.databind.JsonNode d = tools.jackson.databind.json.JsonMapper.builder().build()
                .readTree(finishedRecords().getFirst().sensitive().document());
        assertThat(d.get("damaged").asBoolean()).isTrue();
        tools.jackson.databind.JsonNode first = d.get("runs").get(0);
        assertThat(first.get("position").asInt()).isEqualTo(1);
        assertThat(first.get("damaged").asBoolean()).isTrue();
        assertThat(first.has("job")).isFalse();
        assertThat(first.has("build")).as("the stored build number of a damaged run is not authenticated").isFalse();
        tools.jackson.databind.JsonNode second = d.get("runs").get(1);
        assertThat(second.get("job").asString()).isEqualTo("team/b");
        assertThat(second.get("build").asInt()).isEqualTo(4);
        assertThat(port.calls).noneMatch(c -> c.contains("team/forged") || c.contains("#98"));
    }

    @Test
    void aFinishedBatchIsNotChangedByAStop() {
        long n = batch("team/app", 141);
        port.queue.put(141L, new QueueItemState(QueueItemState.State.STARTED, null, 1, job("team/app")));
        port.builds.put("team/app#1", done(1, "SUCCESS"));
        tracker.tick();
        assertThat(store.batch(n).orElseThrow().status()).isEqualTo(BatchStatus.SUCCESS);
        StopReport report = stops.stop(n, new Actor.Ui(Confirmation.PASSWORD));
        assertThat(report.finishedBefore()).isTrue();
        assertThat(report.summary()).contains("had already finished");
        assertThat(store.batch(n).orElseThrow().status()).isEqualTo(BatchStatus.SUCCESS);
        assertThat(store.batch(n).orElseThrow().stopRequested()).isNull();
        assertThat(port.mutations()).isEmpty();
    }

    @Test
    void unknownBatchesAndDraftsCannotBeStopped() {
        assertThatThrownBy(() -> stops.stop(999, new Actor.Ui(Confirmation.PASSWORD)))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND));
        long d = store.insertBatch(BatchTestSupport.draft("d", BatchTestSupport.TOKEN_ID),
                List.of(BatchTestSupport.draftRun("team/app")));
        assertThatThrownBy(() -> stops.stop(d, new Actor.Ui(Confirmation.PASSWORD)))
                .isInstanceOfSatisfying(GatewayException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT));
        assertThat(store.batch(d).orElseThrow().status()).isEqualTo(BatchStatus.DRAFT);
        assertThat(port.calls).isEmpty();
        assertThat(journal).isEmpty();
    }

    @Test
    void aStopWhileLockedSendsNothing() {
        long n = batch("team/app", 151);
        locked.set(true);
        assertThatThrownBy(() -> stops.stop(n, new Actor.Ui(Confirmation.PASSWORD)))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.VAULT_LOCKED));
        assertThat(port.calls).isEmpty();
    }

    // ------------------------------------------------------------------------------- grid

    @Test
    void theGridUnitesStageNamesInOrderOfFirstAppearance() {
        long n = batch("team/a", 161, "team/b", 162, "team/c", 0);
        store.updateRun(run(n, 1).update().status(RunStatus.RUNNING).build(1).started(BatchTestSupport.T0)
                .stages(List.of(new StageCell("1", "Build", "SUCCESS", BatchTestSupport.T0, 1000, false, null),
                        new StageCell("2", "Test", "IN_PROGRESS", BatchTestSupport.T0, 1000, true, 500L))).build());
        store.updateRun(run(n, 2).update().status(RunStatus.RUNNING).build(2).kind(JobKind.FREESTYLE)
                .started(BatchTestSupport.T0).estimatedMs(100_000L).build());
        store.updateRun(run(n, 3).update().status(RunStatus.SKIPPED).reason("Disabled in Jenkins").build());
        BatchGrid grid = BatchGrid.of(store.runs(n), BatchTestSupport.T0.plusSeconds(250));
        assertThat(grid.columns()).containsExactly("Build", "Test");
        assertThat(grid.rows().get(0).hasStages()).isTrue();
        assertThat(grid.rows().get(0).durationMs()).isEqualTo(250_000L);
        BatchGrid.Row freestyle = grid.rows().get(1);
        assertThat(freestyle.hasStages()).isFalse();
        assertThat(freestyle.progressPercent()).isEqualTo(100);
        assertThat(freestyle.slow()).isTrue(); // 250 s > 2 x 100 s and > 100 s + 60 s
        assertThat(grid.rows().get(2).cells()).containsOnlyNulls();
    }

    // ------------------------------------------------------------------------------- fake

    /** A Jenkins port that records every call; a cancel or stop changes its own state like Jenkins does. */
    static final class FakePort implements JenkinsPort {
        final Map<Long, QueueItemState> queue = new ConcurrentHashMap<>();
        final Map<String, Integer> byQueueId = new ConcurrentHashMap<>();
        final Map<String, BuildInfo> builds = new ConcurrentHashMap<>();
        final Map<String, List<StageInfo>> stages = new ConcurrentHashMap<>();
        final Map<String, Map<String, List<Long>>> history = new ConcurrentHashMap<>();
        /**
         * Queue items that leave the queue (as this build) between the check and the cancel. As in Jenkins, the POST is
         * sent and answered with 500, which the port reports as ALREADY_LEFT_QUEUE.
         */
        final Map<Long, Integer> startsWhileCancelling = new ConcurrentHashMap<>();
        /** Queue items whose cancel POST is answered with 500 although they still wait (ALREADY_LEFT_QUEUE). */
        final java.util.Set<Long> cancelFailsButStillWaits = ConcurrentHashMap.newKeySet();
        /**
         * Queue items cancelled by someone else just before the gateway's cancel arrives: the POST is sent and answered
         * "already left" (404, 422 or 500 in Jenkins), reported as ALREADY_LEFT_QUEUE; the item is then cancelled.
         */
        final java.util.Set<Long> cancelledByOthersWhileCancelling = ConcurrentHashMap.newKeySet();
        /**
         * Queue items that Jenkins reports as left without a build ({@code LEFT}) for this many more reads, whatever
         * {@link #queue} says; then {@link #queue} applies again.
         */
        final Map<Long, Integer> leftReads = new ConcurrentHashMap<>();
        final List<String> calls = new CopyOnWriteArrayList<>();
        /** Runs once when the queue item is read (after the request was recorded): edits the store mid-pass. */
        final Map<Long, Runnable> onQueueRead = new ConcurrentHashMap<>();
        volatile boolean failQueue;

        List<String> mutations() {
            return calls.stream().filter(c -> c.startsWith("cancel ") || c.startsWith("stop ")).toList();
        }

        @Override
        public QueueItemState queueItem(JenkinsCall c, long queueId) {
            calls.add("queue " + queueId);
            Runnable hook = onQueueRead.remove(queueId);
            if (hook != null) {
                hook.run();
            }
            if (failQueue) {
                throw new GatewayException(ErrorCode.UPSTREAM_ERROR, "Jenkins answered with HTTP 503.", null, null);
            }
            Integer left = leftReads.get(queueId);
            if (left != null && left > 0) {
                leftReads.put(queueId, left - 1);
                QueueItemState q = queue.get(queueId);
                return new QueueItemState(QueueItemState.State.LEFT, null, null, q == null ? null : q.job());
            }
            return queue.getOrDefault(queueId, new QueueItemState(QueueItemState.State.GONE, null, null, null));
        }

        @Override
        public OptionalInt buildByQueueId(JenkinsCall c, JobName job, long queueId) {
            calls.add("byQueueId " + job.fullName() + " " + queueId);
            Integer b = byQueueId.get(job.fullName() + "/" + queueId);
            return b == null ? OptionalInt.empty() : OptionalInt.of(b);
        }

        @Override
        public Optional<BuildInfo> build(JenkinsCall c, JobName job, int number) {
            calls.add("build " + job.fullName() + "#" + number);
            return Optional.ofNullable(builds.get(job.fullName() + "#" + number));
        }

        @Override
        public Optional<List<StageInfo>> stages(JenkinsCall c, JobName job, int number) {
            calls.add("stages " + job.fullName() + "#" + number);
            return Optional.ofNullable(stages.get(job.fullName() + "#" + number));
        }

        @Override
        public Map<String, List<Long>> recentStageDurations(JenkinsCall c, JobName job, int completedRuns) {
            calls.add("history " + job.fullName());
            assertThat(completedRuns).isEqualTo(SlowStageRule.HISTORY_BUILDS);
            return history.getOrDefault(job.fullName(), Map.of());
        }

        @Override
        public MutationOutcome cancelQueueItem(JenkinsCall c, long queueId, JobName expectedJob) {
            calls.add("cancel? " + queueId + " " + expectedJob.fullName());
            if (failQueue) {
                throw new GatewayException(ErrorCode.UPSTREAM_ERROR, "Jenkins answered with HTTP 503.", null, null);
            }
            QueueItemState q = queue.get(queueId);
            if (q == null || q.state() == QueueItemState.State.GONE) {
                return MutationOutcome.ALREADY_LEFT_QUEUE;
            }
            if (!q.job().map(expectedJob::equals).orElse(false)) {
                return MutationOutcome.JOB_MISMATCH;
            }
            if (q.state() != QueueItemState.State.WAITING) {
                return MutationOutcome.ALREADY_LEFT_QUEUE; // no POST
            }
            calls.add("cancel " + queueId + " " + expectedJob.fullName());
            Integer started = startsWhileCancelling.get(queueId);
            if (started != null) {
                queue.put(queueId, new QueueItemState(QueueItemState.State.STARTED, null, started, q.job()));
                return MutationOutcome.ALREADY_LEFT_QUEUE; // Jenkins answers 500 (API-NOTES summary item 14)
            }
            if (cancelFailsButStillWaits.contains(queueId)) {
                return MutationOutcome.ALREADY_LEFT_QUEUE; // a 500 that left the item waiting
            }
            if (cancelledByOthersWhileCancelling.contains(queueId)) {
                queue.put(queueId, new QueueItemState(QueueItemState.State.CANCELLED, null, null, q.job()));
                return MutationOutcome.ALREADY_LEFT_QUEUE; // answered "already left"
            }
            queue.put(queueId, new QueueItemState(QueueItemState.State.CANCELLED, null, null, q.job()));
            return MutationOutcome.SENT;
        }

        @Override
        public MutationOutcome stopBuild(JenkinsCall c, JobName job, int number) {
            BuildInfo b = builds.get(job.fullName() + "#" + number);
            if (b == null || !b.building()) {
                calls.add("stop? " + job.fullName() + "#" + number);
                return MutationOutcome.NOT_RUNNING;
            }
            calls.add("stop " + job.fullName() + "#" + number);
            return MutationOutcome.SENT;
        }

        @Override
        public TriggerOutcome trigger(JenkinsCall c, JobName job, Map<String, String> values,
                                      Map<String, List<String>> constraintsOrNull, TriggerParameters.Mode mode,
                                      String fieldPrefix) {
            calls.add("trigger " + job.fullName());
            throw new AssertionError("tracking never triggers");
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
