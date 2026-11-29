package io.jgw.core;

import java.time.Instant;

/**
 * One pipeline stage of a build.
 *
 * @param id         Jenkins node id of the stage
 * @param name       stage name (untrusted text, cut to 256 characters)
 * @param status     Jenkins stage status
 * @param startedAt  start time, or {@code null}
 * @param durationMs duration so far
 */
public record StageInfo(String id, String name, String status, Instant startedAt, long durationMs) {
}
