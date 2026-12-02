package io.jgw.core;

import java.util.Optional;
import java.util.OptionalLong;

/**
 * Facts a handler adds to the single journal record of its call: the batch number it worked on and the event
 * details (for example the launch document of a batch). Thread-safe: a launch may finish on another thread.
 */
public final class JournalNotes {

    private Long batch;
    private JournalEntry.Sensitive details;
    private int secretHits;

    /** Records the batch number of this call. */
    public synchronized void batch(long number) {
        this.batch = number;
    }

    public synchronized OptionalLong batch() {
        return batch == null ? OptionalLong.empty() : OptionalLong.of(batch);
    }

    /** Records the event details (replaces earlier ones). */
    public synchronized void details(JournalEntry.Sensitive details) {
        this.details = details;
    }

    public synchronized Optional<JournalEntry.Sensitive> details() {
        return Optional.ofNullable(details);
    }

    /**
     * Records that the secret scanner withheld something inside a response that was still delivered (a file left out
     * of an archive): the caller counts each like a withheld response (decision C16).
     */
    public synchronized void secretHits(int count) {
        if (count > 0) {
            secretHits = Math.addExact(secretHits, count);
        }
    }

    /** Returns the recorded hits and forgets them, so that each is counted once. */
    public synchronized int takeSecretHits() {
        int n = secretHits;
        secretHits = 0;
        return n;
    }

    @Override
    public synchronized String toString() {
        return "JournalNotes[batch=" + batch + ", details=" + (details == null ? "none" : "set") + "]";
    }
}
