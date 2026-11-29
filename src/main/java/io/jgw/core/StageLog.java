package io.jgw.core;

/**
 * The log of one pipeline stage.
 *
 * @param text      log text (the end is kept when it is cut)
 * @param truncated whether the text was cut
 * @param status    Jenkins stage status
 */
public record StageLog(String text, boolean truncated, String status) {
}
