package io.jgw.batch;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.batch.BatchLauncherTest.Call;
import io.jgw.batch.BatchLauncherTest.TriggerPort;
import io.jgw.core.AgentPrincipal;
import io.jgw.core.AgentTokenStatus;
import io.jgw.core.AllowRule;
import io.jgw.core.Allowlist;
import io.jgw.core.CancellationToken;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.HourlyBudget;
import io.jgw.core.JenkinsCall;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.JournalEntry;
import io.jgw.core.JournalNotes;
import io.jgw.core.Limits;
import io.jgw.core.MutationTracker;
import io.jgw.core.PolicySnapshot;
import io.jgw.core.SecretScanner;
import io.jgw.core.TriggerOutcome;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/**
 * {@link BatchLauncher} for batches with a delay between their runs: one chain in position order, the pause only after
 * a real send, exact due times from the stored schedule (also after a restart), stop and lock during a wait,
 * continuation after an unlock, the 30-minute limit, the checks against the current policy at every send, forged
 * schedules, never a second POST for a run, and the journal records of the launch, of every later send and of a
 * continuation (decision H22). The clock and the waiter are injected: nothing really sleeps for the delay.
 */
class DelayedLaunchTest {

    static final Instant T0 = BatchTestSupport.T0;
    static final String TOKEN = "tok-agent";
    static final String P1 = "runs[0].parameters.";
    static final String P2 = "runs[1].parameters.";
    static final String P3 = "runs[2].parameters.";
    static final String P4 = "runs[3].parameters.";

    @TempDir
    java.nio.file.Path dir;

    final TriggerPort port = new TriggerPort();
    final JobBrowserTest.CountingGate gate = new JobBrowserTest.CountingGate();
    final BatchTestSupport.Keys keys = new BatchTestSupport.Keys();
    final MutableClock clock = new MutableClock(T0);
    /** The saved Jenkins connection that every call is built from; a test changes it like Settings, Jenkins connection. */
    final AtomicReference<Connection> connection = new AtomicReference<>(Connection.ORIGINAL);
    /** The monotonic time of the launcher, in nanoseconds; moved only by the waiter (or the test). */
    final AtomicLong nanos = new AtomicLong(1_000_000_000L);
    final FakeWaiter waiter = new FakeWaiter();
    final AtomicReference<CancellationToken> cancellation = new AtomicReference<>(new CancellationToken());
    final AtomicReference<PolicySnapshot> policy = new AtomicReference<>(agentPolicy(AllowRule.of("team/**", true,
            true, false)));
    final Set<String> validTokens = ConcurrentHashMap.newKeySet();
    final FakeBudget budget = new FakeBudget(100);
    /** The time of every POST, in the order sent. */
    final List<Instant> postTimes = new CopyOnWriteArrayList<>();
    /** Every journal record the batch package wrote, in order. */
    final List<JournalEntry> journaled = new CopyOnWriteArrayList<>();
    /** When set, the journal sink throws it instead of recording (a journal that cannot be written). */
    final AtomicReference<RuntimeException> journalFailure = new AtomicReference<>();
    BatchStore store;
    BatchJournal journal;
    BatchLauncher launcher;
    LaunchService launches;

    @BeforeEach
    void setUp() {
        store = new BatchStore(dir, keys);
        validTokens.add(TOKEN);
        BatchJournal.Sink sink = e -> {
            RuntimeException fail = journalFailure.get();
            if (fail != null) {
                throw fail;
            }
            journaled.add(e);
        };
        journal = new BatchJournal(store, new StaticListableBeanFactory(Map.of("sink", sink))
                .getBeanProvider(BatchJournal.Sink.class));
        launcher = newLauncher();
        launches = new LaunchService(store, launcher, journal, policy::get, clock);
        port.whilePosting = c -> postTimes.add(clock.instant());
    }

    @AfterEach
    void tearDown() {
        waiter.kill = true;
        store.close();
    }

    // ================================================================================================ fixtures

    /** A launcher over the same store (a new process after a restart, when used as a second instance). */
    private BatchLauncher newLauncher() {
        AgentTokenStatus tokens = id -> {
            if (keys.key.get() == null) {
                throw GatewayException.vaultLocked();
            }
            return validTokens.contains(id);
        };
        return new BatchLauncher(store, port, policy::get, p -> call(), () -> gate, clock,
                new BatchCompletion(store, journal, clock), b -> { }, waiter, () -> tokens, () -> budget, nanos::get);
    }

    private JenkinsCall call() {
        Connection c = connection.get();
        JenkinsEndpoint endpoint = new JenkinsEndpoint(URI.create(c.url()), c.username(), c.token().toCharArray(),
                c.caPem(), true);
        return new JenkinsCall(endpoint, Limits.defaults(), SecretScanner.none(), Instant.now().plusSeconds(30),
                cancellation.get(), new MutationTracker());
    }

    static PolicySnapshot agentPolicy(AllowRule... rules) {
        return agentPolicy(Set.of(BatchesCreateHandler.ID, BatchesRerunHandler.ID), rules);
    }

    static PolicySnapshot agentPolicy(Set<String> operations, AllowRule... rules) {
        return new PolicySnapshot(1, operations, Allowlist.of(List.of(rules)), Limits.defaults());
    }

    /** A Jenkins connection as saved in the vault (test values only). */
    record Connection(String url, String username, String token, String caPem) {
        static final Connection ORIGINAL = new Connection("http://127.0.0.1:1/", "gateway-test",
                "11aabbccddeeff00112233445566778899", null);
    }

    /**
     * Stores a launched batch the way {@link BatchLauncher#launch} does before it starts sending: a batch with a delay is
     * bound to the current connection. For batches that the test then hands to a recovery (an earlier process).
     */
    private long insertBound(NewBatch batch, List<NewRun> runs) {
        long n = store.insertBatch(batch, runs);
        if (batch.delaySeconds() != null) {
            JenkinsEndpoint e = call().endpoint();
            assertThat(store.bindJenkins(n, e.baseUrl().toString(), e.username())).isTrue();
        }
        return n;
    }

    private static NewRun stored(String job, String message) {
        return new NewRun(JobName.parse(job), JobKind.PIPELINE, Map.of("TARGET", "dev", "MESSAGE", message),
                BatchTestSupport.definitions());
    }

    private static List<NewRun> runs(String... jobs) {
        List<NewRun> out = new ArrayList<>();
        for (int i = 0; i < jobs.length; i++) {
            out.add(stored(jobs[i], "m" + (i + 1)));
        }
        return out;
    }

    private static NewBatch uiBatch(Integer delay) {
        return new NewBatch("ui", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING, T0, T0, null, null, null, null,
                "password", delay);
    }

    private static NewBatch agentBatch(Integer delay, Long rerunOf) {
        return new NewBatch("agent", BatchStore.AGENT_SOURCE_PREFIX + "bot", TOKEN, BatchStatus.RUNNING, T0, T0,
                rerunOf, rerunOf == null ? null : RerunKind.ALL, null, null, LaunchService.AGENT_CONFIRMATION, delay);
    }

    /** Launches a stored batch with this launcher; the plan is the jobs as stored. */
    private long launch(NewBatch batch, String... jobs) {
        return launcher.launch(() -> store.insertBatch(batch, runs(jobs)),
                java.util.Arrays.stream(jobs).map(JobName::parse).toList(), Map.of(), batch.delaySeconds(), n -> { });
    }

    private Map<Integer, RunRecord> runsOf(long n) {
        Map<Integer, RunRecord> m = new TreeMap<>();
        store.runs(n).forEach(r -> m.put(r.position(), r));
        return m;
    }

    private static List<String> prefixes(List<Call> calls) {
        return calls.stream().map(Call::prefix).toList();
    }

    /** Waits until the chain of {@code n} sleeps in the waiter (hold mode). */
    private void awaitSleeping() throws InterruptedException {
        assertThat(waiter.sleeping.tryAcquire(10, TimeUnit.SECONDS)).as("the chain sleeps").isTrue();
    }

    /** Waits until no run of {@code n} is PENDING (written by background work). */
    private void awaitNoPending(long n) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (runsOf(n).values().stream().anyMatch(r -> r.status() == RunStatus.PENDING)
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
    }

    /** A clock the test moves. */
    static final class MutableClock extends Clock {
        final AtomicReference<Instant> now;

        MutableClock(Instant start) {
            now = new AtomicReference<>(start);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }

        void set(Instant t) {
            now.set(t);
        }
    }

    /**
     * The waiter of the tests: records every due time and monotonic deadline. By default it moves the wall clock and the
     * monotonic time forward together until the first of the due time and the deadline is reached (the wall clock plus
     * {@link #jump}) and returns at once. With {@link #hold} it blocks (and releases {@link #sleeping}) until
     * the chain is woken or the test lets it go ({@link #release}), and then moves the clock to the due time unless told
     * not to. With {@link #monotonic} it moves the monotonic time to the deadline instead and leaves the wall clock where
     * it is (a wall clock that stays behind, for example because it was set back).
     */
    final class FakeWaiter implements BatchLauncher.Waiter {
        final List<Instant> dues = new CopyOnWriteArrayList<>();
        final List<Long> deadlines = new CopyOnWriteArrayList<>();
        volatile boolean monotonic;
        final Semaphore sleeping = new Semaphore(0);
        final Semaphore release = new Semaphore(0);
        volatile boolean hold;
        volatile boolean kill;
        volatile Duration jump = Duration.ZERO;
        /** Whether the chain was woken (not released) the last time. */
        volatile boolean woken;

        @Override
        public void await(Instant due, long deadlineNanos, BatchLauncher.Wakeup wakeup) throws InterruptedException {
            dues.add(due);
            deadlines.add(deadlineNanos);
            if (kill) {
                throw new InterruptedException("process gone");
            }
            if (hold) {
                sleeping.release();
                while (true) {
                    if (kill) {
                        throw new InterruptedException("process gone");
                    }
                    if (wakeup.await(Duration.ofMillis(10))) {
                        woken = true;
                        return; // woken: the clock stays where it is
                    }
                    if (release.tryAcquire()) {
                        break;
                    }
                }
            }
            woken = false;
            if (monotonic) {
                nanos.accumulateAndGet(deadlineNanos, Math::max);
                return;
            }
            // both clocks advance together until the first of the two is reached; the wall clock also jumps
            Duration step = Duration.between(clock.instant(), due);
            Duration monotonicLeft = Duration.ofNanos(deadlineNanos - nanos.get());
            if (monotonicLeft.compareTo(step) < 0) {
                step = monotonicLeft;
            }
            if (step.isNegative()) {
                step = Duration.ZERO;
            }
            nanos.addAndGet(step.toNanos());
            clock.set(clock.instant().plus(step).plus(jump));
        }
    }

    /** An hourly trigger window of {@code max} entries (one window for the whole test). */
    static final class FakeBudget implements HourlyBudget {
        final AtomicInteger used = new AtomicInteger();
        final AtomicInteger reserves = new AtomicInteger();
        volatile int max;

