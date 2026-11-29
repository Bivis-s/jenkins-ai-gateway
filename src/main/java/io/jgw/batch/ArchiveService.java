package io.jgw.batch;

import io.jgw.core.ArtifactStream;
import io.jgw.core.ConcurrencyGate;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JenkinsCall;
import io.jgw.core.JenkinsPort;
import io.jgw.core.JobName;
import io.jgw.core.Limits;
import io.jgw.core.LogStream;
import io.jgw.core.PolicySnapshot;
import io.jgw.core.SecretLeakDetector;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Downloads of a batch as one zip archive, built on the fly from Jenkins (nothing is stored). Used by the admin UI and,
 * with the same rules, by the agent operation that downloads a batch.
 *
 * <h2>Layout</h2>
 * <pre>
 * batch-42_&lt;safe batch name&gt;/
 *   &lt;job, "/" replaced by "__"&gt;/#&lt;build&gt;/console.log
 *   &lt;job, "/" replaced by "__"&gt;/#&lt;build&gt;/artifacts/&lt;relativePath&gt;
 *   manifest.txt
 * </pre>
 * Runs that Jenkins merged into one build share one folder. {@code manifest.txt} is written last: the batch, the UTC
 * time, every file with its size and every skipped file with the reason ({@link ArchiveResult.SkipReason}).
 *
 * <h2>Checks (AGENTS.md §2 invariants 6, 8, 9; decisions D4, D8, D9)</h2>
 * <ul>
 *   <li>An artifact is requested only by a {@code relativePath} from Jenkins' own artifact list of the same build;
 *       other paths are skipped without a request. Paths with empty, {@code .} or {@code ..} segments, a leading
 *       {@code /}, backslashes, control characters or a colon in the first segment are skipped ("unsafe path"), so no
 *       entry can leave the archive's root folder when it is extracted.</li>
 *   <li>Before each artifact the {@code Content-Length} is compared with the artifact size limit and with what is
 *       left of the archive size limit; the smaller one is reached first and gives the reason ("first hit wins"). The
 *       file is skipped and listed. When the size is unknown and a limit is exceeded while streaming, the download is
 *       aborted (the connection is cut; there is no manifest).</li>
 *   <li>Logs are complete ({@code consoleText}) and read twice: the first pass only scans for the Jenkins token and
 *       agent tokens and counts the bytes; a log with a secret is skipped ("secret detected", nothing more) and a log
 *       larger than what is left of the archive limit is skipped. The second pass copies exactly the counted bytes
 *       and scans them again; a hit then aborts the download. Artifacts are binary and are not scanned.</li>
 *   <li>The whole download is bounded by the archive time limit and, for the admin UI, takes one download slot of
 *       the shared concurrency limits (an agent call holds its slot in the API pipeline). A vault lock cancels it.</li>
 * </ul>
 * A Jenkins 404 for a build marks the run "build no longer in Jenkins".
 */
@Component
public class ArchiveService {

    /** How long a download waits for a free Jenkins connection. */
    static final Duration GATE_WAIT = Duration.ofSeconds(10);
    static final int MAX_SAFE_NAME = 100;
    static final String MANIFEST = "manifest.txt";
    static final String LOG_FILE = "console.log";
    static final String ARTIFACTS_DIR = "artifacts/";
    static final String UNKNOWN_BATCH = "Unknown batch.";
    static final String DAMAGED = "The stored data of this batch failed the integrity check, so its job names and "
            + "build numbers are not trusted and nothing is downloaded. Restore batches.db from a backup.";
    private static final int BUFFER = 64 * 1024;
    private static final Logger log = LoggerFactory.getLogger(ArchiveService.class);

    private final BatchStore store;
    private final JenkinsPort port;
    private final Supplier<PolicySnapshot> snapshots;
    private final BiFunction<PolicySnapshot, Duration, JenkinsCall> calls;
    private final Supplier<ConcurrencyGate> gate;
    private final Clock clock;

    @Autowired
    public ArchiveService(BatchStore store, JenkinsPort port, JenkinsCalls calls, ObjectProvider<ConcurrencyGate> gate) {
        this(store, port, calls::snapshot, calls::forUi, () -> {
            ConcurrencyGate g = gate.getIfAvailable();
            if (g == null) {
                throw GatewayException.vaultLocked();
            }
            return g;
        }, Clock.systemUTC());
    }

