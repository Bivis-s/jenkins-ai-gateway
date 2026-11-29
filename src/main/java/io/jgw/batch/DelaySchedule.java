package io.jgw.batch;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The schedule of a batch with a delay between its runs ({@link BatchRecord#delaySeconds()}), computed from the stored
 * batch and runs only (pure, no I/O). {@link BatchLauncher} uses the same rules to decide when the next run is sent;
 * the UI and the API use {@link #estimate} to show when the waiting runs are expected to go.
 * <ul>
 *   <li>A run is <b>waiting</b> while it is PENDING and its trigger was not marked as sent.</li>
 *   <li>A <b>real send</b> is a run whose trigger POST was, or may have been, sent ({@link #realSend}). Its time is
 *       {@link RunRecord#sentAt()}.</li>
 *   <li>The next waiting run is due at the latest real send plus the delay; when nothing was really sent yet, at the
 *       batch's start ({@link BatchRecord#started()}, the launch time; for a launched draft the time of its launch).
 *       A run that sent nothing therefore adds no pause.</li>
 *   <li>The due time is <b>capped by the current time</b> ({@link #nextDue(BatchRecord, List, Instant)}): every real
 *       send and the start lie in the past, so the next run can never legitimately be due later than one delay from
 *       now, or later than now when nothing was really sent yet. A wall clock set back (behind the stored times) would
 *       otherwise make the run wait for as long as the clock went back. A clock set forward is bounded by the next
 *       rule.</li>
 *   <li>A run whose due time lies more than {@link #MAX_OVERDUE} in the past when the launcher looks at it is not sent
 *       any more, and neither is any later waiting run: they end as ERROR with {@link #OVERDUE_REASON}. Exactly
 *       {@link #MAX_OVERDUE} late is still sent.</li>
 * </ul>
 */
public final class DelaySchedule {

    /** How late a due run may still be sent; later, it and every later waiting run end as not sent. */
    public static final Duration MAX_OVERDUE = Duration.ofMinutes(30);
    /** Reason of runs that were not sent because they were overdue by more than {@link #MAX_OVERDUE}. */
    public static final String OVERDUE_REASON = "Not sent: the gateway was not available at the scheduled time.";
    /** Prefix of every reason of a run that ended without its trigger POST. */
    static final String NOT_SENT_PREFIX = "Not sent";

    private DelaySchedule() {
    }

    /** Where a delayed batch stands with its waiting runs. */
    public enum State {
        /** The next waiting run is due now or later. */
        SCHEDULED,
        /**
         * The next waiting run is past its due time, by at most {@link #MAX_OVERDUE}: it is being sent, or the gateway
         * waits for an unlock to continue (the batch page cannot tell which; {@link BatchLauncher#launching} can).
         */
        BEHIND,
        /**
         * The next waiting run is overdue by more than {@link #MAX_OVERDUE}: it and the later waiting runs will end as
         * not sent ({@link #OVERDUE_REASON}) as soon as the launcher looks at the batch (after the next unlock).
         */
        OVERDUE,
        /**
         * The schedule cannot be determined (a sent run without a recorded send time): the launcher sends no further
         * run of this batch.
         */
        UNKNOWN
    }

    /**
     * Estimated send times of the waiting runs.
     *
     * @param sendTimes estimated send time by run position, in position order: for the k-th waiting run (k = 1, 2,
     *                  ...) {@code max(due, now) + (k - 1) * delay}, where {@code due} is the due time of the next run.
     *                  Assumes that every waiting run is really sent; a run that sends nothing brings the later ones
     *                  forward. Empty for {@link State#OVERDUE} and {@link State#UNKNOWN}
     * @param state     where the batch stands
     * @param due       the due time of the next waiting run, capped by {@code now} (may be in the past), or
     *                  {@code null} for {@link State#UNKNOWN}
     */
    public record Estimate(Map<Integer, Instant> sendTimes, State state, Instant due) {
        public Estimate {
            sendTimes = Collections.unmodifiableMap(new LinkedHashMap<>(sendTimes));
            Objects.requireNonNull(state, "state");
        }
    }

    /**
     * The estimate for a launched batch with a delay that has waiting runs, from its stored record and runs.
     *
     * @return empty for a batch without a delay, a draft, a stopped or finished batch, or one without waiting runs
     */
    public static Optional<Estimate> estimate(BatchRecord batch, List<RunRecord> runs, Instant now) {
        Objects.requireNonNull(now, "now");
        if (batch == null || batch.delaySeconds() == null || batch.isDraft() || batch.stopRequested() != null
                || batch.finished() != null) {
            return Optional.empty();
        }
        List<RunRecord> waiting = waiting(runs);
        if (waiting.isEmpty()) {
            return Optional.empty();
        }
        Optional<Instant> due = nextDue(batch, runs, now);
        if (due.isEmpty()) {
            return Optional.of(new Estimate(Map.of(), State.UNKNOWN, null));
        }
        Instant d = due.get();
        if (overdue(d, now)) {
            return Optional.of(new Estimate(Map.of(), State.OVERDUE, d));
        }
        Instant base = d.isBefore(now) ? now : d;
        Duration delay = Duration.ofSeconds(batch.delaySeconds());
        Map<Integer, Instant> times = new LinkedHashMap<>();
        for (int k = 0; k < waiting.size(); k++) {
            times.put(waiting.get(k).position(), base.plus(delay.multipliedBy(k)));
        }
        return Optional.of(new Estimate(times, d.isBefore(now) ? State.BEHIND : State.SCHEDULED, d));
    }

    /** The waiting runs (PENDING, trigger not marked as sent), in position order. */
    static List<RunRecord> waiting(List<RunRecord> runs) {
        List<RunRecord> out = new ArrayList<>();
        for (RunRecord r : runs) {
            if (r.status() == RunStatus.PENDING && !r.sent()) {
                out.add(r);
            }
        }
        out.sort(Comparator.comparingInt(RunRecord::position));
        return out;
    }

    /**
     * {@code true} if the run's trigger POST was or may have been sent. The store's {@code sent} mark is set before the
     * job definition is read, so a run that then ended without a POST (SKIPPED, or ERROR with a "Not sent" reason:
     * refused values, an error before the POST, a locked vault) has the mark but is no real send. Anything else with
     * the mark counts, also a run still PENDING (its outcome is unknown): when in doubt, the pause is kept.
     */
    static boolean realSend(RunRecord r) {
        if (!r.sent()) {
            return false;
        }
        if (r.status() == RunStatus.SKIPPED) {
            return false;
        }
        return !(r.status() == RunStatus.ERROR && r.reason() != null && r.reason().startsWith(NOT_SENT_PREFIX));
    }

    /**
     * The due time of the next waiting run as stored: the latest real send plus the delay, or the batch's start when
     * nothing was really sent yet. Empty when it cannot be determined: no delay, no start time, or a real send without a
     * recorded send time.
     */
    static Optional<Instant> nextDue(BatchRecord batch, List<RunRecord> runs) {
        return lastRealSend(batch, runs).map(last -> last.isEmpty() ? batch.started()
                : last.get().plusSeconds(batch.delaySeconds()));
    }

    /**
     * {@link #nextDue(BatchRecord, List)} capped by {@code now}: at most {@code now} plus the delay, and at most
     * {@code now} when nothing was really sent yet. The stored times were taken in the past, so a later due time can
     * only come from a wall clock that was set back since; the run is then due as if the last send had just happened
     * (or, with nothing sent, at once). A due time that is not later than the cap is returned unchanged, so in the
     * normal case nothing is sent earlier than one delay after the last real send.
     */
    static Optional<Instant> nextDue(BatchRecord batch, List<RunRecord> runs, Instant now) {
        Objects.requireNonNull(now, "now");
        return lastRealSend(batch, runs).map(last -> {
            Instant due = last.isEmpty() ? batch.started() : last.get().plusSeconds(batch.delaySeconds());
            Instant cap = last.isEmpty() ? now : now.plusSeconds(batch.delaySeconds());
            return due.isAfter(cap) ? cap : due;
        });
    }

    /**
     * The send time of the latest real send ({@code Optional.empty()} inside when nothing was really sent yet). Empty
     * when the schedule cannot be determined: no delay, no start time, or a real send without a recorded send time.
     */
    private static Optional<Optional<Instant>> lastRealSend(BatchRecord batch, List<RunRecord> runs) {
        if (batch.delaySeconds() == null || batch.started() == null) {
            return Optional.empty();
        }
        Instant last = null;
        for (RunRecord r : runs) {
            if (!realSend(r)) {
                continue;
            }
            if (r.sentAt() == null) {
                return Optional.empty();
            }
            if (last == null || r.sentAt().isAfter(last)) {
                last = r.sentAt();
            }
        }
        return Optional.of(Optional.ofNullable(last));
    }

    /** {@code true} if a run due at {@code due} is more than {@link #MAX_OVERDUE} late at {@code now}. */
    static boolean overdue(Instant due, Instant now) {
        return Duration.between(due, now).compareTo(MAX_OVERDUE) > 0;
    }
}
