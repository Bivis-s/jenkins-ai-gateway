package io.jgw.vault;

import io.jgw.core.VaultState;

/**
 * Detailed internal vault status. {@link #BLOCKED} is reported externally (health, status, agent errors) as
 * {@link VaultState#LOCKED}; the admin UI may show the {@link BlockReason}.
 */
public enum VaultStatus {
    /** No vault file and no init marker: setup code pending, setup possible. */
    UNINITIALIZED,
    /** Vault exists, keys not in memory. */
    LOCKED,
    /** Keys in memory; agent operations may run. */
    UNLOCKED,
    /** Integrity failure / unknown format / missing file: refuses to work; setup is impossible. */
    BLOCKED;

    /** Mapping onto the public {@link VaultState}. */
    public VaultState toVaultState() {
        return switch (this) {
            case UNINITIALIZED -> VaultState.UNINITIALIZED;
            case LOCKED, BLOCKED -> VaultState.LOCKED;
            case UNLOCKED -> VaultState.UNLOCKED;
        };
    }
}
