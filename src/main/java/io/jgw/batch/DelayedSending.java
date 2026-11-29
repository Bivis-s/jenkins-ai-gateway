package io.jgw.batch;

import java.time.Instant;
import java.util.Optional;

/**
 * How many batches with a delay between runs are still being sent: launched, not finished, not stopped, with runs
 * waiting to be sent ({@link DelaySchedule#estimate}). A lock pauses them until the next unlock (H19); the UI says so
 * next to Lock and Sign out and after a lock. Read-only: it changes nothing in the store and never wakes a chain. A
 * batch that fails the integrity check is not counted (none of its waiting runs is sent).
 */
public final class DelayedSending {

    private DelayedSending() {
    }

    /**
     * The number of such batches, read from {@code store}.
     *
     * @throws BatchStoreUnavailableException when the store cannot be read
     */
    public static int count(BatchStore store, Instant now) {
        int n = 0;
        for (long number : store.unfinishedBatches()) {
            Optional<BatchStore.AuthenticatedBatch> read = store.authenticatedBatch(number);
            if (read.isPresent() && read.get().intact()
                    && DelaySchedule.estimate(read.get().batch(), read.get().runs(), now).isPresent()) {
                n++;
            }
        }
        return n;
    }
}
