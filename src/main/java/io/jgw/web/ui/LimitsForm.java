package io.jgw.web.ui;

import io.jgw.core.GatewayException;
import io.jgw.core.GatewaySettings;
import io.jgw.core.Limits;
import java.util.List;
import java.util.Map;
import java.util.function.ToLongFunction;

/**
 * The Settings screen's limits form in human-friendly units. Each {@link Row} maps one
 * {@link Limits} component (its name is also the form field and the vault's error field) to a display unit with
 * a fixed factor; bounds come from the {@code Limits} constants. Validation of the bounds stays in {@link Limits}.
 */
final class LimitsForm {

    /**
     * @param name   {@link Limits} component name = form field name
     * @param label  English label
     * @param unit   display unit
     * @param factor component value = form value x factor
     * @param min    minimum, in display units
     * @param max    maximum, in display units
     * @param def    default, in display units
     */
    record Row(String name, String label, String unit, long factor, long min, long max, long def,
               ToLongFunction<Limits> getter) {

        long value(Limits limits) {
            return getter.applyAsLong(limits) / factor;
        }
    }

    static final List<Row> ROWS = List.of(
            row("connectTimeoutSeconds", "Connect timeout to Jenkins", "s", 1,
                    Limits.MIN_CONNECT_TIMEOUT_SECONDS, Limits.MAX_CONNECT_TIMEOUT_SECONDS,
                    Limits.DEFAULT_CONNECT_TIMEOUT_SECONDS, Limits::connectTimeoutSeconds),
            row("operationTimeoutSeconds", "Operation timeout", "s", 1,
                    Limits.MIN_OPERATION_TIMEOUT_SECONDS, Limits.MAX_OPERATION_TIMEOUT_SECONDS,
                    Limits.DEFAULT_OPERATION_TIMEOUT_SECONDS, Limits::operationTimeoutSeconds),
            row("triggersPerHour", "Build triggers", "per hour", 1,
                    Limits.MIN_TRIGGERS_PER_HOUR, Limits.MAX_TRIGGERS_PER_HOUR, Limits.DEFAULT_TRIGGERS_PER_HOUR,
                    Limits::triggersPerHour),
            row("stopsPerHour", "Build stops", "per hour", 1,
                    Limits.MIN_STOPS_PER_HOUR, Limits.MAX_STOPS_PER_HOUR, Limits.DEFAULT_STOPS_PER_HOUR,
                    Limits::stopsPerHour),
            row("maxConcurrentOperations", "Concurrent operations", "", 1,
                    Limits.MIN_MAX_CONCURRENT_OPERATIONS, Limits.MAX_MAX_CONCURRENT_OPERATIONS,
                    Limits.DEFAULT_MAX_CONCURRENT_OPERATIONS, Limits::maxConcurrentOperations),
            row("maxConcurrentDownloads", "Concurrent artifact downloads", "", 1,
                    Limits.MIN_MAX_CONCURRENT_DOWNLOADS, Limits.MAX_MAX_CONCURRENT_DOWNLOADS,
                    Limits.DEFAULT_MAX_CONCURRENT_DOWNLOADS, Limits::maxConcurrentDownloads),
            row("logChunkBytes", "Log chunk per request", "KiB", Limits.KIB,
                    Limits.MIN_LOG_CHUNK_BYTES, Limits.MAX_LOG_CHUNK_BYTES, Limits.DEFAULT_LOG_CHUNK_BYTES,
                    Limits::logChunkBytes),
            row("logScanBytes", "Log scanned for grep / tailLines", "MiB", Limits.MIB,
                    Limits.MIN_LOG_SCAN_BYTES, Limits.MAX_LOG_SCAN_BYTES, Limits.DEFAULT_LOG_SCAN_BYTES,
                    Limits::logScanBytes),
            row("artifactMaxBytes", "Artifact size", "MiB", Limits.MIB,
                    Limits.MIN_ARTIFACT_MAX_BYTES, Limits.MAX_ARTIFACT_MAX_BYTES, Limits.DEFAULT_ARTIFACT_MAX_BYTES,
                    Limits::artifactMaxBytes),
            row("artifactDownloadTimeoutSeconds", "Artifact download time", "min", 60,
                    Limits.MIN_ARTIFACT_DOWNLOAD_TIMEOUT_SECONDS, Limits.MAX_ARTIFACT_DOWNLOAD_TIMEOUT_SECONDS,
                    Limits.DEFAULT_ARTIFACT_DOWNLOAD_TIMEOUT_SECONDS, Limits::artifactDownloadTimeoutSeconds),
            row("pageSize", "List page size", "items", 1,
                    Limits.MIN_PAGE_SIZE, Limits.MAX_PAGE_SIZE, Limits.DEFAULT_PAGE_SIZE, Limits::pageSize),
            row("maxBatchRuns", "Runs in one batch", "runs", 1,
                    Limits.MIN_MAX_BATCH_RUNS, Limits.MAX_MAX_BATCH_RUNS, Limits.DEFAULT_MAX_BATCH_RUNS,
                    Limits::maxBatchRuns),
            row("draftsPerToken", "Unlaunched agent drafts", "per token", 1,
                    Limits.MIN_DRAFTS_PER_TOKEN, Limits.MAX_DRAFTS_PER_TOKEN, Limits.DEFAULT_DRAFTS_PER_TOKEN,
                    Limits::draftsPerToken),
            row("archiveMaxBytes", "Batch archive size", "MiB", Limits.MIB,
                    Limits.MIN_ARCHIVE_MAX_BYTES, Limits.MAX_ARCHIVE_MAX_BYTES, Limits.DEFAULT_ARCHIVE_MAX_BYTES,
                    Limits::archiveMaxBytes),
            row("archiveDownloadTimeoutSeconds", "Batch archive download time", "min", 60,
                    Limits.MIN_ARCHIVE_DOWNLOAD_TIMEOUT_SECONDS, Limits.MAX_ARCHIVE_DOWNLOAD_TIMEOUT_SECONDS,
                    Limits.DEFAULT_ARCHIVE_DOWNLOAD_TIMEOUT_SECONDS, Limits::archiveDownloadTimeoutSeconds));

