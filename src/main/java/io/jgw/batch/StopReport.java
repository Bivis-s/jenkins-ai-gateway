package io.jgw.batch;

import io.jgw.core.JobName;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What a stop of a batch did, by run position (runs that Jenkins merged into an earlier run follow that run and are
 * not listed).
 *
 * @param batch           batch number
 * @param firstRequest    {@code true} if this call stopped the batch; {@code false} if it had been stopped before
 *                        (nothing was sent twice) or had already finished
 * @param finishedBefore  the batch had finished before the stop; nothing was done and its status is unchanged
 * @param cancelled       runs that will never start: not sent yet, or removed from the Jenkins queue
 * @param stopRequested   runs whose build was asked to stop
 * @param alreadyFinished runs that had already ended
 * @param stillTracked    runs whose outcome is not known yet (a trigger in flight, Jenkins unreachable, no free
 *                        Jenkins connection); tracking stops them as soon as they show up as queued or running
 * @param damaged         runs whose stored data failed the integrity check in a read of this stop, whatever their
 *                        status: they got no request, and no job name is reported for them
 * @param jobs            the authenticated job of every run listed in the other lists, by position, from the reads of
 *                        this stop ({@link BatchStore#authenticatedBatch}); never a name of a damaged run
 */
public record StopReport(long batch, boolean firstRequest, boolean finishedBefore, List<Integer> cancelled,
                         List<Integer> stopRequested, List<Integer> alreadyFinished, List<Integer> stillTracked,
                         List<Integer> damaged, Map<Integer, JobName> jobs) {

    public StopReport {
        cancelled = List.copyOf(cancelled);
        stopRequested = List.copyOf(stopRequested);
        alreadyFinished = List.copyOf(alreadyFinished);
        stillTracked = List.copyOf(stillTracked);
        damaged = List.copyOf(damaged);
        Map<Integer, JobName> named = new java.util.HashMap<>(jobs);
        damaged.forEach(named::remove);
        jobs = Map.copyOf(named);
    }

    /** One sentence for the admin UI, e.g. "Batch #5 stopped: 2 runs cancelled, 1 build asked to stop." */
    public String summary() {
        if (finishedBefore) {
            return "Batch #" + batch + " had already finished; nothing was stopped.";
        }
        List<String> parts = new ArrayList<>();
        add(parts, cancelled.size(), "run cancelled", "runs cancelled");
        add(parts, stopRequested.size(), "build asked to stop", "builds asked to stop");
        add(parts, alreadyFinished.size(), "run had already finished", "runs had already finished");
        add(parts, stillTracked.size(), "run will be stopped as soon as Jenkins reports it",
                "runs will be stopped as soon as Jenkins reports them");
        add(parts, damaged.size(), "damaged run skipped", "damaged runs skipped");
        String head = firstRequest ? "Batch #" + batch + " stopped" : "Batch #" + batch + " was already stopped";
        return parts.isEmpty() ? head + "." : head + ": " + String.join(", ", parts) + ".";
    }

    private static void add(List<String> parts, int n, String one, String many) {
        if (n > 0) {
            parts.add(n + " " + (n == 1 ? one : many));
        }
    }
}
