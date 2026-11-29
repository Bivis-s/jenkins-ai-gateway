package io.jgw.batch;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.HourlyBudget;
import io.jgw.core.JobName;
import io.jgw.core.JournalEntry;
import io.jgw.core.Limits;
import io.jgw.core.MutationOutcome;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.LongConsumer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Stops a launched batch (decision H9). The stop request is stored first (the batch becomes ABORTED, no further run
 * is sent), then under the batch's tracking lock:
 * <ul>
 *   <li>a run not sent yet becomes CANCELLED without any request;</li>
 *   <li>a queued run gets one {@code cancelItem} for the gateway's own queue id, only if Jenkins still reports that
 *       item as waiting for the run's job (decision H7);</li>
 *   <li>a running run gets one stop request; a finished build gets none (decision C12);</li>
 *   <li>a run whose trigger is in flight, or that left the queue between the check and the cancel, is stopped by
 *       {@link BatchTracker} as soon as it shows up as queued or running;</li>
 *   <li>runs whose stored data fails the integrity check get no request and are reported; tracking marks them UNKNOWN
 *       ({@link BatchTracker#DAMAGED}).</li>
 * </ul>
 * A launch chain of a batch with a delay between runs that waits for its next run is woken at once
 * ({@link BatchLauncher#wake}); it sends nothing more. Every cancel and stop request is marked as sent before it is
 * made, so a repeated stop, a tracking pass or a restart never sends it again. One {@value BatchJournal#STOP} record is written per call.
 */
@Component
public class StopService {

    static final String NOT_SENT = "Not sent: the batch was stopped.";

    private final BatchStore store;
    private final BatchTracker tracker;
    private final BatchJournal journal;
    private final BatchCompletion completion;
    private final Clock clock;
    /** Wakes the launcher's chain of a batch with a delay between runs that waits for its next run. */
    private final LongConsumer wake;

    @Autowired
    public StopService(BatchStore store, BatchTracker tracker, BatchJournal journal, BatchCompletion completion,
                       ObjectProvider<BatchLauncher> launcher) {
        this(store, tracker, journal, completion, Clock.systemUTC(), batch -> {
            BatchLauncher l = launcher.getIfAvailable();
            if (l != null) {
                l.wake(batch);
            }
        });
    }

    /** For tests: {@code journal} may be {@code null}. */
    StopService(BatchStore store, BatchTracker tracker, BatchJournal journal, BatchCompletion completion, Clock clock) {
        this(store, tracker, journal, completion, clock, batch -> { });
    }

    /** For tests: {@code journal} may be {@code null}; {@code wake} wakes a waiting launch chain. */
    StopService(BatchStore store, BatchTracker tracker, BatchJournal journal, BatchCompletion completion, Clock clock,
                LongConsumer wake) {
        this.store = store;
        this.tracker = tracker;
        this.journal = journal;
        this.completion = completion;
        this.clock = clock;
        this.wake = wake;
    }

    /**
     * Stops a batch.
     *
     * @throws GatewayException NOT_FOUND for an unknown batch, INVALID_ARGUMENT for a draft, VAULT_LOCKED
     */
    public StopReport stop(long batch, Actor actor) {
        long start = System.nanoTime();
        BatchRecord before = store.batch(batch)
                .orElseThrow(StopService::unknownBatch);
        if (before.isDraft()) {
            throw GatewayException.invalidArgument("batch", "A draft has not been launched; delete it instead.");
        }
        if (actor instanceof Actor.Agent) {
            throw new IllegalArgumentException("agents stop batches with stopForAgent");
        }
        StopReport report = tracker.withBatchLock(batch, () -> stopLocked(batch, new BatchTracker.StopActions()));
        if (journal != null) {
            journal.stopped(store.batch(batch).orElse(before), report, actor, start);
        }
        return report;
    }

    /**
     * Stops a batch for an agent, with the same steps as {@link #stop}. Before anything changes, one entry of the
     * hourly stop budget is reserved for every run that may need a request to Jenkins (queued, running, or being sent);
     * if the budget is short, nothing happens ({@code RATE_LIMITED}). Entries of runs that needed no request are given
     * back; runs left to tracking keep theirs. The stop document goes into the agent's journal notes (one record per
     * API call). The caller has checked that the agent may see the batch.
     *
     * @throws GatewayException NOT_FOUND, INVALID_ARGUMENT for a draft, RATE_LIMITED, VAULT_LOCKED
     */
    public StopReport stopForAgent(long batch, Actor.Agent agent, Limits limits) {
        BatchRecord before = store.batch(batch).orElseThrow(StopService::unknownBatch);
        if (before.isDraft()) {
            throw new GatewayException(ErrorCode.INVALID_ARGUMENT, "A draft has not been launched; there is nothing "
                    + "to stop.", "batch", "Ask the user to launch or delete the draft in the gateway UI.");
        }
        agent.notes().batch(batch);
        StopReport report = tracker.withBatchLock(batch, () -> {
            List<Integer> owners = store.runs(batch).stream()
                    .filter(r -> !r.merged() && (r.status() == RunStatus.QUEUED || r.status() == RunStatus.RUNNING
                            || (r.status() == RunStatus.PENDING && r.sent())))
                    .map(RunRecord::position).toList();
            HourlyBudget.Reservation reserved = agent.hourly().reserve(HourlyBudget.Kind.STOP, owners.size(), limits);
            BatchTracker.StopActions actions = new BatchTracker.StopActions();
            StopReport r;
            try {
                r = stopLocked(batch, actions);
            } catch (RuntimeException e) {
                if (actions.cancels.isEmpty() && actions.stops.isEmpty()) {
                    reserved.refund(reserved.held());
                } else {
                    agent.mutations().markSent();
                }
                throw e;
            }
            int used = 0;
            for (int p : owners) {
                if (actions.cancels.get(p) == MutationOutcome.SENT || actions.stops.get(p) == MutationOutcome.SENT
                        || r.stillTracked().contains(p)) {
                    used++;
                }
            }
            if (actions.cancels.containsValue(MutationOutcome.SENT) || actions.stops.containsValue(MutationOutcome.SENT)) {
                agent.mutations().markSent();
            }
            reserved.refund(Math.max(0, reserved.held() - used));
            return r;
        });
        if (journal != null) {
            try {
                agent.notes().details(new JournalEntry.Sensitive(Map.of(), null,
                        journal.stopDocument(store.batch(batch).orElse(before), report, agent)));
            } catch (RuntimeException e) {
                // the journal record of the call is written without details
            }
        }
        return report;
    }

    private void wakeLauncher(long batch) {
        try {
            wake.accept(batch);
        } catch (RuntimeException e) {
            // the chain still ends at its next due time: the stop request is stored and no run can be marked as sent
        }
    }

    private StopReport stopLocked(long batch, BatchTracker.StopActions actions) {
        boolean first = store.requestStop(batch, clock.instant());
        // the runs are read once and authenticated in that read; a run that fails there gets no request and no name
        BatchStore.AuthenticatedBatch before = store.authenticatedBatch(batch).orElseThrow(StopService::unknownBatch);
        BatchRecord b = before.batch();
        Set<Integer> damaged = new TreeSet<>(notAuthenticated(before));
        Map<Integer, JobName> jobs = new HashMap<>();
        before.runs().forEach(r -> jobs.put(r.position(), r.job()));
        if (!first && b.stopRequested() == null) {
            // finished before the stop: nothing to do, the status stays
            return new StopReport(batch, false, true, List.of(), List.of(), positions(before.runs()), List.of(),
                    List.copyOf(damaged), jobs);
        }
        Map<Integer, RunStatus> statusBefore = new HashMap<>();
        List<Integer> cancelled = new ArrayList<>();
        for (RunRecord r : before.runs()) {
            statusBefore.put(r.position(), r.status());
            if (r.merged() || r.status().terminal()) {
                continue;
            }
            if (r.status() == RunStatus.PENDING && !r.sent()) {
                store.updateRun(r.update().status(RunStatus.CANCELLED).reason(NOT_SENT).finished(clock.instant())
                        .build());
                cancelled.add(r.position());
            }
        }
        if (first) {
            // a chain of a batch with a delay that waits for its next run ends now, not at that run's due time; woken
            // after the cancels above, it finds nothing left to send
            wakeLauncher(batch);
        }
        tracker.stopPass(batch, actions);
        completion.completeIfDone(batch);

        // the outcome is read again (the tracker changed the runs); only runs that authenticate in both reads with the
        // same job are reported by name, any other one is reported as damaged
        BatchStore.AuthenticatedBatch after = store.authenticatedBatch(batch).orElse(before);
        damaged.addAll(notAuthenticated(after));
        List<Integer> stopRequested = new ArrayList<>();
        List<Integer> alreadyFinished = new ArrayList<>();
        List<Integer> stillTracked = new ArrayList<>();
        for (RunRecord r : after.runs()) {
            int p = r.position();
            if (!r.job().equals(jobs.get(p))) {
                damaged.add(p);
            }
            if (r.merged() || damaged.contains(p) || cancelled.contains(p)) {
                continue;
            }
            RunStatus was = statusBefore.getOrDefault(p, r.status());
            if (was.terminal()) {
                alreadyFinished.add(p);
            } else if (actions.stops.get(p) == MutationOutcome.SENT) {
                stopRequested.add(p);
            } else if (r.status() == RunStatus.CANCELLED) {
                cancelled.add(p);
            } else if (r.status().terminal()) {
                alreadyFinished.add(p);
            } else {
                stillTracked.add(p);
            }
        }
        cancelled.removeIf(damaged::contains);
        cancelled.sort(Integer::compare);
        return new StopReport(batch, first, false, cancelled, stopRequested, alreadyFinished, stillTracked,
                List.copyOf(damaged), jobs);
    }

    /**
     * Positions 1..n of the batch that are not among its authenticated runs: rows that fail authentication, invalid
     * rows and gaps (an invalid row is never listed by the store, so the range is taken from the highest position seen).
     */
    private static Set<Integer> notAuthenticated(BatchStore.AuthenticatedBatch a) {
        Set<Integer> genuine = new HashSet<>();
        a.runs().forEach(r -> genuine.add(r.position()));
        int last = 0;
        for (RunRecord r : a.displayRows()) {
            last = Math.max(last, r.position());
        }
        Set<Integer> out = new TreeSet<>(a.damagedPositions());
        for (int p = 1; p <= last; p++) {
            if (!genuine.contains(p)) {
                out.add(p);
            }
        }
        return out;
    }

    private static GatewayException unknownBatch() {
        return new GatewayException(ErrorCode.NOT_FOUND, "Unknown batch.", "batch", null);
    }

    private static List<Integer> positions(List<RunRecord> runs) {
        return runs.stream().filter(r -> !r.merged()).map(RunRecord::position).toList();
    }
}
