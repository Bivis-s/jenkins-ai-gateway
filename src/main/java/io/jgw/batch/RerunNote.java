package io.jgw.batch;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * What a rerun found and did, for its journal record: the source batch, the kind of rerun, and per change in Jenkins
 * (and per skipped run) what was done with it. Names and kinds only; the values themselves are in the launch part of
 * the record.
 *
 * @param sourceBatch the batch that was rerun
 * @param kind        the kind of rerun
 * @param resolutions one entry per change and per skipped run
 */
public record RerunNote(long sourceBatch, RerunKind kind, List<Resolution> resolutions) {

    /** The value of a changed parameter equals the value of the source run. */
    public static final String KEPT = "kept";
    /** The value equals the current Jenkins default. */
    public static final String DEFAULT_USED = "defaultUsed";
    /** Another value was given. */
    public static final String OVERRIDDEN = "overridden";
    /** The parameter no longer exists and is not sent. */
    public static final String NOT_SENT = "notSent";
    /** The run is skipped (job missing, disabled or not launchable). */
    public static final String SKIPPED = "skipped";
    /** The run was removed from the rerun on the form. */
    public static final String RUN_REMOVED = "runRemoved";

    public RerunNote {
        Objects.requireNonNull(kind, "kind");
        resolutions = List.copyOf(resolutions);
    }

    /**
     * One change and what was done with it.
     *
     * @param sourcePosition position of the run in the source batch
     * @param position       position in the new batch, or {@code null} if the run was removed
     * @param job            the job's full name
     * @param parameter      the parameter, or {@code null} for a skipped run
     * @param change         {@link DriftCheck.Kind#label()}, the {@link DriftCheck.Fate} name for a skipped run, or
     *                       {@code null} for a removed run
     * @param action         {@link #KEPT}, {@link #DEFAULT_USED}, {@link #OVERRIDDEN}, {@link #NOT_SENT},
     *                       {@link #SKIPPED} or {@link #RUN_REMOVED}
     */
    public record Resolution(int sourcePosition, Integer position, String job, String parameter, String change,
                             String action) {
    }

    /**
     * Builds the note.
     *
     * @param drift       the comparison of every selected run (the runs removed on the form included)
     * @param kind        the kind of rerun
     * @param newPosition new position per source position; runs that are not in the new batch are absent
     * @param sent        the values the new batch sends, by source position (empty for a skipped run)
     * @param removed     the runs removed on the form, job by source position (their comparison is not needed)
     */
    public static RerunNote of(DriftReport drift, RerunKind kind, Map<Integer, Integer> newPosition,
                               Map<Integer, Map<String, String>> sent, Map<Integer, String> removed) {
        List<Resolution> out = new ArrayList<>();
        for (DriftCheck.RunDrift r : drift.runs()) {
            Integer position = newPosition.get(r.position());
            String job = r.job().fullName();
            if (position == null) {
                continue; // not in the new batch: listed with the removed runs below
            }
            if (r.fate().skipped()) {
                out.add(new Resolution(r.position(), position, job, null, r.fate().name(), SKIPPED));
                for (DriftCheck.ParamChange c : r.changes()) {
                    out.add(new Resolution(r.position(), position, job, c.name(), c.kind().label(), SKIPPED));
                }
                continue;
            }
            Map<String, String> values = sent.getOrDefault(r.position(), Map.of());
            for (DriftCheck.ParamChange c : r.changes()) {
                out.add(new Resolution(r.position(), position, job, c.name(), c.kind().label(), action(c, values)));
            }
        }
        removed.forEach((p, job) -> out.add(new Resolution(p, null, job, null, null, RUN_REMOVED)));
        return new RerunNote(drift.sourceBatch(), kind, out);
    }

    private static String action(DriftCheck.ParamChange c, Map<String, String> values) {
        if (c.kind() == DriftCheck.Kind.REMOVED) {
            return NOT_SENT;
        }
        if (c.kind() == DriftCheck.Kind.UNSUPPORTED_ADDED) {
            return SKIPPED;
        }
        String v = values.get(c.name());
        if (v == null) {
            return NOT_SENT;
        }
        if (c.oldValue() != null && c.kind() != DriftCheck.Kind.ADDED && v.equals(c.oldValue())) {
            return KEPT;
        }
        if (v.equals(c.newDefault())) {
            return DEFAULT_USED;
        }
        return OVERRIDDEN;
    }
}
