package io.jgw.batch;

import io.jgw.core.AgentTokenStatus;
import io.jgw.core.AllowRule;
import io.jgw.core.ConcurrencyGate;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.HourlyBudget;
import io.jgw.core.JenkinsCall;
import io.jgw.core.JenkinsConnectionListener;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.JenkinsPort;
import io.jgw.core.JobName;
import io.jgw.core.ParamDefinition;
import io.jgw.core.Permission;
import io.jgw.core.PolicySnapshot;
import io.jgw.core.TriggerOutcome;
import io.jgw.core.TriggerParameters;
import io.jgw.core.VaultLockListener;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Sends the trigger requests of a launched batch, in the background (virtual threads). The runs of one planned job are
 * sent in batch order: a run's trigger is sent only after the previous run of that job finished its send attempt
 * (Jenkins answered, or the run ended as skipped, refused, failed or unknown), so Jenkins receives them, and creates
 * their queue items, by position. Runs of different jobs are sent at the same time: one task per job, each run holding
 * one slot of the gateway-wide {@link ConcurrencyGate} while it talks to Jenkins, so parallelism is bounded by
 * {@code maxConcurrentOperations}. One run's failure never stops the others, the later runs of its job included. Per
 * run:
 * <ol>
 *   <li>the stored job and values are read and authenticated together (a damaged run, or one whose job differs from
 *       the one it was listed with or from the job planned for its position, becomes ERROR, nothing sent); the
 *       trigger names only that authenticated job;</li>
 *   <li>a gate slot is taken (the vault limits' per-request timeout as the longest wait);</li>
 *   <li>{@link BatchStore#markSending} marks the run as sent, with the launcher's clock as its send time, before any
 *       request that changes Jenkins; when that fails the run was stopped or already handled, and nothing is sent;</li>
 *   <li>{@link JenkinsPort#trigger} (mode {@code ALL_SUPPORTED}) sends at most one POST, never retried (AGENTS.md §2
 *       invariant 7); its outcome becomes the run status.</li>
 * </ol>
 * Whether a run's POST was (or may have been) sent is counted from the call's {@link io.jgw.core.MutationTracker}
 * (marked by the Jenkins session right before the POST), not from the store's sent mark, which is set before the
 * definition is read: {@link #postsMaybeSent(long)} lets the agent's hourly budget give back the entries of runs that
 * were skipped or refused without a POST.
 * Afterwards runs that Jenkins merged into the queue item of an earlier run are linked to it, and the batch is
 * finished when every run is final; otherwise {@link BatchTracker} follows the queued runs. A run of a batch without a
 * delay that was left PENDING by a gateway that stopped (or a vault lock) is never sent later:
 * {@link #recover()} (on every unlock) marks it ERROR when it was not sent and UNKNOWN when it may have been.
 *
 * <h2>Delay between runs</h2>
 * A batch stored with a delay ({@link BatchRecord#delaySeconds()}) is sent as <b>one</b> chain in position order, all
 * jobs together. Before each run the chain reads the batch once ({@link BatchStore#authenticatedBatch}) and computes the
 * run's due time from the stored, sealed schedule ({@link DelaySchedule}): the latest real send
 * ({@link RunRecord#sentAt()}) plus the delay, or the batch's start when nothing was really sent yet, so a run that
 * sent nothing adds no pause; the due time is capped at one delay from now (at now when nothing was sent), so a wall
 * clock set back behind the stored send time does not lengthen the pause. Until then the chain sleeps ({@link Waiter}:
 * until the due time, without reading the store) and holds no concurrency gate slot and no policy snapshot;
 * {@link #wake} (a stop), {@link #onLock()} and {@link #onJenkinsConnectionChanged()} wake it early, and every wake
 * reads the batch again. A wait is also bounded on the monotonic clock ({@code nanos}, decision H20): when the chain
 * first sleeps for a position, that run is due no later than the time then left until its due time, measured
 * monotonically, so a wall clock set back during the wait does not lengthen it either; the bound is kept, never
 * extended, by every later round for the same position, and the wall-clock due time still wins when it comes first.
 * A run more than {@link DelaySchedule#MAX_OVERDUE} past its due time is
 * not sent: it and every later waiting run end as ERROR ({@link DelaySchedule#OVERDUE_REASON}). A stop ends the waiting
 * runs as CANCELLED, as during any launch; a damaged batch, a damaged run or a schedule that cannot be determined ends
 * them as ERROR. A vault lock ends the chain without touching its waiting runs, and a restart loses it; in both cases
 * {@link #recover()} of the next unlock <b>continues</b> the batch from the stored schedule. A run whose trigger was
 * marked as sent and that is still PENDING then becomes UNKNOWN and is never sent again (invariant 7); it counts as a
 * real send at its {@code sentAt}.
 * <p>
 * <b>Checks at every delayed send.</b> Each send re-derives its authority from the stored, sealed batch row and the
 * <i>current</i> {@link PolicySnapshot}, never from what the launch kept in memory. The job is the run's authenticated
 * job (and, while the launching process lives, it must also be the planned one). A batch confirmed in the admin UI
 * ({@code confirmedBy} {@code password} or {@code window}, also a draft launched there) needs nothing more: that
 * confirmation covered the whole batch, and {@link JenkinsPort#trigger} checks the values against the job definition
 * read right before the POST. A batch created by an agent ({@code confirmedBy} {@code agent}) is checked in the order
 * of AGENTS.md section 2: the creating token ({@code source_token_id}) still exists and has not expired (step 2), the
 * creating operation ({@code batches.create}, or {@code batches.rerun} for a rerun) is enabled (step 3), the allowlist
 * grants read and trigger on the job (step 5), one entry of the hourly trigger window is reserved (step 7; given back
 * when no POST was sent), and the values pass the current rule's parameter constraints together with the job
 * definition (step 6, inside {@link JenkinsPort#trigger}). A run that fails any of these is not sent (ERROR, "Not sent:
 * ..."), and the chain goes on with the next run without a pause. When something needed for a check cannot be
 * determined (no token status, no hourly budget, an unknown confirmation), the run is not sent.
 * <p>
 * <b>The Jenkins connection</b> (decision H21). Every batch with a delay, from the UI or an agent, is bound when it is
 * launched to the connection it is launched with: the connection URL and the Jenkins user name, sealed in the store
 * ({@link BatchStore#bindJenkins}, read before the batch is stored). Every round of the chain, before it sleeps or
 * sends, and every send, with the endpoint of the very call that posts, check that binding against the current
 * connection; when the connection has another URL or user name, or the binding cannot be verified, the waiting runs
 * end as ERROR ({@link #NOT_SENT_CONNECTION}, {@link #NOT_SENT_CONNECTION_UNKNOWN}) and nothing more is sent. The check
 * reads only stored data, so it holds after a restart or a lock between saving the connection and the chain noticing
 * it; {@link #onJenkinsConnectionChanged()} only makes sleeping chains notice at once. Runs already sent are tracked
 * as before and never posted again.
 * <p>
 * <b>Never two chains for one batch.</b> {@code inFlight} holds every batch with live background work. It is added
 * only by {@link #start}, under {@link #launchLock}: the read lock for a new batch (together with its insert), the
 * write lock for {@link #recover()} (which checks it first), and removed only after the work has ended, so neither a
 * second recovery nor a recovery racing an ending chain can start another one. A chain that a lock ended starts a
 * recovery once it is gone ({@link #resumeLater}), so a recovery that skipped the batch while the chain was still
 * ending cannot leave it waiting. Last line of defence: {@link BatchStore#markSending} succeeds only once per run, and
 * nothing is sent when it fails.
 * <p>
 * <b>Journal</b> (decision H22). A new batch with a delay has its launch record written by the caller's
 * {@link LaunchRecord} as soon as the chain handled its first run (or ended before that), not when the chain ends.
 * Every run the chain handles after that, sent or not, gets one {@value BatchJournal#RUN_SEND} record; runs ended
 * together for one reason (schedule, overdue, connection) share one. A continuation by {@link #recover()} writes one
 * {@value BatchJournal#RESUME} record before its chain sends anything. The records are written after the outcome was
 * stored, outside the gate slot, best effort like every journal record (a write that fails is logged and counted by the
 * journal); nothing the chain decides or sends depends on them, so a journal problem can never cause a second POST.
 * Runs that a stop cancelled are in the stop's own record. The source of these records is the batch's creator:
 * {@code ui}, or {@code agent:<token name>} while that token is still valid; once it is not, {@code gateway}, so that a
 * later token with the same name never sees them in {@code me.journal}.
 */
@Component
public class BatchLauncher implements VaultLockListener, JenkinsConnectionListener {

    static final String NOT_SENT_LOCKED = "Not sent: the vault was locked before this run was launched.";
    static final String NOT_SENT_STOPPED = "Not sent: the gateway stopped before launching this run.";
    static final String MAYBE_SENT_STOPPED = "The gateway stopped while launching this run; Jenkins may or may not "
            + "have queued a build.";
    static final String NOT_SENT_BUSY = "Not sent: too many Jenkins requests were running at the same time.";
    static final String UNKNOWN_TEXT = "Jenkins did not confirm the trigger in time; a build may or may not have been "
            + "queued.";
    static final String NO_QUEUE_ID_TEXT = "Jenkins accepted the request but did not return a queue item.";
    static final String NOT_SENT_TOKEN = "Not sent: the agent token that created this batch was revoked or has "
            + "expired.";
    static final String NOT_SENT_RULE = "Not sent: the allowlist no longer grants read and trigger on this job.";
    static final String NOT_SENT_AUTHORITY = "Not sent: the gateway cannot verify who authorised this batch.";
    static final String NOT_SENT_BUDGET = "Not sent: the hourly trigger limit could not be checked.";
    static final String NOT_SENT_SCHEDULE = "Not sent: the schedule of this batch cannot be verified.";
    static final String NOT_SENT_CONNECTION = "Not sent: the Jenkins connection was changed.";
    static final String NOT_SENT_CONNECTION_UNKNOWN = "Not sent: the Jenkins connection of this batch cannot be "
            + "verified.";
    /** Longest single sleep of {@link #clockWaiter}: the wall clock is looked at again after it. */
    static final Duration MAX_SLEEP_SLICE = Duration.ofSeconds(60);

    private static final Logger log = LoggerFactory.getLogger(BatchLauncher.class);

    private final BatchStore store;
    private final JenkinsPort port;
    private final Supplier<PolicySnapshot> snapshots;
    private final Function<PolicySnapshot, JenkinsCall> calls;
    private final Supplier<ConcurrencyGate> gate;
    private final Clock clock;
    /** Monotonic time in nanoseconds ({@link System#nanoTime} in production): bounds a wait when the wall clock is set. */
    private final LongSupplier nanos;
    private final BatchCompletion completion;
    private final LongConsumer stoppedWhileLaunching;
    private final Waiter waiter;
    private final Supplier<AgentTokenStatus> tokens;
    private final Supplier<HourlyBudget> budgets;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Set<Long> inFlight = ConcurrentHashMap.newKeySet();
    private final Map<Long, Future<?>> work = new ConcurrentHashMap<>();
    /** Per batch being launched: runs whose trigger POST was (or may have been) sent. */
    private final Map<Long, AtomicInteger> posts = new ConcurrentHashMap<>();
    /**
     * Outcomes of runs that could not be written because the vault locked meanwhile (the store writes runs only with
     * the batch key), by "batch/position"; written by {@link #endLeftovers} or {@link #recover} after the unlock, so that
     * a queue id received just before the lock is kept. In memory only: after a restart such a run becomes UNKNOWN.
     */
    private final Map<String, Unwritten> unwritten = new ConcurrentHashMap<>();
    /** The wake-up signal of every live chain of a batch with a delay. */
    private final Map<Long, Wakeup> wakeups = new ConcurrentHashMap<>();
    /** The due time a chain of a batch with a delay sleeps until, while it sleeps. */
    private final Map<Long, Instant> waitingUntil = new ConcurrentHashMap<>();

    private record Unwritten(RunStatus status, Long queueId, String reason) {
    }

    /** What identifies the Jenkins a batch is sent to: the connection URL and the Jenkins user name (decision H21). */
    private record Connection(String url, String username) {
        static Connection of(JenkinsEndpoint endpoint) {
            return new Connection(endpoint.baseUrl().toString(), endpoint.username());
        }
    }
    private final ReentrantReadWriteLock launchLock = new ReentrantReadWriteLock();

    /**
     * Sleeps a chain of a batch with a delay until its next run is due. Returns when the wall clock reaches {@code due},
     * when the monotonic time ({@link #nanos}) reaches {@code deadlineNanos}, whichever comes first, or when the chain
     * was woken ({@link Wakeup#signal}); the chain reads the batch again in every case.
     */
    @FunctionalInterface
    interface Waiter {
        void await(Instant due, long deadlineNanos, Wakeup wakeup) throws InterruptedException;
    }

    /** The wake-up signal of one chain; a signal given while the chain is not sleeping ends its next sleep at once. */
    static final class Wakeup {
        private boolean signalled;

        synchronized void signal() {
            signalled = true;
            notifyAll();
        }

        /** Waits up to {@code max}; {@code true} if woken (the signal is consumed). */
        synchronized boolean await(Duration max) throws InterruptedException {
            long deadline = System.nanoTime() + Math.max(0, max.toNanos());
            while (!signalled) {
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    return false;
                }
                TimeUnit.NANOSECONDS.timedWait(this, left);
            }
            signalled = false;
            return true;
        }
    }

    /**
     * The production {@link Waiter}: sleeps until {@code clock} reaches the due time or {@code nanos} the monotonic
     * deadline, in slices of at most {@link #MAX_SLEEP_SLICE} so that a wall clock that jumped (the machine slept, or
     * the clock was set) is noticed within one slice. It reads nothing but the two clocks.
     */
    static Waiter clockWaiter(Clock clock, LongSupplier nanos) {
        return (due, deadlineNanos, wakeup) -> {
            while (true) {
                Duration left = Duration.between(clock.instant(), due);
                Duration monotonic = Duration.ofNanos(deadlineNanos - nanos.getAsLong());
                if (monotonic.compareTo(left) < 0) {
                    left = monotonic;
                }
                if (left.isNegative() || left.isZero()) {
                    return;
                }
                if (wakeup.await(left.compareTo(MAX_SLEEP_SLICE) < 0 ? left : MAX_SLEEP_SLICE)) {
                    return;
                }
            }
        };
    }

    /** Ends a chain of a batch with a delay because the vault is locked: its waiting runs are left for recovery. */
    private static final class ChainLocked extends RuntimeException {
        ChainLocked() {
            super("vault locked", null, false, false);
        }
    }

    /**
     * What a run may be sent with: the parameter constraints checked right before the POST and the hourly entry it
     * holds, or the reason it is not sent.
     */
    private record Permit(Map<String, List<String>> constraints, String refusal, ErrorCode code,
                          HourlyBudget.Reservation reserved) {
        static Permit allow(Map<String, List<String>> constraints, HourlyBudget.Reservation reserved) {
            return new Permit(constraints, null, null, reserved);
        }

        static Permit refuse(String reason, ErrorCode code) {
            return new Permit(null, reason, code, HourlyBudget.EMPTY);
        }
    }

    /**
     * What one attempt to send a run did, for its journal record: whether there is anything to record (nothing when the
     * run had been stopped or handled elsewhere) and the error code and reason ({@code null} when Jenkins queued it).
     */
    private record Handled(boolean record, ErrorCode code, String reason) {
        static final Handled NONE = new Handled(false, null, null);

        static Handled of(ErrorCode code, String reason) {
            return new Handled(true, code, reason);
        }
    }

    /**
     * How the launch of a new batch with a delay is journaled (decision H22).
     *
     * @param write          writes the batch's launch record; called once, as soon as the chain handled its first run
     *                       or ended before that, never again when the chain ends
     * @param coversFirstRun asked once, right after the first run was handled: {@code true} when the launch record
     *                       holds that run's outcome, so it gets no record of its own
     */
    public record LaunchRecord(LongConsumer write, java.util.function.BooleanSupplier coversFirstRun) {
        /** Nothing is written for the launch; every handled run gets its own record. */
        public static final LaunchRecord NONE = new LaunchRecord(n -> { }, () -> false);

        public LaunchRecord {
            Objects.requireNonNull(write, "write");
            Objects.requireNonNull(coversFirstRun, "coversFirstRun");
        }
    }

    /** The journal records of one chain of a batch with a delay (see the class comment). Used by that chain only. */
    private final class ChainJournal {
        private final long batch;
        private final LaunchRecord launch;
        private final boolean resumed;
        private final AtomicBoolean launchWritten = new AtomicBoolean();
        private boolean first = true;

        ChainJournal(long batch, LaunchRecord launch, boolean resumed) {
            this.batch = batch;
            this.launch = launch;
            this.resumed = resumed;
        }

        /** The chain handled {@code positions} (none: it only ended a run that a stop had handled). */
        void handled(BatchRecord b, List<Integer> positions, ErrorCode code, String reason, long startNanos) {
            boolean covered = false;
            if (first) {
                first = false;
                writeLaunch();
                try {
                    covered = launch.coversFirstRun().getAsBoolean();
                } catch (RuntimeException e) {
                    covered = false;
                }
            }
            if (covered || positions.isEmpty()) {
                return;
            }
            BatchJournal journal = completion.journal();
            if (journal != null) {
                journal.runsSent(batch, positions, journalSource(b), code, reason, resumed, startNanos);
            }
        }

        /** Writes the launch record once (also when the chain ends before handling a run). */
        void writeLaunch() {
            if (launchWritten.compareAndSet(false, true)) {
                try {
                    launch.write().accept(batch);
                } catch (RuntimeException e) {
                    log.warn("The launch record of batch #{} could not be written ({}).", batch,
                            e.getClass().getSimpleName());
                }
            }
        }
    }

    /**
     * The journal source of the records of a batch's continued sends: its creator. An agent's batch is attributed to
     * its token only while that token is valid; afterwards (and when that cannot be checked) to {@code gateway}, because
     * a new token may get the same name and must not see these records in {@code me.journal}.
     */
    private String journalSource(BatchRecord b) {
        if (!b.fromAgent()) {
            return b.source();
        }
        try {
            AgentTokenStatus status = tokens.get();
            if (status != null && b.sourceTokenId() != null && status.isValid(b.sourceTokenId())) {
                return b.source();
            }
        } catch (RuntimeException e) {
            // vault locked or no token status: the gateway
        }
        return io.jgw.core.JournalEntry.SOURCE_GATEWAY;
    }

    /** Decides, with the policy snapshot of the send, whether a run of a job may be sent. */
    @FunctionalInterface
    private interface Authority {
        Permit check(PolicySnapshot snapshot, JobName job);
    }

    @Autowired
    public BatchLauncher(BatchStore store, JenkinsPort port, JenkinsCalls calls, ObjectProvider<ConcurrencyGate> gate,
                         BatchCompletion completion, ObjectProvider<BatchTracker> tracker,
                         ObjectProvider<AgentTokenStatus> tokens, ObjectProvider<HourlyBudget> budgets) {
        this(store, port, calls::snapshot, calls::forUi, () -> {
            ConcurrencyGate g = gate.getIfAvailable();
            if (g == null) {
                throw new IllegalStateException("no concurrency gate");
            }
            return g;
        }, Clock.systemUTC(), completion, batch -> {
            BatchTracker t = tracker.getIfAvailable();
            if (t != null) {
                t.pollNow(batch);
            }
        }, clockWaiter(Clock.systemUTC(), System::nanoTime), () -> unique(tokens), () -> unique(budgets),
                System::nanoTime);
    }

    /** The only bean of a type, or {@code null}; then nothing that needs it is sent. */
    private static <T> T unique(ObjectProvider<T> provider) {
        try {
            return provider.getIfUnique();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** For tests: the policy, the calls, the gate and the clock are injected; finished batches are not journaled. */
    BatchLauncher(BatchStore store, JenkinsPort port, Supplier<PolicySnapshot> snapshots,
                  Function<PolicySnapshot, JenkinsCall> calls, Supplier<ConcurrencyGate> gate,
                  Clock clock) {
        this(store, port, snapshots, calls, gate, clock, new BatchCompletion(store, null, clock), batch -> { });
    }

    /** For tests: no token status and no hourly budget (so an agent's batch with a delay sends nothing). */
    BatchLauncher(BatchStore store, JenkinsPort port, Supplier<PolicySnapshot> snapshots,
                  Function<PolicySnapshot, JenkinsCall> calls, Supplier<ConcurrencyGate> gate,
                  Clock clock, BatchCompletion completion, LongConsumer stoppedWhileLaunching) {
        this(store, port, snapshots, calls, gate, clock, completion, stoppedWhileLaunching,
                clockWaiter(clock, System::nanoTime), () -> null, () -> null);
    }

    /** For tests: the waiter of delayed batches, the token status and the budget injected; the system's monotonic time. */
    BatchLauncher(BatchStore store, JenkinsPort port, Supplier<PolicySnapshot> snapshots,
                  Function<PolicySnapshot, JenkinsCall> calls, Supplier<ConcurrencyGate> gate,
                  Clock clock, BatchCompletion completion, LongConsumer stoppedWhileLaunching, Waiter waiter,
                  Supplier<AgentTokenStatus> tokens, Supplier<HourlyBudget> budgets) {
        this(store, port, snapshots, calls, gate, clock, completion, stoppedWhileLaunching, waiter, tokens, budgets,
                System::nanoTime);
    }

    /** For tests: everything injected, including the monotonic time that bounds the waits of delayed batches. */
    BatchLauncher(BatchStore store, JenkinsPort port, Supplier<PolicySnapshot> snapshots,
                  Function<PolicySnapshot, JenkinsCall> calls, Supplier<ConcurrencyGate> gate,
                  Clock clock, BatchCompletion completion, LongConsumer stoppedWhileLaunching, Waiter waiter,
                  Supplier<AgentTokenStatus> tokens, Supplier<HourlyBudget> budgets, LongSupplier nanos) {
        this.store = store;
        this.port = port;
        this.snapshots = snapshots;
        this.calls = calls;
        this.gate = gate;
        this.clock = clock;
        this.completion = completion;
        this.stoppedWhileLaunching = stoppedWhileLaunching;
        this.waiter = Objects.requireNonNull(waiter, "waiter");
        this.tokens = Objects.requireNonNull(tokens, "tokens");
        this.budgets = Objects.requireNonNull(budgets, "budgets");
        this.nanos = Objects.requireNonNull(nanos, "nanos");
    }

    /**
     * Inserts a RUNNING batch with {@code insert} and starts sending its runs in the background. Insertion and start
     * are atomic with respect to {@link #recover()}, which therefore never sees the new runs before they are being
     * launched. {@code whenDone} receives the batch number once every run was handled (also when the launch ended
     * early); exceptions it throws are logged.
     * <p>
     * A run is sent only if the job its stored data authenticates right before the POST is the planned job of its
     * position. Any other run, including a run at a position the plan does not have (so every run when the plan is
     * empty), is marked ERROR ({@link DamagedRunException#MESSAGE}) without a request, whatever the batch file holds by
     * then. An agent's run is also checked, right before its POST, against the parameter constraints of the allowlist
     * rule that granted the agent the trigger right on its job.
     *
     * @param planned     the planned job of every position, in order
     * @param constraints constraints by 1-based run position; a position without an entry has none
     * @return the batch number
     */
    public long launch(LongSupplier insert, List<JobName> planned, Map<Integer, Map<String, List<String>>> constraints,
                       LongConsumer whenDone) {
        return launch(insert, planned, constraints, null, whenDone);
    }

    /**
     * {@link #launch(LongSupplier, List, Map, LongConsumer)} for a batch stored with {@code delaySeconds} between its
     * runs ({@code null}: none, exactly the method above). With a delay the runs are sent as one chain in position
     * order and each is checked against the current policy (see the class comment; {@code constraints} are not used),
     * and {@code whenDone} runs when that chain ends: when every run was handled, or earlier when a vault lock ended
     * it (the unlock continues the batch without calling {@code whenDone} again). If the stored delay differs from
     * {@code delaySeconds}, no run is sent.
     */
    public long launch(LongSupplier insert, List<JobName> planned, Map<Integer, Map<String, List<String>>> constraints,
                       Integer delaySeconds, LongConsumer whenDone) {
        return launch(insert, planned, constraints, delaySeconds, LaunchRecord.NONE, whenDone);
    }

    /**
     * {@link #launch(LongSupplier, List, Map, Integer, LongConsumer)} with how the launch of a batch with a delay is
     * journaled ({@code launchRecord}, decision H22; not used without a delay, where the caller journals the launch in
     * {@code whenDone}).
     */
    public long launch(LongSupplier insert, List<JobName> planned, Map<Integer, Map<String, List<String>>> constraints,
                       Integer delaySeconds, LaunchRecord launchRecord, LongConsumer whenDone) {
        Objects.requireNonNull(launchRecord, "launchRecord");
        Map<Integer, Map<String, List<String>>> byPosition = Map.copyOf(constraints);
        List<JobName> jobs = List.copyOf(planned);
        // read before the batch is stored: a connection changed in between fails the batch's checks (nothing is sent)
        Connection connection = delaySeconds == null ? null : currentConnectionOrNull();
        launchLock.readLock().lock();
        try {
            long batch = insert.getAsLong();
            if (connection != null) {
                bind(batch, connection);
            }
            start(batch, jobs, byPosition, delaySeconds, new ChainJournal(batch, launchRecord, false),
                    () -> whenDone.accept(batch));
            return batch;
        } finally {
            launchLock.readLock().unlock();
        }
    }

    /** The connection of the current Jenkins endpoint, or {@code null} when it cannot be read (then nothing is bound). */
    private Connection currentConnectionOrNull() {
        try {
            return currentConnection();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * The connection of the current Jenkins endpoint, from the same source as the call of a send.
     *
     * @throws GatewayException VAULT_LOCKED; UPSTREAM_ERROR when Jenkins is not configured
     */
    private Connection currentConnection() {
        return Connection.of(calls.apply(snapshots.get()).endpoint());
    }

    /**
     * Binds a new batch with a delay to the connection it was launched with ({@link BatchStore#bindJenkins}). When that
     * fails, the batch stays unbound and its runs are not sent ({@link #NOT_SENT_CONNECTION_UNKNOWN}).
     */
    private void bind(long batch, Connection connection) {
        try {
            if (!store.bindJenkins(batch, connection.url(), connection.username())) {
                log.warn("Batch #{} could not be bound to its Jenkins connection.", batch);
            }
        } catch (RuntimeException e) {
            log.warn("Batch #{} could not be bound to its Jenkins connection ({}).", batch,
                    e.getClass().getSimpleName());
        }
    }

    /**
     * Why a run of a batch with a delay may not be sent to {@code connection}, or {@code null} if the batch is bound to
     * exactly this connection (decision H21).
     *
     * @throws GatewayException VAULT_LOCKED
     */
    private String connectionRefusal(long batch, Connection connection) {
        return switch (store.jenkinsBinding(batch, connection.url(), connection.username())) {
            case SAME -> null;
            case OTHER -> NOT_SENT_CONNECTION;
            case UNVERIFIABLE -> NOT_SENT_CONNECTION_UNKNOWN;
        };
    }

    /**
     * Waits up to {@code max} until every run of the batch was handled, or, for a batch with a delay between runs,
     * until its chain sleeps until the due time of its next run.
     *
     * @return {@code true} if the launch is done or sleeping
     */
    public boolean awaitLaunched(long batch, Duration max) {
        long deadline = System.nanoTime() + Math.max(0, max.toNanos());
        while (inFlight.contains(batch) && !waitingUntil.containsKey(batch)) {
            if (System.nanoTime() - deadline >= 0) {
                return false;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return !inFlight.contains(batch) || waitingUntil.containsKey(batch);
            }
        }
        return true;
    }

    /** Waits until the background work of a batch is done (tests). */
    void awaitLaunched(long batch) throws Exception {
        Future<?> f = work.get(batch);
        if (f != null) {
            f.get();
        }
        while (inFlight.contains(batch)) {
            Thread.sleep(5);
        }
    }

    /**
     * The number of runs of a batch being launched by this process whose trigger POST was or may have been sent
     * (outcome UNKNOWN included); valid until its {@code whenDone} callback has returned, empty afterwards or for a
     * batch this process does not launch.
     */
    public OptionalInt postsMaybeSent(long batch) {
        AtomicInteger n = posts.get(batch);
        return n == null ? OptionalInt.empty() : OptionalInt.of(n.get());
    }

    private void countPost(RunRecord r) {
        AtomicInteger n = posts.get(r.batch());
        if (n != null) {
            n.incrementAndGet();
        }
    }

    /**
     * Starts the background work of a batch. The caller holds {@link #launchLock}: the read lock for a new batch, the
     * write lock for {@link #recover()}, which checks {@code inFlight} first; so no second chain is ever started for a
     * batch whose work has not ended.
     *
     * @param planned      the planned jobs of a new launch; {@code null} to continue a batch with a delay (recovery)
     * @param delaySeconds the batch's delay between runs, or {@code null} for none (or, with {@code planned == null},
     *                     the stored one)
     */
    private Future<?> start(long batch, List<JobName> planned, Map<Integer, Map<String, List<String>>> constraints,
                            Integer delaySeconds, ChainJournal records, Runnable whenDone) {
        if (!inFlight.add(batch)) {
            throw new IllegalStateException("batch #" + batch + " is already being launched");
        }
        posts.put(batch, new AtomicInteger());
        boolean delayed = delaySeconds != null || planned == null;
        if (delayed) {
            wakeups.put(batch, new Wakeup());
        }
        AtomicBoolean endedByLock = new AtomicBoolean();
        try {
            Future<?> f = executor.submit(() -> {
                try {
                    if (delayed) {
                        endedByLock.set(launchDelayed(batch, planned, delaySeconds, records));
                    } else {
                        launch(batch, planned, constraints);
                    }
                } catch (RuntimeException e) {
                    log.warn("Launching batch #{} ended early ({}).", batch, e.getClass().getSimpleName());
                } finally {
                    if (delayed) {
                        records.writeLaunch(); // the chain ended before it handled a run: the launch record now
                    }
                    try {
                        whenDone.run();
                    } catch (RuntimeException e) {
                        log.warn("Post-launch work of batch #{} failed ({}).", batch, e.getClass().getSimpleName());
                    } finally {
                        work.remove(batch);
                        wakeups.remove(batch);
                        waitingUntil.remove(batch);
                        inFlight.remove(batch);
                        posts.remove(batch);
                        if (endedByLock.get()) {
                            resumeLater(batch);
                        } else {
                            recoverUnwritten(batch);
                        }
                    }
                }
            });
            work.put(batch, f);
            if (f.isDone()) {
                work.remove(batch, f);
            }
            return f;
        } catch (RuntimeException e) {
            wakeups.remove(batch);
            inFlight.remove(batch);
            posts.remove(batch);
            throw e;
        }
    }

    /**
     * An outcome still parked for this batch could not be written before its launch ended (the vault locked after a
     * POST). A recovery that ran while the batch was still in flight skipped it, so it is started again now: it only
     * writes the parked outcome of a run that is still PENDING and never sends anything. While the vault is still
     * locked it does nothing, and the recovery of the next unlock writes the outcome.
     */
    private void recoverUnwritten(long batch) {
        String prefix = batch + "/";
        if (unwritten.keySet().stream().anyMatch(k -> k.startsWith(prefix))) {
            try {
                executor.submit(this::recover);
            } catch (RuntimeException e) {
                log.warn("Recovery of batch #{} could not be started ({}).", batch, e.getClass().getSimpleName());
            }
        }
    }

    /**
     * A chain of a batch with a delay was ended by a vault lock. A recovery started by an unlock while the chain was
     * still ending skipped the batch, so one is started now, after the chain is gone: it does nothing while the vault
     * is still locked (then the recovery of the next unlock continues the batch). Recoveries are serialized by the
     * write lock and never start a second chain.
     */
    private void resumeLater(long batch) {
        try {
            executor.submit(this::recover);
        } catch (RuntimeException e) {
            log.warn("Recovery of batch #{} could not be started ({}).", batch, e.getClass().getSimpleName());
        }
    }

    private void launch(long batch, List<JobName> planned, Map<Integer, Map<String, List<String>>> constraints) {
        List<RunRecord> runs = new ArrayList<>(store.runs(batch));
        runs.sort(Comparator.comparingInt(RunRecord::position));
        Map<Object, List<Runnable>> chains = new LinkedHashMap<>();
        for (RunRecord r : runs) {
            if (r.status() == RunStatus.PENDING && !r.sent()) {
                Map<String, List<String>> c = constraints.get(r.position());
                // a position outside the plan has no planned job: it is a mismatch, never a run without a check
                JobName expected = r.position() >= 1 && r.position() <= planned.size()
                        ? planned.get(r.position() - 1) : null;
                // the constraints of the launch request, checked right before the POST
                Authority asLaunched = (snapshot, job) -> Permit.allow(c, HourlyBudget.EMPTY);
                chains.computeIfAbsent(chainKey(expected, r.position()), k -> new ArrayList<>())
                        .add(() -> launchRun(r, expected, asLaunched, false));
            }
        }
        List<Future<?>> tasks = new ArrayList<>();
        for (List<Runnable> chain : chains.values()) {
            tasks.add(executor.submit(() -> sendInOrder(batch, chain)));
        }
        for (Future<?> t : tasks) {
            try {
                t.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.warn("A run of batch #{} could not be launched ({}).", batch, e.getClass().getSimpleName());
            }
        }
        endLeftovers(batch);
        linkMergedRuns(batch);
        finishIfDone(batch);
        stopIfRequested(batch);
    }

    /**
     * The chain a run is sent in: runs with the same key are sent one after another by position, chains run in
     * parallel. The key is the job the plan has for the position (the launch request itself, never the stored row, so a
     * damaged row cannot join or hold up another job's chain); a position without a planned job, which is never sent,
     * is a chain of its own. A batch with a delay between runs is sent as one chain ({@link #launchDelayed}).
     */
    private static Object chainKey(JobName planned, int position) {
        return planned != null ? planned : Integer.valueOf(position);
    }

    /**
     * Sends the runs of one chain in order: each run starts only after the previous one finished its send attempt
     * (answered, refused, skipped or failed). A run that fails unexpectedly does not stop the later ones, which are
     * checked on their own (a stop request or a locked vault ends each of them without a request). Only an interrupt
     * ends the chain early; its unsent runs stay PENDING and are ended as not sent ({@link #endLeftovers}).
     */
    private void sendInOrder(long batch, List<Runnable> chain) {
        for (Runnable run : chain) {
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            try {
                run.run();
            } catch (RuntimeException e) {
                log.warn("A run of batch #{} could not be launched ({}).", batch, e.getClass().getSimpleName());
            }
        }
    }

    // ===================================================================================== delay between runs

    /**
     * The background work of a batch with a delay: the chain ({@link #sendDelayed}), then the same follow-up as a launch
     * without a delay. Runs still waiting when a lock ended the chain are left PENDING for {@link #recover()}.
     *
     * @return {@code true} if a vault lock ended the chain
     */
    private boolean launchDelayed(long batch, List<JobName> planned, Integer delaySeconds, ChainJournal records) {
        boolean locked = sendDelayed(batch, planned, delaySeconds, records);
        endSentLeftovers(batch);
        linkMergedRuns(batch);
        finishIfDone(batch);
        stopIfRequested(batch);
        return locked;
    }

    /**
     * The one chain of a batch with a delay, in position order. Each round reads the batch (one authenticated read),
     * ends what can no longer be sent, sleeps until the next run is due, or sends that run. The chain sleeps holding
     * nothing but its {@link Wakeup}.
     *
     * @param planned  the planned jobs while the launching process lives, {@code null} when continued by a recovery
     * @param expected the delay the batch was launched with, {@code null} when continued by a recovery
     * @param records  the journal records of this chain
     * @return {@code true} if a vault lock ended the chain
     */
    private boolean sendDelayed(long batch, List<JobName> planned, Integer expected, ChainJournal records) {
        Wakeup wakeup = wakeups.computeIfAbsent(batch, k -> new Wakeup());
        Integer lastTried = null;
        // the monotonic bound of the wait for one position: set when the chain first sleeps for it, kept across every
        // later round for the same position (a wake by a stop, a lock or a connection change, a slice), never extended
        int boundPosition = 0;
        long boundNanos = 0;
        while (!Thread.currentThread().isInterrupted()) {
            BatchStore.AuthenticatedBatch a;
            try {
                a = store.authenticatedBatch(batch).orElse(null);
            } catch (GatewayException e) {
                if (e.code() == ErrorCode.VAULT_LOCKED) {
                    return true;
                }
                log.warn("Batch #{} could not be read for its next run ({}).", batch, e.code().name());
                return false;
            } catch (RuntimeException e) {
                log.warn("Batch #{} could not be read for its next run ({}).", batch, e.getClass().getSimpleName());
                return false;
            }
            if (a == null || !a.headerIntact()) {
                return false; // a damaged batch row: no run of it gets a request (decision H15)
            }
            BatchRecord b = a.batch();
            List<RunRecord> rows = a.displayRows();
            List<RunRecord> waiting = DelaySchedule.waiting(rows);
            if (waiting.isEmpty()) {
                return false;
            }
            if (b.stopRequested() != null || b.finished() != null) {
                waiting.forEach(this::stoppedOrHandled); // in the stop's own journal record
                return false;
            }
            if (b.delaySeconds() == null || expected != null && !expected.equals(b.delaySeconds()) || !a.intact()) {
                // the stored schedule is not the one launched, or a row is damaged: its real send time is unknown
                endWaiting(waiting, a, NOT_SENT_SCHEDULE, ErrorCode.FORBIDDEN, records);
                return false;
            }
            String changed;
            try {
                // before every wait and every send: a change of the Jenkins connection ends the waiting runs at once
                changed = connectionRefusal(batch, currentConnection());
            } catch (GatewayException e) {
                if (e.code() == ErrorCode.VAULT_LOCKED) {
                    return true;
                }
                log.warn("The Jenkins connection of batch #{} could not be checked ({}).", batch, e.code().name());
                return false;
            } catch (RuntimeException e) {
                log.warn("The Jenkins connection of batch #{} could not be checked ({}).", batch,
                        e.getClass().getSimpleName());
                return false;
            }
            if (changed != null) {
                endWaiting(waiting, a, changed, ErrorCode.FORBIDDEN, records);
                return false;
            }
            Instant now = clock.instant();
            // capped by now (DelaySchedule): a clock set back since the last send does not lengthen the pause
            Optional<Instant> due = DelaySchedule.nextDue(b, rows, now);
            if (due.isEmpty()) {
                endWaiting(waiting, a, NOT_SENT_SCHEDULE, ErrorCode.FORBIDDEN, records);
                return false;
            }
            if (DelaySchedule.overdue(due.get(), now)) {
                endWaiting(waiting, a, DelaySchedule.OVERDUE_REASON, ErrorCode.TIMEOUT, records);
                return false;
            }
            RunRecord next = waiting.getFirst();
            long nowNanos = nanos.getAsLong();
            boolean bound = boundPosition == next.position();
            if (now.isBefore(due.get()) && !(bound && nowNanos - boundNanos >= 0)) {
                if (!bound) {
                    // the run goes no later than the time left now, measured on the monotonic clock: a wall clock set
                    // back during the wait does not lengthen it (the wall clock still wins when it gets there first)
                    boundPosition = next.position();
                    boundNanos = nowNanos + Duration.between(now, due.get()).toNanos();
                }
                Instant sendAt = now.plusNanos(boundNanos - nowNanos);
                waitingUntil.put(batch, sendAt.isBefore(due.get()) ? sendAt : due.get());
                try {
                    waiter.await(due.get(), boundNanos, wakeup);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                } finally {
                    waitingUntil.remove(batch);
                }
                continue; // read the batch again: a stop, a lock, a policy change or a jumped clock
            }
            if (Integer.valueOf(next.position()).equals(lastTried)) {
                // the last attempt left the run as it was (a write failed): never loop on it; a recovery takes it up
                log.warn("Run {} of batch #{} could not be handled; it waits for the next unlock.", next.position(),
                        batch);
                return false;
            }
            lastTried = next.position();
            JobName job = a.run(next.position()).map(RunRecord::job).orElse(null);
            if (planned != null) {
                JobName p = next.position() >= 1 && next.position() <= planned.size()
                        ? planned.get(next.position() - 1) : null;
                if (!Objects.equals(p, job)) {
                    job = null; // never sent: the stored job is not the planned one
                }
            }
            long sendStart = System.nanoTime();
            Handled handled;
            try {
                handled = launchRun(next, job, authority(b), true);
            } catch (ChainLocked e) {
                return true;
            } catch (RuntimeException e) {
                // as in a launch without a delay: a run whose task failed unexpectedly ends as not sent (or UNKNOWN if
                // its trigger was marked as sent), and the chain goes on
                log.warn("A run of batch #{} could not be launched ({}).", batch, e.getClass().getSimpleName());
                handled = Handled.of(ErrorCode.UPSTREAM_ERROR, null);
                try {
                    RunRecord left = current(next);
                    if (left != null && left.status() == RunStatus.PENDING) {
                        endPending(left);
                        RunRecord ended = current(next);
                        handled = Handled.of(ended != null && ended.status() == RunStatus.UNKNOWN ? ErrorCode.TIMEOUT
                                : ErrorCode.UPSTREAM_ERROR, ended == null ? null : ended.reason());
                    }
                } catch (RuntimeException ignored) {
                    // the next round reads the batch again; a run left as it was is not tried twice
                }
            }
            // after the outcome was stored and outside the gate slot; never decides anything (decision H22)
            records.handled(b, handled.record() ? List.of(next.position()) : List.of(), handled.code(),
                    handled.reason(), sendStart);
        }
        return false;
    }

    /**
     * Ends waiting runs that will not be sent: ERROR with {@code reason}, a damaged one with the damage message; one
     * journal record for all of them ({@code code}, {@code reason}).
     */
    private void endWaiting(List<RunRecord> waiting, BatchStore.AuthenticatedBatch a, String reason, ErrorCode code,
                            ChainJournal records) {
        long start = System.nanoTime();
        Set<Integer> damaged = a.damagedPositions();
        for (RunRecord r : waiting) {
            finish(r, RunStatus.ERROR, damaged.contains(r.position()) ? DamagedRunException.MESSAGE : reason);
        }
        records.handled(a.batch(), waiting.stream().map(RunRecord::position).toList(), code, reason, start);
    }

    /**
     * Who authorised a batch, from its sealed row: the administrator ({@code password} or {@code window}, also for a
     * draft launched in the UI) or an agent ({@code agent}, with the token id and the operation that created it).
     */
    private Authority authority(BatchRecord b) {
        String by = b.confirmedBy();
        if (Confirmation.PASSWORD.label().equals(by) || Confirmation.WINDOW.label().equals(by)) {
            return (snapshot, job) -> Permit.allow(null, HourlyBudget.EMPTY);
        }
        if (LaunchService.AGENT_CONFIRMATION.equals(by) && b.fromAgent() && b.sourceTokenId() != null
                && !b.sourceTokenId().isBlank()) {
            String tokenId = b.sourceTokenId();
            String operation = b.rerunOf() != null ? BatchesRerunHandler.ID : BatchesCreateHandler.ID;
            return (snapshot, job) -> agentPermit(snapshot, job, tokenId, operation);
        }
        return (snapshot, job) -> Permit.refuse(NOT_SENT_AUTHORITY, ErrorCode.FORBIDDEN);
    }

    /**
     * The checks of an agent's request (AGENTS.md section 2) for one delayed send, with the current policy: token
     * (step 2), operation (step 3), read and trigger on the job (step 5), the hourly trigger entry (step 7). The rule's
     * parameter constraints (step 6) are checked by {@link JenkinsPort#trigger} with the job definition.
     *
     * @throws GatewayException VAULT_LOCKED
     */
    private Permit agentPermit(PolicySnapshot snapshot, JobName job, String tokenId, String operation) {
        AgentTokenStatus status = tokens.get();
        if (status == null) {
            return Permit.refuse(NOT_SENT_AUTHORITY, ErrorCode.FORBIDDEN);
        }
        if (!status.isValid(tokenId)) {
            return Permit.refuse(NOT_SENT_TOKEN, ErrorCode.UNAUTHORIZED);
        }
        if (!snapshot.isEnabled(operation)) {
            GatewayException disabled = GatewayException.operationDisabled(operation);
            return Permit.refuse("Not sent: " + disabled.getMessage(), disabled.code());
        }
        if (!snapshot.allowlist().allows(job, Permission.READ) || !snapshot.allowlist().allows(job, Permission.TRIGGER)) {
            return Permit.refuse(NOT_SENT_RULE, ErrorCode.FORBIDDEN);
        }
        AllowRule rule = snapshot.allowlist().require(job, Permission.TRIGGER, "job");
        HourlyBudget budget = budgets.get();
        if (budget == null) {
            return Permit.refuse(NOT_SENT_BUDGET, ErrorCode.RATE_LIMITED);
        }
        HourlyBudget.Reservation reserved;
        try {
            reserved = budget.reserve(HourlyBudget.Kind.TRIGGER, 1, snapshot.limits());
        } catch (GatewayException e) {
            if (e.code() == ErrorCode.RATE_LIMITED) {
                return Permit.refuse("Not sent: " + e.getMessage(), ErrorCode.RATE_LIMITED);
            }
            throw e;
        }
        return Permit.allow(BatchOperationHandler.constraintsOf(rule), reserved);
    }

    /**
     * Wakes the chain of a batch with a delay if it sleeps (a stop was requested): it reads the batch again at once.
     * Does nothing for a batch without such a chain.
     */
    public void wake(long batch) {
        Wakeup w = wakeups.get(batch);
        if (w != null) {
            w.signal();
        }
    }

    /**
     * When the chain of a batch with a delay sends its next run, while it sleeps until then; empty when it does not
     * sleep (sending, done, or no chain in this process, for example while the vault was locked).
     */
    public Optional<Instant> nextSendAt(long batch) {
        return Optional.ofNullable(waitingUntil.get(batch));
    }

    // ===================================================================================== one run

    /**
     * A batch stopped while its runs were being sent may now have queued runs that the stop could not see yet: one
     * tracking pass cancels or stops them at once (instead of at the next tracking tick).
     */
    private void stopIfRequested(long batch) {
        try {
            BatchRecord b = store.batch(batch).orElse(null);
            if (b != null && b.stopRequested() != null && b.finished() == null) {
                stoppedWhileLaunching.accept(batch);
            }
        } catch (RuntimeException e) {
            log.warn("Stopped batch #{} could not be checked after its launch ({}).", batch,
                    e.getClass().getSimpleName());
        }
    }

    /**
     * Sends one run (see the class comment).
     *
     * @param expected  the job the run must have, or {@code null} (never sent)
     * @param authority decides with the policy snapshot of this send; for a launch without a delay it only passes the
     *                  constraints of the launch request
     * @param delayed   a run of a batch with a delay: a locked vault before the sent mark leaves the run PENDING for
     *                  recovery and ends the chain ({@link ChainLocked}) instead of ending the run as not sent
     */
    private Handled launchRun(RunRecord r, JobName expected, Authority authority, boolean delayed) {
        RunValues values;
        JobName job;
        try {
            // the job and the values are read and authenticated together; the trigger names only this job, and only
            // when it is the job that was planned for this position (no planned job: never sent)
            if (expected == null) {
                throw new DamagedRunException(r.batch(), r.position());
            }
            BatchStore.AuthenticatedRun run = store.authenticatedRun(r.batch(), r.position());
            if (!run.job().equals(r.job()) || !run.job().equals(expected)) {
                throw new DamagedRunException(r.batch(), r.position());
            }
            values = run.values();
            job = run.job();
        } catch (DamagedRunException e) {
            return ended(r, RunStatus.ERROR, DamagedRunException.MESSAGE, ErrorCode.FORBIDDEN);
        } catch (GatewayException e) {
            return notSentBeforeMark(r, e, delayed);
        }
        PolicySnapshot snapshot;
        JenkinsCall call;
        Permit permit;
        try {
            snapshot = snapshots.get();
            call = calls.apply(snapshot);
            permit = authority.check(snapshot, job);
        } catch (GatewayException e) {
            return notSentBeforeMark(r, e, delayed);
        }
        if (permit.refusal() != null) {
            return ended(r, RunStatus.ERROR, permit.refusal(), permit.code());
        }
        JenkinsCall timed = null;
        try (ConcurrencyGate.Slot _ = gate.get().acquire(false, snapshot.limits(), snapshot.limits().operationTimeout())) {
            if (call.cancellation().isCancelled()) {
                if (delayed) {
                    throw new ChainLocked();
                }
                return ended(r, RunStatus.ERROR, NOT_SENT_LOCKED, ErrorCode.VAULT_LOCKED);
            }
            // a fresh deadline: the wait for the slot must not eat the request's time budget
            timed = calls.apply(snapshot);
            if (delayed) {
                // the connection this POST goes to must be the one the batch was launched with (decision H21)
                String changed = connectionRefusal(r.batch(), Connection.of(timed.endpoint()));
                if (changed != null) {
                    return ended(r, RunStatus.ERROR, changed, ErrorCode.FORBIDDEN);
                }
            }
            if (!store.markSending(r.batch(), r.position(), clock.instant())) {
                stoppedOrHandled(r);
                return Handled.NONE;
            }
            TriggerOutcome outcome;
            try {
                outcome = port.trigger(timed, job, values.values(), permit.constraints(),
                        TriggerParameters.Mode.ALL_SUPPORTED, "runs[" + (r.position() - 1) + "].parameters.");
            } catch (GatewayException e) {
                // thrown only before any POST (JenkinsPort contract); the sent mark stays, but nothing was sent
                boolean maybeSent = timed.mutations().sent();
                if (maybeSent) {
                    countPost(r);
                }
                String reason = maybeSent ? UNKNOWN_TEXT : notSent(e);
                sentOutcome(r, maybeSent ? RunStatus.UNKNOWN : RunStatus.ERROR, null, reason);
                return Handled.of(maybeSent ? ErrorCode.TIMEOUT : e.code(), reason);
            } catch (RuntimeException e) {
                timed.mutations().markSent(); // unexpected: treated as possibly sent, the hourly entry stays charged
                countPost(r);
                sentOutcome(r, RunStatus.UNKNOWN, null, UNKNOWN_TEXT);
                return Handled.of(ErrorCode.TIMEOUT, UNKNOWN_TEXT);
            }
            if (timed.mutations().sent()) {
                countPost(r);
            }
            return apply(r, values.definitions(), outcome);
        } catch (GatewayException e) {
            // the gate refused (RATE_LIMITED after the wait) or the vault locked meanwhile: nothing was sent
            if (delayed && e.code() == ErrorCode.VAULT_LOCKED) {
                throw new ChainLocked();
            }
            return ended(r, RunStatus.ERROR, e.code() == ErrorCode.RATE_LIMITED ? NOT_SENT_BUSY
                    : e.code() == ErrorCode.VAULT_LOCKED ? NOT_SENT_LOCKED : notSent(e), e.code());
        } finally {
            if (timed == null || !timed.mutations().sent()) {
                permit.reserved().refund(permit.reserved().held()); // no POST: the hourly entry is given back
            }
        }
    }

    /** Ends a run that was not sent ({@link #finish}) and says so for its journal record. */
    private Handled ended(RunRecord r, RunStatus status, String reason, ErrorCode code) {
        finish(r, status, reason);
        return Handled.of(code, reason);
    }

    /** A run that failed before its sent mark: ends it as not sent, or, delayed and locked, ends the chain. */
    private Handled notSentBeforeMark(RunRecord r, GatewayException e, boolean delayed) {
        if (delayed && e.code() == ErrorCode.VAULT_LOCKED) {
            throw new ChainLocked();
        }
        return ended(r, RunStatus.ERROR, notSent(e), e.code());
    }

    private static String notSent(GatewayException e) {
        return e.code() == ErrorCode.VAULT_LOCKED ? NOT_SENT_LOCKED : "Not sent: " + e.getMessage();
    }

    private Handled apply(RunRecord r, List<ParamDefinition> defs, TriggerOutcome outcome) {
        return switch (outcome) {
            case TriggerOutcome.Queued q -> sent(r, RunStatus.QUEUED, q.queueId(), null, null);
            case TriggerOutcome.QueuedWithoutId q -> sent(r, RunStatus.UNKNOWN, null, NO_QUEUE_ID_TEXT,
                    ErrorCode.UPSTREAM_ERROR);
            case TriggerOutcome.Unknown u -> sent(r, RunStatus.UNKNOWN, null, UNKNOWN_TEXT, ErrorCode.TIMEOUT);
            case TriggerOutcome.Skipped s -> sent(r, RunStatus.SKIPPED, null, skipText(s.reason(), defs),
                    s.reason() == TriggerOutcome.SkipReason.NOT_FOUND ? ErrorCode.NOT_FOUND : ErrorCode.UNSUPPORTED_OBJECT);
            case TriggerOutcome.Refused f -> sent(r, RunStatus.ERROR, null, "Not sent: " + f.error().getMessage(),
                    f.error().code());
            case TriggerOutcome.Failed f -> sent(r, RunStatus.ERROR, null, f.error().getMessage(), f.error().code());
        };
    }

    /** {@link #sentOutcome} and what it was, for the journal record. */
    private Handled sent(RunRecord r, RunStatus status, Long queueId, String reason, ErrorCode code) {
        sentOutcome(r, status, queueId, reason);
        return Handled.of(code, reason);
    }

    /** The reason shown for a skipped run. */
    static String skipText(TriggerOutcome.SkipReason reason, List<ParamDefinition> defs) {
        return switch (reason) {
            case DISABLED -> "Disabled in Jenkins";
            case NOT_FOUND -> "Not found in Jenkins";
            case CONTAINER -> "A folder or multibranch project cannot be launched";
            case UNSUPPORTED -> {
                List<String> blockers = TriggerParameters.batchBlockers(defs);
                yield blockers.isEmpty() ? "The job has parameters the gateway cannot send"
                        : "The job has parameters the gateway cannot send: " + String.join(", ", blockers);
            }
        };
    }

    private void stoppedOrHandled(RunRecord r) {
        try {
            BatchRecord b = store.batch(r.batch()).orElse(null);
            RunRecord now = current(r);
            if (b != null && b.stopRequested() != null && now != null && now.status() == RunStatus.PENDING && !now.sent()) {
                store.updateRun(now.update().status(RunStatus.CANCELLED).reason("Not sent: the batch was stopped.")
                        .finished(clock.instant()).build());
            }
        } catch (RuntimeException e) {
            log.warn("Run {} of batch #{} could not be updated ({}).", r.position(), r.batch(), e.getClass().getSimpleName());
        }
    }

    /** Final status of a run that was not sent. */
    private void finish(RunRecord r, RunStatus status, String reason) {
        write(r, status, null, reason);
    }

    /** Status after the sent mark. */
    private void sentOutcome(RunRecord r, RunStatus status, Long queueId, String reason) {
        write(r, status, queueId, reason);
    }

    private void write(RunRecord r, RunStatus status, Long queueId, String reason) {
        String key = r.batch() + "/" + r.position();
        try {
            RunRecord now = current(r);
            if (now == null || now.status() != RunStatus.PENDING) {
                unwritten.remove(key);
                return;
            }
            Instant t = clock.instant();
            RunUpdate.Builder u = now.update().status(status).reason(reason == null ? null
                    : BatchText.clean(reason, BatchStore.MAX_TEXT_LENGTH));
            if (queueId != null) {
                u.queueId(queueId).queued(t);
            }
            if (status.terminal()) {
                u.finished(t);
            }
            store.updateRun(u.build());
            unwritten.remove(key);
        } catch (GatewayException e) {
            if (e.code() == ErrorCode.VAULT_LOCKED) {
                unwritten.put(key, new Unwritten(status, queueId, reason));
            } else {
                log.warn("Run {} of batch #{} could not be updated ({}).", r.position(), r.batch(), e.code().name());
            }
        } catch (RuntimeException e) {
            log.warn("Run {} of batch #{} could not be updated ({}).", r.position(), r.batch(), e.getClass().getSimpleName());
        }
    }

    /**
     * Ends a run left PENDING: with the outcome that could not be written while the vault was locked, else as not sent
     * (ERROR) or possibly sent (UNKNOWN).
     */
    private void endPending(RunRecord r) {
        Unwritten u = unwritten.get(r.batch() + "/" + r.position());
        if (u != null) {
            write(r, u.status(), u.queueId(), u.reason());
        } else {
            write(r, r.sent() ? RunStatus.UNKNOWN : RunStatus.ERROR, null,
                    r.sent() ? MAYBE_SENT_STOPPED : NOT_SENT_STOPPED);
        }
    }

    private RunRecord current(RunRecord r) {
        return store.runs(r.batch()).stream().filter(x -> x.position() == r.position()).findFirst().orElse(null);
    }

    /**
     * A run still PENDING after its task ended could not be written (the vault locked while it was sent: the store
     * writes only with the batch key). It is ended with the outcome that could not be written ({@link #endPending});
     * while the vault is still locked this fails too, and {@link #recover} ends it after the unlock.
     */
    private void endLeftovers(long batch) {
        try {
            for (RunRecord r : store.runs(batch)) {
                if (r.status() == RunStatus.PENDING) {
                    endPending(r);
                }
            }
        } catch (RuntimeException e) {
            // vault locked or store unavailable: recover() ends them later
        }
    }

    /**
     * {@link #endLeftovers} for a batch with a delay: only runs whose trigger was marked as sent, or whose outcome is
     * parked; a waiting run (not sent) is left for the chain that {@link #recover()} continues.
     */
    private void endSentLeftovers(long batch) {
        try {
            for (RunRecord r : store.runs(batch)) {
                if (r.status() == RunStatus.PENDING
                        && (r.sent() || unwritten.containsKey(r.batch() + "/" + r.position()))) {
                    endPending(r);
                }
            }
        } catch (RuntimeException e) {
            // vault locked or store unavailable: recover() ends them later
        }
    }

    /**
     * Runs whose queue id an earlier run of the same batch already has were merged by Jenkins. Only runs of one job can
     * share a queue item, and those are sent by position, so the earlier run is the one whose trigger created it.
     */
    private void linkMergedRuns(long batch) {
        try {
            Map<Long, Integer> owner = new HashMap<>();
            for (RunRecord r : store.runs(batch)) {
                if (r.queueId() == null) {
                    continue;
                }
                Integer first = owner.putIfAbsent(r.queueId(), r.position());
                if (first != null && r.mergedWith() == null) {
                    store.updateRun(r.update().mergedWith(first).build());
                }
            }
        } catch (RuntimeException e) {
            log.warn("Merged runs of batch #{} could not be linked ({}).", batch, e.getClass().getSimpleName());
        }
    }

    /**
     * Finishes the batch when every run is final ({@link BatchCompletion}); a batch with runs in Jenkins stays RUNNING
     * and {@link BatchTracker} takes over.
     */
    private void finishIfDone(long batch) {
        completion.completeIfDone(batch);
    }

    /**
     * Runs left PENDING by an earlier process (or a launch interrupted by a vault lock). In a batch without a delay they
     * are never sent later: the outcome that could not be written while the vault was locked, else not sent - ERROR;
     * possibly sent - UNKNOWN. In a batch with a delay (from its sealed row) a run marked as sent is ended the same way
     * (UNKNOWN, never sent again), and the runs not sent yet are continued by a new chain from the stored schedule
     * (subject to {@link DelaySchedule#MAX_OVERDUE} and the checks of every delayed send). Batches with live background
     * work in this process are left alone; the check and the start of a chain happen under the write lock, so two
     * recoveries never start two chains for one batch.
     */
    public void recover() {
        Set<Long> touched = new LinkedHashSet<>();
        launchLock.writeLock().lock();
        try {
            List<RunRecord> active;
            try {
                active = store.activeRuns();
            } catch (RuntimeException e) {
                return; // store unavailable: nothing to recover now
            }
            Map<Long, Optional<Integer>> delays = new HashMap<>();
            Map<Long, List<Integer>> waiting = new LinkedHashMap<>();
            Map<Long, List<Integer>> endedNow = new HashMap<>();
            for (RunRecord r : active) {
                if (r.status() != RunStatus.PENDING || inFlight.contains(r.batch())) {
                    continue;
                }
                boolean parked = unwritten.containsKey(r.batch() + "/" + r.position());
                boolean delayed = delays.computeIfAbsent(r.batch(), this::storedDelay).isPresent();
                if (!r.sent() && !parked && delayed) {
                    waiting.computeIfAbsent(r.batch(), k -> new ArrayList<>()).add(r.position()); // continued below
                    continue;
                }
                endPending(r);
                touched.add(r.batch());
                if (delayed && !parked) {
                    // the gateway stopped while this run was being sent: UNKNOWN, never sent again; in the resume record
                    endedNow.computeIfAbsent(r.batch(), k -> new ArrayList<>()).add(r.position());
                }
            }
            for (Map.Entry<Long, List<Integer>> e : endedNow.entrySet()) {
                if (!waiting.containsKey(e.getKey())) {
                    // nothing left to continue: the runs ended now get the record of their send
                    sendRecord(e.getKey(), e.getValue(), ErrorCode.TIMEOUT, MAYBE_SENT_STOPPED);
                }
            }
            for (Map.Entry<Long, List<Integer>> w : waiting.entrySet()) {
                long batch = w.getKey();
                // before the chain starts: the record of the continuation comes before the records of its sends
                resumeRecord(batch, w.getValue(), endedNow.getOrDefault(batch, List.of()));
                try {
                    start(batch, null, Map.of(), null, new ChainJournal(batch, LaunchRecord.NONE, true), () -> { });
                } catch (RuntimeException e) {
                    log.warn("Batch #{} could not be continued ({}).", batch, e.getClass().getSimpleName());
                }
            }
        } finally {
            launchLock.writeLock().unlock();
        }
        touched.forEach(this::finishIfDone);
    }

    /** A {@value BatchJournal#RUN_SEND} record written by a recovery, outside any chain. */
    private void sendRecord(long batch, List<Integer> positions, ErrorCode code, String reason) {
        BatchJournal journal = completion.journal();
        if (journal == null) {
            return;
        }
        try {
            BatchRecord b = store.batch(batch).orElse(null);
            if (b != null) {
                journal.runsSent(batch, positions, journalSource(b), code, reason, true, System.nanoTime());
            }
        } catch (RuntimeException e) {
            log.warn("A send record of batch #{} could not be written ({}).", batch, e.getClass().getSimpleName());
        }
    }

    /** The {@value BatchJournal#RESUME} record of a batch whose waiting runs a recovery continues (decision H22). */
    private void resumeRecord(long batch, List<Integer> waiting, List<Integer> endedNow) {
        BatchJournal journal = completion.journal();
        if (journal == null) {
            return;
        }
        try {
            BatchRecord b = store.batch(batch).orElse(null);
            if (b != null) {
                journal.resumed(batch, waiting, endedNow, journalSource(b));
            }
        } catch (RuntimeException e) {
            log.warn("The resume record of batch #{} could not be written ({}).", batch, e.getClass().getSimpleName());
        }
    }

    /** The delay of a batch from its sealed row; empty for none, a damaged row or a read that failed. */
    private Optional<Integer> storedDelay(long batch) {
        try {
            return store.batch(batch).map(BatchRecord::delaySeconds);
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * In-flight Jenkins calls are cancelled through {@link BatchCancellations}; their runs end as ERROR or UNKNOWN.
     * Chains of batches with a delay that sleep are woken: they find the vault locked and end, leaving their waiting
     * runs to the recovery of the next unlock.
     */
    @Override
    public void onLock() {
        wakeups.values().forEach(Wakeup::signal);
    }

    /**
     * The saved Jenkins connection got another URL or user name: every sleeping chain of a batch with a delay is woken
     * and reads its batch again at once, finds that the batch is bound to another connection and ends its waiting runs
     * ({@link #NOT_SENT_CONNECTION}). The check itself does not depend on this signal: every round and every send of a
     * chain makes it, also after a restart.
     */
    @Override
    public void onJenkinsConnectionChanged() {
        wakeups.values().forEach(Wakeup::signal);
    }

    @Override
    public void onUnlock() {
        try {
            executor.submit(this::recover);
        } catch (RuntimeException e) {
            log.warn("Recovery of interrupted batch launches could not be started ({}).", e.getClass().getSimpleName());
        }
    }

    /**
     * {@code true} while this process has background work for the batch: its runs are being sent, or, for a batch with
     * a delay, its chain sleeps until the next run is due ({@link #nextSendAt}).
     */
    public boolean launching(long batch) {
        return inFlight.contains(batch);
    }
}
