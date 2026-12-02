package io.jgw.web.ui;

import io.jgw.core.GatewayException;
import io.jgw.core.GatewaySettings;
import io.jgw.core.Limits;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.ToLongFunction;

/**
 * The Settings screen's limits form in human-friendly units. Each {@link Row} maps one
 * {@link Limits} component (its name is also the form field and the vault's error field) to a display unit with
 * a fixed factor; bounds come from the {@code Limits} constants. Validation of the bounds stays in {@link Limits}.
 * Every row also carries its scope and its "?" help text (AGENTS.md section 8), so the template only renders them.
 */
final class LimitsForm {

    /** What a limit applies to: agent calls ({@code /api/**}), the administrator's work in the web UI, or both. */
    enum Scope {
        AGENT(true, false), UI(false, true), BOTH(true, true);

        private final boolean agent;
        private final boolean ui;

        Scope(boolean agent, boolean ui) {
            this.agent = agent;
            this.ui = ui;
        }

        /** {@code true} if the limit applies to agent calls (badge "agent"). */
        boolean agent() {
            return agent;
        }

        /** {@code true} if the limit applies to the administrator's work in the web UI (badge "UI"). */
        boolean ui() {
            return ui;
        }
    }

    /**
     * @param name   {@link Limits} component name = form field name
     * @param label  English label
     * @param unit   display unit
     * @param scope  what the limit applies to (the row's scope badges)
     * @param help   the row's "?" help, plain text: what the limit restricts and what happens when it is reached
     * @param factor component value = form value x factor
     * @param min    minimum, in display units
     * @param max    maximum, in display units
     * @param def    default, in display units
     */
    record Row(String name, String label, String unit, Scope scope, String help, long factor, long min, long max,
               long def, ToLongFunction<Limits> getter) {

        Row {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(label, "label");
            Objects.requireNonNull(unit, "unit");
            Objects.requireNonNull(scope, "scope");
            Objects.requireNonNull(getter, "getter");
            if (help == null || help.isBlank()) {
                throw new IllegalArgumentException("A limit row needs a help text: " + name);
            }
        }

        long value(Limits limits) {
            return getter.applyAsLong(limits) / factor;
        }
    }

