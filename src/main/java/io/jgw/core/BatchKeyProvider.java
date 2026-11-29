package io.jgw.core;

import java.util.Optional;
import javax.crypto.SecretKey;

/**
 * Port: the AES-256 key that encrypts the parameter values and definition snapshots of batch runs (the key lives
 * in the vault). Implemented by {@code vault}; consumed by {@code batch}.
 *
 * <p>Returns empty while the vault is locked or uninitialized: then nothing can be written or decrypted. The
 * returned key may be destroyed when the vault locks: do not cache it.
 */
public interface BatchKeyProvider {

    Optional<SecretKey> batchKey();
}
