package io.jgw.batch;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.OptionalLong;

/**
 * When a running stage (or a freestyle build) is shown as "slower than usual": its elapsed time exceeds twice the
 * median of earlier runs <b>and</b> the median plus one minute. The median of a pipeline stage comes from the durations
 * of the stage with the same name in the last {@value #HISTORY_BUILDS} completed builds of the job; a freestyle build
 * uses Jenkins' estimated duration. Without history nothing is ever slow.
 */
public final class SlowStageRule {

    /** Completed builds whose stage durations make the history. */
    public static final int HISTORY_BUILDS = 5;
    /** A stage must also run this much longer than the median. */
    public static final long MIN_MARGIN_MS = 60_000;

    private SlowStageRule() {
    }

    /** Median of the durations (the mean of the two middle values for an even count); empty without durations. */
    public static OptionalLong median(List<Long> durations) {
        if (durations == null || durations.isEmpty()) {
            return OptionalLong.empty();
        }
        List<Long> sorted = new ArrayList<>(durations);
        Collections.sort(sorted);
        int n = sorted.size();
        long m = n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
        return OptionalLong.of(m);
    }

    /** {@code true} if {@code elapsedMs} is slow compared with the median of {@code history}. */
    public static boolean isSlow(long elapsedMs, List<Long> history) {
        OptionalLong m = median(history);
        return m.isPresent() && isSlowAgainst(elapsedMs, m.getAsLong());
    }

    /**
     * {@code true} if {@code elapsedMs > 2 * medianMs} and {@code elapsedMs > medianMs + 60 s}; never for a
     * non-positive median.
     */
    public static boolean isSlowAgainst(long elapsedMs, long medianMs) {
        if (medianMs <= 0) {
            return false;
        }
        return elapsedMs > 2 * medianMs && elapsedMs > medianMs + MIN_MARGIN_MS;
    }
}
