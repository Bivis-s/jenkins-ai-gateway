package io.jgw.vault;

/**
 * Why the vault refuses to work ({@link VaultStatus#BLOCKED}, decision E3). The vault never repairs or
 * re-creates itself in this state; the administrator restores the data volume from a backup (docs/administration.md).
 */
public enum BlockReason {
    /** The initialization marker exists but the vault file is gone. */
    VAULT_FILE_MISSING,
    /** The vault file declares a format version or payload schema this build does not read. */
    UNSUPPORTED_FORMAT_VERSION,
    /** The vault file structure is invalid (bad magic, lengths, trailing data, unknown KDF). */
    MALFORMED_FILE,
    /** Stored Argon2id parameters are outside the accepted lower/upper bounds. */
    KDF_PARAMS_OUT_OF_BOUNDS,
    /** The data key was unwrapped, but the payload failed authentication or validation. */
    INTEGRITY_FAILURE,
    /** The vault file could not be read. */
    UNREADABLE
}
