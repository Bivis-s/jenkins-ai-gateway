package io.jgw.core;

import java.time.Duration;

/**
 * Protective limits (docs/reference.md). Only the administrator can change them (stored in the vault).
 * Immutable; every component is validated against its {@code MIN_*}/{@code MAX_*} bounds on construction.
 *
 * <p>Units are encoded in the component names (seconds, bytes, per hour) so that persistence formats stay
 * trivial. The JSON request body limits ({@link #JSON_BODY_MAX_BYTES}, {@link #JSON_MAX_DEPTH}) are fixed
 * constants, not administrator-editable.
 *
 * <p>Truncation caused by any limit must always be explicit to the agent: the {@code truncated} field of a
 * JSON response or the {@link GatewayHeaders#TRUNCATED} header.
 *
 * @param connectTimeoutSeconds        TCP/TLS connect timeout to Jenkins (default 5 s, 1..60 s)
 * @param operationTimeoutSeconds      timeout of one agent operation excluding explicit waits (default 30 s, 1..120 s)
 * @param triggersPerHour              {@code builds.trigger} calls per rolling hour (default 20, 1..200)
 * @param stopsPerHour                 {@code builds.stop} calls per rolling hour (default 10, 1..100)
 * @param maxConcurrentOperations      concurrently running agent operations (default 4, 1..16)
 * @param maxConcurrentDownloads       concurrently running artifact downloads (default 2, 1..4)
 * @param logChunkBytes                max log bytes returned by one {@code logs.get}/{@code stages.log} call
 *                                     (default 64 KiB, 1 KiB..1 MiB)
 * @param logScanBytes                 max log bytes read from Jenkins for {@code grep} and {@code tailLines}
 *                                     (default 20 MiB, 1 MiB..200 MiB)
 * @param artifactMaxBytes             max artifact size (default 2 GiB, 1 MiB..4 GiB)
 * @param artifactDownloadTimeoutSeconds max artifact transfer time (default 10 min, 1..60 min)
 * @param pageSize                     max items per list page; larger requested {@code limit}s are clamped
 *                                     (default 50, 1..500)
 * @param maxBatchRuns                 max runs in one batch, UI and agent (default 15, 1..50)
 * @param draftsPerToken               max unlaunched draft batches saved per agent token (default 20, 1..100)
 * @param archiveMaxBytes              max size of one batch archive (default 2 GiB, 1 MiB..16 GiB)
 * @param archiveDownloadTimeoutSeconds max transfer time of one batch archive (default 30 min, 1..120 min)
 */
