package io.jgw.core;

import java.time.Instant;

/**
 * The last build of a job as listed in a folder.
 *
 * @param number    build number (positive)
 * @param result    Jenkins result name ({@code SUCCESS}, {@code UNSTABLE}, {@code FAILURE}, {@code ABORTED},
 *                  {@code NOT_BUILT}), or {@code null} while running or unknown
 * @param building  whether the build is still running
 * @param startedAt start time, or {@code null} if Jenkins did not report one
 */
public record LastBuild(int number, String result, boolean building, Instant startedAt) {

    public LastBuild {
        if (number < 1) {
            throw new IllegalArgumentException("build number must be positive");
        }
    }
}
