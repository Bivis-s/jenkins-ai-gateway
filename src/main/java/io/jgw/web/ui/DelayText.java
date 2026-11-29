package io.jgw.web.ui;

import io.jgw.batch.DelaySchedule;
import io.jgw.batch.RunRecord;
import io.jgw.batch.RunStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The batch page's texts for a batch with a delay between its runs, from {@link DelaySchedule#estimate} (pure: the
 * caller passes the current time).
 *
 * <p>Times to wait are shown in whole minutes: under one minute "less than a minute", otherwise rounded to the nearest
 * minute (half a minute up), at least 1 ("~2 min" from 1 min 30 s to 2 min 29 s). They are estimates: a run that sends
 * nothing brings the later ones forward.
 */
final class DelayText {

    static final String WAITING = "Waiting to be sent";
    static final String OVERDUE = "Will not be sent: more than 30 minutes late";

    private DelayText() {
    }

    /** "in less than a minute" or "in ~N min" for a wait of {@code d} (negative counts as none). */
    static String in(Duration d) {
        if (d.compareTo(Duration.ofMinutes(1)) < 0) {
            return "in less than a minute";
        }
        return "in ~" + Math.max(1, Math.round(d.toMillis() / 60_000.0)) + " min";
    }

    /**
     * The text of each waiting run (PENDING, trigger not marked as sent) by position: SCHEDULED "Waiting to be sent, in
     * ~N min" from its estimated send time; BEHIND and UNKNOWN "Waiting to be sent" (the page cannot tell whether the
     * run is being sent or the gateway waits for an unlock); OVERDUE "Will not be sent: more than 30 minutes late".
     */
    static Map<Integer, String> waiting(DelaySchedule.Estimate estimate, List<RunRecord> runs, Instant now) {
        Map<Integer, String> out = new LinkedHashMap<>();
        for (RunRecord r : runs) {
            if (r.status() != RunStatus.PENDING || r.sent()) {
                continue;
            }
            Instant at = estimate.sendTimes().get(r.position());
            out.put(r.position(), switch (estimate.state()) {
                case SCHEDULED -> at == null ? WAITING : WAITING + ", " + in(Duration.between(now, at));
                case OVERDUE -> OVERDUE;
                case BEHIND, UNKNOWN -> WAITING;
            });
        }
        return out;
    }

    /** The line above the grid while runs wait; replaces "The trigger requests are being sent." */
    static String note(DelaySchedule.Estimate estimate, Instant now) {
        return switch (estimate.state()) {
            case SCHEDULED -> "Runs are sent one by one; next send " + in(Duration.between(now, estimate.due())) + ".";
            case BEHIND -> "Runs are sent one by one; the next run is due now.";
            case OVERDUE -> "The waiting runs are more than 30 minutes late and will not be sent; you can rerun them.";
            case UNKNOWN -> "Runs are sent one by one.";
        };
    }
}