        FakeBudget(int max) {
            this.max = max;
        }

        @Override
        public synchronized Reservation reserve(Kind kind, int count, Limits limits) {
            assertThat(kind).isEqualTo(Kind.TRIGGER);
            if (used.get() + count > max) {
                throw new GatewayException(ErrorCode.RATE_LIMITED, "Hourly limit for triggers reached: " + count
                        + " needed, " + (max - used.get()) + " of " + max + " left this hour.", null, null);
            }
            reserves.incrementAndGet();
            used.addAndGet(count);
            AtomicInteger held = new AtomicInteger(count);
            return new Reservation() {
                @Override
                public void refund(int n) {
                    synchronized (FakeBudget.this) {
                        int r = Math.min(Math.max(0, n), held.get());
                        held.addAndGet(-r);
                        used.addAndGet(-r);
                    }
                }

                @Override
                public int held() {
                    return held.get();
                }
            };
        }
    }

    // ================================================================================================ the schedule

    /** One chain by position across jobs, each POST exactly at its due time, the first at once. */
    @Test
    void runsAreSentOneChainByPositionEachAtItsDueTime() throws Exception {
        port.runOutcomes.put(P1, new TriggerOutcome.Queued(11, Map.of(), List.of()));
        port.runOutcomes.put(P2, new TriggerOutcome.Queued(12, Map.of(), List.of()));
        port.runOutcomes.put(P3, new TriggerOutcome.Queued(13, Map.of(), List.of()));
        port.runOutcomes.put(P4, new TriggerOutcome.Queued(14, Map.of(), List.of()));
        long n = launches.launchFromUi(new LaunchPlan("", List.of(planRun("team/a"), planRun("team/b"),
                planRun("team/a"), planRun("team/c")), null, null, null, null, 60), new Actor.Ui(Confirmation.PASSWORD));
        launcher.awaitLaunched(n);

        assertThat(store.batch(n).orElseThrow().delaySeconds()).isEqualTo(60);
        assertThat(prefixes(port.posts)).as("strictly by position, all jobs in one chain")
                .containsExactly(P1, P2, P3, P4);
        assertThat(postTimes).as("the first at once, then exactly one delay after the previous real send")
                .containsExactly(T0, T0.plusSeconds(60), T0.plusSeconds(120), T0.plusSeconds(180));
        assertThat(waiter.dues).containsExactly(T0.plusSeconds(60), T0.plusSeconds(120), T0.plusSeconds(180));
        Map<Integer, RunRecord> r = runsOf(n);
        assertThat(r.values()).extracting(RunRecord::status).containsOnly(RunStatus.QUEUED);
        assertThat(r.values()).extracting(RunRecord::sentAt)
                .containsExactly(T0, T0.plusSeconds(60), T0.plusSeconds(120), T0.plusSeconds(180));
        assertThat(port.maxActive.values()).containsOnly(1);
        assertThat(gate.active.get()).isZero();
    }

    /** While the chain sleeps it holds no concurrency slot, and the launch counts as handled for a waiting caller. */
    @Test
    void aSleepingChainHoldsNoGateSlot() throws Exception {
        waiter.hold = true;
        long n = launch(uiBatch(600), "team/a", "team/b");
        awaitSleeping();
        assertThat(gate.active.get()).as("no slot while sleeping").isZero();
        assertThat(launcher.launching(n)).isTrue();
        assertThat(launcher.nextSendAt(n)).contains(T0.plusSeconds(600));
        assertThat(launcher.awaitLaunched(n, Duration.ofSeconds(5))).as("an agent call does not wait for the delay")
                .isTrue();
        assertThat(prefixes(port.posts)).containsExactly(P1);
        waiter.hold = false;
        waiter.release.release();
        launcher.awaitLaunched(n);
        assertThat(prefixes(port.posts)).containsExactly(P1, P2);
        assertThat(postTimes).containsExactly(T0, T0.plusSeconds(600));
        assertThat(launcher.nextSendAt(n)).isEmpty();
    }

    /**
     * A run that sent nothing (skipped, refused, failed before the POST, a busy gate) adds no pause: the next run goes
     * at once, due one delay after the last real send.
     */
    @Test
    void noPauseAfterARunThatSentNothing() throws Exception {
        port.runOutcomes.put(P2, new TriggerOutcome.Skipped(TriggerOutcome.SkipReason.DISABLED));
        port.runOutcomes.put(P3, new TriggerOutcome.Refused(GatewayException.invalidArgument(P3 + "TARGET",
                "Value is not one of the choices of 'TARGET'.")));
        port.failBeforePost.put(P4, new GatewayException(ErrorCode.UPSTREAM_ERROR, "Jenkins could not be read.", null,
                null));
        long n = launch(uiBatch(60), "team/a", "team/b", "team/c", "team/d", "team/e");
        launcher.awaitLaunched(n);

        Map<Integer, RunRecord> r = runsOf(n);
        assertThat(r.get(2).status()).isEqualTo(RunStatus.SKIPPED);
        assertThat(r.get(3).status()).isEqualTo(RunStatus.ERROR);
        assertThat(r.get(4).status()).isEqualTo(RunStatus.ERROR);
        assertThat(r.get(5).status()).isEqualTo(RunStatus.QUEUED);
        assertThat(prefixes(port.posts)).containsExactly(P1, "runs[4].parameters.");
        assertThat(postTimes).as("run 5 is due one delay after run 1, the last real send")
                .containsExactly(T0, T0.plusSeconds(60));
        assertThat(waiter.dues).as("one pause only: before run 2; runs 3 to 5 went at once")
                .containsExactly(T0.plusSeconds(60));

        // a busy gate (nothing marked, nothing sent) adds no pause either
        gate.refuse = true;
        clock.set(T0.plusSeconds(1000));
        waiter.dues.clear();
        long m = launcher.launch(() -> store.insertBatch(new NewBatch("busy", BatchStore.UI_SOURCE, null,
                BatchStatus.RUNNING, T0.plusSeconds(1000), T0.plusSeconds(1000), null, null, null, null, "window", 60),
                runs("team/a", "team/b")), List.of(JobName.parse("team/a"), JobName.parse("team/b")), Map.of(), 60,
                b -> { });
        launcher.awaitLaunched(m);
        assertThat(runsOf(m).values()).extracting(RunRecord::reason).containsOnly(BatchLauncher.NOT_SENT_BUSY);
        assertThat(waiter.dues).isEmpty();
    }

    /** A trigger whose answer was lost (UNKNOWN) may have been sent: the next run waits the full delay. */
    @Test
    void aPauseFollowsARunWithAnUnknownOutcome() throws Exception {
        port.runOutcomes.put(P1, new TriggerOutcome.Unknown(Map.of(), List.of()));
        long n = launch(uiBatch(90), "team/a", "team/b");
        launcher.awaitLaunched(n);
        assertThat(runsOf(n).get(1).status()).isEqualTo(RunStatus.UNKNOWN);
        assertThat(postTimes).containsExactly(T0, T0.plusSeconds(90));
        assertThat(waiter.dues).containsExactly(T0.plusSeconds(90));
    }

    // ================================================================================================ stop and lock

    /** A stop during a wait (through {@link StopService}) wakes the chain at once; nothing more is sent. */
    @Test
    void aStopDuringAWaitCancelsTheWaitingRunsAtOnce() throws Exception {
        port.runOutcomes.put(P1, new TriggerOutcome.Unknown(Map.of(), List.of()));
        waiter.hold = true;
        long n = launch(uiBatch(3600), "team/a", "team/b", "team/c");
        awaitSleeping();
        BatchCompletion completion = new BatchCompletion(store, null, clock);
        BatchTracker tracker = new BatchTracker(store, port, policy::get, s -> call(), () -> gate, completion, clock,
                false, d -> { });
        StopService stops = new StopService(store, tracker, null, completion, clock, launcher::wake);
        stops.stop(n, new Actor.Ui(Confirmation.PASSWORD));

        launcher.awaitLaunched(n); // the chain ended without its due time being reached
        assertThat(waiter.woken).as("woken by the stop").isTrue();
        assertThat(clock.instant()).isEqualTo(T0);
        Map<Integer, RunRecord> r = runsOf(n);
        for (int p : List.of(2, 3)) {
            assertThat(r.get(p).status()).isEqualTo(RunStatus.CANCELLED);
            assertThat(r.get(p).reason()).isEqualTo("Not sent: the batch was stopped.");
            assertThat(r.get(p).sent()).isFalse();
        }
        assertThat(prefixes(port.calls)).containsExactly(P1);
        assertThat(store.batch(n).orElseThrow().status()).isEqualTo(BatchStatus.ABORTED);
        assertThat(store.batch(n).orElseThrow().finished()).isNotNull();
    }