public record Limits(
        int connectTimeoutSeconds,
        int operationTimeoutSeconds,
        int triggersPerHour,
        int stopsPerHour,
        int maxConcurrentOperations,
        int maxConcurrentDownloads,
        int logChunkBytes,
        long logScanBytes,
        long artifactMaxBytes,
        int artifactDownloadTimeoutSeconds,
        int pageSize,
        int maxBatchRuns,
        int draftsPerToken,
        long archiveMaxBytes,
        int archiveDownloadTimeoutSeconds) {

    public static final int KIB = 1024;
    public static final int MIB = 1024 * 1024;
    public static final long GIB = 1024L * 1024 * 1024;

    public static final int DEFAULT_CONNECT_TIMEOUT_SECONDS = 5, MIN_CONNECT_TIMEOUT_SECONDS = 1, MAX_CONNECT_TIMEOUT_SECONDS = 60;
    public static final int DEFAULT_OPERATION_TIMEOUT_SECONDS = 30, MIN_OPERATION_TIMEOUT_SECONDS = 1, MAX_OPERATION_TIMEOUT_SECONDS = 120;
    public static final int DEFAULT_TRIGGERS_PER_HOUR = 30, MIN_TRIGGERS_PER_HOUR = 1, MAX_TRIGGERS_PER_HOUR = 200;
    public static final int DEFAULT_STOPS_PER_HOUR = 30, MIN_STOPS_PER_HOUR = 1, MAX_STOPS_PER_HOUR = 100;
    public static final int DEFAULT_MAX_CONCURRENT_OPERATIONS = 4, MIN_MAX_CONCURRENT_OPERATIONS = 1, MAX_MAX_CONCURRENT_OPERATIONS = 16;
    public static final int DEFAULT_MAX_CONCURRENT_DOWNLOADS = 2, MIN_MAX_CONCURRENT_DOWNLOADS = 1, MAX_MAX_CONCURRENT_DOWNLOADS = 4;
    public static final int DEFAULT_LOG_CHUNK_BYTES = 64 * KIB, MIN_LOG_CHUNK_BYTES = KIB, MAX_LOG_CHUNK_BYTES = MIB;
    public static final long DEFAULT_LOG_SCAN_BYTES = 20L * MIB, MIN_LOG_SCAN_BYTES = MIB, MAX_LOG_SCAN_BYTES = 200L * MIB;
    public static final long DEFAULT_ARTIFACT_MAX_BYTES = 2 * GIB, MIN_ARTIFACT_MAX_BYTES = MIB, MAX_ARTIFACT_MAX_BYTES = 4 * GIB;
    public static final int DEFAULT_ARTIFACT_DOWNLOAD_TIMEOUT_SECONDS = 600, MIN_ARTIFACT_DOWNLOAD_TIMEOUT_SECONDS = 60,
            MAX_ARTIFACT_DOWNLOAD_TIMEOUT_SECONDS = 3600;
    public static final int DEFAULT_PAGE_SIZE = 50, MIN_PAGE_SIZE = 1, MAX_PAGE_SIZE = 500;
    public static final int DEFAULT_MAX_BATCH_RUNS = 15, MIN_MAX_BATCH_RUNS = 1, MAX_MAX_BATCH_RUNS = 50;
    public static final int DEFAULT_DRAFTS_PER_TOKEN = 20, MIN_DRAFTS_PER_TOKEN = 1, MAX_DRAFTS_PER_TOKEN = 100;
    public static final long DEFAULT_ARCHIVE_MAX_BYTES = 2 * GIB, MIN_ARCHIVE_MAX_BYTES = MIB, MAX_ARCHIVE_MAX_BYTES = 16 * GIB;
    public static final int DEFAULT_ARCHIVE_DOWNLOAD_TIMEOUT_SECONDS = 1800, MIN_ARCHIVE_DOWNLOAD_TIMEOUT_SECONDS = 60,
            MAX_ARCHIVE_DOWNLOAD_TIMEOUT_SECONDS = 7200;

    /** Fixed: maximum JSON request body size (64 KiB). */
    public static final int JSON_BODY_MAX_BYTES = 64 * KIB;
    /** Fixed: maximum JSON nesting depth of a request body. */
    public static final int JSON_MAX_DEPTH = 16;
    /** Fixed: lines longer than this are cut in returned logs, with a marker (logs.get). */
    public static final int LOG_MAX_LINE_CHARS = 4000;
    /** Fixed: maximum length of one trigger parameter value. */
    public static final int TRIGGER_PARAMETER_MAX_LENGTH = 4096;

    /**
     * @throws GatewayException {@link ErrorCode#INVALID_ARGUMENT}, field = component name, if out of bounds
     */
    public Limits {
        check("connectTimeoutSeconds", connectTimeoutSeconds, MIN_CONNECT_TIMEOUT_SECONDS, MAX_CONNECT_TIMEOUT_SECONDS);
        check("operationTimeoutSeconds", operationTimeoutSeconds, MIN_OPERATION_TIMEOUT_SECONDS, MAX_OPERATION_TIMEOUT_SECONDS);
        check("triggersPerHour", triggersPerHour, MIN_TRIGGERS_PER_HOUR, MAX_TRIGGERS_PER_HOUR);
        check("stopsPerHour", stopsPerHour, MIN_STOPS_PER_HOUR, MAX_STOPS_PER_HOUR);
        check("maxConcurrentOperations", maxConcurrentOperations, MIN_MAX_CONCURRENT_OPERATIONS, MAX_MAX_CONCURRENT_OPERATIONS);
        check("maxConcurrentDownloads", maxConcurrentDownloads, MIN_MAX_CONCURRENT_DOWNLOADS, MAX_MAX_CONCURRENT_DOWNLOADS);
        check("logChunkBytes", logChunkBytes, MIN_LOG_CHUNK_BYTES, MAX_LOG_CHUNK_BYTES);
        check("logScanBytes", logScanBytes, MIN_LOG_SCAN_BYTES, MAX_LOG_SCAN_BYTES);
        check("artifactMaxBytes", artifactMaxBytes, MIN_ARTIFACT_MAX_BYTES, MAX_ARTIFACT_MAX_BYTES);
        check("artifactDownloadTimeoutSeconds", artifactDownloadTimeoutSeconds,
                MIN_ARTIFACT_DOWNLOAD_TIMEOUT_SECONDS, MAX_ARTIFACT_DOWNLOAD_TIMEOUT_SECONDS);
        check("pageSize", pageSize, MIN_PAGE_SIZE, MAX_PAGE_SIZE);
        check("maxBatchRuns", maxBatchRuns, MIN_MAX_BATCH_RUNS, MAX_MAX_BATCH_RUNS);
        check("draftsPerToken", draftsPerToken, MIN_DRAFTS_PER_TOKEN, MAX_DRAFTS_PER_TOKEN);
        check("archiveMaxBytes", archiveMaxBytes, MIN_ARCHIVE_MAX_BYTES, MAX_ARCHIVE_MAX_BYTES);
        check("archiveDownloadTimeoutSeconds", archiveDownloadTimeoutSeconds,
                MIN_ARCHIVE_DOWNLOAD_TIMEOUT_SECONDS, MAX_ARCHIVE_DOWNLOAD_TIMEOUT_SECONDS);
        if (maxConcurrentDownloads > maxConcurrentOperations) {
            throw GatewayException.invalidArgument("maxConcurrentDownloads",
                    "maxConcurrentDownloads must not exceed maxConcurrentOperations.");
        }
    }

    /**
     * The protective limits with the batch limits ({@link #maxBatchRuns}, {@link #draftsPerToken},
     * {@link #archiveMaxBytes}, {@link #archiveDownloadTimeoutSeconds}) at their defaults.
     *
     * @throws GatewayException {@link ErrorCode#INVALID_ARGUMENT}, field = component name, if out of bounds
     */
    public Limits(int connectTimeoutSeconds, int operationTimeoutSeconds, int triggersPerHour, int stopsPerHour,
                  int maxConcurrentOperations, int maxConcurrentDownloads, int logChunkBytes, long logScanBytes,
                  long artifactMaxBytes, int artifactDownloadTimeoutSeconds, int pageSize) {
        this(connectTimeoutSeconds, operationTimeoutSeconds, triggersPerHour, stopsPerHour, maxConcurrentOperations,
                maxConcurrentDownloads, logChunkBytes, logScanBytes, artifactMaxBytes, artifactDownloadTimeoutSeconds,
                pageSize, DEFAULT_MAX_BATCH_RUNS, DEFAULT_DRAFTS_PER_TOKEN, DEFAULT_ARCHIVE_MAX_BYTES,
                DEFAULT_ARCHIVE_DOWNLOAD_TIMEOUT_SECONDS);
    }

    /** The defaults of the protective limits and of the batch limits. */
    public static Limits defaults() {
        return new Limits(DEFAULT_CONNECT_TIMEOUT_SECONDS, DEFAULT_OPERATION_TIMEOUT_SECONDS, DEFAULT_TRIGGERS_PER_HOUR,
                DEFAULT_STOPS_PER_HOUR, DEFAULT_MAX_CONCURRENT_OPERATIONS, DEFAULT_MAX_CONCURRENT_DOWNLOADS,
                DEFAULT_LOG_CHUNK_BYTES, DEFAULT_LOG_SCAN_BYTES, DEFAULT_ARTIFACT_MAX_BYTES,
                DEFAULT_ARTIFACT_DOWNLOAD_TIMEOUT_SECONDS, DEFAULT_PAGE_SIZE, DEFAULT_MAX_BATCH_RUNS,
                DEFAULT_DRAFTS_PER_TOKEN, DEFAULT_ARCHIVE_MAX_BYTES, DEFAULT_ARCHIVE_DOWNLOAD_TIMEOUT_SECONDS);
    }

    public Duration connectTimeout() {
        return Duration.ofSeconds(connectTimeoutSeconds);
    }

    public Duration operationTimeout() {
        return Duration.ofSeconds(operationTimeoutSeconds);
    }

    public Duration artifactDownloadTimeout() {
        return Duration.ofSeconds(artifactDownloadTimeoutSeconds);
    }

    public Duration archiveDownloadTimeout() {
        return Duration.ofSeconds(archiveDownloadTimeoutSeconds);
    }

    /** Clamps a requested page size to {@code 1..pageSize}. */
    public int clampPageSize(long requested) {
        return (int) Math.max(1, Math.min(requested, pageSize));
    }

    private static void check(String field, long value, long min, long max) {
        if (value < min || value > max) {
            throw GatewayException.invalidArgument(field, field + " must be between " + min + " and " + max + ".");
        }
    }
}