    /** For tests: everything injected. */
    ArchiveService(BatchStore store, JenkinsPort port, Supplier<PolicySnapshot> snapshots,
                   BiFunction<PolicySnapshot, Duration, JenkinsCall> calls, Supplier<ConcurrencyGate> gate, Clock clock) {
        this.store = store;
        this.port = port;
        this.snapshots = snapshots;
        this.calls = calls;
        this.gate = gate;
        this.clock = clock;
    }

    /**
     * The download was aborted after the archive had started: the caller must cut the connection (never complete the
     * response) and journal {@link #result()}.
     */
    public static final class Aborted extends IOException {
        private final transient ArchiveResult result;

        Aborted(ArchiveResult result) {
            super("The archive download was aborted: " + result.abortReason());
            this.result = result;
        }

        public ArchiveResult result() {
            return result;
        }
    }

    // ================================================================================================ names

    /** {@code batch-<n>_<safe name>}: the root folder of the archive and, with {@code .zip}, its file name. */
    public static String rootName(BatchRecord b) {
        return "batch-" + b.number() + "_" + safeName(b.name());
    }

    /** {@code batch-<n>_<safe name>.zip} */
    public static String fileName(BatchRecord b) {
        return rootName(b) + ".zip";
    }

    /**
     * {@link #rootName(BatchRecord)}, or only {@code batch-<n>} when the batch name contains a secret that
     * {@code leaks} knows (the name is then withheld from file and folder names).
     */
    public static String rootName(BatchRecord b, SecretLeakDetector leaks) {
        String full = rootName(b);
        return leaks.containsSecret(full) || leaks.containsSecret(b.name() == null ? "" : b.name())
                ? "batch-" + b.number() : full;
    }

    /** {@link #fileName(BatchRecord)} with the name withheld as in {@link #rootName(BatchRecord, SecretLeakDetector)}. */
    public static String fileName(BatchRecord b, SecretLeakDetector leaks) {
        return rootName(b, leaks) + ".zip";
    }

    /** What the manifest shows instead of a name that contains a secret. */
    static final String NAME_WITHHELD = "(name withheld)";

    /**
     * The batch name for file names: {@code A-Z a-z 0-9 . _ + -} are kept, {@code :} becomes {@code -} (the time in
     * default names), every other character becomes {@code _}; at most {@value #MAX_SAFE_NAME} characters.
     */
    static String safeName(String name) {
        StringBuilder sb = new StringBuilder();
        String s = name == null ? "" : name;
        for (int i = 0; i < s.length() && sb.length() < MAX_SAFE_NAME; ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if ((cp >= 'A' && cp <= 'Z') || (cp >= 'a' && cp <= 'z') || (cp >= '0' && cp <= '9') || cp == '.'
                    || cp == '_' || cp == '+' || cp == '-') {
                sb.append((char) cp);
            } else {
                sb.append(cp == ':' ? '-' : '_');
            }
        }
        return sb.isEmpty() ? "batch" : sb.toString();
    }

