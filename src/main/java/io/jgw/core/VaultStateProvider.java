package io.jgw.core;

/**
 * Port: current vault state. Implemented by {@code vault}; never throws and never reveals configuration.
 * Used by {@code GET /health} (no authentication) and {@code GET /api/v1/status}.
 */
public interface VaultStateProvider {

    VaultState state();
}
