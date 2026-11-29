package io.jgw.batch;

import java.time.Instant;

/**
 * Last known state of one pipeline stage of a run (display only, refreshed by tracking).
 *
 * @param id         Jenkins stage node id
 * @param name       stage name (untrusted text, cut to 256 characters)
 * @param status     stage status as reported by Jenkins
 * @param started    stage start, or {@code null}
 * @param durationMs duration so far
 * @param slow       whether the stage runs much longer than in recent builds
 * @param medianMs   median duration in recent builds, or {@code null} when unknown
 */
public record StageCell(String id, String name, String status, Instant started, long durationMs, boolean slow,
                        Long medianMs) {

    public static final int MAX_NAME_LENGTH = 256;

    public StageCell {
        id = BatchText.clean(id, 64);
        name = BatchText.clean(name, MAX_NAME_LENGTH);
        status = BatchText.clean(status, 32);
    }
}
