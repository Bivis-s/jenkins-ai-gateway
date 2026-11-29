package io.jgw.batch;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * What to put into a batch archive ({@link ArchiveService#write}): per run position, the console log and/or artifacts
 * by their exact Jenkins {@code relativePath}. Positions may name runs that Jenkins merged into an earlier run (they
 * share its folder) or runs without a build (listed as skipped). Paths are taken as they are: a path that is not in
 * Jenkins' own artifact list of that build is never requested and is listed as skipped.
 *
 * @param picks one entry per position (several entries for one position are combined)
 */
public record Selection(List<Pick> picks) {

    /** Files of one run. */
    public record Pick(int position, boolean log, List<String> artifacts) {
        public Pick {
            if (position < 1) {
                throw new IllegalArgumentException("positions are 1-based");
            }
            Objects.requireNonNull(artifacts, "artifacts");
            artifacts = List.copyOf(new LinkedHashSet<>(artifacts));
        }

        /** {@code true} if nothing of this run is selected. */
        public boolean isEmpty() {
            return !log && artifacts.isEmpty();
        }
    }

    public Selection {
        Objects.requireNonNull(picks, "picks");
        Map<Integer, Boolean> logs = new LinkedHashMap<>();
        Map<Integer, Set<String>> artifacts = new LinkedHashMap<>();
        for (Pick p : picks) {
            logs.merge(p.position(), p.log(), Boolean::logicalOr);
            artifacts.computeIfAbsent(p.position(), k -> new LinkedHashSet<>()).addAll(p.artifacts());
        }
        List<Pick> combined = new ArrayList<>();
        logs.forEach((position, log) -> combined.add(new Pick(position, log, List.copyOf(artifacts.get(position)))));
        picks = List.copyOf(combined);
    }

    /**
     * The same files from every given run: the console log if {@code logs}, and every path of {@code artifacts} that
     * the run's build has (the others are listed as skipped).
     */
    public static Selection uniform(boolean logs, Collection<String> artifacts, Collection<Integer> positions) {
        List<Pick> picks = new ArrayList<>();
        for (int p : new LinkedHashSet<>(positions)) {
            picks.add(new Pick(p, logs, List.copyOf(artifacts)));
        }
        return new Selection(picks);
    }

    /** {@code true} if no file is selected. */
    public boolean isEmpty() {
        return picks.stream().allMatch(Pick::isEmpty);
    }

    /** Number of selected files (logs plus artifact paths, per run). */
    public int fileCount() {
        return picks.stream().mapToInt(p -> (p.log() ? 1 : 0) + p.artifacts().size()).sum();
    }
}