    /** A stop stored while the chain does not notice it (no wake): its next round still sends nothing. */
    @Test
    void aStopWithoutAWakeStillSendsNothingMore() throws Exception {
        waiter.hold = true;
        long n = launch(uiBatch(60), "team/a", "team/b", "team/c");
        awaitSleeping();
        assertThat(store.requestStop(n, T0)).isTrue();
        waiter.hold = false;
        waiter.release.release();
        launcher.awaitLaunched(n);
        assertThat(runsOf(n).get(2).status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(runsOf(n).get(3).status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(prefixes(port.calls)).containsExactly(P1);
    }

    /**
     * A lock during a wait ends the chain without sending or touching the waiting runs; the unlock continues them from
     * the stored schedule, each sent exactly once.
     */
    @Test
    void aLockDuringAWaitSendsNothingUntilTheUnlockWhichContinuesTheChain() throws Exception {
        waiter.hold = true;
        long n = launch(uiBatch(60), "team/a", "team/b", "team/c");
        awaitSleeping();
        keys.key.set(null);
        cancellation.get().cancel();
        launcher.onLock();
        launcher.awaitLaunched(n);
        assertThat(waiter.woken).isTrue();
        clock.set(T0.plusSeconds(30));
        assertThat(prefixes(port.calls)).as("nothing more while locked").containsExactly(P1);
        assertThat(rawState(n, 2)).as("left waiting, untouched").isEqualTo("PENDING/0");
        assertThat(rawState(n, 3)).isEqualTo("PENDING/0");

        waiter.hold = false;
        cancellation.set(new CancellationToken());
        keys.key.set(BatchTestSupport.testKey(7));
        launcher.recover();
        awaitNoPending(n);
        waitIdle(launcher, n);
        assertThat(prefixes(port.posts)).as("each run exactly once").containsExactly(P1, P2, P3);
        assertThat(postTimes).containsExactly(T0, T0.plusSeconds(60), T0.plusSeconds(120));
        launcher.recover();
        assertThat(prefixes(port.posts)).hasSize(3);
    }

    /** A lock and an unlock while the chain sleeps and does not notice: one chain, one POST per run. */
    @Test
    void aLockAndUnlockDuringAWaitNeverStartASecondChain() throws Exception {
        waiter.hold = true;
        long n = launch(uiBatch(60), "team/a", "team/b", "team/c");
        awaitSleeping();
        keys.key.set(null);
        keys.key.set(BatchTestSupport.testKey(7));
        launcher.recover(); // the unlock's recovery: the batch is in flight
        launcher.recover();
        waiter.hold = false;
        waiter.release.release();
        launcher.awaitLaunched(n);
        assertThat(prefixes(port.posts)).containsExactly(P1, P2, P3);
        launcher.recover();
        assertThat(prefixes(port.posts)).containsExactly(P1, P2, P3);
    }

    /** Stress: locks, unlocks and recoveries racing a chain that ends: every run is sent at most once. */
    @Test
    void recoveriesRacingAChainThatALockEndsNeverSendARunTwice() throws Exception {
        for (int i = 0; i < 15; i++) {
            port.posts.clear();
            port.calls.clear();
            waiter.hold = true;
            clock.set(T0);
            long n = launch(uiBatch(60), "team/a", "team/b", "team/c");
            awaitSleeping();
            keys.key.set(null);
            launcher.onLock();
            CountDownLatch go = new CountDownLatch(1);
            List<Thread> threads = new ArrayList<>();
            for (int t = 0; t < 3; t++) {
                threads.add(Thread.startVirtualThread(() -> {
                    try {
                        go.await();
                    } catch (InterruptedException e) {
                        return;
                    }
                    keys.key.set(BatchTestSupport.testKey(7));
                    launcher.recover();
                }));
            }
            waiter.hold = false;
            go.countDown();
            for (Thread t : threads) {
                t.join();
            }
            waiter.release.drainPermits();
            awaitNoPending(n);
            waitIdle(launcher, n);
            List<String> sent = port.posts.stream().map(Call::prefix).toList();
            assertThat(sent).as("round " + i).doesNotHaveDuplicates();
            assertThat(sent).as("round " + i).containsExactly(P1, P2, P3);
            waiter.sleeping.drainPermits();
        }
    }

    /** Waits until the launcher has no background work for {@code n} (a chain started by a recovery). */
    private static void waitIdle(BatchLauncher l, long n) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (l.launching(n) && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        assertThat(l.launching(n)).isFalse();
    }

    // ================================================================================================ restart

    /**
     * A restart mid-chain (a new launcher over the same store): the unlock's recovery ends the possibly sent run as
     * UNKNOWN without a POST and sends the rest with the spacing from the stored send time.
     */
    @Test
    void aRestartContinuesFromTheStoredSendTimeAndNeverResendsAPossiblySentRun() throws Exception {
        long n = insertBound(uiBatch(60), runs("team/a", "team/b", "team/c"));
        assertThat(store.markSending(n, 1, T0.plusSeconds(5))).isTrue(); // the old process died during this POST
        clock.set(T0.plusSeconds(20));
        BatchLauncher fresh = newLauncher();
        fresh.recover();
        awaitNoPending(n);
        waitIdle(fresh, n);
        Map<Integer, RunRecord> r = runsOf(n);
        assertThat(r.get(1).status()).isEqualTo(RunStatus.UNKNOWN);
        assertThat(r.get(1).reason()).isEqualTo(BatchLauncher.MAYBE_SENT_STOPPED);
        assertThat(prefixes(port.calls)).as("run 1 never again").containsExactly(P2, P3);
        assertThat(postTimes).as("spaced from run 1's stored send time")
                .containsExactly(T0.plusSeconds(65), T0.plusSeconds(125));
        fresh.recover();
        assertThat(prefixes(port.calls)).containsExactly(P2, P3);
    }

    /** A restart while the chain sleeps: the old chain is gone, the new process continues it after the unlock. */
    @Test
    void aRestartWhileTheChainSleepsIsContinuedByTheNextProcess() throws Exception {
        port.runOutcomes.put(P1, new TriggerOutcome.Queued(5, Map.of(), List.of()));
        waiter.hold = true;
        long n = launch(uiBatch(120), "team/a", "team/b");
        awaitSleeping();
        waiter.kill = true; // the process ends
        launcher.awaitLaunched(n);
        assertThat(runsOf(n).get(2).status()).as("left waiting").isEqualTo(RunStatus.PENDING);
        waiter.kill = false;
        waiter.hold = false;
        clock.set(T0.plusSeconds(100));
        BatchLauncher fresh = newLauncher();
        fresh.recover();
        awaitNoPending(n);
        waitIdle(fresh, n);
        assertThat(prefixes(port.posts)).containsExactly(P1, P2);
        assertThat(postTimes).containsExactly(T0, T0.plusSeconds(120));
        assertThat(runsOf(n).get(1).status()).isEqualTo(RunStatus.QUEUED);
    }

    /** The counterpart of "a run left PENDING is never sent later" for batches without a delay: unchanged. */
    @Test
    void withoutADelayARecoveryStillSendsNothing() throws Exception {
        long n = store.insertBatch(uiBatch(null), runs("team/a", "team/b"));
        BatchLauncher fresh = newLauncher();
        fresh.recover();
        Map<Integer, RunRecord> r = runsOf(n);
        assertThat(r.get(1).reason()).isEqualTo(BatchLauncher.NOT_SENT_STOPPED);
        assertThat(r.get(2).reason()).isEqualTo(BatchLauncher.NOT_SENT_STOPPED);
        assertThat(port.calls).isEmpty();
        assertThat(fresh.launching(n)).isFalse();
    }

    // ================================================================================================ 30 minutes

    /** After a restart more than 30 minutes past the due time: nothing is sent; exactly 30 minutes is still sent. */
    @Test
    void aRunMoreThanThirtyMinutesOverdueAndAllLaterOnesEndAsNotSent() throws Exception {
        long late = insertBound(uiBatch(60), runs("team/a", "team/b", "team/c"));
        sentAndQueued(late, 1, T0, 31);
        long onTime = insertBound(uiBatch(60), runs("team/a", "team/b", "team/c"));
        sentAndQueued(onTime, 1, T0.plusMillis(1), 32);
        // late: due T0+60s, now 1 ms more than 30 minutes past it; onTime: due 1 ms later, exactly 30 minutes
        clock.set(T0.plusSeconds(60).plus(DelaySchedule.MAX_OVERDUE).plusMillis(1));
        BatchLauncher fresh = newLauncher();
        fresh.recover();
        awaitNoPending(late);
        awaitNoPending(onTime);
        waitIdle(fresh, late);
        waitIdle(fresh, onTime);
        for (int p : List.of(2, 3)) {
            assertThat(runsOf(late).get(p).status()).isEqualTo(RunStatus.ERROR);
            assertThat(runsOf(late).get(p).reason())
                    .isEqualTo("Not sent: the gateway was not available at the scheduled time.");
            assertThat(runsOf(late).get(p).sent()).isFalse();
        }
        assertThat(runsOf(onTime).get(2).status()).as("exactly 30 minutes late: still sent").isEqualTo(RunStatus.QUEUED);
        assertThat(runsOf(onTime).get(3).status()).isEqualTo(RunStatus.QUEUED);
        assertThat(port.posts).as("only the runs of the batch that was on time").hasSize(2);
        assertThat(port.posts).extracting(Call::values).extracting(v -> v.get("MESSAGE")).containsExactly("m2", "m3");
    }

    /** A batch that sent nothing yet is due at its start; more than 30 minutes later nothing is sent. */
    @Test
    void aBatchThatSentNothingIsDueAtItsStart() throws Exception {
        long late = insertBound(uiBatch(60), runs("team/a", "team/b"));
        clock.set(T0.plus(DelaySchedule.MAX_OVERDUE).plusSeconds(1));
        BatchLauncher fresh = newLauncher();
        fresh.recover();
        awaitNoPending(late);
        assertThat(runsOf(late).values()).extracting(RunRecord::reason).containsOnly(DelaySchedule.OVERDUE_REASON);
        assertThat(port.calls).isEmpty();

        long exact = insertBound(new NewBatch("exact", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING, T0,
                clock.instant().minus(DelaySchedule.MAX_OVERDUE), null, null, null, null, "password", 60),
                runs("team/a"));
        fresh.recover();
        awaitNoPending(exact);
        assertThat(runsOf(exact).get(1).status()).isEqualTo(RunStatus.QUEUED);
    }

    /** The machine slept (the clock jumped) while the chain waited: the late run and the later ones are not sent. */
    @Test
    void aClockThatJumpedWhileWaitingEndsTheRestAsNotSent() throws Exception {
        waiter.jump = DelaySchedule.MAX_OVERDUE.plusSeconds(1);
        long n = launch(uiBatch(60), "team/a", "team/b", "team/c");
        launcher.awaitLaunched(n);
        assertThat(prefixes(port.calls)).containsExactly(P1);
        assertThat(runsOf(n).get(2).reason()).isEqualTo(DelaySchedule.OVERDUE_REASON);
        assertThat(runsOf(n).get(3).reason()).isEqualTo(DelaySchedule.OVERDUE_REASON);
        // a jump of exactly 30 minutes is still sent
        waiter.jump = DelaySchedule.MAX_OVERDUE;
        port.calls.clear();
        long m = launcher.launch(() -> store.insertBatch(new NewBatch("j", BatchStore.UI_SOURCE, null,
                BatchStatus.RUNNING, clock.instant(), clock.instant(), null, null, null, null, "password", 60),
                runs("team/a", "team/b")), List.of(JobName.parse("team/a"), JobName.parse("team/b")), Map.of(), 60,
                b -> { });
        launcher.awaitLaunched(m);
        assertThat(prefixes(port.calls)).containsExactly(P1, P2);
    }

    private void sentAndQueued(long batch, int position, Instant sentAt, long queueId) {
        assertThat(store.markSending(batch, position, sentAt)).isTrue();
        RunRecord r = runsOf(batch).get(position);
        store.updateRun(r.update().status(RunStatus.QUEUED).queueId(queueId).queued(sentAt).build());
    }

    // ================================================================================================ agent checks

    /** Launches an agent batch and lets the first run go; the chain then sleeps (hold mode). */
    private long agentLaunchFirst(Integer delay, Long rerunOf, String... jobs) throws InterruptedException {
        waiter.hold = true;
        long n = launch(agentBatch(delay, rerunOf), jobs);
        awaitSleeping();
        assertThat(prefixes(port.posts)).containsExactly(P1);
        return n;
    }

    private void releaseAndFinish(long n) throws Exception {
        waiter.hold = false;
        waiter.release.release();
        launcher.awaitLaunched(n);
    }

    @Test
    void anAgentBatchIsCheckedAgainstTheCurrentPolicyAtEverySend() throws Exception {
        port.checkConstraints = true;
        long n = agentLaunchFirst(60, null, "team/a", "team/a");
        releaseAndFinish(n);
        assertThat(prefixes(port.posts)).containsExactly(P1, P2);
        assertThat(port.calls).as("the current rule has no constraints").allMatch(c -> c.constraints() == null);
        assertThat(budget.reserves.get()).as("one hourly entry per send").isEqualTo(2);
        assertThat(budget.used.get()).isEqualTo(2);
    }

    @Test
    void aRevokedOrExpiredTokenStopsTheLaterSends() throws Exception {
        long n = agentLaunchFirst(60, null, "team/a", "team/b", "team/c");
        validTokens.clear(); // revoked, or expired: the vault no longer reports it as valid
        releaseAndFinish(n);
        Map<Integer, RunRecord> r = runsOf(n);
        assertThat(r.get(2).reason()).isEqualTo(BatchLauncher.NOT_SENT_TOKEN);
        assertThat(r.get(3).reason()).isEqualTo(BatchLauncher.NOT_SENT_TOKEN);
        assertThat(r.get(2).status()).isEqualTo(RunStatus.ERROR);
        assertThat(r.get(2).sent()).isFalse();
        assertThat(prefixes(port.calls)).as("Jenkins untouched for them").containsExactly(P1);
        assertThat(budget.used.get()).as("refused runs hold no hourly entry").isEqualTo(1);
    }

    @Test
    void aDisabledOperationStopsTheLaterSends() throws Exception {
        long n = agentLaunchFirst(60, null, "team/a", "team/b");
        policy.set(agentPolicy(Set.of(BatchesRerunHandler.ID), AllowRule.of("team/**", true, true, false)));
        releaseAndFinish(n);
        assertThat(runsOf(n).get(2).reason())
                .isEqualTo("Not sent: Operation 'batches.create' is disabled by the administrator.");
        assertThat(prefixes(port.calls)).containsExactly(P1);

        // a rerun batch needs batches.rerun, not batches.create
        port.calls.clear();
        port.posts.clear();
        policy.set(agentPolicy(AllowRule.of("team/**", true, true, false)));
        long m = agentLaunchFirst(60, n, "team/a", "team/b");
        policy.set(agentPolicy(Set.of(BatchesCreateHandler.ID), AllowRule.of("team/**", true, true, false)));
        releaseAndFinish(m);
        assertThat(runsOf(m).get(2).reason())
                .isEqualTo("Not sent: Operation 'batches.rerun' is disabled by the administrator.");
        assertThat(prefixes(port.calls)).containsExactly(P1);
    }

    @Test
    void aRemovedOrNarrowedRuleStopsOnlyTheAffectedRuns() throws Exception {
        port.checkConstraints = true;
        long n = agentLaunchFirst(60, null, "team/a", "team/b", "team/c", "team/d", "team/a");
        policy.set(agentPolicy(
                AllowRule.of("team/b", true, false, false), // trigger right gone
                new AllowRule("team/c", true, true, false, Map.of("TARGET", List.of("prod")), ""), // constraint narrowed
                AllowRule.exclude("team/d"), // rule removed
                AllowRule.of("team/**", true, true, false)));
        releaseAndFinish(n);
        Map<Integer, RunRecord> r = runsOf(n);
        assertThat(r.get(2).reason()).isEqualTo(BatchLauncher.NOT_SENT_RULE);
        assertThat(r.get(3).status()).isEqualTo(RunStatus.ERROR);
        assertThat(r.get(3).reason()).startsWith("Not sent: ").contains("TARGET");
        assertThat(r.get(4).reason()).isEqualTo(BatchLauncher.NOT_SENT_RULE);
        assertThat(r.get(5).status()).as("a later allowed run still goes").isEqualTo(RunStatus.QUEUED);
        assertThat(prefixes(port.posts)).containsExactly(P1, "runs[4].parameters.");
        assertThat(postTimes).as("no pause after the refused runs").containsExactly(T0, T0.plusSeconds(60));
        assertThat(prefixes(port.calls)).as("only the constrained run reached the definition check, without a POST")
                .containsExactly(P1, P3, "runs[4].parameters.");
        assertThat(port.calls.get(1).constraints()).containsEntry("TARGET", List.of("prod"));
        assertThat(budget.used.get()).isEqualTo(2);

        // a removed allowlist altogether
        port.calls.clear();
        port.posts.clear();
        policy.set(agentPolicy(AllowRule.of("team/**", true, true, false)));
        long m = agentLaunchFirst(60, null, "team/a", "team/b");
        policy.set(agentPolicy());
        releaseAndFinish(m);
        assertThat(runsOf(m).get(2).reason()).isEqualTo(BatchLauncher.NOT_SENT_RULE);
        assertThat(prefixes(port.calls)).containsExactly(P1);
    }

    /** The same checks after a restart: the new process has no memory of the launch. */
    @Test
    void theChecksHoldAfterARestartToo() throws Exception {
        long n = insertBound(agentBatch(60, null), runs("team/a", "team/b", "team/c"));
        sentAndQueued(n, 1, T0, 3);
        policy.set(agentPolicy(AllowRule.of("team/b", true, false, false), AllowRule.of("team/**", true, true, false)));
        clock.set(T0.plusSeconds(10));
        BatchLauncher fresh = newLauncher();
        fresh.recover();
        awaitNoPending(n);
        waitIdle(fresh, n);
        assertThat(runsOf(n).get(2).reason()).isEqualTo(BatchLauncher.NOT_SENT_RULE);
        assertThat(runsOf(n).get(3).status()).isEqualTo(RunStatus.QUEUED);
        assertThat(prefixes(port.calls)).containsExactly(P3);
        assertThat(postTimes).containsExactly(T0.plusSeconds(60));

        long m = insertBound(agentBatch(60, null), runs("team/a", "team/b"));
        sentAndQueued(m, 1, T0.plusSeconds(60), 4);
        validTokens.clear();
        port.calls.clear();
        fresh.recover();
        awaitNoPending(m);
        assertThat(runsOf(m).get(2).reason()).isEqualTo(BatchLauncher.NOT_SENT_TOKEN);
        assertThat(port.calls).isEmpty();
    }

    /** Without a token status or an hourly budget the checks cannot be made: nothing is sent (fail closed). */
    @Test
    void anAgentBatchSendsNothingWhenItsChecksCannotBeMade() throws Exception {
        BatchLauncher blind = new BatchLauncher(store, port, policy::get, p -> call(), () -> gate, clock,
                new BatchCompletion(store, null, clock), b -> { }, waiter, () -> null, () -> budget);
        long n = blind.launch(() -> store.insertBatch(agentBatch(60, null), runs("team/a")),
                List.of(JobName.parse("team/a")), Map.of(), 60, b -> { });
        blind.awaitLaunched(n);
        assertThat(runsOf(n).get(1).reason()).isEqualTo(BatchLauncher.NOT_SENT_AUTHORITY);

        BatchLauncher noBudget = new BatchLauncher(store, port, policy::get, p -> call(), () -> gate, clock,
                new BatchCompletion(store, null, clock), b -> { }, waiter, () -> id -> true, () -> null);
        long m = noBudget.launch(() -> store.insertBatch(agentBatch(60, null), runs("team/a")),
                List.of(JobName.parse("team/a")), Map.of(), 60, b -> { });
        noBudget.awaitLaunched(m);
        assertThat(runsOf(m).get(1).reason()).isEqualTo(BatchLauncher.NOT_SENT_BUDGET);

        // a batch row that names no known authority (an agent source without a token id)
        long k = launcher.launch(() -> store.insertBatch(new NewBatch("x", BatchStore.AGENT_SOURCE_PREFIX + "bot", null,
                BatchStatus.RUNNING, T0, T0, null, null, null, null, LaunchService.AGENT_CONFIRMATION, 60),
                runs("team/a")), List.of(JobName.parse("team/a")), Map.of(), 60, b -> { });
        launcher.awaitLaunched(k);
        assertThat(runsOf(k).get(1).reason()).isEqualTo(BatchLauncher.NOT_SENT_AUTHORITY);
        assertThat(port.calls).isEmpty();
    }

    /** The hourly window is charged per send; a full window refuses the run, no POST, and the chain goes on. */
    @Test
    void everyDelayedAgentSendTakesAnHourlyEntryAndAFullWindowRefusesIt() throws Exception {
        budget.max = 2;
        port.runOutcomes.put(P2, new TriggerOutcome.Skipped(TriggerOutcome.SkipReason.DISABLED));
        long n = launch(agentBatch(60, null), "team/a", "team/b", "team/c", "team/d", "team/e");
        launcher.awaitLaunched(n);
        Map<Integer, RunRecord> r = runsOf(n);
        assertThat(r.get(1).status()).isEqualTo(RunStatus.QUEUED);
        assertThat(r.get(2).status()).as("skipped: its entry is given back").isEqualTo(RunStatus.SKIPPED);
        assertThat(r.get(3).status()).isEqualTo(RunStatus.QUEUED);
        assertThat(r.get(4).reason()).startsWith("Not sent: Hourly limit for triggers reached");
        assertThat(r.get(5).reason()).startsWith("Not sent: Hourly limit for triggers reached");
        assertThat(prefixes(port.posts)).containsExactly(P1, P3);
        assertThat(budget.used.get()).isEqualTo(2);
    }

    /** Through {@link LaunchService#launchForAgent}: the creation reservation is given back, each send charges one. */
    @Test
    void anAgentLaunchWithADelayGivesBackTheCreationReservation() throws Exception {
        Actor.Agent agent = new Actor.Agent(new AgentPrincipal("bot", TOKEN), "req-1",
                policy.get().allowlist(), budget, new JournalNotes(), new MutationTracker());
        HourlyBudget.Reservation reserved = budget.reserve(HourlyBudget.Kind.TRIGGER, 3, Limits.defaults());
        Map<String, List<String>> none = null;
        LaunchPlan plan = new LaunchPlan("", List.of(
                new LaunchPlan.Run(JobName.parse("team/a"), JobKind.PIPELINE, Map.of("TARGET", "dev"),
                        BatchTestSupport.definitions(), none),
                new LaunchPlan.Run(JobName.parse("team/b"), JobKind.PIPELINE, Map.of("TARGET", "dev"),
                        BatchTestSupport.definitions(), none),
                new LaunchPlan.Run(JobName.parse("team/c"), JobKind.PIPELINE, Map.of("TARGET", "dev"),
                        BatchTestSupport.definitions(), none)), null, null, null, null, 60);
        waiter.hold = true;
        long n = launches.launchForAgent(plan, agent, reserved);
        awaitSleeping();
        assertThat(reserved.held()).as("given back once stored").isZero();
        assertThat(budget.used.get()).as("only the first send is charged so far").isEqualTo(1);
        BatchRecord b = store.batch(n).orElseThrow();
        assertThat(b.delaySeconds()).isEqualTo(60);
        assertThat(b.confirmedBy()).isEqualTo(LaunchService.AGENT_CONFIRMATION);
        assertThat(b.sourceTokenId()).isEqualTo(TOKEN);
        releaseAndFinish(n);
        // runs 2 and 3: the waiter is released once; the second sleep goes on without hold
        assertThat(prefixes(port.posts)).containsExactly(P1, P2, P3);
        assertThat(budget.used.get()).isEqualTo(3);
    }

    // ================================================================================================ drafts

    @Test
    void aDraftIsLaunchedWithTheDelayPassedAtLaunch() throws Exception {
        long draft = store.insertBatch(new NewBatch("d", BatchStore.AGENT_SOURCE_PREFIX + "bot", TOKEN,
                BatchStatus.DRAFT, T0, null, null, null, null, null, null, 60), runs("team/a", "team/b"));
        assertThat(store.batch(draft).orElseThrow().delaySeconds()).isEqualTo(60);
        validTokens.clear(); // launched by the administrator: the agent's token does not matter
        long n = launches.launchDraftFromUi(draft, LaunchPlan.of("d", List.of(planRun("team/a"), planRun("team/b")))
                .withDelay(120), new Actor.Ui(Confirmation.WINDOW));
        launcher.awaitLaunched(n);
        BatchRecord b = store.batch(n).orElseThrow();
        assertThat(b.delaySeconds()).as("the value passed at launch wins; the row's seal covers it").isEqualTo(120);
        assertThat(store.verifyIntegrity(n)).isTrue();
        assertThat(postTimes).containsExactly(T0, T0.plusSeconds(120));
        assertThat(budget.reserves.get()).as("an administrator's launch takes no agent budget").isZero();

        long other = store.insertBatch(new NewBatch("d2", BatchStore.AGENT_SOURCE_PREFIX + "bot", TOKEN,
                BatchStatus.DRAFT, T0, null, null, null, null, null, null, 60), runs("team/a", "team/a"));
        long m = launches.launchDraftFromUi(other, LaunchPlan.of("d2", List.of(planRun("team/a"), planRun("team/a"))),
                new Actor.Ui(Confirmation.PASSWORD));
        launcher.awaitLaunched(m);
        assertThat(store.batch(m).orElseThrow().delaySeconds()).as("none passed: launched without a delay").isNull();
        assertThat(store.verifyIntegrity(m)).isTrue();
    }

    private static LaunchPlan.Run planRun(String job) {
        return new LaunchPlan.Run(JobName.parse(job), JobKind.PIPELINE, Map.of("TARGET", "dev", "MESSAGE", "x"),
                BatchTestSupport.definitions(), null);
    }

    // ================================================================================================ forged schedules

    /** A delay removed, changed or added in the file: the batch row is damaged and nothing is sent because of it. */
    @Test
    void aForgedDelayDamagesTheBatchAndNothingIsSent() throws Exception {
        for (String forged : List.of("NULL", "1", "3600")) {
            port.calls.clear();
            long n = launcher.launch(() -> {
                long number = store.insertBatch(uiBatch(600), runs("team/a", "team/b"));
                sql("UPDATE batch SET delay_seconds = " + forged + " WHERE number = " + number);
                return number;
            }, List.of(JobName.parse("team/a"), JobName.parse("team/b")), Map.of(), 600, b -> { });
            launcher.awaitLaunched(n);
            assertThat(store.batch(n)).as(forged).isEmpty();
            assertThat(port.calls).as(forged).isEmpty();
        }
        // a delay added to a batch without one, launched in this process or recovered after a restart
        long n = launcher.launch(() -> {
            long number = store.insertBatch(uiBatch(null), runs("team/a", "team/b"));
            sql("UPDATE batch SET delay_seconds = 1 WHERE number = " + number);
            return number;
        }, List.of(JobName.parse("team/a"), JobName.parse("team/b")), Map.of(), b -> { });
        launcher.awaitLaunched(n);
        long stored = store.insertBatch(uiBatch(null), runs("team/a"));
        sql("UPDATE batch SET delay_seconds = 60 WHERE number = " + stored);
        long removed = insertBound(uiBatch(60), runs("team/a"));
        sql("UPDATE batch SET delay_seconds = NULL WHERE number = " + removed);
        newLauncher().recover();
        Thread.sleep(100);
        assertThat(port.calls).isEmpty();
        assertThat(store.verifyIntegrity(n)).isFalse();
        assertThat(store.batch(stored)).isEmpty();
        assertThat(store.batch(removed)).isEmpty();
    }

    /** A send time moved back to shorten the pause makes the run damaged: the later runs are not sent. */
    @Test
    void aForgedSendTimeDamagesTheRunAndNothingMoreIsSent() throws Exception {
        long n = insertBound(uiBatch(600), runs("team/a", "team/b", "team/c"));
        sentAndQueued(n, 1, T0, 9);
        sql("UPDATE batch_run SET sent_ms = sent_ms - 600000 WHERE batch = " + n + " AND position = 1");
        clock.set(T0.plusSeconds(10));
        BatchLauncher fresh = newLauncher();
        fresh.recover();
        awaitNoPending(n);
        waitIdle(fresh, n);
        assertThat(runsOf(n).get(2).reason()).isEqualTo(BatchLauncher.NOT_SENT_SCHEDULE);
        assertThat(runsOf(n).get(3).reason()).isEqualTo(BatchLauncher.NOT_SENT_SCHEDULE);
        assertThat(port.calls).isEmpty();
        assertThat(waiter.dues).as("no sleep on a forged schedule").isEmpty();
    }

    /** {@code STATUS/sent} of a run, read past the store (no key needed). */
    private String rawState(long batch, int position) throws java.sql.SQLException {
        try (java.sql.Connection c = BatchTestSupport.raw(dir); java.sql.Statement st = c.createStatement();
             java.sql.ResultSet rs = st.executeQuery("SELECT status, sent FROM batch_run WHERE batch = " + batch
                     + " AND position = " + position)) {
            assertThat(rs.next()).isTrue();
            return rs.getString(1) + "/" + rs.getInt(2);
        }
    }

    private void sql(String statement) {
        try {
            BatchTestSupport.sql(dir, statement);
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    // ================================================================================================ concurrency

    /** Two recoveries at the same time start one chain: exactly one POST per run. */
    @Test
    void twoConcurrentRecoveriesSendEveryRunOnce() throws Exception {
        for (int round = 0; round < 20; round++) {
            port.posts.clear();
            clock.set(T0);
            long n = insertBound(uiBatch(5), runs("team/a", "team/b", "team/c"));
            BatchLauncher fresh = newLauncher();
            CountDownLatch go = new CountDownLatch(1);
            AtomicBoolean failed = new AtomicBoolean();
            List<Thread> threads = new ArrayList<>();
            for (int t = 0; t < 2; t++) {
                threads.add(Thread.startVirtualThread(() -> {
                    try {
                        go.await();
                        fresh.recover();
                    } catch (Exception e) {
                        failed.set(true);
                    }
                }));
            }
            go.countDown();
            for (Thread t : threads) {
                t.join();
            }
            awaitNoPending(n);
            waitIdle(fresh, n);
            assertThat(failed).isFalse();
            assertThat(prefixes(port.posts)).as("round " + round).containsExactly(P1, P2, P3);
        }
    }

    /** A recovery while a chain sleeps leaves it alone. */
    @Test
    void aRecoveryWhileAChainSleepsStartsNoSecondChain() throws Exception {
        waiter.hold = true;
        long n = launch(uiBatch(60), "team/a", "team/b");
        awaitSleeping();
        for (int i = 0; i < 5; i++) {
            launcher.recover();
        }
        assertThat(waiter.sleeping.tryAcquire(200, TimeUnit.MILLISECONDS)).as("no second chain sleeps").isFalse();
        waiter.hold = false;
        waiter.release.release();
        launcher.awaitLaunched(n);
        assertThat(prefixes(port.posts)).containsExactly(P1, P2);
    }

    /** The store's sent mark is the last line of defence: a run marked as sent elsewhere is never sent again. */
    @Test
    void aRunAlreadyMarkedAsSentIsNeverSent() throws Exception {
        waiter.hold = true;
        long n = launch(uiBatch(60), "team/a", "team/b");
        awaitSleeping();
        assertThat(store.markSending(n, 2, T0.plusSeconds(1))).isTrue(); // as if another chain had taken it
        waiter.hold = false;
        waiter.release.release();
        launcher.awaitLaunched(n);
        assertThat(prefixes(port.calls)).containsExactly(P1);
        assertThat(runsOf(n).get(2).status()).as("ended as possibly sent, never sent").isEqualTo(RunStatus.UNKNOWN);
    }

    // ================================================================================================ clock set back

    /**
     * The clock is set back between a send and the wait for the next run: the stored send time lies in the future, but
     * the run is due one delay from now, not one delay plus the time the clock went back.
     */
    @Test
    void aClockSetBackBeforeAWaitDoesNotLengthenThePause() throws Exception {
        Instant back = T0.minusSeconds(3600);
        port.whilePosting = c -> {
            postTimes.add(clock.instant());
            if (c.prefix().equals(P1)) {
                clock.set(back); // run 1 is marked as sent at T0; then the clock goes back an hour
            }
        };
        long n = launch(uiBatch(60), "team/a", "team/b", "team/c");
        launcher.awaitLaunched(n);
        assertThat(runsOf(n).get(1).sentAt()).isEqualTo(T0);
        assertThat(waiter.dues).as("capped at one delay from now, not T0 + 60 s")
                .containsExactly(back.plusSeconds(60), back.plusSeconds(120));
        assertThat(postTimes).containsExactly(T0, back.plusSeconds(60), back.plusSeconds(120));
        assertThat(prefixes(port.posts)).containsExactly(P1, P2, P3);
    }

    /**
     * The clock is set back while the chain sleeps: the run goes when the monotonic time of the wait is over, although
     * the wall clock still says "before the due time". Wakes in between (here a connection notice with the same
     * connection, which ends nothing) read the batch again but keep the bound: it is never extended.
     */
    @Test
    void aClockSetBackDuringAWaitDoesNotLengthenIt() throws Exception {
        waiter.hold = true;
        long start = nanos.get();
        long n = launch(uiBatch(60), "team/a", "team/b");
        awaitSleeping();
        assertThat(waiter.deadlines).containsExactly(start + Duration.ofSeconds(60).toNanos());
        Instant back = T0.minusSeconds(3600);
        clock.set(back);
        nanos.addAndGet(Duration.ofSeconds(30).toNanos()); // half of the wait has passed
        launcher.onJenkinsConnectionChanged();
        awaitSleeping();
        assertThat(waiter.woken).isTrue();
        assertThat(waiter.deadlines).as("the same bound after the wake, not now + 60 s")
                .containsExactly(start + Duration.ofSeconds(60).toNanos(), start + Duration.ofSeconds(60).toNanos());
        assertThat(launcher.nextSendAt(n)).as("30 s of the wait are left").contains(back.plusSeconds(30));
        assertThat(prefixes(port.posts)).containsExactly(P1);

        waiter.hold = false;
        waiter.monotonic = true; // the wall clock stays an hour behind; only the monotonic time reaches the bound
        waiter.release.release();
        launcher.awaitLaunched(n);
        assertThat(prefixes(port.posts)).containsExactly(P1, P2);
        assertThat(postTimes).containsExactly(T0, back);
        assertThat(runsOf(n).get(2).status()).isEqualTo(RunStatus.QUEUED);
        assertThat(waiter.dues).hasSize(2);
    }

    /**
     * In the normal case the monotonic bound is the due time itself: wakes before it send nothing, and nothing is sent
     * before the wall-clock due time or the monotonic bound is reached.
     */
    @Test
    void noRunIsSentBeforeItsDueTime() throws Exception {
        waiter.hold = true;
        long start = nanos.get();
        long n = launch(uiBatch(60), "team/a", "team/b");
        awaitSleeping();
        long bound = start + Duration.ofSeconds(60).toNanos();
        for (int i = 1; i <= 3; i++) {
            nanos.set(bound - 1_000_000);
            clock.set(T0.plusSeconds(60).minusMillis(1));
            launcher.onJenkinsConnectionChanged();
            awaitSleeping();
            assertThat(prefixes(port.posts)).as("wake " + i).containsExactly(P1);
        }
        assertThat(waiter.deadlines).containsOnly(bound);
        assertThat(waiter.dues).containsOnly(T0.plusSeconds(60));
        waiter.hold = false;
        waiter.release.release();
        launcher.awaitLaunched(n);
        assertThat(postTimes).containsExactly(T0, T0.plusSeconds(60));
    }

    /**
     * After a restart with the clock set back, the stored send time lies in the future: the recovery sends the next run
     * one delay from now; a batch that sent nothing yet is sent at once instead of waiting for its start time.
     */
    @Test
    void aClockSetBackAcrossARestartWaitsAtMostOneDelay() throws Exception {
        long n = insertBound(uiBatch(600), runs("team/a", "team/b"));
        sentAndQueued(n, 1, T0, 7);
        Instant back = T0.minusSeconds(7200);
        clock.set(back);
        BatchLauncher next = newLauncher();
        next.recover();
        awaitNoPending(n);
        waitIdle(next, n);
        assertThat(waiter.dues).as("one delay from now, not T0 + 600 s").containsExactly(back.plusSeconds(600));
        assertThat(runsOf(n).get(2).sentAt()).isEqualTo(back.plusSeconds(600));

        long fresh = insertBound(new NewBatch("later", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING, T0,
                T0.plusSeconds(1800), null, null, null, null, "password", 600), runs("team/c"));
        clock.set(back);
        waiter.dues.clear();
        next.recover();
        awaitNoPending(fresh);
        waitIdle(next, fresh);
        assertThat(runsOf(fresh).get(1).sentAt()).as("nothing sent yet: at once, not at its start").isEqualTo(back);
        assertThat(waiter.dues).isEmpty();
        assertThat(port.posts).hasSize(2);
    }

    // ================================================================================================ Jenkins connection

    /** A UI batch: a new connection URL ends the waiting runs at once; nothing goes to the new Jenkins. */
    @Test
    void aChangedConnectionUrlEndsTheWaitingRunsOfAUiBatch() throws Exception {
        waiter.hold = true;
        long n = launch(uiBatch(3600), "team/a", "team/b", "team/c");
        awaitSleeping();
        connection.set(new Connection("http://127.0.0.2:1/", "gateway-test", Connection.ORIGINAL.token(), null));
        launcher.onJenkinsConnectionChanged();
        launcher.awaitLaunched(n);

        assertThat(waiter.woken).as("woken at once").isTrue();
        assertThat(clock.instant()).isEqualTo(T0);
        assertNotSentAfterChange(n, BatchLauncher.NOT_SENT_CONNECTION, 2, 3);
        assertThat(port.postUrls).as("only run 1, to the old Jenkins").containsExactly("http://127.0.0.1:1");
        assertThat(runsOf(n).get(1).status()).isEqualTo(RunStatus.QUEUED);
    }

    /** An agent batch: another Jenkins user name ends the waiting runs too; no hourly entry is taken for them. */
    @Test
    void aChangedUserNameEndsTheWaitingRunsOfAnAgentBatch() throws Exception {
        long n = agentLaunchFirst(600, null, "team/a", "team/b", "team/c");
        int reserves = budget.reserves.get();
        connection.set(new Connection(Connection.ORIGINAL.url(), "other-user", Connection.ORIGINAL.token(), null));
        launcher.onJenkinsConnectionChanged();
        launcher.awaitLaunched(n);
        assertNotSentAfterChange(n, BatchLauncher.NOT_SENT_CONNECTION, 2, 3);
        assertThat(port.posts).hasSize(1);
        assertThat(budget.reserves.get()).isEqualTo(reserves);
    }

    /** A rerun created by an agent with a delay is bound like any other delayed batch. */
    @Test
    void aChangedConnectionEndsTheWaitingRunsOfAnAgentRerun() throws Exception {
        long n = agentLaunchFirst(60, 1L, "team/a", "team/b");
        connection.set(new Connection("http://127.0.0.1:2/", "gateway-test", Connection.ORIGINAL.token(), null));
        launcher.onJenkinsConnectionChanged();
        launcher.awaitLaunched(n);
        assertNotSentAfterChange(n, BatchLauncher.NOT_SENT_CONNECTION, 2);
    }

    /** A new API token alone is the same Jenkins: a wake ends nothing, and the runs go on schedule. */
    @Test
    void aNewTokenAloneKeepsTheWaitingRuns() throws Exception {
        waiter.hold = true;
        long n = launch(uiBatch(60), "team/a", "team/b");
        awaitSleeping();
        connection.set(new Connection(Connection.ORIGINAL.url(), Connection.ORIGINAL.username(),
                "99aabbccddeeff00112233445566778800", null));
        launcher.onJenkinsConnectionChanged();
        awaitSleeping(); // woken, checked, and asleep again
        assertThat(runsOf(n).get(2).status()).isEqualTo(RunStatus.PENDING);
        waiter.hold = false;
        waiter.release.release();
        launcher.awaitLaunched(n);
        assertThat(prefixes(port.posts)).containsExactly(P1, P2);
        assertThat(postTimes).containsExactly(T0, T0.plusSeconds(60));
    }

    /**
     * The process stops after the connection was saved and before any chain noticed (no wake at all): the recovery of
     * the next process ends the waiting runs, and a run that was being sent stays UNKNOWN and is never posted again.
     */
    @Test
    void aChangeIsHonouredAfterARestartAndASentRunIsNeverPostedAgain() throws Exception {
        long n = insertBound(uiBatch(60), runs("team/a", "team/b", "team/c"));
        assertThat(store.markSending(n, 1, T0)).isTrue(); // the old process died during this POST
        long m = insertBound(agentBatch(60, null), runs("team/a", "team/b"));
        connection.set(new Connection("http://127.0.0.2:1/", "gateway-test", Connection.ORIGINAL.token(), null));
        clock.set(T0.plusSeconds(5));
        BatchLauncher fresh = newLauncher();
        fresh.recover();
        awaitNoPending(n);
        awaitNoPending(m);
        waitIdle(fresh, n);
        waitIdle(fresh, m);
        assertThat(runsOf(n).get(1).status()).isEqualTo(RunStatus.UNKNOWN);
        assertThat(runsOf(n).get(1).reason()).isEqualTo(BatchLauncher.MAYBE_SENT_STOPPED);
        assertNotSentAfterChange(n, BatchLauncher.NOT_SENT_CONNECTION, 2, 3);
        assertNotSentAfterChange(m, BatchLauncher.NOT_SENT_CONNECTION, 1, 2);
        assertThat(port.calls).isEmpty();
        assertThat(budget.reserves.get()).isZero();
    }

    /** A lock between the change and the chain noticing it: the unlock's recovery ends the waiting runs. */
    @Test
    void aChangeDuringALockIsHonouredByTheUnlock() throws Exception {
        waiter.hold = true;
        long n = launch(uiBatch(60), "team/a", "team/b");
        awaitSleeping();
        keys.key.set(null);
        cancellation.get().cancel();
        launcher.onLock();
        launcher.awaitLaunched(n);
        assertThat(rawState(n, 2)).isEqualTo("PENDING/0");
        connection.set(new Connection("http://127.0.0.2:1/", "gateway-test", Connection.ORIGINAL.token(), null));
        waiter.hold = false;
        cancellation.set(new CancellationToken());
        keys.key.set(BatchTestSupport.testKey(7));
        launcher.recover();
        awaitNoPending(n);
        waitIdle(launcher, n);
        assertNotSentAfterChange(n, BatchLauncher.NOT_SENT_CONNECTION, 2);
        assertThat(port.postUrls).containsExactly("http://127.0.0.1:1");
    }

    /**
     * The connection changes after the chain's check and before the run's call is made: the run is checked again with
     * the endpoint of the very call that would post, and nothing is posted to the new Jenkins.
     */
    @Test
    void aChangeRightBeforeASendIsCaughtWithTheCallThatWouldPost() throws Exception {
        AtomicBoolean changeOnCheck = new AtomicBoolean();
        AgentTokenStatus tokens = id -> {
            if (changeOnCheck.get()) {
                connection.set(new Connection("http://127.0.0.2:1/", "gateway-test", Connection.ORIGINAL.token(),
                        null));
            }
            return validTokens.contains(id);
        };
        launcher = new BatchLauncher(store, port, policy::get, p -> call(), () -> gate, clock,
                new BatchCompletion(store, null, clock), b -> { }, waiter, () -> tokens, () -> budget, nanos::get);
        waiter.hold = true;
        long n = launch(agentBatch(60, null), "team/a", "team/b", "team/c");
        awaitSleeping();
        changeOnCheck.set(true);
        waiter.hold = false;
        waiter.release.release();
        launcher.awaitLaunched(n);
        assertThat(runsOf(n).get(2).reason()).isEqualTo(BatchLauncher.NOT_SENT_CONNECTION);
        assertThat(runsOf(n).get(3).reason()).isEqualTo(BatchLauncher.NOT_SENT_CONNECTION);
        assertThat(port.postUrls).containsExactly("http://127.0.0.1:1");
        assertThat(budget.used.get()).as("the entry taken for run 2 was given back").isEqualTo(1);
    }

    /**
     * A delayed batch without a binding that verifies (stored by an earlier build, the binding removed, or a binding
     * copied from another batch) sends nothing more: fail closed.
     */
    @Test
    void aBatchWithoutAValidBindingSendsNothing() throws Exception {
        long unbound = store.insertBatch(uiBatch(60), runs("team/a", "team/b"));
        long removed = insertBound(uiBatch(60), runs("team/a"));
        sql("DELETE FROM ui_setting WHERE key = '" + BatchStore.SETTING_JENKINS_PREFIX + removed + "'");
        long source = insertBound(uiBatch(60), runs("team/a"));
        long copied = store.insertBatch(uiBatch(60), runs("team/a"));
        sql("INSERT INTO ui_setting (key, value) SELECT '" + BatchStore.SETTING_JENKINS_PREFIX + copied + "', value"
                + " FROM ui_setting WHERE key = '" + BatchStore.SETTING_JENKINS_PREFIX + source + "'");
        long garbled = store.insertBatch(uiBatch(60), runs("team/a"));
        sql("INSERT INTO ui_setting (key, value) VALUES ('" + BatchStore.SETTING_JENKINS_PREFIX + garbled + "', '%%')");
        port.calls.clear();
        BatchLauncher fresh = newLauncher();
        fresh.recover();
        for (long b : List.of(unbound, removed, copied, garbled, source)) {
            awaitNoPending(b);
            waitIdle(fresh, b);
        }
        assertNotSentAfterChange(unbound, BatchLauncher.NOT_SENT_CONNECTION_UNKNOWN, 1, 2);
        assertNotSentAfterChange(removed, BatchLauncher.NOT_SENT_CONNECTION_UNKNOWN, 1);
        assertNotSentAfterChange(copied, BatchLauncher.NOT_SENT_CONNECTION, 1);
        assertNotSentAfterChange(garbled, BatchLauncher.NOT_SENT_CONNECTION_UNKNOWN, 1);
        assertThat(runsOf(source).get(1).status()).as("its own binding verifies").isEqualTo(RunStatus.QUEUED);
        assertThat(port.calls).hasSize(1);
    }

    /** The binding is stored once, only for a batch with a delay, never replaced, and removed with the batch. */
    @Test
    void theBindingIsWrittenOnceForDelayedBatchesOnly() throws Exception {
        port.runOutcomes.put(P1, new TriggerOutcome.Skipped(TriggerOutcome.SkipReason.DISABLED)); // finishes at once
        long delayed = launch(uiBatch(60), "team/a");
        long plain = launch(uiBatch(null), "team/a");
        launcher.awaitLaunched(delayed);
        launcher.awaitLaunched(plain);
        String url = call().endpoint().baseUrl().toString();
        assertThat(store.jenkinsBinding(delayed, url, "gateway-test")).isEqualTo(BatchStore.JenkinsBinding.SAME);
        assertThat(store.jenkinsBinding(delayed, url, "other")).isEqualTo(BatchStore.JenkinsBinding.OTHER);
        assertThat(store.jenkinsBinding(delayed, "http://127.0.0.2:1", "gateway-test"))
                .isEqualTo(BatchStore.JenkinsBinding.OTHER);
        assertThat(store.jenkinsBinding(plain, url, "gateway-test")).isEqualTo(BatchStore.JenkinsBinding.UNVERIFIABLE);
        assertThat(store.bindJenkins(delayed, "http://127.0.0.2:1", "gateway-test")).as("never replaced").isFalse();
        assertThat(store.jenkinsBinding(delayed, url, "gateway-test")).isEqualTo(BatchStore.JenkinsBinding.SAME);
        assertThat(store.verifyIntegrity(delayed)).isTrue();
        assertThat(store.deleteBatch(delayed)).isTrue();
        try (java.sql.Connection c = BatchTestSupport.raw(dir); java.sql.Statement st = c.createStatement();
             java.sql.ResultSet rs = st.executeQuery("SELECT count(*) FROM ui_setting WHERE key LIKE '"
                     + BatchStore.SETTING_JENKINS_PREFIX + "%'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isZero();
        }
    }

    /** A batch without a delay is not affected: its runs are all sent at once, also after a change. */
    @Test
    void aBatchWithoutADelayIsNotAffected() throws Exception {
        connection.set(new Connection("http://127.0.0.2:1/", "gateway-test", Connection.ORIGINAL.token(), null));
        long n = launch(uiBatch(null), "team/a", "team/b");
        launcher.awaitLaunched(n);
        assertThat(prefixes(port.posts)).containsExactlyInAnyOrder(P1, P2);
    }

    private void assertNotSentAfterChange(long batch, String reason, int... positions) {
        Map<Integer, RunRecord> r = runsOf(batch);
        for (int p : positions) {
            assertThat(r.get(p).status()).as("run " + p).isEqualTo(RunStatus.ERROR);
            assertThat(r.get(p).reason()).as("run " + p).isEqualTo(reason).startsWith(DelaySchedule.NOT_SENT_PREFIX);
            assertThat(r.get(p).sent()).as("run " + p).isFalse();
        }
    }

    // ================================================================================================ journal (H22)

    /** The records of batch {@code n} with {@code operation}, in the order written. */
    private List<JournalEntry> records(long n, String operation) {
        return journaled.stream().filter(e -> e.batch() != null && e.batch() == n && e.operation().equals(operation))
                .toList();
    }

    private static String doc(JournalEntry e) {
        return e.sensitive() == null ? null : e.sensitive().document();
    }

    private LaunchPlan uiPlan(int delay, String... jobs) {
        List<LaunchPlan.Run> runs = new ArrayList<>();
        for (int i = 0; i < jobs.length; i++) {
            runs.add(new LaunchPlan.Run(JobName.parse(jobs[i]), JobKind.PIPELINE,
                    Map.of("TARGET", "dev", "MESSAGE", "secret-value-" + (i + 1)), BatchTestSupport.definitions(),
                    null));
        }
        return new LaunchPlan("", runs, null, null, null, null, delay);
    }

    /**
     * A UI batch with a delay: its launch record is written as soon as the first run was handled (while the chain
     * sleeps), with the delay and the waiting runs; each later run gets one record; the end of the chain writes no
     * second launch record.
     */
    @Test
    void theLaunchIsJournaledOnceTheFirstRunWasHandledAndEachLaterSendOnce() throws Exception {
        port.runOutcomes.put(P1, new TriggerOutcome.Queued(21, Map.of(), List.of()));
        port.runOutcomes.put(P2, new TriggerOutcome.Queued(22, Map.of(), List.of()));
        waiter.hold = true;
        long n = launches.launchFromUi(uiPlan(60, "team/a", "team/b", "team/c"), new Actor.Ui(Confirmation.PASSWORD));
        awaitSleeping();
        List<JournalEntry> launch = records(n, BatchJournal.LAUNCH);
        assertThat(launch).as("written right after run 1, before the chain ends").hasSize(1);
        assertThat(launch.getFirst().source()).isEqualTo("ui");
        assertThat(doc(launch.getFirst())).contains("\"delaySeconds\":60").contains("\"waitingRuns\":2")
                .contains("\"queueId\":21").contains("secret-value-1");
        assertThat(records(n, BatchJournal.RUN_SEND)).as("run 1 is in the launch record").isEmpty();

        waiter.hold = false;
        waiter.release.release();
        launcher.awaitLaunched(n);
        assertThat(records(n, BatchJournal.LAUNCH)).as("never a second launch record").hasSize(1);
        List<JournalEntry> sends = records(n, BatchJournal.RUN_SEND);
        assertThat(sends).hasSize(2);
        assertThat(sends).extracting(JournalEntry::job).containsExactly("team/b", "team/c");
        assertThat(sends).extracting(JournalEntry::source).containsOnly("ui");
        assertThat(sends).extracting(JournalEntry::requestId).containsOnlyNulls();
        assertThat(sends.get(0).status()).as("queued").isNull();
        assertThat(doc(sends.get(0))).contains("\"event\":\"batch.run.send\"").contains("\"continued\":true")
                .contains("\"resumed\":false").contains("\"position\":2").contains("\"outcome\":\"QUEUED\"")
                .contains("\"queueId\":22").contains("\"confirmedBy\":\"password\"");
        assertNothingSecretInPlainText(n);
    }

    /** Values sent appear only in the encrypted launch document, never in a plain column or a send record. */
    private void assertNothingSecretInPlainText(long n) {
        for (JournalEntry e : journaled) {
            if (e.batch() == null || e.batch() != n) {
                continue;
            }
            for (String plain : java.util.Arrays.asList(e.job(), e.error(), e.source(), e.operation(), e.build())) {
                assertThat(plain == null ? "" : plain).as(e.operation()).doesNotContain("secret-value");
            }
            assertThat(e.sensitive() == null ? Map.of() : e.sensitive().parameters()).isEmpty();
            if (!e.operation().equals(BatchJournal.LAUNCH)) {
                assertThat(doc(e) == null ? "" : doc(e)).as(e.operation() + " repeats no values")
                        .doesNotContain("secret-value").doesNotContain("\"values\"");
            }
        }
    }

    /** Runs that sent nothing (skipped, refused, failed before the POST) get a record each, with the reason. */
    @Test
    void everyLaterRunGetsARecordAlsoWhenItIsNotSent() throws Exception {
        port.runOutcomes.put(P2, new TriggerOutcome.Skipped(TriggerOutcome.SkipReason.DISABLED));
        port.runOutcomes.put(P3, new TriggerOutcome.Refused(GatewayException.invalidArgument(P3 + "TARGET",
                "Value is not one of the choices of 'TARGET'.")));
        port.failBeforePost.put(P4, new GatewayException(ErrorCode.UPSTREAM_ERROR, "Jenkins could not be read.", null,
                null));
        port.runOutcomes.put("runs[4].parameters.", new TriggerOutcome.Queued(55, Map.of(), List.of()));
        long n = launches.launchFromUi(uiPlan(60, "team/a", "team/b", "team/c", "team/d", "team/e"),
                new Actor.Ui(Confirmation.WINDOW));
        launcher.awaitLaunched(n);
        List<JournalEntry> sends = records(n, BatchJournal.RUN_SEND);
        assertThat(sends).extracting(JournalEntry::job).containsExactly("team/b", "team/c", "team/d", "team/e");
        assertThat(sends).extracting(JournalEntry::status).containsExactly(ErrorCode.UNSUPPORTED_OBJECT,
                ErrorCode.INVALID_ARGUMENT, ErrorCode.UPSTREAM_ERROR, null);
        assertThat(sends.get(0).error()).isEqualTo("Disabled in Jenkins");
        assertThat(sends.get(1).error()).startsWith("Not sent: ").contains("TARGET");
        assertThat(sends.get(2).error()).isEqualTo("Not sent: Jenkins could not be read.");
        assertThat(sends.get(3).error()).isNull();
        assertThat(records(n, BatchJournal.LAUNCH)).hasSize(1);
        assertNothingSecretInPlainText(n);
    }

    /** Runs ended together (overdue, connection changed) share one record that lists them. */
    @Test
    void runsEndedTogetherShareOneRecord() throws Exception {
        waiter.jump = DelaySchedule.MAX_OVERDUE.plusSeconds(1);
        long n = launches.launchFromUi(uiPlan(60, "team/a", "team/b", "team/c"), new Actor.Ui(Confirmation.PASSWORD));
        launcher.awaitLaunched(n);
        List<JournalEntry> sends = records(n, BatchJournal.RUN_SEND);
        assertThat(sends).hasSize(1);
        assertThat(sends.getFirst().job()).isEqualTo("2 runs");
        assertThat(sends.getFirst().status()).isEqualTo(ErrorCode.TIMEOUT);
        assertThat(sends.getFirst().error()).isEqualTo(DelaySchedule.OVERDUE_REASON);
        assertThat(doc(sends.getFirst())).contains("\"position\":2").contains("\"position\":3")
                .contains("\"job\":\"team/b\"").contains("\"job\":\"team/c\"");

        waiter.jump = Duration.ZERO;
        waiter.hold = true;
        long m = launches.launchFromUi(uiPlan(60, "team/a", "team/b", "team/c"), new Actor.Ui(Confirmation.PASSWORD));
        awaitSleeping();
        connection.set(new Connection("http://127.0.0.2:1/", "gateway-test", Connection.ORIGINAL.token(), null));
        launcher.onJenkinsConnectionChanged();
        launcher.awaitLaunched(m);
        List<JournalEntry> changed = records(m, BatchJournal.RUN_SEND);
        assertThat(changed).hasSize(1);
        assertThat(changed.getFirst().status()).isEqualTo(ErrorCode.FORBIDDEN);
        assertThat(changed.getFirst().error()).isEqualTo(BatchLauncher.NOT_SENT_CONNECTION);
    }

    /** A stop is journaled by its own record (which lists the cancelled runs): no send record for them. */
    @Test
    void runsCancelledByAStopAreInTheStopRecordOnly() throws Exception {
        waiter.hold = true;
        long n = launches.launchFromUi(uiPlan(3600, "team/a", "team/b", "team/c"), new Actor.Ui(Confirmation.PASSWORD));
        awaitSleeping();
        BatchCompletion completion = new BatchCompletion(store, journal, clock);
        BatchTracker tracker = new BatchTracker(store, port, policy::get, s -> call(), () -> gate, completion, clock,
                false, d -> { });
        new StopService(store, tracker, journal, completion, clock, launcher::wake)
                .stop(n, new Actor.Ui(Confirmation.PASSWORD));
        launcher.awaitLaunched(n);
        assertThat(records(n, BatchJournal.RUN_SEND)).isEmpty();
        assertThat(records(n, BatchJournal.STOP)).hasSize(1);
        assertThat(doc(records(n, BatchJournal.STOP).getFirst())).contains("\"cancelled\":[{\"position\":2");
        assertThat(records(n, BatchJournal.LAUNCH)).hasSize(1);
    }

    /**
     * A restart before the batch ends: the launch record was already written; the next process writes one resume
     * record (with the waiting runs and the run that was being sent, now UNKNOWN), then one record per send, marked as
     * resumed; never a second launch record.
     */
    @Test
    void aRestartKeepsTheLaunchRecordAndTheContinuationIsJournaled() throws Exception {
        waiter.hold = true;
        long n = launches.launchFromUi(uiPlan(120, "team/a", "team/b", "team/c"), new Actor.Ui(Confirmation.PASSWORD));
        awaitSleeping();
        assertThat(records(n, BatchJournal.LAUNCH)).hasSize(1);
        waiter.kill = true; // the process ends while the chain sleeps
        launcher.awaitLaunched(n);
        assertThat(records(n, BatchJournal.LAUNCH)).as("not written again when the chain is gone").hasSize(1);
        waiter.kill = false;
        waiter.hold = false;
        clock.set(T0.plusSeconds(100));
        BatchLauncher fresh = newLauncher();
        fresh.recover();
        awaitNoPending(n);
        waitIdle(fresh, n);
        List<JournalEntry> resume = records(n, BatchJournal.RESUME);
        assertThat(resume).hasSize(1);
        assertThat(resume.getFirst().source()).isEqualTo("ui");
        assertThat(resume.getFirst().job()).isEqualTo("2 runs waiting");
        assertThat(doc(resume.getFirst())).contains("\"waitingRuns\":2").contains("\"resumed\":true")
                .contains("\"endedByRecovery\":[]");
        List<JournalEntry> sends = records(n, BatchJournal.RUN_SEND);
        assertThat(sends).extracting(JournalEntry::job).containsExactly("team/b", "team/c");
        assertThat(sends).allMatch(e -> doc(e).contains("\"resumed\":true"));
        assertThat(journaled.indexOf(resume.getFirst())).as("the continuation before its sends")
                .isLessThan(journaled.indexOf(sends.getFirst()));
        assertThat(records(n, BatchJournal.LAUNCH)).hasSize(1);
        fresh.recover();
        assertThat(records(n, BatchJournal.RESUME)).as("nothing to continue any more").hasSize(1);
        assertNothingSecretInPlainText(n);
    }

    /** The run that was being sent when the process died is in the resume record, never sent again. */
    @Test
    void theResumeRecordNamesTheRunThatTheRestartLeftUnknown() throws Exception {
        long n = insertBound(uiBatch(60), runs("team/a", "team/b", "team/c"));
        assertThat(store.markSending(n, 1, T0.plusSeconds(5))).isTrue();
        clock.set(T0.plusSeconds(20));
        BatchLauncher fresh = newLauncher();
        fresh.recover();
        awaitNoPending(n);
        waitIdle(fresh, n);
        JournalEntry resume = records(n, BatchJournal.RESUME).getFirst();
        assertThat(doc(resume)).contains("\"endedByRecovery\":[{\"position\":1,\"job\":\"team/a\",\"outcome\":\"UNKNOWN\"");
        assertThat(records(n, BatchJournal.RUN_SEND)).extracting(JournalEntry::job).containsExactly("team/b", "team/c");

        // nothing left to continue: the run ended by the recovery gets a send record of its own
        long m = insertBound(uiBatch(60), runs("team/a"));
        assertThat(store.markSending(m, 1, T0.plusSeconds(15))).isTrue();
        fresh.recover();
        assertThat(records(m, BatchJournal.RESUME)).isEmpty();
        List<JournalEntry> ended = records(m, BatchJournal.RUN_SEND);
        assertThat(ended).hasSize(1);
        assertThat(ended.getFirst().error()).isEqualTo(BatchLauncher.MAYBE_SENT_STOPPED);
        assertThat(ended.getFirst().status()).isEqualTo(ErrorCode.TIMEOUT);
    }

    /** A lock during a wait, then the unlock: one resume record, then the sends; the launch record stays single. */
    @Test
    void aLockAndUnlockJournalTheContinuation() throws Exception {
        waiter.hold = true;
        long n = launches.launchFromUi(uiPlan(60, "team/a", "team/b", "team/c"), new Actor.Ui(Confirmation.PASSWORD));
        awaitSleeping();
        keys.key.set(null);
        cancellation.get().cancel();
        launcher.onLock();
        launcher.awaitLaunched(n);
        waiter.hold = false;
        cancellation.set(new CancellationToken());
        keys.key.set(BatchTestSupport.testKey(7));
        launcher.recover();
        awaitNoPending(n);
        waitIdle(launcher, n);
        assertThat(records(n, BatchJournal.LAUNCH)).hasSize(1);
        assertThat(records(n, BatchJournal.RESUME)).hasSize(1);
        assertThat(records(n, BatchJournal.RUN_SEND)).extracting(JournalEntry::job).containsExactly("team/b", "team/c");
        assertThat(prefixes(port.posts)).containsExactly(P1, P2, P3);
    }

    /**
     * An agent batch launched by a call that cannot wait for its first run (one concurrency slot): every run gets a
     * record, attributed to the agent token; once the token is revoked, the records name the gateway instead, so that a
     * new token with the same name never sees them.
     */
    @Test
    void agentSendsAreAttributedToTheTokenWhileItIsValid() throws Exception {
        Actor.Agent agent = new Actor.Agent(new AgentPrincipal("bot", TOKEN), "req-1",
                policy.get().allowlist(), budget, new JournalNotes(), new MutationTracker());
        HourlyBudget.Reservation reserved = budget.reserve(HourlyBudget.Kind.TRIGGER, 3, Limits.defaults());
        LaunchPlan plan = uiPlan(60, "team/a", "team/b", "team/c");
        waiter.hold = true;
        long n = launches.launchForAgent(plan, agent, reserved, () -> false);
        awaitSleeping();
        assertThat(records(n, BatchJournal.LAUNCH)).as("an agent launch is the record of its API call").isEmpty();
        List<JournalEntry> first = records(n, BatchJournal.RUN_SEND);
        assertThat(first).as("the call's record did not wait for run 1").hasSize(1);
        assertThat(first.getFirst().source()).isEqualTo("agent:bot");
        assertThat(doc(first.getFirst())).contains("\"confirmedBy\":\"agent\"").contains("\"source\":\"agent:bot\"");

        validTokens.clear();
        waiter.hold = false;
        waiter.release.release();
        launcher.awaitLaunched(n);
        List<JournalEntry> later = records(n, BatchJournal.RUN_SEND);
        assertThat(later).hasSize(3);
        assertThat(later.subList(1, 3)).extracting(JournalEntry::source).containsOnly(JournalEntry.SOURCE_GATEWAY);
        assertThat(later.subList(1, 3)).extracting(JournalEntry::status).containsOnly(ErrorCode.UNAUTHORIZED);
        assertThat(later.get(1).error()).isEqualTo(BatchLauncher.NOT_SENT_TOKEN);
        assertThat(doc(later.get(1))).as("the creator stays in the details").contains("\"source\":\"agent:bot\"");
        assertNothingSecretInPlainText(n);
    }

    /** A call that waits for the first run holds it in its own record: only the later runs get records. */
    @Test
    void aCallThatWaitsCoversTheFirstRun() throws Exception {
        Actor.Agent agent = new Actor.Agent(new AgentPrincipal("bot", TOKEN), "req-2",
                policy.get().allowlist(), budget, new JournalNotes(), new MutationTracker());
        HourlyBudget.Reservation reserved = budget.reserve(HourlyBudget.Kind.TRIGGER, 2, Limits.defaults());
        AtomicBoolean waiting = new AtomicBoolean(true);
        long n = launches.launchForAgent(uiPlan(60, "team/a", "team/b"), agent, reserved, waiting::get);
        launcher.awaitLaunched(n);
        assertThat(records(n, BatchJournal.RUN_SEND)).extracting(JournalEntry::job).containsExactly("team/b");
    }

    /**
     * A journal that cannot be written changes nothing: every run is still sent exactly once at its due time, and the
     * chain goes on (best effort, like every journal record; AGENTS.md section 2 invariant 7).
     */
    @Test
    void aJournalThatCannotBeWrittenNeverChangesWhatIsSent() throws Exception {
        journalFailure.set(new IllegalStateException("journal down"));
        long n = launches.launchFromUi(uiPlan(60, "team/a", "team/b", "team/c"), new Actor.Ui(Confirmation.PASSWORD));
        launcher.awaitLaunched(n);
        assertThat(prefixes(port.posts)).containsExactly(P1, P2, P3);
        assertThat(postTimes).containsExactly(T0, T0.plusSeconds(60), T0.plusSeconds(120));
        assertThat(journaled).isEmpty();

        // and across a restart: the resume record fails too, the continuation still sends each run once
        port.posts.clear();
        long m = insertBound(uiBatch(60), runs("team/a", "team/b"));
        sentAndQueued(m, 1, clock.instant(), 77);
        BatchLauncher fresh = newLauncher();
        fresh.recover();
        awaitNoPending(m);
        waitIdle(fresh, m);
        assertThat(prefixes(port.posts)).containsExactly(P2);
        journalFailure.set(null);
        fresh.recover();
        assertThat(prefixes(port.posts)).hasSize(1);
    }
}
