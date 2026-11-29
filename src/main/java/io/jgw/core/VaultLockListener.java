package io.jgw.core;

/**
 * Lifecycle hook for vault lock/unlock. The {@code vault} package invokes every Spring bean
 * implementing this interface: {@link #onLock()} synchronously <i>after</i> the vault stopped serving new
 * calls and <i>before</i> it wipes its key and secret buffers. Typical listeners: the in-flight operation
 * registry in {@code web} (cancels every {@link CancellationToken}), the admin session registry (invalidates
 * sessions), caches in {@code jenkins} (drop HTTP clients / SSL contexts built from the CA PEM).
 *
 * <p>Listeners must be fast, must not throw (the vault logs and ignores exceptions) and must not call back
 * into the vault.
 */
public interface VaultLockListener {

    /** The vault was locked (manually or because of an integrity failure). */
    void onLock();

    /** The vault was unlocked. Default: nothing. */
    default void onUnlock() {
    }
}
