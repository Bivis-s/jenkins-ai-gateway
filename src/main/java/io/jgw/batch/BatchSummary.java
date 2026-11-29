package io.jgw.batch;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The run summary of the Batches list, e.g. {@code 3 ✓ · 1 ✗ · 1 skipped}. */
public final class BatchSummary {

    private BatchSummary() {
    }

    /**
     * Succeeded runs ("✓"), failed ones (FAILURE and ERROR: "✗"), then the other statuses by name, in a fixed order;
     * statuses without runs are left out. Empty text for no runs.
     */
    public static String of(Map<RunStatus, Integer> counts) {
        if (counts == null || counts.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        int ok = counts.getOrDefault(RunStatus.SUCCESS, 0);
        int failed = counts.getOrDefault(RunStatus.FAILURE, 0) + counts.getOrDefault(RunStatus.ERROR, 0);
        if (ok > 0) {
            parts.add(ok + " ✓");
        }
        if (failed > 0) {
            parts.add(failed + " ✗");
        }
        add(parts, counts, RunStatus.UNSTABLE, "unstable");
        add(parts, counts, RunStatus.ABORTED, "aborted");
        add(parts, counts, RunStatus.NOT_BUILT, "not built");
        add(parts, counts, RunStatus.SKIPPED, "skipped");
        add(parts, counts, RunStatus.CANCELLED, "cancelled");
        add(parts, counts, RunStatus.UNKNOWN, "unknown");
        int active = counts.getOrDefault(RunStatus.PENDING, 0) + counts.getOrDefault(RunStatus.QUEUED, 0)
                + counts.getOrDefault(RunStatus.RUNNING, 0);
        if (active > 0) {
            parts.add(active + " running");
        }
        return String.join(" · ", parts);
    }

    /** {@link #of(Map)}, but the runs of a draft are counted as not launched (they are stored as PENDING). */
    public static String of(Map<RunStatus, Integer> counts, boolean draft) {
        if (!draft) {
            return of(counts);
        }
        int runs = counts == null ? 0 : counts.values().stream().mapToInt(Integer::intValue).sum();
        return runs == 0 ? "" : runs + " not launched";
    }

    private static void add(List<String> parts, Map<RunStatus, Integer> counts, RunStatus status, String label) {
        int n = counts.getOrDefault(status, 0);
        if (n > 0) {
            parts.add(n + " " + label);
        }
    }
}
