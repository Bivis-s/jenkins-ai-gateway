package io.jgw.web.api;

import io.jgw.core.OperationCatalog;
import io.jgw.core.VaultLockListener;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Limits how often one agent token can make the secret scanner withhold a response. Each hit is a yes/no answer to
 * "did this upstream text contain a gateway secret"; an agent that controls a build log could otherwise print
 * guesses and narrow down a weak stored credential by bisection. After {@value #MAX_HITS} hits within
 * {@link #WINDOW} the token is refused ({@code RATE_LIMITED}) for every operation (all of them can return upstream
 * text) until the oldest of those hits is older than the window. Help and status stay available.
 *
 * <p>In memory, per agent token id, at most {@value #MAX_TRACKED_TOKENS} tokens tracked; cleared when the vault
 * locks (the next unlock starts with a clean slate, as all other limiters do). Thread-safe.
 */
public final class SecretHitLimiter implements VaultLockListener {

    public static final int MAX_HITS = 5;
    public static final Duration WINDOW = Duration.ofHours(1);
    static final int MAX_TRACKED_TOKENS = 1024;

    private final LongSupplier clockMillis;
    private final Map<String, Deque<Long>> hits = new LinkedHashMap<>(16, 0.75f, true);

    public SecretHitLimiter() {
        this(System::currentTimeMillis);
    }

    SecretHitLimiter(LongSupplier clockMillis) {
        this.clockMillis = clockMillis;
    }

    /** Records one scanner hit of the token. */
    public synchronized void record(String tokenId) {
        long now = clockMillis.getAsLong();
        Deque<Long> d = hits.computeIfAbsent(tokenId, k -> new ArrayDeque<>());
        prune(d, now);
        d.addLast(now);
        while (d.size() > MAX_HITS) {
            d.pollFirst();
        }
        Iterator<String> it = hits.keySet().iterator();
        while (hits.size() > MAX_TRACKED_TOKENS && it.hasNext()) {
            it.next();
            it.remove();
        }
    }

    /**
     * Throws {@code RATE_LIMITED} if the token had {@value #MAX_HITS} scanner hits within the window.
     *
     * @throws ApiRefusal {@link io.jgw.core.ErrorCode#RATE_LIMITED} with {@code Retry-After}
     */
    public synchronized void check(String tokenId) {
        Deque<Long> d = hits.get(tokenId);
        if (d == null) {
            return;
        }
        long now = clockMillis.getAsLong();
        prune(d, now);
        if (d.isEmpty()) {
            hits.remove(tokenId);
            return;
        }
        if (d.size() >= MAX_HITS) {
            long retry = (WINDOW.toMillis() - (now - d.peekFirst()) + 999) / 1000;
            throw ApiRefusal.rateLimited("Too many responses of this agent token were withheld by the gateway; "
                            + "operations are paused for this token.",
                    "Contact the administrator; do not retry in a loop. GET " + OperationCatalog.API_PREFIX
                            + "/status still works.", retry);
        }
    }

    /** Clears everything (tests). */
    public synchronized void reset() {
        hits.clear();
    }

    @Override
    public void onLock() {
        reset();
    }

    private static void prune(Deque<Long> d, long now) {
        while (!d.isEmpty() && now - d.peekFirst() >= WINDOW.toMillis()) {
            d.pollFirst();
        }
    }
}
