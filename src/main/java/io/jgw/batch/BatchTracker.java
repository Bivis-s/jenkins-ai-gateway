package io.jgw.batch;

import io.jgw.core.BuildInfo;
import io.jgw.core.ConcurrencyGate;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JenkinsCall;
import io.jgw.core.JenkinsPort;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.MutationOutcome;
import io.jgw.core.PolicySnapshot;
import io.jgw.core.QueueItemState;
import io.jgw.core.StageInfo;
import io.jgw.core.VaultLockListener;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Follows launched batches in Jenkins in the background (decision H8), whether or not a page is open: every poll
 * interval (3-30 s, {@link BatchStore#pollIntervalSeconds()}, read again before each tick) one tick looks at every
 * launched batch that is not finished, holding <b>one</b> slot of the shared {@link ConcurrencyGate} for the whole tick.
 * Nothing is journaled per poll; Jenkins failures keep the stored state and are logged at most once a minute per batch.
 *
 * <p>Per run that is not merged into an earlier run (runs Jenkins merged mirror their owner):
 * <ul>
 *   <li>QUEUED: the queue item of the gateway's own trigger is read. Its job ({@code task.url}) must be the run's job,
 *       else the run becomes UNKNOWN and is no longer followed. Waiting: Jenkins' reason is stored; cancelled:
 *       CANCELLED; started: RUNNING with the build number. When Jenkins has forgotten the item, the build is looked
 *       up among the job's last 100 builds by its queue id; none: UNKNOWN.</li>
 *   <li>RUNNING: the build is read (a 404 makes the run UNKNOWN, "Build no longer in Jenkins"); pipelines also get
 *       their stages, a running stage is flagged slow by {@link SlowStageRule} against the stage durations of the
 *       job's last completed builds (cached 10 minutes per job). A finished build gives the run its result.</li>
 *   <li>PENDING runs belong to {@link BatchLauncher}; final runs are left alone.</li>
 * </ul>
 * When a stop was requested for the batch, a queued run whose cancel was not sent yet gets one
 * {@link JenkinsPort#cancelQueueItem} and a running run whose stop was not sent yet gets one
 * {@link JenkinsPort#stopBuild}; each is marked as sent before the request, so it is never sent twice. All cancels of
 * a pass are sent, oldest queue item first, before any build is stopped, so a stopped build does not free an executor
 * for a queued run of the same batch before that run's cancel is out. After its cancel, a queued run's item is read
 * again, so a run that left the queue between the stop and the cancel request (Jenkins answers that cancel with 500,
 * reported as {@link MutationOutcome#ALREADY_LEFT_QUEUE}) is normally stopped as a build in the same pass. An item
 * that has left the queue but whose build Jenkins has not created yet ({@link QueueItemState.State#LEFT}) is read
 * again up to {@value #LEFT_REREADS} times, {@link #LEFT_REREAD_PAUSE} apart (GET requests only), so a stop waits at
 * most {@code LEFT_REREADS x LEFT_REREAD_PAUSE} (1 s) plus those reads per such run while it holds the batch lock. All
 * runs of one pass share a budget of {@value #LEFT_REREAD_BUDGET} such reads (2 s of pauses), so a stop of a batch with
 * many such runs does not hold the batch lock for one second per run; a run left without reads by the budget is read
 * once as usual. If the build has still not appeared, the run stays QUEUED and the next tracking pass stops it. A cancel answered
 * "already left" while the item is still waiting is logged (rate-limited) and not sent again. When every run is final
 * the batch is finished by {@link BatchCompletion}.
 *
 * <p><b>Integrity (decisions H7, H10, H15).</b> The {@code job} column of a run is plain text, authenticated together
 * with the run's encrypted data and the row's seal. Every request for a run (queue read, build read, stages, cancel, stop) names only a
 * job that authenticated for that run in the same pass, re-compared with the row read just before the request
 * ({@link Genuine}). A run that fails gets no request of any kind, now or later: it becomes UNKNOWN with
 * {@link #DAMAGED}, so the batch can end without claiming a result, and the batch shows as damaged. Its queue id and
 * build number are sealed with the row (H15): an edited one makes the run damaged in the same way.
 *
 * <p>While the vault is locked the tracker is paused (no Jenkins token in memory; a lock cancels the tick in flight);
 * after an unlock it continues from the stored queue ids and build numbers. Work on one batch (a tick, a
 * {@link #pollNow} or a stop) is serialized by a per-batch lock.
 */
@Component
public class BatchTracker implements VaultLockListener {

    static final Duration STAGE_HISTORY_TTL = Duration.ofMinutes(10);
    static final Duration WARN_EVERY = Duration.ofMinutes(1);
    static final String OTHER_JOB = "Jenkins reports this queue item for another job; it is no longer followed.";
    static final String LOST_QUEUE = "Lost track of the queue item: Jenkins no longer knows it and none of the job's "
            + "recent builds has its queue id.";
    static final String NO_QUEUE_ID = "The run has no queue item to follow.";
    static final String BUILD_GONE = "Build no longer in Jenkins";
    static final String CANCELLED_BY_STOP = "Removed from the Jenkins queue: the batch was stopped.";
    static final String CANCELLED_IN_JENKINS = "Cancelled in Jenkins.";
    static final String DAMAGED = DamagedRunException.DAMAGED_REASON;
    static final String IN_PROGRESS = "IN_PROGRESS";
    /** Reads of a queue item that left the queue without a build yet, during a stop (decision H7). */
    static final int LEFT_REREADS = 5;
    /** Pause before each of those reads. */
    static final Duration LEFT_REREAD_PAUSE = Duration.ofMillis(200);
    /**
     * Those reads in one pass, shared by all its runs: two runs' worth ({@code 2 x LEFT_REREADS}), at most 2 s of
     * pauses plus 10 GET requests per pass while the batch lock is held. Usually one or two runs are caught between
     * leaving the queue and starting their build; further ones are stopped by the next pass.
     */
    static final int LEFT_REREAD_BUDGET = 2 * LEFT_REREADS;

    private static final Logger log = LoggerFactory.getLogger(BatchTracker.class);

    private final BatchStore store;
    private final JenkinsPort port;
    private final Supplier<PolicySnapshot> snapshots;
    private final Function<PolicySnapshot, JenkinsCall> calls;
    private final Supplier<ConcurrencyGate> gate;
    private final BatchCompletion completion;
    private final Clock clock;
    private final boolean background;
    private final Pause pause;
    private final Map<Long, ReentrantLock> locks = new ConcurrentHashMap<>();
    private final Map<String, History> histories = new ConcurrentHashMap<>();
    private final Map<Long, Instant> lastWarning = new ConcurrentHashMap<>();
    private final AtomicLong lockGeneration = new AtomicLong();
    private volatile ScheduledExecutorService scheduler;

    /** Waits between the reads of a queue item that left the queue without a build yet (replaced in tests). */
    @FunctionalInterface
    interface Pause {
        void sleep(Duration d) throws InterruptedException;
    }

    /** Stage durations of the last completed builds of one job, as fetched at {@code at}. */
    private record History(Instant at, Map<String, List<Long>> durations) {
    }

    /**
     * @param manualTracking {@code true} only in tests that drive tracking themselves ({@link #tick()},
     *                       {@link #pollNow}): no background thread is started
     */
    @Autowired
    public BatchTracker(BatchStore store, JenkinsPort port, JenkinsCalls calls, ObjectProvider<ConcurrencyGate> gate,
                        BatchCompletion completion, @Value("${jgw.test.manual-tracking:false}") boolean manualTracking) {
        this(store, port, calls::snapshot, calls::forBackground, () -> {
            ConcurrencyGate g = gate.getIfAvailable();
            if (g == null) {
                throw new IllegalStateException("no concurrency gate");
            }
            return g;
        }, completion, Clock.systemUTC(), !manualTracking);
    }

    /** For tests: everything injected; {@code background} starts the scheduler in {@link #start()}. */
    BatchTracker(BatchStore store, JenkinsPort port, Supplier<PolicySnapshot> snapshots,
                 Function<PolicySnapshot, JenkinsCall> calls, Supplier<ConcurrencyGate> gate,
                 BatchCompletion completion, Clock clock, boolean background) {
        this(store, port, snapshots, calls, gate, completion, clock, background, Thread::sleep);
    }

    /** For tests: as above, with the pause between the reads of a queue item that left the queue without a build. */
    BatchTracker(BatchStore store, JenkinsPort port, Supplier<PolicySnapshot> snapshots,
                 Function<PolicySnapshot, JenkinsCall> calls, Supplier<ConcurrencyGate> gate,
                 BatchCompletion completion, Clock clock, boolean background, Pause pause) {
        this.store = store;
        this.port = port;
        this.snapshots = snapshots;
        this.calls = calls;
        this.gate = gate;
        this.completion = completion;
        this.clock = clock;
        this.background = background;
        this.pause = Objects.requireNonNull(pause, "pause");
    }

    // ================================================================================================ lifecycle

    @PostConstruct
    void start() {
        if (!background) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "batch-tracker");
            t.setDaemon(true);
            return t;
        });
        scheduleNext();
    }

    @PreDestroy
    void shutdown() {
        ScheduledExecutorService s = scheduler;
        if (s != null) {
            s.shutdownNow();
        }
    }

    private void scheduleNext() {
        ScheduledExecutorService s = scheduler;
        if (s == null || s.isShutdown()) {
            return;
        }
        try {
            s.schedule(this::scheduledTick, intervalSeconds(), TimeUnit.SECONDS);
        } catch (RejectedExecutionException e) {
            // shutting down
        }
    }

    private void scheduledTick() {
        try {
            tick();
        } catch (Throwable t) {
            log.warn("A batch tracking tick failed ({}).", t.getClass().getSimpleName());
        } finally {
            scheduleNext();
        }
    }

    private int intervalSeconds() {
        try {
            return store.pollIntervalSeconds();
        } catch (RuntimeException e) {
            return BatchStore.DEFAULT_POLL_INTERVAL_SECONDS;
        }
    }

    @Override
    public void onLock() {
        lockGeneration.incrementAndGet(); // in-flight Jenkins calls are cancelled through BatchCancellations
        histories.clear();
    }

    @Override
    public void onUnlock() {
        ScheduledExecutorService s = scheduler;
        if (s == null) {
            return;
        }
        try {
            s.execute(() -> {
                try {
                    tick(); // resume at once from the stored queue ids and build numbers
                } catch (Throwable t) {
                    log.warn("Batch tracking after unlock failed ({}).", t.getClass().getSimpleName());
                }
            });
        } catch (RejectedExecutionException e) {
            // shutting down
        }
    }

    // ================================================================================================ ticks

    /**
     * One tracking pass over every unfinished launched batch, holding one concurrency slot (waiting at most one poll
     * interval for it). Does nothing while the vault is locked, the batch store is unavailable, Jenkins is not
     * configured or there is nothing to follow. Never throws.
     */
    public void tick() {
        if (store.status() != BatchStoreStatus.OK) {
            return;
        }
        PolicySnapshot snapshot;
        List<Long> batches;
        try {
            snapshot = snapshots.get();
            batches = store.unfinishedBatches();
        } catch (RuntimeException e) {
            return; // locked or store unavailable
        }
        if (batches.isEmpty()) {
            return;
        }
        long generation = lockGeneration.get();
        try (ConcurrencyGate.Slot _ = gate.get().acquire(false, snapshot.limits(),
                Duration.ofSeconds(intervalSeconds()))) {
            for (long batch : batches) {
                if (lockGeneration.get() != generation || !pass(batch, snapshot, null)) {
                    return;
                }
            }
        } catch (GatewayException | BatchStoreUnavailableException e) {
            // no free slot (next tick), vault locked or store gone
        }
    }

    /**
     * One synchronous tracking pass for one batch (for a "refresh" and for callers that wait for a batch to start),
     * with its own concurrency slot (waiting at most the per-request timeout). Never throws.
     *
     * @return {@code false} if nothing could be checked (vault locked, Jenkins not configured, no free slot, store
     *         unavailable)
     */
    public boolean pollNow(long batch) {
        try {
            PolicySnapshot snapshot = snapshots.get();
            try (ConcurrencyGate.Slot _ = gate.get().acquire(false, snapshot.limits(),
                    snapshot.limits().operationTimeout())) {
                return pass(batch, snapshot, null);
            }
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Runs {@code work} while holding the lock of {@code batch} (shared with tracking passes and stops). */
    <T> T withBatchLock(long batch, Supplier<T> work) {
        ReentrantLock lock = locks.computeIfAbsent(batch, b -> new ReentrantLock());
        lock.lock();
        try {
            return work.get();
        } finally {
            lock.unlock();
        }
    }

    /**
     * The tracking pass of a stop ({@link StopService}): like {@link #pollNow} but records the cancel and stop
     * requests in {@code actions}.
     *
     * @return {@code false} if nothing could be done now (no free slot, Jenkins not usable); tracking continues later
     */
    boolean stopPass(long batch, StopActions actions) {
        try {
            PolicySnapshot snapshot = snapshots.get();
            try (ConcurrencyGate.Slot _ = gate.get().acquire(false, snapshot.limits(),
                    snapshot.limits().operationTimeout())) {
                return pass(batch, snapshot, actions);
            }
        } catch (GatewayException e) {
            if (e.code() == ErrorCode.VAULT_LOCKED) {
                throw e;
            }
            return false;
        }
    }

    /** Cancel and stop requests sent during a stop pass, by run position. */
    static final class StopActions {
        final Map<Integer, MutationOutcome> cancels = new HashMap<>();
        final Map<Integer, MutationOutcome> stops = new HashMap<>();
    }

    /**
     * Updates the runs of one batch. Returns {@code false} when Jenkins cannot be used at all (vault locked or no
     * connection configured), so a tick stops early.
     */
    private boolean pass(long batch, PolicySnapshot snapshot, StopActions actions) {
        return withBatchLock(batch, () -> {
            BatchRecord b = store.batch(batch).orElse(null);
            if (b == null || b.isDraft() || b.finished() != null) {
                return true;
            }
            try {
                calls.apply(snapshot); // fails fast when locked or Jenkins is not configured
            } catch (GatewayException e) {
                return false;
            }
            boolean stop = b.stopRequested() != null;
            List<RunRecord> runs = store.runs(batch);
            Genuine genuine = new Genuine(batch, runs);
            Map<Integer, MutationOutcome> cancelled = new HashMap<>(); // outcomes of this pass's cancels
            int[] rereads = {LEFT_REREAD_BUDGET}; // re-reads of items that left the queue, left in this pass
            if (stop) {
                // every cancel goes out before any build is stopped: a stopped build frees its executor, and a queued
                // run of the batch that was still waiting for it would otherwise start before its own cancel (H9).
                // Oldest queue item first: Jenkins gives a free executor to the oldest waiting item of a job.
                List<RunRecord> toCancel = runs.stream().filter(r -> !r.merged() && r.status() == RunStatus.QUEUED
                                && !r.cancelSent() && genuine.isGenuine(r))
                        .sorted(Comparator.comparing(RunRecord::queueId, Comparator.nullsLast(Comparator.naturalOrder())))
                        .toList();
                for (RunRecord r : toCancel) {
                    try {
                        cancel(r, snapshot, actions, cancelled, genuine);
                    } catch (DamagedRunException e) {
                        damaged(r);
                    } catch (GatewayException e) {
                        if (e.code() == ErrorCode.VAULT_LOCKED) {
                            return false;
                        }
                        warn(batch, r.position(), e.code().name());
                    } catch (RuntimeException e) {
                        warn(batch, r.position(), e.getClass().getSimpleName());
                    }
                }
                runs = store.runs(batch);
            }
            for (RunRecord r : runs) {
                if (!followed(r)) {
                    continue;
                }
                try {
                    genuine.job(r); // before anything else: a damaged run gets no request at all
                    if (r.status() == RunStatus.QUEUED) {
                        queued(r, stop, snapshot, actions, cancelled.get(r.position()), rereads, genuine);
                    } else {
                        running(r, stop, snapshot, actions, genuine);
                    }
                } catch (DamagedRunException e) {
                    damaged(r);
                } catch (GatewayException e) {
                    if (e.code() == ErrorCode.VAULT_LOCKED) {
                        return false;
                    }
                    warn(batch, r.position(), e.code().name());
                } catch (RuntimeException e) {
                    warn(batch, r.position(), e.getClass().getSimpleName());
                }
            }
            mirrorMergedRuns(batch);
            completion.completeIfDone(batch);
            return true;
        });
    }

    /** A run the tracker follows in Jenkins: queued or running, and not merged into an earlier run. */
    private static boolean followed(RunRecord r) {
        return !r.merged() && (r.status() == RunStatus.QUEUED || r.status() == RunStatus.RUNNING);
    }

    /**
     * The authenticated jobs of the runs of one pass (H7, H10). The {@code job} column is plain text; only its
     * encrypted data binds it to the run. Every followed run is checked once per pass, in one read
     * ({@link BatchStore#authenticatedJobs}); a run that becomes followed during the pass is checked when first asked
     * for. Every request of the pass takes its job from {@link #job}, which compares the job of the run <i>as read
     * just before the request</i> with the authenticated one, so a row edited after the check fails before any request
     * uses it, and no request ever names a job that did not authenticate for the run.
     */
    private final class Genuine {
        private final long batch;
        private final Map<Integer, Optional<JobName>> known = new HashMap<>();

        Genuine(long batch, List<RunRecord> runs) {
            this.batch = batch;
            List<Integer> positions = runs.stream().filter(BatchTracker::followed).map(RunRecord::position).toList();
            Map<Integer, JobName> ok = store.authenticatedJobs(batch, positions);
            positions.forEach(p -> known.put(p, Optional.ofNullable(ok.get(p))));
        }

        /** @throws DamagedRunException if the run's stored job is not the authenticated one */
        JobName job(RunRecord r) {
            Optional<JobName> j = known.computeIfAbsent(r.position(),
                    p -> Optional.ofNullable(store.authenticatedJobs(batch, List.of(p)).get(p)));
            if (j.isEmpty() || !j.get().equals(r.job())) {
                throw new DamagedRunException(r.batch(), r.position());
            }
            return j.get();
        }

        boolean isGenuine(RunRecord r) {
            try {
                job(r);
                return true;
            } catch (DamagedRunException e) {
                return false;
            }
        }
    }

    /**
     * A followed run whose stored data fails the integrity check: no request is made for it, now or later. It becomes
     * UNKNOWN (the gateway cannot tell what happened to it) with {@link #DAMAGED}, so the batch can end; the batch
     * fails the integrity check and is shown as damaged.
     */
    private void damaged(RunRecord r) {
        log.warn("Run {} of batch #{} failed the integrity check; it is no longer followed and no request is sent for "
                + "it.", r.position(), r.batch());
        try {
            RunRecord now = store.runs(r.batch()).stream().filter(x -> x.position() == r.position()).findFirst()
                    .orElse(null);
            if (now != null && !now.status().terminal()) {
                store.updateRun(now.update().status(RunStatus.UNKNOWN).reason(DAMAGED).queueWhy(null)
                        .finished(clock.instant()).build());
            }
        } catch (RuntimeException e) {
            warn(r.batch(), r.position(), e.getClass().getSimpleName());
        }
    }

    // ================================================================================================ one run

    /**
     * @param cancelOutcome the answer to this run's cancel sent earlier in the same pass, or {@code null}
     * @param rereads       one element: the re-reads of items that left the queue still allowed in this pass
     * @throws DamagedRunException before any request, if the run's stored job does not authenticate
     */
    private void queued(RunRecord r, boolean stop, PolicySnapshot snapshot, StopActions actions,
                        MutationOutcome cancelOutcome, int[] rereads, Genuine genuine) {
        genuine.job(r);
        if (r.queueId() == null) {
            save(r.update().status(RunStatus.UNKNOWN).reason(NO_QUEUE_ID).finished(clock.instant()));
            return;
        }
        long queueId = r.queueId();
        if (stop && !r.cancelSent()) {
            Map<Integer, MutationOutcome> outcome = new HashMap<>(1);
            r = cancel(r, snapshot, actions, outcome, genuine);
            cancelOutcome = outcome.get(r.position());
            if (r.status() != RunStatus.QUEUED) {
                return;
            }
        }
        // read again after a cancel: an item that left the queue in between is stopped below as a build
        JobName job = genuine.job(r);
        QueueItemState item = port.queueItem(calls.apply(snapshot), queueId);
        if (stop && item.state() == QueueItemState.State.LEFT) {
            item = awaitBuild(queueId, snapshot, item, rereads);
        }
        if (item.state() != QueueItemState.State.GONE && !item.job().map(job::equals).orElse(false)) {
            save(r.update().status(RunStatus.UNKNOWN).reason(OTHER_JOB).queueWhy(null).finished(clock.instant()));
            return;
        }
        switch (item.state()) {
            case WAITING -> {
                if (cancelOutcome == MutationOutcome.ALREADY_LEFT_QUEUE) {
                    // Jenkins refused the cancel although the item still waits; it is not sent again, and the build
                    // is stopped once it starts
                    warn(r.batch(), r.position(), ErrorCode.UPSTREAM_ERROR.name());
                }
                if (!Objects.equals(item.why(), r.queueWhy())) {
                    save(r.update().queueWhy(item.why()));
                }
            }
            case LEFT -> {
                // taken by an executor, no build yet: still QUEUED; the next pass reads it again
                if (r.queueWhy() != null) {
                    save(r.update().queueWhy(null));
                }
            }
            case CANCELLED -> save(r.update().status(RunStatus.CANCELLED).queueWhy(null)
                    .reason(r.cancelSent() ? CANCELLED_BY_STOP : CANCELLED_IN_JENKINS).finished(clock.instant()));
            case STARTED -> {
                if (item.build() != null && item.build() > 0) {
                    started(r, item.build(), stop, snapshot, actions, genuine);
                } else {
                    lookUp(r, queueId, stop, snapshot, actions, genuine);
                }
            }
            case GONE -> lookUp(r, queueId, stop, snapshot, actions, genuine);
        }
    }

    /**
     * Sends the one cancel of a queued run (marked as sent before the request, so it is never sent twice). A cancel
     * that finds the item of another job makes the run UNKNOWN. Any other outcome, including
     * {@link MutationOutcome#ALREADY_LEFT_QUEUE} after Jenkins answered the POST with 500 because the item had just
     * left the queue, leaves the run QUEUED for the queue read that decides by the item's real state.
     *
     * @return the run as stored now
     * @throws DamagedRunException before the request, if the run's stored job does not authenticate
     */
    private RunRecord cancel(RunRecord r, PolicySnapshot snapshot, StopActions actions,
                             Map<Integer, MutationOutcome> outcomes, Genuine genuine) {
        genuine.job(r);
        if (r.queueId() == null) {
            return r; // the queue read handles it
        }
        r = save(r.update().cancelSent(true)); // marked before the request: never sent twice
        MutationOutcome outcome = port.cancelQueueItem(calls.apply(snapshot), r.queueId(), genuine.job(r));
        outcomes.put(r.position(), outcome);
        if (actions != null) {
            actions.cancels.put(r.position(), outcome);
        }
        if (outcome == MutationOutcome.JOB_MISMATCH) {
            return save(r.update().status(RunStatus.UNKNOWN).reason(OTHER_JOB).queueWhy(null)
                    .finished(clock.instant()));
        }
        return r;
    }

    /**
     * During a stop: reads an item that left the queue without a build again, at most {@link #LEFT_REREADS} times
     * and at most as many times as {@code rereads[0]} still allows in this pass, with {@link #LEFT_REREAD_PAUSE}
     * before each read (GET requests only), until it is no longer {@link QueueItemState.State#LEFT}. An interrupt
     * ends the waiting early.
     */
    private QueueItemState awaitBuild(long queueId, PolicySnapshot snapshot, QueueItemState item, int[] rereads) {
        for (int i = 0; i < LEFT_REREADS && rereads[0] > 0 && item.state() == QueueItemState.State.LEFT; i++) {
            rereads[0]--;
            try {
                pause.sleep(LEFT_REREAD_PAUSE);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return item;
            }
            item = port.queueItem(calls.apply(snapshot), queueId);
        }
        return item;
    }

    /** The queue item no longer tells the build: look for it among the job's recent builds by queue id. */
    private void lookUp(RunRecord r, long queueId, boolean stop, PolicySnapshot snapshot, StopActions actions,
                        Genuine genuine) {
        OptionalInt build = port.buildByQueueId(calls.apply(snapshot), genuine.job(r), queueId);
        if (build.isPresent()) {
            started(r, build.getAsInt(), stop, snapshot, actions, genuine);
        } else {
            save(r.update().status(RunStatus.UNKNOWN).reason(LOST_QUEUE).queueWhy(null).finished(clock.instant()));
        }
    }

    private void started(RunRecord r, int build, boolean stop, PolicySnapshot snapshot, StopActions actions,
                         Genuine genuine) {
        RunRecord running = save(r.update().status(RunStatus.RUNNING).build(build).queueWhy(null));
        running(running, stop, snapshot, actions, genuine);
    }

    /** @throws DamagedRunException before any request, if the run's stored job does not authenticate */
    private void running(RunRecord r, boolean stop, PolicySnapshot snapshot, StopActions actions, Genuine genuine) {
        Instant now = clock.instant();
        genuine.job(r);
        if (r.build() == null) {
            save(r.update().status(RunStatus.UNKNOWN).reason(BUILD_GONE).finished(now));
            return;
        }
        int build = r.build();
        if (stop && !r.stopSent()) {
            r = save(r.update().stopSent(true)); // marked before the request: never sent twice
            MutationOutcome outcome = port.stopBuild(calls.apply(snapshot), genuine.job(r), build);
            if (actions != null) {
                actions.stops.put(r.position(), outcome);
            }
        }
        JobName job = genuine.job(r);
        Optional<BuildInfo> info = port.build(calls.apply(snapshot), job, build);
        if (info.isEmpty()) {
            save(r.update().status(RunStatus.UNKNOWN).buildGone(true).reason(BUILD_GONE).finished(now));
            return;
        }
        BuildInfo b = info.get();
        RunUpdate.Builder u = r.update();
        Instant started = b.startedAt() != null ? b.startedAt() : r.started();
        u.started(started);
        if (b.estimatedDurationMs() > 0) {
            u.estimatedMs(b.estimatedDurationMs());
        }
        if (b.tests() != null) {
            u.tests(b.tests());
        }
        if (r.kind() == null || r.kind() == JobKind.PIPELINE) {
            Optional<List<StageInfo>> stages = port.stages(calls.apply(snapshot), job, build);
            if (stages.isPresent()) {
                u.stages(cells(job, stages.get(), b.building(), now, snapshot));
            }
        }
        if (!b.building() && b.result() != null) {
            u.status(resultStatus(b.result()))
                    .finished(started != null ? started.plusMillis(b.durationMs()) : now);
        } else {
            u.status(RunStatus.RUNNING);
        }
        save(u);
    }

    /** The run status of a Jenkins build result; a result Jenkins does not document gives UNKNOWN. */
    static RunStatus resultStatus(String result) {
        try {
            RunStatus s = RunStatus.valueOf(result);
            return s.isBuildResult() ? s : RunStatus.UNKNOWN;
        } catch (IllegalArgumentException e) {
            return RunStatus.UNKNOWN;
        }
    }

    /** Stage cells with the slow flag of running stages (the history is read only when a stage is running). */
    private List<StageCell> cells(JobName job, List<StageInfo> stages, boolean building, Instant now,
                                  PolicySnapshot snapshot) {
        List<StageCell> out = new ArrayList<>();
        Map<String, List<Long>> history = null;
        for (StageInfo s : stages) {
            String name = s.name() == null ? "" : s.name();
            boolean inProgress = building && IN_PROGRESS.equals(s.status());
            long elapsed = s.durationMs();
            if (inProgress && s.startedAt() != null) {
                elapsed = Math.max(elapsed, Duration.between(s.startedAt(), now).toMillis());
            }
            boolean slow = false;
            Long median = null;
            if (inProgress) {
                if (history == null) {
                    history = history(job, snapshot);
                }
                List<Long> h = history.get(name);
                OptionalLong m = SlowStageRule.median(h);
                median = m.isPresent() ? m.getAsLong() : null;
                slow = SlowStageRule.isSlow(elapsed, h);
            }
            out.add(new StageCell(s.id(), name, s.status(), s.startedAt(), Math.max(0, elapsed), slow, median));
        }
        return out;
    }

    private Map<String, List<Long>> history(JobName job, PolicySnapshot snapshot) {
        Instant now = clock.instant();
        History h = histories.get(job.fullName());
        if (h != null && h.at().plus(STAGE_HISTORY_TTL).isAfter(now)) {
            return h.durations();
        }
        Map<String, List<Long>> durations;
        try {
            durations = port.recentStageDurations(calls.apply(snapshot), job, SlowStageRule.HISTORY_BUILDS);
        } catch (GatewayException e) {
            if (e.code() == ErrorCode.VAULT_LOCKED) {
                throw e;
            }
            durations = Map.of(); // no history: never slow; asked again after the cache time
        }
        histories.put(job.fullName(), new History(now, durations));
        return durations;
    }

    /** Runs that Jenkins merged into an earlier run's queue item mirror that run (status, build, times, stages). */
    private void mirrorMergedRuns(long batch) {
        List<RunRecord> runs = store.runs(batch);
        Map<Integer, RunRecord> byPosition = new HashMap<>();
        runs.forEach(r -> byPosition.put(r.position(), r));
        for (RunRecord m : runs) {
            if (!m.merged() || m.status().terminal()) {
                continue;
            }
            RunRecord owner = byPosition.get(m.mergedWith());
            if (owner == null || !m.status().canBecome(owner.status())) {
                continue;
            }
            try {
                store.updateRun(m.update().status(owner.status()).build(owner.build()).queueWhy(owner.queueWhy())
                        .started(owner.started()).finished(owner.finished()).estimatedMs(owner.estimatedMs())
                        .tests(owner.tests()).stages(owner.stages()).buildGone(owner.buildGone()).build());
            } catch (RuntimeException e) {
                warn(batch, m.position(), e.getClass().getSimpleName());
            }
        }
    }

    private RunRecord save(RunUpdate.Builder u) {
        RunUpdate update = u.build();
        store.updateRun(update);
        return store.runs(update.batch()).stream().filter(x -> x.position() == update.position()).findFirst()
                .orElseThrow(() -> new IllegalStateException("the run is gone"));
    }

    private void warn(long batch, int position, String what) {
        Instant now = clock.instant();
        Instant last = lastWarning.get(batch);
        if (last == null || !last.plus(WARN_EVERY).isAfter(now)) {
            lastWarning.put(batch, now);
            log.warn("Tracking batch #{} (run {}) failed: {}. The stored state is kept.", batch, position, what);
        }
    }
}
