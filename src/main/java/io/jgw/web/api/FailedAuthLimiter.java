package io.jgw.web.api;

import io.jgw.core.AgentTokens;
import io.jgw.core.VaultLockListener;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Failed agent-token limiter (decision C5: more than 20 failed token checks per minute -> 429).
 *
 * <h2>Scope: global (process-wide)</h2>
 * The gateway listens on loopback only, so every local process - the agent and any attacker - has the same
 * remote address; a per-address limit would protect nothing. The limiter therefore counts all failed checks
 * (missing, malformed, unknown, revoked or expired tokens) in a sliding 60 s window.
 *
 * <h2>Tripped state</h2>
 * When {@value #MAX_FAILURES} failures happened within the window, further requests are answered with
 * {@code 429 RATE_LIMITED} <b>without consulting the token verifier</b> - so a flood cannot use the gateway as a
 * verification oracle. Exception, so that a local flood cannot lock out the legitimate agent: a token whose
 * SHA-256 digest was <i>successfully verified before</i> ({@link #rememberValid}, at most {@value #MAX_KNOWN}
 * digests kept for {@link #KNOWN_TTL}) is still verified normally (revocation still applies). This reveals
 * nothing to a guesser: a guess only "passes" if it already is a valid, recently used token. The known digests
 * are cleared when the vault locks.
 *
 * <p>Thread-safe.
 */
public final class FailedAuthLimiter implements VaultLockListener {

    /** Failures allowed per window before requests are refused with 429. */
    public static final int MAX_FAILURES = 20;
    public static final Duration WINDOW = Duration.ofMinutes(1);
    static final Duration KNOWN_TTL = Duration.ofHours(24);
    static final int MAX_KNOWN = 16;

    private final LongSupplier clockMillis;
    private final long[] failures = new long[MAX_FAILURES]; // ring buffer of the last MAX_FAILURES failure times
    private int next;
    private int count;
    private final Map<String, Long> known = new LinkedHashMap<>(); // digest hex -> last successful verification

    public FailedAuthLimiter() {
        this(System::currentTimeMillis);
    }

    FailedAuthLimiter(LongSupplier clockMillis) {
        this.clockMillis = clockMillis;
    }

    /** {@code true} if at least {@value #MAX_FAILURES} failures happened within the last minute. */
    public synchronized boolean isTripped() {
        if (count < MAX_FAILURES) {
            return false;
        }
        long oldest = failures[next]; // ring is full: next slot holds the oldest entry
        return clockMillis.getAsLong() - oldest < WINDOW.toMillis();
    }

    /** Seconds until the window frees a slot (for {@code Retry-After}). */
    public synchronized long retryAfterSeconds() {
        if (count < MAX_FAILURES) {
            return 1;
        }
        long waitMs = WINDOW.toMillis() - (clockMillis.getAsLong() - failures[next]);
        return Math.max(1, (waitMs + 999) / 1000);
    }

    /** Records one failed (or refused) token check. */
    public synchronized void recordFailure() {
        failures[next] = clockMillis.getAsLong();
        next = (next + 1) % MAX_FAILURES;
        count = Math.min(MAX_FAILURES, count + 1);
    }

    /** Remembers the digest of a token that was just verified successfully. */
    public void rememberValid(CharSequence token) {
        String digest = digestHex(token);
        long now = clockMillis.getAsLong();
        synchronized (this) {
            known.remove(digest);
            known.put(digest, now);
            while (known.size() > MAX_KNOWN) {
                Iterator<String> it = known.keySet().iterator();
                it.next();
                it.remove();
            }
        }
    }

    /** {@code true} if the token was verified successfully within {@link #KNOWN_TTL}. */
    public boolean isKnownValid(CharSequence token) {
        if (!AgentTokens.isWellFormed(token)) {
            return false;
        }
        String digest = digestHex(token);
        long now = clockMillis.getAsLong();
        synchronized (this) {
            Long at = known.get(digest);
            return at != null && now - at < KNOWN_TTL.toMillis();
        }
    }

    /** Clears all state (also used by tests). */
    public synchronized void reset() {
        next = 0;
        count = 0;
        known.clear();
    }

    @Override
    public synchronized void onLock() {
        known.clear();
    }

    private static String digestHex(CharSequence token) {
        return HexFormat.of().formatHex(AgentTokens.digest(token));
    }
}
