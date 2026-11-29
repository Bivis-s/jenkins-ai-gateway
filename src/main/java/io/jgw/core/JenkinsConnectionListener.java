package io.jgw.core;

/**
 * Hook for a change of the saved Jenkins connection. The {@code vault} package invokes every Spring bean implementing
 * this interface after a saved connection got another URL or another Jenkins user name; replacing only the API token,
 * the CA PEM or the plain-HTTP mark keeps the same Jenkins and calls nothing. Consumed by the batch launcher, which
 * wakes the waiting runs of batches with a delay between their runs so that they end at once (decision H21).
 *
 * <p>Listeners must be fast, must not throw (the vault logs and ignores exceptions) and must not call back into the
 * vault. Nothing may depend on this signal alone for safety: it is not sent again after a restart.
 */
public interface JenkinsConnectionListener {

    /** The saved Jenkins connection now has another URL or another user name. */
    void onJenkinsConnectionChanged();
}
