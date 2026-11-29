package io.jgw.batch;

import io.jgw.core.JobKind;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * The stage grid of a batch page, built from stored runs only (no Jenkins request): one row per run, one column per
 * stage name (the union of the stage names of all runs in order of first appearance, at most {@value #MAX_COLUMNS}).
 * A run without a stage of that name has an empty cell. Freestyle runs have no stages: a running freestyle build
 * gets a progress value against Jenkins' estimated duration, flagged slow by the same {@link SlowStageRule}, and a
 * finished one a note ({@link Row#noStagesNote()}).
 *
 * @param columns     stage names
 * @param rows        one per run, in position order
 * @param moreColumns {@code true} if stage names beyond {@value #MAX_COLUMNS} were left out
 */
public record BatchGrid(List<String> columns, List<Row> rows, boolean moreColumns) {

    /** Most stage columns shown. */
    public static final int MAX_COLUMNS = 60;

    public BatchGrid {
        columns = List.copyOf(columns);
        rows = List.copyOf(rows);
    }

    /**
     * One run.
     *
     * @param run             the stored run
     * @param cells           one per column; {@code null} where the run has no such stage
     * @param durationMs      run time (start to end, or to now while running), or {@code null} before the start
     * @param waitingMs       time in the queue while QUEUED, or {@code null}
     * @param progressPercent progress of a running freestyle build against the estimate (0-100), or {@code null}
     * @param slow            a running freestyle build exceeds its estimate by the slow rule
     * @param mergedLabel     "merged by Jenkins with run 1", or {@code null}
     */
    public record Row(RunRecord run, List<StageCell> cells, Long durationMs, Long waitingMs, Integer progressPercent,
                      boolean slow, String mergedLabel) {

        public Row {
            cells = Collections.unmodifiableList(new ArrayList<>(cells));
        }

        /** {@code true} if the run shows a stage grid (and not a note or progress bar across the stage columns). */
        public boolean hasStages() {
            return cells.stream().anyMatch(Objects::nonNull);
        }

        /**
         * The note shown across the stage columns of a finished run with a build but no stages and no reason:
         * "No stages (freestyle job)" when the stored job kind is freestyle, otherwise "No stages reported by Jenkins"
         * (kind unknown, or a pipeline whose stages could not be read). {@code null} in every other case (queued and
         * running rows show the queue reason or the progress bar, a run with a reason shows the reason).
         */
        public String noStagesNote() {
            if (hasStages() || run.reason() != null || run.build() == null || !run.status().terminal()) {
                return null;
            }
            return run.kind() == JobKind.FREESTYLE ? "No stages (freestyle job)" : "No stages reported by Jenkins";
        }
    }

    /** Builds the grid of {@code runs} at time {@code now}. */
    public static BatchGrid of(List<RunRecord> runs, Instant now) {
        Set<String> names = new LinkedHashSet<>();
        boolean more = false;
        for (RunRecord r : runs) {
            for (StageCell s : r.stages()) {
                if (names.contains(s.name())) {
                    continue;
                }
                if (names.size() >= MAX_COLUMNS) {
                    more = true;
                } else {
                    names.add(s.name());
                }
            }
        }
        List<String> columns = List.copyOf(names);
        List<Row> rows = new ArrayList<>();
        for (RunRecord r : runs) {
            List<StageCell> cells = new ArrayList<>();
            for (String c : columns) {
                cells.add(r.stages().stream().filter(s -> s.name().equals(c)).findFirst().orElse(null));
            }
            Long duration = r.started() == null ? null
                    : nonNegative(Duration.between(r.started(), r.finished() != null ? r.finished() : now));
            Long waiting = r.status() == RunStatus.QUEUED && r.queued() != null
                    ? nonNegative(Duration.between(r.queued(), now)) : null;
            Integer progress = null;
            boolean slow = false;
            if (r.status() == RunStatus.RUNNING && r.kind() != JobKind.PIPELINE && r.stages().isEmpty()
                    && duration != null && r.estimatedMs() != null && r.estimatedMs() > 0) {
                progress = (int) Math.min(100, duration * 100 / r.estimatedMs());
                slow = SlowStageRule.isSlowAgainst(duration, r.estimatedMs());
            }
            String merged = r.mergedWith() == null ? null : "merged by Jenkins with run " + r.mergedWith();
            rows.add(new Row(r, cells, duration, waiting, progress, slow, merged));
        }
        return new BatchGrid(columns, rows, more);
    }

    private static long nonNegative(Duration d) {
        return Math.max(0, d.toMillis());
    }
}
