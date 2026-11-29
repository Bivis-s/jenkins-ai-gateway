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

    @Override
    public synchronized String toString() {
        return "JournalNotes[batch=" + batch + ", details=" + (details == null ? "none" : "set") + "]";
    }
}