    /** The launch confirmation window ({@link GatewaySettings}) is saved with the limits form. */
    static final Row LAUNCH_WINDOW = new Row("launchConfirmWindowMinutes", "Launch confirmation window", "min", 1,
            GatewaySettings.MIN_LAUNCH_CONFIRM_WINDOW_MINUTES, GatewaySettings.MAX_LAUNCH_CONFIRM_WINDOW_MINUTES,
            GatewaySettings.DEFAULT_LAUNCH_CONFIRM_WINDOW_MINUTES, l -> 0);

    private LimitsForm() {
    }

    private static Row row(String name, String label, String unit, long factor, long min, long max, long def,
                           ToLongFunction<Limits> getter) {
        return new Row(name, label, unit, factor, min / factor, max / factor, def / factor, getter);
    }

    /**
     * Builds {@link Limits} from the submitted form values (display units).
     *
     * @throws GatewayException INVALID_ARGUMENT with the component name as field
     */
    static Limits parse(Map<String, String> form) {
        Map<String, Long> v = new java.util.HashMap<>();
        for (Row row : ROWS) {
            v.put(row.name(), value(form, row) * row.factor());
        }
        return new Limits(i(v, "connectTimeoutSeconds"), i(v, "operationTimeoutSeconds"), i(v, "triggersPerHour"),
                i(v, "stopsPerHour"), i(v, "maxConcurrentOperations"), i(v, "maxConcurrentDownloads"),
                i(v, "logChunkBytes"), v.get("logScanBytes"), v.get("artifactMaxBytes"),
                i(v, "artifactDownloadTimeoutSeconds"), i(v, "pageSize"), i(v, "maxBatchRuns"),
                i(v, "draftsPerToken"), v.get("archiveMaxBytes"), i(v, "archiveDownloadTimeoutSeconds"));
    }

    /**
     * The launch confirmation window in minutes from the submitted form.
     *
     * @throws GatewayException INVALID_ARGUMENT, field {@code launchConfirmWindowMinutes}
     */
    static int parseLaunchWindow(Map<String, String> form) {
        return (int) value(form, LAUNCH_WINDOW);
    }

    private static long value(Map<String, String> form, Row row) {
        String raw = form.get(row.name());
        long value;
        try {
            value = Long.parseLong(raw == null ? "" : raw.strip());
        } catch (NumberFormatException e) {
            throw GatewayException.invalidArgument(row.name(), row.label() + ": enter a whole number.");
        }
        if (value < row.min() || value > row.max()) {
            throw GatewayException.invalidArgument(row.name(), row.label() + " must be between " + row.min()
                    + " and " + row.max() + (row.unit().isEmpty() ? "" : " " + row.unit()) + ".");
        }
        return value;
    }

    private static int i(Map<String, Long> v, String name) {
        return Math.toIntExact(v.get(name));
    }
}
