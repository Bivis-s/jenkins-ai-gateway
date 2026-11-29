package io.jgw.vault;

import java.util.Optional;

/**
 * A lifecycle call that is not possible in the current status: setup when already initialized or blocked,
 * unlock before setup, unlock of a blocked vault, or a vault found damaged during unlock. Safe message.
 */
public class VaultStateException extends RuntimeException {

    private final VaultStatus status;
    private final BlockReason blockReason;

    public VaultStateException(VaultStatus status, BlockReason blockReason, String message) {
        super(message);
        this.status = status;
        this.blockReason = blockReason;
    }

    /** Vault status after the failed call. */
    public VaultStatus status() {
        return status;
    }

    /** Present when {@link #status()} is {@link VaultStatus#BLOCKED}. */
    public Optional<BlockReason> blockReason() {
        return Optional.ofNullable(blockReason);
    }
}
