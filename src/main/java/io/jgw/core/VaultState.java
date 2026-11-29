package io.jgw.core;

import java.util.Locale;

/** Vault lifecycle state, as reported by {@code GET /health} and {@code GET /api/v1/status}. */
public enum VaultState {
    /** First start: no vault yet, setup code pending. */
    UNINITIALIZED,
    /** Vault exists but is locked (always the case right after a process start). */
    LOCKED,
    /** Vault unlocked; agent operations may run. */
    UNLOCKED;

    /** Wire value: {@code uninitialized}, {@code locked}, {@code unlocked}. */
    public String wireName() {
        return name().toLowerCase(Locale.ROOT);
    }
}
