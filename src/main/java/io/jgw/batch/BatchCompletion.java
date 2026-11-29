package io.jgw.batch;

import io.jgw.core.GatewayException;
import io.jgw.core.JobName;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Ends a batch when every run is final (decision H9): the status is {@link BatchStatus#derive derived} from the batch
 * and its runs (ABORTED whenever a stop was requested), the finish time is stored once, and exactly one
 * {@value BatchJournal#FINISHED} record is written, by whichever caller (launcher or tracker) finished the batch.
 */
@Component
public class BatchCompletion {

    private static final Logger log = LoggerFactory.getLogger(BatchCompletion.class);

    private final BatchStore store;
    private final BatchJournal journal;
    private final Clock clock;

    @Autowired
    public BatchCompletion(BatchStore store, BatchJournal journal) {
        this(store, journal, Clock.systemUTC());
    }

    /** For tests: {@code journal} may be {@code null} (nothing is journaled). */
    BatchCompletion(BatchStore store, BatchJournal journal, Clock clock) {
        this.store = store;
        this.journal = journal;
        this.clock = clock;
    }

    /** The journal batch events go to, or {@code null} (tests): also used for the records of delayed sends. */
    BatchJournal journal() {
        return journal;
    }

    /**
     * Finishes the batch if it is launched, not finished and every (readable) run is final. A damaged run counts as
     * UNKNOWN, and so does a run missing from a batch that has fewer run rows than it should. Nothing happens while the
     * vault is locked (the batch is finished by the next tracking pass). Never throws.
     *
     * @return {@code true} if this call finished it
     */
    public boolean completeIfDone(long batch) {
        try {
            BatchRecord b = store.batch(batch).orElse(null);
            if (b == null || b.isDraft() || b.finished() != null) {
                return false;
            }
            List<RunRecord> runs = store.runs(batch);
            if (runs.isEmpty() || !runs.stream().allMatch(r -> r.status().terminal())) {
                return false;
            }
            BatchJournal.Integrity integrity = integrity(batch, runs);
            List<RunStatus> statuses = new java.util.ArrayList<>(runs.stream().map(RunRecord::status).toList());
            if (integrity.checked() && integrity.batchDamaged()) {
                statuses.add(RunStatus.UNKNOWN); // a run may be missing: the batch cannot count as a success
            }
            BatchStatus status = BatchStatus.derive(b, statuses);
            // the end of the last run (Jenkins' build end, or when the gateway saw it end), never before the launch
            Instant end = runs.stream().map(RunRecord::finished).filter(Objects::nonNull).max(Instant::compareTo)
                    .orElse(clock.instant());
            if (end.isBefore(b.started())) {
                end = b.started();
            }
            if (!store.finishBatch(batch, status, end)) {
                return false;
            }
            if (journal != null) {
                store.batch(batch).ifPresent(done -> journal.finished(done, runs, integrity));
            }
            return true;
        } catch (GatewayException e) {
            return false; // vault locked: finished by the next tracking pass after the unlock
        } catch (RuntimeException e) {
            log.warn("Batch #{} could not be finished ({}).", batch, e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Which runs of the batch authenticate, and their jobs, from one read (needs the batch key) for the journal
     * record: a run of {@code runs} that is not authenticated in that read, or is with another job, is damaged.
     */
    private BatchJournal.Integrity integrity(long batch, List<RunRecord> runs) {
        try {
            BatchStore.AuthenticatedBatch a = store.authenticatedBatch(batch).orElse(null);
            Map<Integer, JobName> genuine = new HashMap<>();
            if (a != null) {
                a.runs().forEach(r -> genuine.put(r.position(), r.job()));
            }
            Set<Integer> damaged = new HashSet<>();
            for (RunRecord r : runs) {
                if (!r.job().equals(genuine.get(r.position()))) {
                    damaged.add(r.position());
                    genuine.remove(r.position());
                }
            }
            return new BatchJournal.Integrity(true, !damaged.isEmpty() || a == null || !a.intact(), damaged, genuine);
        } catch (GatewayException e) {
            return BatchJournal.Integrity.UNCHECKED; // vault locked: no job name is journaled
        }
    }
}
