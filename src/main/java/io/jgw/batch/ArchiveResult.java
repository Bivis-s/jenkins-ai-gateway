package io.jgw.batch;

import io.jgw.core.ErrorCode;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

/**
 * What one archive download produced, for the journal: files written (logs and artifacts, not the manifest), their
 * bytes before compression, the skipped files counted by reason, and whether the download was aborted (then the
 * connection was cut, the archive is incomplete and has no manifest).
 *
 * @param files       files written completely
 * @param bytes       bytes of those files (uncompressed)
 * @param skipped     skipped files by reason
 * @param aborted     whether the download was aborted
 * @param abortCode   why, as an error code ({@code LIMIT_EXCEEDED}, {@code TIMEOUT}, {@code UPSTREAM_ERROR}, ...), or
 *                    {@code null}
 * @param abortReason a short safe text, or {@code null}
 */
public record ArchiveResult(int files, long bytes, Map<SkipReason, Integer> skipped, boolean aborted,
                            ErrorCode abortCode, String abortReason) {

    /** Why a selected file is not in the archive; the label is what {@code manifest.txt} says. */
    public enum SkipReason {
        NO_BUILD("no build in Jenkins"),
        GONE("no longer in Jenkins"),
        NOT_IN_BUILD("not an artifact of this build"),
        ARTIFACT_LIMIT("artifact size limit"),
        ARCHIVE_LIMIT("archive size limit"),
        SECRET("secret detected"),
        UNSAFE_PATH("unsafe path"),
        ERROR("error"),
        /** An agent's archive while {@code logs.get} is disabled. */
        LOGS_DISABLED("logs.get is disabled for the agent"),
        /** An agent's archive while {@code artifacts.download} is disabled. */
        ARTIFACTS_DISABLED("artifacts.download is disabled for the agent");

        private final String label;

        SkipReason(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    public ArchiveResult {
        Objects.requireNonNull(skipped, "skipped");
        EnumMap<SkipReason, Integer> copy = new EnumMap<>(SkipReason.class);
        copy.putAll(skipped);
        skipped = Collections.unmodifiableMap(copy);
    }

    /** What {@link #abortReason()} says when a log contained a secret only in the second read (D9). */
    public static final String SECRET_ABORT_REASON = "A log changed between the two reads and contained a secret.";

    /**
     * How often the secret scanner withheld something in this download: every file left out for a secret, and the
     * abort for a secret in the second read. An agent's download counts each like a withheld response (C16).
     */
    public int secretHits() {
        return skipped.getOrDefault(SkipReason.SECRET, 0) + (aborted && SECRET_ABORT_REASON.equals(abortReason) ? 1 : 0);
    }

    /** Number of skipped files. */
    public int skippedCount() {
        return skipped.values().stream().mapToInt(Integer::intValue).sum();
    }
}
