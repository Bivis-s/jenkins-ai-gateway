package io.jgw.core;

import java.util.Optional;
import javax.crypto.SecretKey;

/**
 * Port: the AES-256 key that encrypts {@link JournalEntry.Sensitive} details (the key lives in the
 * vault). Implemented by {@code vault}; consumed by {@code history}.
 *
 * <p>Returns empty while the vault is locked or uninitialized; then {@code history} stores entries without
 * sensitive details and shows existing details as unavailable. The returned key may be destroyed when the
 * vault locks: do not cache it.
 */
public interface JournalKeyProvider {

    Optional<SecretKey> journalKey();
}