    static final List<Row> ROWS = List.of(
            row("connectTimeoutSeconds", "Connect timeout to Jenkins", "s", Scope.BOTH,
                    "How long the gateway waits to open a connection to Jenkins, for every request it sends there: "
                            + "agent calls as well as browsing, launches, tracking and downloads in the UI. If it runs "
                            + "out, the request fails with TIMEOUT.", 1,
                    Limits.MIN_CONNECT_TIMEOUT_SECONDS, Limits.MAX_CONNECT_TIMEOUT_SECONDS,
                    Limits.DEFAULT_CONNECT_TIMEOUT_SECONDS, Limits::connectTimeoutSeconds),
            row("operationTimeoutSeconds", "Operation timeout", "s", Scope.BOTH,
                    "How long the gateway waits for Jenkins to answer one request; if it runs out, the call fails "
                            + "with TIMEOUT. An agent call that asks to wait (waitSeconds, waitForStartSeconds) gets "
                            + "that wait on top, and downloads are bounded as a whole by their download time. A "
                            + "trigger that times out after it was sent is never sent again; its outcome is reported "
                            + "as unknown.", 1,
                    Limits.MIN_OPERATION_TIMEOUT_SECONDS, Limits.MAX_OPERATION_TIMEOUT_SECONDS,
                    Limits.DEFAULT_OPERATION_TIMEOUT_SECONDS, Limits::operationTimeoutSeconds),
            row("triggersPerHour", "Build triggers", "per hour", Scope.AGENT,
                    "Builds the agents may start, counted in a sliding one-hour window shared by all agent tokens; "
                            + "batches.create and batches.rerun take one entry per run. Only calls that sent, or may "
                            + "have sent, the request to Jenkins are counted, and the counters reset when the gateway "
                            + "restarts. Over the limit the call fails with RATE_LIMITED before Jenkins is contacted; "
                            + "launches in the UI are not counted.", 1,
                    Limits.MIN_TRIGGERS_PER_HOUR, Limits.MAX_TRIGGERS_PER_HOUR, Limits.DEFAULT_TRIGGERS_PER_HOUR,
                    Limits::triggersPerHour),
            row("stopsPerHour", "Build stops", "per hour", Scope.AGENT,
                    "Stop requests the agents may send, counted in a sliding one-hour window shared by all agent "
                            + "tokens; batches.stop takes one entry per queued or running run. Only stops that sent, or "
                            + "may have sent, a request to Jenkins are counted (not a stop of a finished build), and "
                            + "the counters reset when the gateway restarts. Over the limit the call fails with "
                            + "RATE_LIMITED; Stop batch in the UI is not counted.", 1,
                    Limits.MIN_STOPS_PER_HOUR, Limits.MAX_STOPS_PER_HOUR, Limits.DEFAULT_STOPS_PER_HOUR,
                    Limits::stopsPerHour),
            row("maxConcurrentOperations", "Concurrent operations", "", Scope.BOTH,
                    "Agent calls and the gateway's own work with Jenkins (browsing, launches, tracking and downloads "
                            + "in the UI) running at the same time, counted together. An agent call over the limit is "
                            + "refused at once with RATE_LIMITED; work of the UI waits for a free slot instead.", 1,
                    Limits.MIN_MAX_CONCURRENT_OPERATIONS, Limits.MAX_MAX_CONCURRENT_OPERATIONS,
                    Limits.DEFAULT_MAX_CONCURRENT_OPERATIONS, Limits::maxConcurrentOperations),
            row("maxConcurrentDownloads", "Concurrent artifact downloads", "", Scope.BOTH,
                    "Downloads running at the same time: the agent's artifacts.download, logs.download and "
                            + "batches.download and batch archives downloaded in the UI; each also takes one of the concurrent operations. "
                            + "An agent download over the limit is refused with RATE_LIMITED; a download in the UI "
                            + "waits up to 10 seconds for a free slot.", 1,
                    Limits.MIN_MAX_CONCURRENT_DOWNLOADS, Limits.MAX_MAX_CONCURRENT_DOWNLOADS,
                    Limits.DEFAULT_MAX_CONCURRENT_DOWNLOADS, Limits::maxConcurrentDownloads),
            row("logChunkBytes", "Log chunk per request", "KiB", Scope.BOTH,
                    "Most log text one agent call returns: logs.get (also with tailLines or grep) and stages.log; a "
                            + "larger maxBytes is lowered to it. In the UI it caps the stage log shown for a run. Text "
                            + "cut by it is always marked for the agent (truncated, X-Gateway-Truncated). The "
                            + "complete log of logs.download is not cut by it; the artifact size limit applies there.", Limits.KIB,
                    Limits.MIN_LOG_CHUNK_BYTES, Limits.MAX_LOG_CHUNK_BYTES, Limits.DEFAULT_LOG_CHUNK_BYTES,
                    Limits::logChunkBytes),
            row("logScanBytes", "Log scanned for grep / tailLines", "MiB", Scope.AGENT,
                    "How much of the end of a build log logs.get reads for tailLines and grep; older parts of the "
                            + "log are not searched. When the log is longer, the X-Gateway-Log-Scan-Start header tells "
                            + "the agent where the scan began.", Limits.MIB,
                    Limits.MIN_LOG_SCAN_BYTES, Limits.MAX_LOG_SCAN_BYTES, Limits.DEFAULT_LOG_SCAN_BYTES,
                    Limits::logScanBytes),
            row("artifactMaxBytes", "Artifact size", "MiB", Scope.BOTH,
                    "Largest single artifact, and largest complete build log for logs.download. artifacts.download "
                            + "and logs.download refuse a larger file with LIMIT_EXCEEDED before the transfer; "
                            + "artifacts.download also aborts the download if a file of unannounced size grows past "
                            + "it. In a batch archive (UI or batches.download) a larger artifact is skipped and listed "
                            + "in manifest.txt.", Limits.MIB,
                    Limits.MIN_ARTIFACT_MAX_BYTES, Limits.MAX_ARTIFACT_MAX_BYTES, Limits.DEFAULT_ARTIFACT_MAX_BYTES,
                    Limits::artifactMaxBytes),
            row("artifactDownloadTimeoutSeconds", "Artifact download time", "min", Scope.AGENT,
                    "Total time one artifacts.download or logs.download call may take, including the transfer of "
                            + "the file. When it runs out, the download is aborted. Batch archives have their own "
                            + "download time.", 60,
                    Limits.MIN_ARTIFACT_DOWNLOAD_TIMEOUT_SECONDS, Limits.MAX_ARTIFACT_DOWNLOAD_TIMEOUT_SECONDS,
                    Limits.DEFAULT_ARTIFACT_DOWNLOAD_TIMEOUT_SECONDS, Limits::artifactDownloadTimeoutSeconds),
            row("pageSize", "List page size", "items", Scope.AGENT,
                    "Most items one list call of the agent returns (jobs.list, builds.list, artifacts.list, "
                            + "tests.get, batches.list, templates.list, me.journal); a larger limit is lowered to it. "
                            + "The agent gets the rest page by page.", 1,
                    Limits.MIN_PAGE_SIZE, Limits.MAX_PAGE_SIZE, Limits.DEFAULT_PAGE_SIZE, Limits::pageSize),
            row("maxBatchRuns", "Runs in one batch", "runs", Scope.BOTH,
                    "Most runs in one batch. The agent's batches.create, batches.rerun and batches.draft are refused "
                            + "above it with LIMIT_EXCEEDED, and in the UI it also caps the cart, the launch form and "
                            + "templates.", 1,
                    Limits.MIN_MAX_BATCH_RUNS, Limits.MAX_MAX_BATCH_RUNS, Limits.DEFAULT_MAX_BATCH_RUNS,
                    Limits::maxBatchRuns),
            row("draftsPerToken", "Unlaunched agent drafts per token", "drafts", Scope.AGENT,
                    "How many unlaunched drafts one agent token may have. A batches.create or batches.rerun with a "
                            + "job the agent may not launch is saved as a draft for you, and batches.draft saves one on "
                            + "purpose for your review; both count here. Beyond this number the call fails with "
                            + "LIMIT_EXCEEDED and nothing is saved. A draft stops counting when you launch or delete "
                            + "it.", 1,
                    Limits.MIN_DRAFTS_PER_TOKEN, Limits.MAX_DRAFTS_PER_TOKEN, Limits.DEFAULT_DRAFTS_PER_TOKEN,
                    Limits::draftsPerToken),
            row("archiveMaxBytes", "Batch archive size", "MiB", Scope.BOTH,
                    "Most data in one batch archive, downloaded in the UI or with batches.download, counting the "
                            + "uncompressed files but not the manifest. A file that does not fit in what is left is "
                            + "skipped and listed in manifest.txt; a file of unknown size that grows past the limit "
                            + "aborts the download.", Limits.MIB,
                    Limits.MIN_ARCHIVE_MAX_BYTES, Limits.MAX_ARCHIVE_MAX_BYTES, Limits.DEFAULT_ARCHIVE_MAX_BYTES,
                    Limits::archiveMaxBytes),
            row("archiveDownloadTimeoutSeconds", "Batch archive download time", "min", Scope.BOTH,
                    "Total time one batch archive download may take, in the UI or with batches.download. When it "
                            + "runs out, the download is aborted.", 60,
                    Limits.MIN_ARCHIVE_DOWNLOAD_TIMEOUT_SECONDS, Limits.MAX_ARCHIVE_DOWNLOAD_TIMEOUT_SECONDS,
                    Limits.DEFAULT_ARCHIVE_DOWNLOAD_TIMEOUT_SECONDS, Limits::archiveDownloadTimeoutSeconds));

    /** The launch confirmation window ({@link GatewaySettings}) is saved with the limits form. */
    static final Row LAUNCH_WINDOW = new Row("launchConfirmWindowMinutes", "Launch confirmation window", "min",
            Scope.UI, "After you enter the master password for a launch, rerun, draft launch or Stop batch, the same "
                    + "browser session needs no password for these for this long; 0 asks for it every time. Policy "
                    + "changes always need the password. The window ends early with End now, sign-out or Lock, and a "
                    + "new value applies to the next window opened.", 1,
            GatewaySettings.MIN_LAUNCH_CONFIRM_WINDOW_MINUTES, GatewaySettings.MAX_LAUNCH_CONFIRM_WINDOW_MINUTES,
            GatewaySettings.DEFAULT_LAUNCH_CONFIRM_WINDOW_MINUTES, l -> 0);

    private LimitsForm() {
    }

    private static Row row(String name, String label, String unit, Scope scope, String help, long factor, long min,
                           long max, long def, ToLongFunction<Limits> getter) {
        return new Row(name, label, unit, scope, help, factor, min / factor, max / factor, def / factor, getter);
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
