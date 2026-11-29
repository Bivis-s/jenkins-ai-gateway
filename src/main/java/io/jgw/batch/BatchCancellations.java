package io.jgw.batch;

import io.jgw.core.CancellationToken;
import io.jgw.core.VaultLockListener;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import org.springframework.stereotype.Component;

/**
 * Cancellation tokens of the Jenkins calls made for the admin UI and batch work. When the vault locks, every token
 * handed out so far is cancelled, so in-flight Jenkins requests are aborted at once (the Jenkins endpoint is destroyed
 * by the lock anyway). Tokens are held weakly: a finished call needs no explicit release.
 */
@Component
public class BatchCancellations implements VaultLockListener {

    private final Set<CancellationToken> tokens = Collections.newSetFromMap(new WeakHashMap<>());

    /** A new token, cancelled on the next vault lock. */
    public CancellationToken register() {
        CancellationToken t = new CancellationToken();
        synchronized (tokens) {
            tokens.add(t);
        }
        return t;
    }

    @Override
    public void onLock() {
        List<CancellationToken> all;
        synchronized (tokens) {
            all = List.copyOf(tokens);
            tokens.clear();
        }
        all.forEach(CancellationToken::cancel);
    }

    /** Number of tokens still registered (tests). */
    int registered() {
        synchronized (tokens) {
            return tokens.size();
        }
    }
}
