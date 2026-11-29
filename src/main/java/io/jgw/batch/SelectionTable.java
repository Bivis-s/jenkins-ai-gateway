package io.jgw.batch;

import io.jgw.core.JobName;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * The selection table of an archive download ({@link ArchiveService#table}): one column per run that owns a build
 * (runs Jenkins merged into it are listed with it), one row per file: the console log and every artifact
 * {@code relativePath} that at least one run has (sorted). No file sizes (decision D10).
 *
 * @param batch       the batch
 * @param columns     the runs, in position order
 * @param paths       artifact rows, sorted
 * @param fingerprint identifies {@code paths}: a form that refers to rows by index is valid only for the same list
 * @param source      the one read of the batch the table was built from; the archive of this table is written from
 *                    it ({@link ArchiveService#write(SelectionTable, Selection, java.io.OutputStream,
 *                    ArchiveService.DownloadSlot)}), so it asks Jenkins about the jobs the table shows
 */
public record SelectionTable(BatchRecord batch, List<Column> columns, List<String> paths, String fingerprint,
                             BatchStore.AuthenticatedBatch source) {

    /** Whether files of a run can be selected. */
    public enum State {
        /** The run has a build in Jenkins (also while it runs: the log so far is downloaded). */
        AVAILABLE,
        /** The run never got a build (skipped, cancelled, error, still queued, ...). */
        NO_BUILD,
        /** Jenkins answered 404 for the build. */
        GONE
    }

    /**
     * One run.
     *
     * @param position        the run's position
     * @param mergedPositions positions of the runs Jenkins merged into this one (same build, same folder)
     * @param job             the job
     * @param build           the build number, or {@code null}
     * @param status          the run's status
     * @param state           whether its files can be selected
     * @param artifacts       the build's artifact paths (empty unless available and listed)
     * @param artifactsListed {@code false} if Jenkins' artifact list could not be read (only the log can be selected)
     */
    public record Column(int position, List<Integer> mergedPositions, JobName job, Integer build, RunStatus status,
                         State state, Set<String> artifacts, boolean artifactsListed) {

        public Column {
            mergedPositions = List.copyOf(mergedPositions);
            artifacts = Set.copyOf(artifacts);
        }

        public boolean available() {
            return state == State.AVAILABLE;
        }

        /** {@code true} if this run's build has the artifact. */
        public boolean has(String path) {
            return artifacts.contains(path);
        }

        /** {@code true} while the build may still write to its log. */
        public boolean running() {
            return !status.terminal();
        }
    }

    public SelectionTable {
        Objects.requireNonNull(batch, "batch");
        Objects.requireNonNull(source, "source");
        columns = List.copyOf(columns);
        paths = List.copyOf(paths);
    }

    /** {@code true} if at least one run has a build whose files can be selected. */
    public boolean hasAvailable() {
        return columns.stream().anyMatch(Column::available);
    }

    /** The column of a position (an owner run), or {@code null}. */
    public Column column(int position) {
        return columns.stream().filter(c -> c.position() == position).findFirst().orElse(null);
    }

    /** A short hash of the artifact row list. */
    public static String fingerprint(List<String> paths) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (String p : paths) {
                md.update(p.getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0);
            }
            return HexFormat.of().formatHex(md.digest(), 0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
