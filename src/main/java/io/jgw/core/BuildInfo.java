package io.jgw.core;

import java.time.Instant;

/**
 * State of one build.
 *
 * @param number              build number
 * @param result              Jenkins result name, or {@code null} while running or unknown
 * @param building            whether it is still running
 * @param startedAt           start time, or {@code null}
 * @param durationMs          duration of a finished build (0 while running)
 * @param estimatedDurationMs estimate reported by Jenkins, or a non-positive value if unknown
 * @param tests               test counts, or {@code null} if the build has no test report
 */
public record BuildInfo(int number, String result, boolean building, Instant startedAt, long durationMs,
                        long estimatedDurationMs, TestSummary tests) {
}
