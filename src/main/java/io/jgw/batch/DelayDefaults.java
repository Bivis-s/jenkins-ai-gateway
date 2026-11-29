package io.jgw.batch;

import io.jgw.core.GatewayException;

/**
 * Defaults of the launch form for the delay between runs, set on Settings, Batches and stored in {@code batches.db}
 * ({@link BatchStore#delayDefaults()}). They only prefill the form and the recommendation shown to the agent: they grant
 * nothing and are not enforced.
 *
 * @param thresholdRuns a launch form with at least this many runs has "Delay between runs" ticked by default
 *                      ({@value #MIN_THRESHOLD_RUNS} to {@value #MAX_THRESHOLD_RUNS})
 * @param delaySeconds  the delay prefilled then ({@link NewBatch#MIN_DELAY_SECONDS} to
 *                      {@link NewBatch#MAX_DELAY_SECONDS})
 */
public record DelayDefaults(int thresholdRuns, int delaySeconds) {

    public static final int MIN_THRESHOLD_RUNS = 2, MAX_THRESHOLD_RUNS = 1000, DEFAULT_THRESHOLD_RUNS = 10;
    public static final int DEFAULT_DELAY_SECONDS = 60;
    /** The values used while nothing (valid) is stored. */
    public static final DelayDefaults DEFAULT = new DelayDefaults(DEFAULT_THRESHOLD_RUNS, DEFAULT_DELAY_SECONDS);

    /**
     * @throws GatewayException INVALID_ARGUMENT, field {@code delayThresholdRuns} or {@code defaultDelaySeconds}, for a
     *                          value out of range
     */
    public DelayDefaults {
        if (!validThreshold(thresholdRuns)) {
            throw GatewayException.invalidArgument("delayThresholdRuns", "The number of runs from which a delay is "
                    + "proposed must be between " + MIN_THRESHOLD_RUNS + " and " + MAX_THRESHOLD_RUNS + ".");
        }
        if (!validDelay(delaySeconds)) {
            throw GatewayException.invalidArgument("defaultDelaySeconds", "The default delay between runs must be "
                    + "between " + NewBatch.MIN_DELAY_SECONDS + " and " + NewBatch.MAX_DELAY_SECONDS + " seconds.");
        }
    }

    static boolean validThreshold(int runs) {
        return runs >= MIN_THRESHOLD_RUNS && runs <= MAX_THRESHOLD_RUNS;
    }

    static boolean validDelay(int seconds) {
        return seconds >= NewBatch.MIN_DELAY_SECONDS && seconds <= NewBatch.MAX_DELAY_SECONDS;
    }
}
