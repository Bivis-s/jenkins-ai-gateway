package io.jgw.batch;

import io.jgw.core.Allowlist;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.HourlyBudget;
import io.jgw.core.JobName;
import io.jgw.core.JournalEntry;
import io.jgw.core.Limits;
import io.jgw.core.OperationContext;
import io.jgw.core.Permission;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import org.springframework.stereotype.Component;

/**
 * The steps that {@code batches.create} and {@code batches.rerun} share (decisions C20, C23): the hourly reservation,
 * the rights check that turns a refused batch into a draft, and the launch with the wait for its start; and the draft
 * that {@code batches.draft} saves for review (decision C26). The runs are
 * launched by the same {@link LaunchService} and {@link BatchLauncher} as a launch from the admin UI.
 */
@Component
public class AgentLaunches {

    static final String DRAFT_HINT_FORMAT = "Saved as draft batch #%d. Ask the user to review and launch it in the "
            + "gateway UI.";
    private static final Duration POLL_INTERVAL = Duration.ofSeconds(2);
    /** Time kept back from the request deadline so the answer is still delivered in time. */
    private static final Duration MARGIN = Duration.ofSeconds(1);

    private final BatchStore store;
    private final LaunchService launches;
    private final BatchLauncher launcher;
    private final BatchTracker tracker;
    private final BatchJournal journal;

    public AgentLaunches(BatchStore store, LaunchService launches, BatchLauncher launcher, BatchTracker tracker,
                         BatchJournal journal) {
        this.store = store;
        this.launches = launches;
        this.launcher = launcher;
        this.tracker = tracker;
        this.journal = journal;
    }

    /** {@code LIMIT_EXCEEDED} (field {@code field}) when the batch has more runs than {@code maxBatchRuns}. */
    static void checkCount(int runs, Limits limits, String field) {
        if (runs > limits.maxBatchRuns()) {
            throw new GatewayException(ErrorCode.LIMIT_EXCEEDED, LaunchForms.tooManyRuns(limits.maxBatchRuns()), field,
                    "Split the work into smaller batches; maxBatchRuns is in me.get.");
        }
    }

    /** Index of the first job without read and trigger, or empty when every job may be launched. */
    static OptionalInt firstRefused(List<JobName> jobs, Allowlist allowlist) {
        for (int i = 0; i < jobs.size(); i++) {
            if (!allowlist.allows(jobs.get(i), Permission.READ) || !allowlist.allows(jobs.get(i), Permission.TRIGGER)) {
                return OptionalInt.of(i);
            }
        }
        return OptionalInt.empty();
    }

    /**
     * Saves the plan as a draft (values as passed, no Jenkins request) and returns the refusal to answer: FORBIDDEN
     * naming the draft. The journal record of the call gets the draft's number and document.
     *
     * @throws GatewayException {@code LIMIT_EXCEEDED} when the token has too many drafts (nothing saved)
     */
    GatewayException saveDraft(LaunchPlan plan, Actor.Agent agent, String field) {
        long number = launches.saveDraftForAgent(plan, agent);
        recordDraft(number, agent);
        return new GatewayException(ErrorCode.FORBIDDEN, "Not allowed by the gateway policy; the batch was saved as "
                + "draft #" + number + ".", field, String.format(DRAFT_HINT_FORMAT, number));
    }

    /**
     * Saves a checked plan as a draft sent for review ({@code batches.draft}, decision C26; stored like the draft of
     * {@link #saveDraft}) and records its number and {@value BatchJournal#DRAFT} document in the call's journal notes.
     *
     * @return the draft's batch number
     * @throws GatewayException {@code LIMIT_EXCEEDED} when the token has too many drafts (nothing saved)
     */
    long saveDraftForReview(LaunchPlan plan, Actor.Agent agent) {
        long number = launches.saveDraftForReview(plan, agent);
        recordDraft(number, agent);
        return number;
    }

    /** The draft's number and document in the journal record of the call. */
    private void recordDraft(long number, Actor.Agent agent) {
        agent.notes().batch(number);
        try {
            store.batch(number).ifPresent(b -> agent.notes().details(
                    new JournalEntry.Sensitive(Map.of(), null, journal.draftDocument(b))));
        } catch (RuntimeException e) {
            // the record of the call is written without details
        }
    }

    /**
     * Stores and launches a checked plan, waits (within the request deadline) until every run was handled and then up
     * to {@code waitForStartSeconds} for queued runs to start, and records the launch in the journal notes. For a plan
     * with a delay between runs it waits only until the chain sleeps for its next run (the first run is sent at once),
     * and runs that wait for their turn are not waited for. The call's journal record holds the runs handled before it
     * answers; with a delay, every run handled after that has a {@value BatchJournal#RUN_SEND} record of its own
     * (decision H22).
     *
     * @return the batch number
     */
    long launchAndWait(LaunchPlan plan, Actor.Agent agent, HourlyBudget.Reservation reserved, LaunchNote note,
                       OperationContext context, long waitForStartSeconds) {
        // With a single concurrency slot this call holds it: the runs can only be sent after the answer.
        boolean canWait = context.limits().maxConcurrentOperations() > 1;
        // true while this call will still build its record from the store: the first run handled by then is in it.
        // Set to false before the record is built, so a run handled later is journaled by the chain (a run handled in
        // between is in both, never in neither).
        java.util.concurrent.atomic.AtomicBoolean covers = new java.util.concurrent.atomic.AtomicBoolean(canWait);
        long number;
        try {
            number = launches.launchForAgent(plan, agent, reserved, covers::get);
        } catch (RuntimeException e) {
            reserved.refund(reserved.held());
            throw e;
        }
        agent.notes().batch(number);
        recordLaunch(number, agent, note);
        if (canWait) {
            launcher.awaitLaunched(number, left(context));
            long until = System.nanoTime() + Duration.ofSeconds(waitForStartSeconds).toNanos();
            while (waitForStartSeconds > 0 && System.nanoTime() - until < 0 && waitingToStart(number)) {
                Duration sleep = min(POLL_INTERVAL, min(left(context), Duration.ofNanos(until - System.nanoTime())));
                if (sleep.isZero() || sleep.isNegative()) {
                    break;
                }
                if (!sleep(sleep)) {
                    break;
                }
                if (left(context).isZero()) {
                    break;
                }
                tracker.pollNow(number);
            }
        }
        covers.set(false);
        if (store.runs(number).stream().anyMatch(RunRecord::sent)) {
            agent.mutations().markSent();
        }
        recordLaunch(number, agent, note);
        return number;
    }

    private void recordLaunch(long number, Actor.Agent agent, LaunchNote note) {
        try {
            store.batch(number).ifPresent(b -> agent.notes().details(
                    new JournalEntry.Sensitive(Map.of(), null, journal.launchDocument(b, agent, note))));
        } catch (RuntimeException e) {
            // keep the earlier details
        }
    }

    /**
     * {@code true} while a run waits to start. A run of a batch with a delay between runs that waits for its turn
     * (PENDING, not sent) does not count: the call would otherwise wait until its deadline.
     */
    private boolean waitingToStart(long number) {
        boolean delayed = store.batch(number).map(b -> b.delaySeconds() != null).orElse(false);
        return store.runs(number).stream().anyMatch(r -> r.status() == RunStatus.QUEUED
                || r.status() == RunStatus.PENDING && (!delayed || r.sent()));
    }

    private static Duration left(OperationContext context) {
        Duration d = context.remaining().minus(MARGIN);
        return d.isNegative() ? Duration.ZERO : d;
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }

    private static boolean sleep(Duration d) {
        try {
            Thread.sleep(d.toMillis());
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
