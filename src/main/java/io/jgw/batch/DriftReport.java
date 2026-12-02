package io.jgw.batch;

import io.jgw.core.JobName;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * What changed in Jenkins since the runs of a batch were launched ({@link DriftCheck}), one entry per selected run.
 *
 * @param sourceBatch   the batch that is rerun
 * @param sourceStarted when it was launched
 * @param runs          one comparison per selected run, in the order of the selection
 */
public record DriftReport(long sourceBatch, Instant sourceStarted, List<DriftCheck.RunDrift> runs) {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    public DriftReport {
        Objects.requireNonNull(sourceStarted, "sourceStarted");
        runs = List.copyOf(runs);
    }

    /** {@code true} if every run is launched again exactly as before: no skip and no parameter change. */
    public boolean isEmpty() {
        return runs.stream().allMatch(DriftCheck.RunDrift::unchanged);
    }

    /** {@code true} if a value must be given before the batch can be launched. */
    public boolean blocksLaunch() {
        return runs.stream().anyMatch(DriftCheck.RunDrift::blocksLaunch);
    }

    /**
     * Number of changes: each parameter change counted once per job (runs of the same job share their definition),
     * plus each job that will be skipped.
     */
    public int changeCount() {
        Set<String> seen = new LinkedHashSet<>();
        for (DriftCheck.RunDrift r : runs) {
            if (r.fate().skipped()) {
                seen.add(r.job().fullName() + "\u0000fate");
            }
            for (DriftCheck.ParamChange c : r.changes()) {
                seen.add(r.job().fullName() + "\u0000" + c.name() + "\u0000" + c.kind());
            }
        }
        return seen.size();
    }

    /** The comparison of the run at {@code position} of the source batch. */
    public Optional<DriftCheck.RunDrift> run(int position) {
        return runs.stream().filter(r -> r.position() == position).findFirst();
    }

    /** The jobs with a change or a skip, in order, once each. */
    public List<JobName> changedJobs() {
        return runs.stream().filter(r -> !r.unchanged()).map(DriftCheck.RunDrift::job).distinct().toList();
    }

    /** "3 changes in Jenkins since batch #41 (2026-11-20 14:02 UTC)": the time in UTC, like every time in the UI. */
    public String summary() {
        int n = changeCount();
        return n + (n == 1 ? " change" : " changes") + " in Jenkins since batch #" + sourceBatch + " ("
                + TIME.format(sourceStarted.atZone(ZoneOffset.UTC)) + " UTC)";
    }
}