    /** The folder of a job: its full name with {@code /} replaced by {@code __}; characters unusable in file names become {@code _}. */
    static String jobFolder(JobName job) {
        StringBuilder sb = new StringBuilder();
        String s = job.fullName().replace("/", "__");
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            boolean bad = cp < 0x20 || cp == 0x7F || "<>:\"|*".indexOf(cp) >= 0 || Character.getType(cp) == Character.FORMAT;
            sb.appendCodePoint(bad ? '_' : cp);
        }
        return sb.toString();
    }

    /**
     * {@code true} if a Jenkins {@code relativePath} can become an archive entry below the run's folder: segments are
     * non-empty, not {@code .} or {@code ..}, without backslashes or control characters, and the first segment has no
     * colon (no drive letter).
     */
    static boolean safePath(String path) {
        if (path == null || path.isEmpty() || path.startsWith("/")) {
            return false;
        }
        String[] segments = path.split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            String seg = segments[i];
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..") || seg.indexOf('\\') >= 0
                    || (i == 0 && seg.indexOf(':') >= 0)
                    || seg.codePoints().anyMatch(c -> c < 0x20 || c == 0x7F
                    || Character.getType(c) == Character.FORMAT || Character.getType(c) == Character.LINE_SEPARATOR
                    || Character.getType(c) == Character.PARAGRAPH_SEPARATOR)) {
                return false;
            }
        }
        return true;
    }

    // ================================================================================================ table

    /**
     * The selection table: every run that owns a build (with the runs merged into it); for runs whose build is in
     * Jenkins, the artifact list (one request each, within one slot of the shared concurrency limits). A build that
     * Jenkins no longer knows is marked so and its column is unavailable.
     *
     * @throws GatewayException {@code NOT_FOUND} (field {@code batch}) for an unknown batch, {@code INVALID_ARGUMENT}
     *                          for a draft or a batch whose stored data fails the integrity check (decision H10; no
     *                          request to Jenkins), {@code RATE_LIMITED} when no slot became free, {@code VAULT_LOCKED}
     */
    public SelectionTable table(long batch) {
        BatchStore.AuthenticatedBatch source = requireLaunched(batch);
        BatchRecord b = source.batch();
        List<Group> groups = groups(source.runs());
        Map<Integer, Optional<List<String>>> listed = new HashMap<>();
        if (groups.stream().anyMatch(g -> buildInJenkins(g.owner()))) {
            PolicySnapshot snapshot = snapshots.get();
            try (ConcurrencyGate.Slot _ = gate.get().acquire(false, snapshot.limits(), GATE_WAIT)) {
                for (Group g : groups) {
                    RunRecord r = g.owner();
                    if (!buildInJenkins(r)) {
                        continue;
                    }
                    try {
                        JenkinsCall call = calls.apply(snapshot, snapshot.limits().operationTimeout());
                        Optional<List<String>> a = port.artifacts(call, r.job(), r.build());
                        if (a.isEmpty()) {
                            markGone(r);
                        }
                        listed.put(r.position(), a);
                    } catch (GatewayException e) {
                        if (e.code() == ErrorCode.VAULT_LOCKED) {
                            throw e;
                        }
                        listed.put(r.position(), null); // not listed: only the log can be selected
                    }
                }
            }
        }
        List<SelectionTable.Column> columns = new ArrayList<>();
        Set<String> paths = new TreeSet<>();
        for (Group g : groups) {
            RunRecord r = g.owner();
            SelectionTable.State state;
            Set<String> artifacts = Set.of();
            boolean artifactsListed = false;
            if (r.build() == null) {
                state = SelectionTable.State.NO_BUILD;
            } else if (r.buildGone() || (listed.containsKey(r.position()) && listed.get(r.position()) != null
                    && listed.get(r.position()).isEmpty())) {
                state = SelectionTable.State.GONE;
            } else {
                state = SelectionTable.State.AVAILABLE;
                Optional<List<String>> a = listed.get(r.position());
                if (a != null && a.isPresent()) {
                    artifacts = new LinkedHashSet<>(a.get());
                    artifactsListed = true;
                    paths.addAll(a.get());
                }
            }
            columns.add(new SelectionTable.Column(r.position(), g.merged(), r.job(), r.build(), r.status(), state,
                    artifacts, artifactsListed));
        }
        List<String> rows = List.copyOf(paths);
        return new SelectionTable(b, columns, rows, SelectionTable.fingerprint(rows), source);
    }

    private static boolean buildInJenkins(RunRecord r) {
        return r.build() != null && !r.buildGone();
    }

    private void markGone(RunRecord r) {
        try {
            store.markBuildGone(r.batch(), r.position());
        } catch (RuntimeException e) {
            log.warn("Could not record that a build of batch #{} is no longer in Jenkins ({}).", r.batch(),
                    e.getClass().getSimpleName());
        }
    }

    /**
     * One read of a launched batch that passes the integrity check: the job names and build numbers of a damaged
     * batch are not trusted, so nothing of it is requested from Jenkins (decision H10). Everything the download shows
     * or requests comes from this one read.
     */
    private BatchStore.AuthenticatedBatch requireLaunched(long batch) {
        BatchStore.AuthenticatedBatch a = (batch > 0 ? store.authenticatedBatch(batch)
                : Optional.<BatchStore.AuthenticatedBatch>empty())
                .orElseThrow(() -> new GatewayException(ErrorCode.NOT_FOUND, UNKNOWN_BATCH, "batch", null));
        return requireLaunched(a);
    }

    private static BatchStore.AuthenticatedBatch requireLaunched(BatchStore.AuthenticatedBatch a) {
        if (a.batch().isDraft()) {
            throw GatewayException.invalidArgument("batch", "A draft has no builds to download.");
        }
        if (!a.intact()) {
            throw GatewayException.invalidArgument("batch", DAMAGED);
        }
        return a;
    }

    /** A run that owns a build (or has none yet) and the positions of the runs that share it. */
    record Group(RunRecord owner, List<Integer> merged) {
    }

    /**
     * Runs grouped by build: a run merged into an earlier run (or, defensively, with the same job and build number as
     * an earlier run) belongs to that run's group.
     */
    static List<Group> groups(List<RunRecord> runs) {
        Map<Integer, Integer> ownerOf = new HashMap<>();
        Map<String, Integer> byBuild = new HashMap<>();
        Map<Integer, RunRecord> owners = new LinkedHashMap<>();
        Map<Integer, List<Integer>> merged = new HashMap<>();
        for (RunRecord r : runs) {
            Integer owner = r.mergedWith() == null ? null : ownerOf.get(r.mergedWith());
            if (owner == null && r.build() != null) {
                owner = byBuild.get(r.job().fullName() + "#" + r.build());
            }
            if (owner != null) {
                ownerOf.put(r.position(), owner);
                merged.get(owner).add(r.position());
                continue;
            }
            ownerOf.put(r.position(), r.position());
            owners.put(r.position(), r);
            merged.put(r.position(), new ArrayList<>());
            if (r.build() != null) {
                byBuild.put(r.job().fullName() + "#" + r.build(), r.position());
            }
        }
        List<Group> out = new ArrayList<>();
        owners.forEach((p, r) -> out.add(new Group(r, List.copyOf(merged.get(p)))));
        return out;
    }

    // ================================================================================================ archive

    /**
     * Writes the archive of {@code selection} to {@code out} (not closed). Everything that can be refused is checked
     * before the first byte is written. Runs are written in position order; the files of a run that Jenkins merged
     * into an earlier run go to that run's folder.
     *
     * @return what was written (for the journal)
     * @throws GatewayException {@code NOT_FOUND} (field {@code batch}), {@code INVALID_ARGUMENT} (a draft, a batch
     *                          that fails the integrity check, an empty selection, field {@code run} for a position the
     *                          batch does not have), {@code RATE_LIMITED}
     *                          when no download slot became free, {@code VAULT_LOCKED}; nothing was written
     * @throws Aborted          when the download was aborted after it started (limit hit while streaming a file of
     *                          unknown size, time limit, vault lock, failed transfer, secret found in the second pass
     *                          of a log, closed connection): the caller must cut the connection
     */
    public ArchiveResult write(long batch, Selection selection, OutputStream out, DownloadSlot slotRule)
            throws IOException {
        return write(requireLaunched(batch), selection, out, slotRule, true, true);
    }

    /**
     * {@link #write(long, Selection, OutputStream, DownloadSlot)} of the batch as read for {@code table}: the archive
     * holds the files of the jobs the table showed, whatever was stored since.
     */
    public ArchiveResult write(SelectionTable table, Selection selection, OutputStream out, DownloadSlot slotRule)
            throws IOException {
        return write(requireLaunched(table.source()), selection, out, slotRule, true, true);
    }

    /**
     * {@link #write(long, Selection, OutputStream, DownloadSlot)} for the agent, of the batch as read by the visibility
     * check of its call ({@code source}): selected logs are left out (and listed in the manifest as
     * {@link ArchiveResult.SkipReason#LOGS_DISABLED}, never requested) unless {@code logsAllowed}, selected artifacts
     * likewise unless {@code artifactsAllowed}. Every request names a job of {@code source} (checked and authenticated
     * in that one read); nothing stored later changes which builds are read.
     */
    public ArchiveResult write(BatchStore.AuthenticatedBatch source, Selection selection, OutputStream out,
                               DownloadSlot slotRule, boolean logsAllowed, boolean artifactsAllowed) throws IOException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(selection, "selection");
        Objects.requireNonNull(out, "out");
        Objects.requireNonNull(slotRule, "slotRule");
        BatchRecord b = requireLaunched(source).batch();
        if (selection.isEmpty()) {
            throw GatewayException.invalidArgument("selection", "Select at least one file.");
        }
        List<RunRecord> runs = source.runs();
        List<Group> groups = groups(runs);
        Map<Integer, Integer> ownerOf = new HashMap<>();
        for (Group g : groups) {
            ownerOf.put(g.owner().position(), g.owner().position());
            g.merged().forEach(m -> ownerOf.put(m, g.owner().position()));
        }
        Map<Integer, Boolean> logs = new HashMap<>();
        Map<Integer, Set<String>> artifacts = new HashMap<>();
        for (Selection.Pick p : selection.picks()) {
            Integer owner = ownerOf.get(p.position());
            if (owner == null) {
                throw GatewayException.invalidArgument("run", "The batch has no run " + p.position() + ".");
            }
            logs.merge(owner, p.log(), Boolean::logicalOr);
            artifacts.computeIfAbsent(owner, k -> new LinkedHashSet<>()).addAll(p.artifacts());
        }
        PolicySnapshot snapshot = snapshots.get();
        Limits limits = snapshot.limits();
        ConcurrencyGate.Slot slot = slotRule == DownloadSlot.ACQUIRE ? gate.get().acquire(true, limits, GATE_WAIT) : null;
        try {
            JenkinsCall call = calls.apply(snapshot, limits.archiveDownloadTimeout());
            Writer w = new Writer(b, call, limits, out, logsAllowed, artifactsAllowed);
            return w.run(groups, logs, artifacts);
        } finally {
            if (slot != null) {
                slot.close();
            }
        }
    }

    /** Who takes the download slot of the shared concurrency limits for an archive. */
    public enum DownloadSlot {
        /** The service takes one (waiting up to 10 s): downloads from the admin UI. */
        ACQUIRE,
        /** The caller already holds one: an agent call, whose slot the API pipeline took. */
        HELD_BY_CALLER
    }

    /** Ends the download early: no manifest, the connection is cut. */
    private static final class Abort extends Exception {
        final ErrorCode code;
        final String reason;

        Abort(ErrorCode code, String reason) {
            super(reason, null, false, false);
            this.code = code;
            this.reason = reason;
        }
    }

    /** Output to the client; remembers that a write failed (the browser went away). Never closes the response. */
    private static final class ClientStream extends FilterOutputStream {
        boolean failed;

        ClientStream(OutputStream out) {
            super(out);
        }

        @Override
        public void write(int b) throws IOException {
            try {
                out.write(b);
            } catch (IOException e) {
                failed = true;
                throw e;
            }
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            try {
                out.write(b, off, len);
            } catch (IOException e) {
                failed = true;
                throw e;
            }
        }

        @Override
        public void flush() throws IOException {
            try {
                out.flush();
            } catch (IOException e) {
                failed = true;
                throw e;
            }
        }

        @Override
        public void close() throws IOException {
            flush();
        }
    }

    /** One download. */
    private final class Writer {
        private final BatchRecord batch;
        private final JenkinsCall call;
        private final Limits limits;
        private final ClientStream client;
        private final ZipOutputStream zip;
        private final String root;
        private final List<String> fileLines = new ArrayList<>();
        private final List<String> skipLines = new ArrayList<>();
        private final EnumMap<ArchiveResult.SkipReason, Integer> skipped = new EnumMap<>(ArchiveResult.SkipReason.class);
        private final Map<String, String> folders = new HashMap<>();
        private final Set<String> entries = new HashSet<>();
        private final byte[] buf = new byte[BUFFER];
        private final boolean logsAllowed;
        private final boolean artifactsAllowed;
        private int files;
        private long bytes;

        Writer(BatchRecord batch, JenkinsCall call, Limits limits, OutputStream out, boolean logsAllowed,
               boolean artifactsAllowed) {
            this.logsAllowed = logsAllowed;
            this.artifactsAllowed = artifactsAllowed;
            this.batch = batch;
            this.call = call;
            this.limits = limits;
            this.client = new ClientStream(out);
            this.zip = new ZipOutputStream(client, StandardCharsets.UTF_8);
            this.root = rootName(batch, call.leakDetector()) + "/";
        }

        ArchiveResult run(List<Group> groups, Map<Integer, Boolean> logs, Map<Integer, Set<String>> artifacts)
                throws Aborted {
            try {
                for (Group g : groups) {
                    int p = g.owner().position();
                    if (logs.containsKey(p)) {
                        files(g.owner(), logs.get(p), List.copyOf(artifacts.get(p)));
                    }
                }
                manifest();
                zip.finish();
                client.flush();
                return result(false, null, null);
            } catch (Abort a) {
                throw new Aborted(result(true, a.code, a.reason));
            } catch (IOException e) {
                throw new Aborted(result(true, ErrorCode.UPSTREAM_ERROR, client.failed
                        ? "The connection to the browser was closed." : "The archive could not be written."));
            }
        }

        private ArchiveResult result(boolean aborted, ErrorCode code, String reason) {
            return new ArchiveResult(files, bytes, skipped, aborted, code, reason);
        }

        // -------------------------------------------------------------------------------------------- per run

        private void files(RunRecord r, boolean wantLog, List<String> wanted) throws Abort, IOException {
            String label = "run " + r.position() + " (" + r.job().fullName() + ")/";
            if (wantLog && !logsAllowed) {
                skip(label + LOG_FILE, ArchiveResult.SkipReason.LOGS_DISABLED);
                wantLog = false;
            }
            if (!wanted.isEmpty() && !artifactsAllowed) {
                for (String path : wanted) {
                    skip(label + ARTIFACTS_DIR + printable(path), ArchiveResult.SkipReason.ARTIFACTS_DISABLED);
                }
                wanted = List.of();
            }
            if (!wantLog && wanted.isEmpty()) {
                return;
            }
            if (r.build() == null || r.buildGone()) {
                ArchiveResult.SkipReason why = r.build() == null ? ArchiveResult.SkipReason.NO_BUILD
                        : ArchiveResult.SkipReason.GONE;
                if (wantLog) {
                    skip(label + LOG_FILE, why);
                }
                for (String path : wanted) {
                    skip(label + ARTIFACTS_DIR + printable(path), why);
                }
                return;
            }
            String folder = folder(r);
            List<String> listed = null;
            boolean listFailed = false;
            if (!wanted.isEmpty()) {
                checkActive();
                try {
                    Optional<List<String>> a = port.artifacts(call, r.job(), r.build());
                    if (a.isEmpty()) {
                        markGone(r);
                        if (wantLog) {
                            skip(folder + LOG_FILE, ArchiveResult.SkipReason.GONE);
                        }
                        for (String path : wanted) {
                            skip(folder + ARTIFACTS_DIR + printable(path), ArchiveResult.SkipReason.GONE);
                        }
                        return;
                    }
                    listed = a.get();
                } catch (GatewayException e) {
                    requireStillActive(e);
                    listFailed = true;
                }
            }
            if (wantLog) {
                log(r, folder + LOG_FILE);
            }
            for (String path : wanted) {
                artifact(r, folder, path, listed, listFailed);
            }
        }

        /** {@code <job folder>/#<build>/}, made unique when two jobs map to the same folder name. */
        private String folder(RunRecord r) {
            String key = r.job().fullName() + "#" + r.build();
            String base = jobFolder(r.job()) + "/#" + r.build();
            String name = base;
            for (int i = 2; folders.containsKey(name) && !folders.get(name).equals(key); i++) {
                name = base + "_" + i;
            }
            folders.put(name, key);
            return name + "/";
        }

        // -------------------------------------------------------------------------------------------- log

        private void log(RunRecord r, String name) throws Abort, IOException {
            if (secretIn(root + name)) {
                skip(name, ArchiveResult.SkipReason.SECRET); // the manifest withholds the name
                return;
            }
            long remaining = limits.archiveMaxBytes() - bytes;
            // pass 1: scan and count, nothing is written
            long counted = 0;
            boolean secret = false;
            boolean tooLarge = false;
            checkActive();
            LogStream first;
            try {
                first = port.openConsole(call, r.job(), r.build());
            } catch (GatewayException e) {
                openFailed(e, r, name, true);
                return;
            }
            try (first) {
                SecretLeakDetector.Scanner scanner = call.leakDetector().newScanner();
                int n;
                while ((n = first.body().read(buf)) != -1) {
                    if (scanner.feed(buf, 0, n)) {
                        secret = true;
                        break;
                    }
                    counted += n;
                    if (counted > remaining) {
                        tooLarge = true;
                        break;
                    }
                }
            } catch (LogStream.SecretFound e) {
                secret = true;
            } catch (IOException e) {
                requireStillActive();
                skip(name, ArchiveResult.SkipReason.ERROR);
                return;
            }
            if (secret) {
                skip(name, ArchiveResult.SkipReason.SECRET);
                return;
            }
            if (tooLarge) {
                skip(name, ArchiveResult.SkipReason.ARCHIVE_LIMIT);
                return;
            }
            if (counted == 0) {
                begin(name);
                end(name, 0);
                return;
            }
            // pass 2: copy exactly the counted bytes, scanning them again
            checkActive();
            LogStream second;
            try {
                second = port.openConsole(call, r.job(), r.build());
            } catch (GatewayException e) {
                openFailed(e, r, name, true);
                return;
            }
            try (second) {
                begin(name);
                SecretLeakDetector.Scanner scanner = call.leakDetector().newScanner();
                long copied = 0;
                int n;
                while (copied < counted
                        && (n = second.body().read(buf, 0, (int) Math.min(buf.length, counted - copied))) != -1) {
                    if (scanner.feed(buf, 0, n)) {
                        throw secretAbort();
                    }
                    zip.write(buf, 0, n);
                    copied += n;
                }
                end(name, copied);
            } catch (LogStream.SecretFound e) {
                throw secretAbort();
            } catch (IOException e) {
                if (client.failed) {
                    throw e;
                }
                throw transferAbort();
            }
        }

        private Abort secretAbort() {
            return new Abort(ErrorCode.UPSTREAM_ERROR, "A log changed between the two reads and contained a secret.");
        }

        // -------------------------------------------------------------------------------------------- artifact

        private void artifact(RunRecord r, String folder, String path, List<String> listed, boolean listFailed)
                throws Abort, IOException {
            String name = folder + ARTIFACTS_DIR + path;
            String shown = folder + ARTIFACTS_DIR + printable(path);
            if (listFailed) {
                skip(shown, ArchiveResult.SkipReason.ERROR);
                return;
            }
            if (listed == null || !listed.contains(path)) {
                skip(shown, ArchiveResult.SkipReason.NOT_IN_BUILD); // never requested (invariant 8)
                return;
            }
            if (!safePath(path)) {
                skip(shown, ArchiveResult.SkipReason.UNSAFE_PATH);
                return;
            }
            if (secretIn(root + name)) {
                skip(shown, ArchiveResult.SkipReason.SECRET); // never requested; the manifest withholds the name
                return;
            }
            if (entries.contains(root + name)) {
                return; // already in the archive
            }
            checkActive();
            ArtifactStream a;
            try {
                a = port.openArtifact(call, r.job(), r.build(), path);
            } catch (GatewayException e) {
                openFailed(e, r, shown, false);
                return;
            }
            try (a) {
                long remaining = limits.archiveMaxBytes() - bytes;
                long cap = Math.min(limits.artifactMaxBytes(), remaining);
                ArchiveResult.SkipReason capReason = limits.artifactMaxBytes() <= remaining
                        ? ArchiveResult.SkipReason.ARTIFACT_LIMIT : ArchiveResult.SkipReason.ARCHIVE_LIMIT;
                long length = a.contentLength();
                if (length > cap) {
                    skip(shown, capReason);
                    return;
                }
                begin(name);
                long copied = 0;
                int n;
                while ((n = a.body().read(buf)) != -1) {
                    if (copied + n > cap) {
                        throw new Abort(ErrorCode.LIMIT_EXCEEDED, "The " + capReason.label()
                                + " was reached while an artifact of unknown size was downloaded.");
                    }
                    zip.write(buf, 0, n);
                    copied += n;
                }
                if (length >= 0 && copied != length) {
                    throw new Abort(ErrorCode.UPSTREAM_ERROR, "An artifact transfer from Jenkins was incomplete.");
                }
                end(name, copied);
            } catch (IOException e) {
                if (client.failed) {
                    throw e;
                }
                throw transferAbort();
            }
        }

        // -------------------------------------------------------------------------------------------- helpers

        private void begin(String name) throws IOException {
            entries.add(root + name);
            zip.putNextEntry(new ZipEntry(root + name));
        }

        private void end(String name, long size) throws IOException {
            zip.closeEntry();
            files++;
            bytes += size;
            fileLines.add(line(name, size + " bytes"));
        }

        private void skip(String shown, ArchiveResult.SkipReason why) {
            skipped.merge(why, 1, Integer::sum);
            skipLines.add(line(shown, why.label()));
        }

        /** A request could not be opened: nothing was written for the file. */
        private void openFailed(GatewayException e, RunRecord r, String shown, boolean buildLevel) throws Abort {
            requireStillActive(e);
            if (e.code() == ErrorCode.NOT_FOUND) {
                if (buildLevel) {
                    markGone(r);
                }
                skip(shown, ArchiveResult.SkipReason.GONE);
            } else {
                skip(shown, ArchiveResult.SkipReason.ERROR);
            }
        }

        private void checkActive() throws Abort {
            if (call.cancellation().isCancelled()) {
                throw new Abort(ErrorCode.VAULT_LOCKED, "The vault was locked during the download.");
            }
            if (call.remaining().isZero()) {
                throw new Abort(ErrorCode.TIMEOUT, "The archive download time limit was reached.");
            }
        }

        private void requireStillActive(GatewayException e) throws Abort {
            checkActive();
            if (e.code() == ErrorCode.VAULT_LOCKED) {
                throw new Abort(ErrorCode.VAULT_LOCKED, "The vault was locked during the download.");
            }
        }

        private void requireStillActive() throws Abort {
            checkActive();
        }

        private Abort transferAbort() {
            try {
                checkActive();
            } catch (Abort a) {
                return a;
            }
            return new Abort(ErrorCode.UPSTREAM_ERROR, "A transfer from Jenkins failed.");
        }

        private boolean secretIn(String text) {
            return call.leakDetector().containsSecret(text);
        }

        /**
         * One manifest line, {@code name<TAB>detail}. A name containing a secret (batch, job and artifact names are
         * text from Jenkins or from people) is replaced by {@value #NAME_WITHHELD}; the secret is never written.
         */
        private String line(String name, String detail) {
            String l = (secretIn(name) ? NAME_WITHHELD : name) + "\t" + detail;
            return secretIn(l) ? NAME_WITHHELD : l;
        }

        private void manifest() throws IOException {
            StringBuilder m = new StringBuilder();
            String header = "Batch #" + batch.number() + ": " + printable(batch.name());
            m.append(secretIn(header) ? "Batch #" + batch.number() + ": " + NAME_WITHHELD : header).append('\n');
            m.append("Downloaded: ")
                    .append(DateTimeFormatter.ISO_INSTANT.format(clock.instant().truncatedTo(ChronoUnit.SECONDS)))
                    .append(" (UTC)\n\n");
            m.append("Files (").append(fileLines.size()).append("):\n");
            if (fileLines.isEmpty()) {
                m.append("  (none)\n");
            }
            fileLines.forEach(l -> m.append("  ").append(l).append('\n'));
            m.append("\nSkipped (").append(skipLines.size()).append("):\n");
            if (skipLines.isEmpty()) {
                m.append("  (none)\n");
            }
            skipLines.forEach(l -> m.append("  ").append(l).append('\n'));
            String text = m.toString();
            if (secretIn(text)) {
                // a secret spread over several lines: only the counts
                text = "Batch #" + batch.number() + "\n\nFiles (" + fileLines.size() + "), skipped (" + skipLines.size()
                        + "): " + NAME_WITHHELD + "\n";
            }
            zip.putNextEntry(new ZipEntry(root + MANIFEST));
            zip.write(text.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
    }

    /** Text for the manifest: control and format characters become {@code ?}. */
    static String printable(String s) {
        StringBuilder sb = new StringBuilder();
        String t = s == null ? "" : s;
        for (int i = 0; i < t.length(); ) {
            int cp = t.codePointAt(i);
            i += Character.charCount(cp);
            int type = Character.getType(cp);
            boolean bad = Character.isISOControl(cp) || type == Character.FORMAT || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR;
            sb.appendCodePoint(bad ? '?' : cp);
        }
        return sb.toString();
    }
}
