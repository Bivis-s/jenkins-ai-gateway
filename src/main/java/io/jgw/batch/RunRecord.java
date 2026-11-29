package io.jgw.batch;

import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.TestSummary;
import java.time.Instant;
import java.util.List;

/**
 * One run of a batch as stored, without its parameter values ({@link BatchStore#values}).
 *
 * @param batch       batch number
 * @param position    1-based position in the batch
 * @param job         the job (validated when read)
 * @param kind        job kind at launch time, or {@code null} when not known yet
 * @param status      run status
 * @param sent        whether the trigger POST was (or may have been) sent; never reset
 * @param queueId     Jenkins queue item id from the gateway's own POST, or {@code null}
 * @param build       build number, or {@code null}
 * @param mergedWith  position of the run that owns the same queue item (Jenkins merged them), or {@code null}
 * @param reason      skip reason or error text, or {@code null}
 * @param queueWhy    Jenkins' explanation why the item waits in the queue, or {@code null}
 * @param queued      when the item was queued, or {@code null}
 * @param started     build start, or {@code null}
 * @param finished    when the run became terminal, or {@code null}
 * @param estimatedMs Jenkins' estimated build duration, or {@code null}
 * @param tests       test counts, or {@code null}
 * @param stages      last stage snapshot (empty when none)
 * @param cancelSent  whether the queue item cancel POST was sent
 * @param stopSent    whether the build stop POST was sent
 * @param buildGone   whether Jenkins answered 404 for the build
 * @param sentAt      when the trigger POST was (or may have been) sent, recorded with the {@code sent} mark
 *                    ({@link BatchStore#markSending(long, int, Instant)}); {@code null} if never sent, if sent before
 *                    {@code batches.db} version 4, or for a damaged run; never reset
 */
public record RunRecord(long batch, int position, JobName job, JobKind kind, RunStatus status, boolean sent,
                        Long queueId, Integer build, Integer mergedWith, String reason, String queueWhy,
                        Instant queued, Instant started, Instant finished, Long estimatedMs, TestSummary tests,
                        List<StageCell> stages, boolean cancelSent, boolean stopSent, boolean buildGone,
                        Instant sentAt) {

    public RunRecord {
        stages = stages == null ? List.of() : List.copyOf(stages);
    }

    /** A run without a recorded send time. */
    public RunRecord(long batch, int position, JobName job, JobKind kind, RunStatus status, boolean sent,
                     Long queueId, Integer build, Integer mergedWith, String reason, String queueWhy,
                     Instant queued, Instant started, Instant finished, Long estimatedMs, TestSummary tests,
                     List<StageCell> stages, boolean cancelSent, boolean stopSent, boolean buildGone) {
        this(batch, position, job, kind, status, sent, queueId, build, mergedWith, reason, queueWhy, queued, started,
                finished, estimatedMs, tests, stages, cancelSent, stopSent, buildGone, null);
    }

    /** {@code true} if Jenkins merged this run into the queue item of an earlier run of the same batch. */
    public boolean merged() {
        return mergedWith != null;
    }

    /** A builder for {@link BatchStore#updateRun} that starts from this run's current state. */
    public RunUpdate.Builder update() {
        return RunUpdate.from(this);
    }
}
