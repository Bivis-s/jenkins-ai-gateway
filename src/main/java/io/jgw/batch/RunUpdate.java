package io.jgw.batch;

import io.jgw.core.JobKind;
import io.jgw.core.TestSummary;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * New state of the mutable columns of one run, for {@link BatchStore#updateRun}. The job, the values, the
 * {@code sent} flag and its send time are not part of it: they never change after insertion (the flag and the time
 * only through {@link BatchStore#markSending}). Start from the current state with {@link RunRecord#update()}.
 */
public record RunUpdate(long batch, int position, JobKind kind, RunStatus status, Long queueId, Integer build,
                        Integer mergedWith, String reason, String queueWhy, Instant queued, Instant started,
                        Instant finished, Long estimatedMs, TestSummary tests, List<StageCell> stages,
                        boolean cancelSent, boolean stopSent, boolean buildGone) {

    public RunUpdate {
        Objects.requireNonNull(status, "status");
        stages = stages == null ? List.of() : List.copyOf(stages);
    }

    static Builder from(RunRecord r) {
        return new Builder(r);
    }

    /** Mutable builder; every setter returns {@code this}. */
    public static final class Builder {
        private final long batch;
        private final int position;
        private JobKind kind;
        private RunStatus status;
        private Long queueId;
        private Integer build;
        private Integer mergedWith;
        private String reason;
        private String queueWhy;
        private Instant queued;
        private Instant started;
        private Instant finished;
        private Long estimatedMs;
        private TestSummary tests;
        private List<StageCell> stages;
        private boolean cancelSent;
        private boolean stopSent;
        private boolean buildGone;

        private Builder(RunRecord r) {
            batch = r.batch();
            position = r.position();
            kind = r.kind();
            status = r.status();
            queueId = r.queueId();
            build = r.build();
            mergedWith = r.mergedWith();
            reason = r.reason();
            queueWhy = r.queueWhy();
            queued = r.queued();
            started = r.started();
            finished = r.finished();
            estimatedMs = r.estimatedMs();
            tests = r.tests();
            stages = r.stages();
            cancelSent = r.cancelSent();
            stopSent = r.stopSent();
            buildGone = r.buildGone();
        }

        public Builder kind(JobKind v) {
            kind = v;
            return this;
        }

        public Builder status(RunStatus v) {
            status = v;
            return this;
        }

        public Builder queueId(Long v) {
            queueId = v;
            return this;
        }

        public Builder build(Integer v) {
            build = v;
            return this;
        }

        public Builder mergedWith(Integer v) {
            mergedWith = v;
            return this;
        }

        public Builder reason(String v) {
            reason = v;
            return this;
        }

        public Builder queueWhy(String v) {
            queueWhy = v;
            return this;
        }

        public Builder queued(Instant v) {
            queued = v;
            return this;
        }

        public Builder started(Instant v) {
            started = v;
            return this;
        }

        public Builder finished(Instant v) {
            finished = v;
            return this;
        }

        public Builder estimatedMs(Long v) {
            estimatedMs = v;
            return this;
        }

        public Builder tests(TestSummary v) {
            tests = v;
            return this;
        }

        public Builder stages(List<StageCell> v) {
            stages = v;
            return this;
        }

        public Builder cancelSent(boolean v) {
            cancelSent = v;
            return this;
        }

        public Builder stopSent(boolean v) {
            stopSent = v;
            return this;
        }

        public Builder buildGone(boolean v) {
            buildGone = v;
            return this;
        }

        public RunUpdate build() {
            return new RunUpdate(batch, position, kind, status, queueId, build, mergedWith, reason, queueWhy, queued,
                    started, finished, estimatedMs, tests, stages, cancelSent, stopSent, buildGone);
        }
    }
}
