package io.jgw.core;

/**
 * Risk class of an operation. READ operations may be enabled all at once from the UI;
 * MUTATE operations only one by one and with a warning.
 */
public enum RiskClass {
    /** Reads Jenkins state only. Always {@code GET} with query parameters. */
    READ,
    /** Changes Jenkins state (starts or stops builds). Always {@code POST} with a JSON body. */
    MUTATE
}
