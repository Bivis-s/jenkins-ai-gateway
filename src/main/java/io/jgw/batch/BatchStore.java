package io.jgw.batch;

import io.jgw.core.BatchKeyProvider;
import io.jgw.core.GatewayException;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.Limits;
import io.jgw.core.ParamDefinition;
import io.jgw.core.TestSummary;
import jakarta.annotation.PreDestroy;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import javax.crypto.SecretKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The batch store: {@code <data>/batches.db} (see {@link BatchDatabase} for the file handling), opened once when the
 * process starts. One connection under one lock (decision F2: no pool); every public method is one transaction.
 *
 * <p><b>Availability.</b> When the file is corrupt, foreign, edited, newer or unreadable, {@link #status()} is not
 * {@link BatchStoreStatus#OK} and every other method throws {@link BatchStoreUnavailableException}; the file is
 * never repaired or re-created (decision H10). A corruption reported by SQLite while running switches the store
 * off the same way until the next start.
 *
 * <p><b>Encryption and seals.</b> Run parameter values and definition snapshots are encrypted with the vault's batch
 * key ({@link BatchCrypto}), bound to the batch number, the batch's random id, the position and the job. Every batch
 * row and every run row carries a seal over all its columns (decision H15): the batch row binds its number, id
 * and run count, each run row binds the batch id and its columns including both encrypted blobs. Everything that reads or writes batches and runs therefore
 * needs the key ({@link GatewayException} VAULT_LOCKED while the vault is locked), except the reads that only select
 * or count rows for display or for a later checked read ({@link #search}, {@link #runCounts}, {@link #scanNewestFirst},
 * {@link #unfinishedBatches}, {@link #countDrafts}). A change is written only to a row whose seal verifies, and the
 * row is sealed again in the same transaction; a row that fails is never written by the gateway (it is damaged). Every
 * value read back is validated again ({@link JobName#parse}, enums); a row that fails is treated as damaged (and makes
 * {@link #verifyIntegrity} fail for its batch). Cart, display settings and UI settings are plain text that never
 * steers a request or an answer to the agent.
 *
 * <p><b>Templates</b> are plain text too, but every template carries a tag ({@code template_seal}) that authenticates
 * all of its stored columns and items with the batch key ({@link BatchCrypto#sealTemplate}). Reading a template
 * therefore needs the key (VAULT_LOCKED while the vault is locked); {@link #template} and {@link #templates} return
 * only templates whose tag verifies, the others are reported only by {@link #damagedTemplates} and
 * {@link #damagedTemplate} so that they can be shown as damaged and deleted. A save seals only the rows it wrote itself
 * ({@link #insertTemplate(NewTemplate, int)}).
 *
 * <p><b>Job names of runs</b> are authenticated only through the run's encrypted data. Whoever decides about a batch,
 * shows or journals its job names or reads its builds from Jenkins takes one {@link #authenticatedBatch} read and uses
 * only the jobs of that read to the end (the agent's batch operations, the archive, the batch pages, reruns, drafts,
 * templates and grants from a batch, the stop report and the journal records). The launcher and the tracker (and so a
 * stop) take the job of each request from {@link #authenticatedRun} or {@link #authenticatedJobs}, read in the same
 * statement as the data it authenticates. The job column of {@link #runs(long)} is never trusted alone.
 *
 * <p><b>Damaged rows.</b> A batch row whose seal fails is not a batch for {@link #batch}, and all its runs are
 * damaged. A run row whose seal fails (or that does not belong to a genuine batch row) is returned by {@link #runs} only
 * as a placeholder: UNKNOWN, with every request marked as done, no queue item and no build, so that no request is
 * ever made from it and its batch can end. {@link #authenticatedBatch} also checks that the batch has exactly its
 * stored number of runs, so a removed or added run row makes the batch damaged.
 *
 * <p><b>Run state.</b> {@link #updateRun} enforces the transitions of {@link RunStatus}; a queue id can only be
 * stored for a run whose trigger POST was marked with {@link #markSending}, and once stored it never changes.
 * Nothing is deleted automatically.
 */
@Component
public class BatchStore {

    public static final String UI_SOURCE = "ui";
    public static final String AGENT_SOURCE_PREFIX = "agent:";
    public static final int MAX_NAME_LENGTH = 120;
    public static final int MAX_TEXT_LENGTH = 1000;
    public static final int MAX_TEMPLATE_DESCRIPTION_LENGTH = 1000;
    public static final int MIN_POLL_INTERVAL_SECONDS = 3, MAX_POLL_INTERVAL_SECONDS = 30,
            DEFAULT_POLL_INTERVAL_SECONDS = 10;
    static final String SETTING_HOME_FOLDER = "home_folder";
    static final String SETTING_POLL_INTERVAL = "poll_interval_seconds";
    static final String SETTING_DELAY_THRESHOLD = "delay_threshold_runs";
    static final String SETTING_DEFAULT_DELAY = "default_delay_seconds";
    /**
     * Prefix of the {@code ui_setting} key that holds the Jenkins connection seal of a delayed batch, followed by the
     * batch number ({@link #bindJenkins}).
     */
    static final String SETTING_JENKINS_PREFIX = "batch_jenkins:";
    private static final int MAX_SOURCE_LENGTH = 200;
    private static final int MAX_STAGES = 500;
    /** At most this many templates are remembered for the rate limit of the damaged warnings. */
    static final int DAMAGED_WARN_MAX = 1024;

    /** A damaged template is logged at most once per this interval (reads of it can be repeated by the agent). */
    static final Duration DAMAGED_WARN_EVERY = Duration.ofMinutes(10);

    private static final Logger log = LoggerFactory.getLogger(BatchStore.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /**
     * Every plain column of a batch row, all of them sealed: the first {@link #BATCH_COLUMN_COUNT} (the columns of
     * version 3) always, in this order, then {@link #BATCH_OPTIONAL} only when not NULL ({@link #content}).
     */
    private static final String BATCH_COLUMNS = "number, batch_id, run_count, name, source, source_token_id, status,"
            + " created_ms, started_ms, finished_ms, stop_requested_ms, rerun_of, rerun_kind, template_id, template_name,"
            + " confirmed_by, delay_seconds";
    private static final int BATCH_COLUMN_COUNT = 16;
    /** Columns added in version 4, sealed only when not NULL (so that rows sealed by version 3 still verify). */
    private static final List<String> BATCH_OPTIONAL = List.of("delay_seconds");
    /**
     * Every column of a run row, all of them sealed (in this order), the two encrypted blobs last: a blob of the same
     * run put back from an older copy (the draft values after a launch) fails the run's seal.
     */
    private static final String RUN_COLUMNS = "batch, position, job, job_kind, status, sent, queue_id, build_number,"
            + " merged_with, reason, queue_why, queued_ms, started_ms, finished_ms, estimated_ms, tests_json,"
            + " stages_json, cancel_sent, stop_sent, build_gone, values_blob, definitions_blob, sent_ms";
    /** The run columns of version 3, always sealed; {@link #RUN_OPTIONAL} follow only when not NULL. */
    private static final int RUN_COLUMN_COUNT = 22;
    /** Columns added in version 4, sealed only when not NULL. */
    private static final List<String> RUN_OPTIONAL = List.of("sent_ms");
    /** A run row with its seal (which includes its encrypted data). */
    private static final String ROW_SELECT = "SELECT " + RUN_COLUMNS + ", seal FROM batch_run";
    private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();

    @FunctionalInterface
    private interface Work<T> {
        T run(Connection c) throws SQLException, GeneralSecurityException;
    }

    private final BatchKeyProvider keys;
    private final BatchDatabase db;
    private final ReentrantLock lock = new ReentrantLock();
    private volatile BatchStoreStatus status;
    private volatile String reason;
    /** When each damaged template was last logged ({@link System#nanoTime()}); used under {@link #lock}. */
    private final Map<Long, Long> damagedWarned = new HashMap<>();
    private final LongSupplier nanoTime;
    /** See {@link #beforeEachTransaction}; {@code null} in production. */
    private volatile Runnable beforeTransaction;

    @Autowired
    public BatchStore(@Value("${gateway.data-dir:./data}") String dataDir, ObjectProvider<BatchKeyProvider> keys) {
        this(Path.of(dataDir), () -> {
            BatchKeyProvider p = keys.getIfUnique();
            return p == null ? Optional.empty() : p.batchKey();
        });
    }

    /** Opens (or creates) {@code <dataDir>/batches.db}; never throws, check {@link #status()}. */
    public BatchStore(Path dataDir, BatchKeyProvider keys) {
        this(dataDir, keys, System::nanoTime);
    }

    /** For tests: {@code nanoTime} replaces {@link System#nanoTime()} for the rate limit of the damaged warnings. */
    BatchStore(Path dataDir, BatchKeyProvider keys, LongSupplier nanoTime) {
        this.keys = keys;
        this.nanoTime = nanoTime;
        this.db = new BatchDatabase(dataDir);
        BatchDatabase.Opened o = db.open();
        this.status = o.status();
        this.reason = o.reason();
    }

    // ===================================================================================== status

    /** Decided at process start (or switched off by a corruption found later); never throws. */
    public BatchStoreStatus status() {
        return status;
    }

    /** Text for the UI when the store is unavailable, or {@code null} when it is {@link BatchStoreStatus#OK}. */
    public String unavailableMessage() {
        if (status == BatchStoreStatus.OK) {
            return null;
        }
        if (status == BatchStoreStatus.OLDER_SCHEMA) {
            return "Batch storage is unavailable: " + reason + ". Move " + BatchDatabase.FILE_NAME + " out of the data "
                    + "directory and restart the gateway to start with an empty batch storage.";
        }
        return "Batch storage is unavailable: " + reason + ". Restore " + BatchDatabase.FILE_NAME
                + " from a backup.";
    }

    @PreDestroy
    public void close() {
        lock.lock();
        try {
            db.close();
            if (status == BatchStoreStatus.OK) {
                status = BatchStoreStatus.UNAVAILABLE;
                reason = "it was closed";
            }
        } finally {
            lock.unlock();
        }
    }

    // ===================================================================================== batches and runs

    /**
     * Inserts a batch and its runs (positions 1..n in list order, status PENDING) in one transaction; the run data
     * is encrypted with the number assigned to the batch.
     *
     * @return the new batch number
     * @throws IllegalArgumentException       for an invalid batch (no runs, more than
     *                                        {@link Limits#MAX_MAX_BATCH_RUNS}, empty name, a draft with a start time
     *                                        or definitions missing on a launched batch)
     * @throws BatchStoreUnavailableException when runs already exist for the new number (rows planted by editing the
     *                                        file); nothing is saved
     * @throws GatewayException               VAULT_LOCKED
     */
    public long insertBatch(NewBatch b, List<NewRun> runs) {
        return insert(b, runs, null, 0).orElseThrow();
    }

    /**
     * Inserts an unlaunched draft of an agent token unless that token already has {@code maxDrafts} drafts, counted in
     * the same transaction as the insert, so concurrent calls of one token cannot exceed the maximum (like the template
     * maximum, decision H12). Otherwise as {@link #insertBatch}.
     *
     * @return the new batch number, or empty when the token already has {@code maxDrafts} drafts (nothing is saved)
     * @throws IllegalArgumentException       as {@link #insertBatch}, also for a batch that is not a draft of a token
     * @throws BatchStoreUnavailableException as {@link #insertBatch}
     * @throws GatewayException               VAULT_LOCKED
     */
    public OptionalLong insertDraft(NewBatch b, List<NewRun> runs, int maxDrafts) {
        if (b.status() != BatchStatus.DRAFT || b.sourceTokenId() == null) {
            throw new IllegalArgumentException("an agent draft needs its token id");
        }
        return insert(b, runs, b.sourceTokenId(), maxDrafts);
    }

    /** {@code limitedToken} {@code null}: no draft limit; else at most {@code maxDrafts} drafts of that token. */
    private OptionalLong insert(NewBatch b, List<NewRun> runs, String limitedToken, int maxDrafts) {
        if (runs == null || runs.isEmpty() || runs.size() > Limits.MAX_MAX_BATCH_RUNS) {
            throw new IllegalArgumentException("a batch has 1.." + Limits.MAX_MAX_BATCH_RUNS + " runs");
        }
        boolean draft = b.status() == BatchStatus.DRAFT;
        if (draft != (b.started() == null) || !(draft || b.status() == BatchStatus.RUNNING)) {
            throw new IllegalArgumentException("a new batch is either a draft without start time or running");
        }
        if (!draft && runs.stream().anyMatch(r -> r.definitions() == null)) {
            throw new IllegalArgumentException("a launched run needs its definition snapshot");
        }
        String name = cleanName(b.name());
        String source = BatchText.clean(b.source(), MAX_SOURCE_LENGTH);
        if (!source.equals(UI_SOURCE) && !source.startsWith(AGENT_SOURCE_PREFIX)) {
            throw new IllegalArgumentException("unknown batch source");
        }
        byte[] batchId = new byte[BatchDatabase.BATCH_ID_BYTES];
        RANDOM.nextBytes(batchId);
        return tx(true, c -> {
            if (limitedToken != null && countDrafts(c, limitedToken) >= maxDrafts) {
                return OptionalLong.empty();
            }
            SecretKey key = key();
            long number;
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO batch (batch_id, run_count, name, source,"
                    + " source_token_id, status, created_ms, started_ms, rerun_of, rerun_kind, template_id, template_name,"
                    + " confirmed_by, delay_seconds, seal) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?, X'')",
                    Statement.RETURN_GENERATED_KEYS)) {
                ps.setBytes(1, batchId);
                ps.setInt(2, runs.size());
                ps.setString(3, name);
                ps.setString(4, source);
                ps.setString(5, b.sourceTokenId());
                ps.setString(6, b.status().name());
                ps.setLong(7, b.created().toEpochMilli());
                setInstant(ps, 8, b.started());
                setLong(ps, 9, b.rerunOf());
                ps.setString(10, b.rerunKind() == null ? null : b.rerunKind().label());
                setLong(ps, 11, b.templateId());
                ps.setString(12, BatchText.clean(b.templateName(), MAX_NAME_LENGTH));
                ps.setString(13, BatchText.clean(b.confirmedBy(), 16));
                setInt(ps, 14, b.delaySeconds());
                ps.executeUpdate();
                try (ResultSet rs = ps.getGeneratedKeys()) {
                    if (!rs.next()) {
                        throw new SQLException("no batch number assigned");
                    }
                    number = rs.getLong(1);
                }
            }
            // rows planted for the number before it was assigned (possible only by editing the file) would become runs
            // of this batch: refuse, everything is rolled back
            requireNoRows(c, "SELECT 1 FROM batch_run WHERE batch = ? LIMIT 1", number, "batch");
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO batch_run (batch, position, job, job_kind,"
                    + " status, values_blob, definitions_blob, seal) VALUES (?,?,?,?,?,?,?, X'')")) {
                int position = 0;
                for (NewRun r : runs) {
                    position++;
                    String job = r.job().fullName();
                    ps.setLong(1, number);
                    ps.setInt(2, position);
                    ps.setString(3, job);
                    ps.setString(4, r.kind() == null ? null : r.kind().name());
                    ps.setString(5, RunStatus.PENDING.name());
                    ps.setBytes(6, encryptValues(key, number, batchId, position, job, r.values()));
                    ps.setBytes(7, r.definitions() == null ? null
                            : encryptDefinitions(key, number, batchId, position, job, r.definitions()));
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            // sealed from the rows read back in this transaction: exactly what was written above
            for (int position = 1; position <= runs.size(); position++) {
                resealRun(c, key, batchId, number, position);
            }
            resealHeader(c, key, number);
            return OptionalLong.of(number);
        });
    }

    /**
     * The batch, or empty if there is none with this number or its row is damaged (invalid, or its seal fails).
     *
     * @throws GatewayException VAULT_LOCKED
     */
    public Optional<BatchRecord> batch(long number) {
        return tx(false, c -> {
            Header h = readHeader(c, key(), number);
            return h != null && h.genuine() ? Optional.of(h.record()) : Optional.<BatchRecord>empty();
        });
    }

    /**
     * The batch row as stored, without checking its seal; only for the journal record of a launch that ends while the
     * vault is locked (marked as not checked there).
     */
    Optional<BatchRecord> unverifiedBatch(long number) {
        return tx(false, c -> {
            Header h = readHeader(c, null, number);
            return h == null ? Optional.<BatchRecord>empty() : Optional.ofNullable(h.record());
        });
    }

    /**
     * Runs of a batch in position order, for their state (status, ids, times). A row whose seal verifies is returned as
     * stored; a damaged one (its seal fails, or the batch row is damaged) as the placeholder of the class comment; rows
     * with invalid columns are left out. The job names here are <b>not</b> authenticated: they are never used for a
     * decision, an output to the agent or the journal, or a Jenkins request; those take the job from
     * {@link #authenticatedBatch} (or, for one run at a time, {@link #authenticatedRun} / {@link #authenticatedJobs}).
     *
     * @throws GatewayException VAULT_LOCKED
     */
    public List<RunRecord> runs(long batch) {
        return tx(false, c -> {
            SecretKey key = key();
            Header h = readHeader(c, key, batch);
            List<RunRecord> out = new ArrayList<>();
            for (Row row : readRows(c, key, h, batch)) {
                if (row.run() != null) {
                    out.add(row.sealed() ? row.run() : damagedView(row.run()));
                }
            }
            return out;
        });
    }

    /** The runs as stored, without checking any seal; only for the journal record of {@link #unverifiedBatch}. */
    List<RunRecord> unverifiedRuns(long batch) {
        return tx(false, c -> {
            List<RunRecord> out = new ArrayList<>();
            for (Row row : readRows(c, null, null, batch)) {
                if (row.run() != null) {
                    out.add(row.run());
                }
            }
            return out;
        });
    }

    /**
     * Decrypts the parameter data of one run.
     *
     * @throws DamagedRunException      if it fails authentication or validation
     * @throws IllegalArgumentException if there is no such run
     * @throws GatewayException         VAULT_LOCKED
     */
    public RunValues values(long batch, int position) {
        return authenticatedRun(batch, position).values();
    }

    /**
     * A run's job and parameter data, read in one statement and authenticated together: the job returned is the one
     * the encrypted data is bound to. Code that sends a request for a run takes the job from here (or from
     * {@link #authenticatedJobs}), never from a separately read {@link RunRecord}.
     *
     * @param job    the stored job, authenticated
     * @param values the decrypted parameter data
     */
    public record AuthenticatedRun(JobName job, RunValues values) {
    }

    /**
     * Reads and authenticates one run (see {@link AuthenticatedRun}).
     *
     * @throws DamagedRunException      if it fails authentication or validation
     * @throws IllegalArgumentException if there is no such run
     * @throws GatewayException         VAULT_LOCKED
     */
    public AuthenticatedRun authenticatedRun(long batch, int position) {
        return tx(false, c -> {
            SecretKey key = key();
            Header h = readHeader(c, key, batch);
            Row row = readRow(c, key, h, batch, position);
            if (h == null || row == null) {
                throw new IllegalArgumentException("no such run");
            }
            if (!row.sealed() || row.run() == null) {
                throw new DamagedRunException(batch, position);
            }
            String job = row.run().job().fullName();
            RunValues v = decryptRun(key, batch, h.batchId(), position, job, row.values(), row.definitions());
            return new AuthenticatedRun(JobName.parse(job), v);
        });
    }

    /**
     * The authenticated jobs of some runs of a batch, by position: a run is included only if its stored job, together
     * with its batch number and position, authenticates its encrypted values and definitions (the check of
     * {@link #values}). Runs that fail, and positions without a run, are left out. One statement for all of them, so a
     * tracking pass costs one read and two AES-GCM decryptions per run asked for.
     *
     * @throws GatewayException VAULT_LOCKED
     */
    public Map<Integer, JobName> authenticatedJobs(long batch, Collection<Integer> positions) {
        if (positions.isEmpty()) {
            return Map.of();
        }
        java.util.Set<Integer> wanted = new java.util.HashSet<>(positions);
        return tx(false, c -> {
            SecretKey key = key();
            Map<Integer, JobName> out = new HashMap<>();
            Header h = readHeader(c, key, batch);
            for (Row row : readRows(c, key, h, batch)) {
                RunRecord r = row.run();
                if (r == null || !row.sealed() || !wanted.contains(r.position())) {
                    continue; // left out: damaged or not asked for
                }
                try {
                    decryptRun(key, batch, h.batchId(), r.position(), r.job().fullName(), row.values(),
                            row.definitions());
                    out.put(r.position(), r.job());
                } catch (DamagedRunException e) {
                    // left out: damaged
                }
            }
            return Map.copyOf(out);
        });
    }

    /**
     * A batch and its runs as one consistent read (one transaction), with every run authenticated in the same read: a
     * run is in {@link #runs} only if the batch row's seal and the run row's seal verify and its stored job, together
     * with the batch number, id and its position, authenticates its encrypted values and definitions (read from the
     * same row). Every decision about a batch, every
     * job name shown to the agent or written to the journal and every Jenkins request for a run takes the job from
     * {@link #runs} of one such read and never goes back to the stored column ({@link BatchStore#runs(long)}).
     *
     * @param batch   the batch row
     * @param runs    the runs whose job authenticated, in position order; their {@link RunRecord#job()} is the
     *                authenticated job. The other columns (status, build number, ...) are plain state, as always
     * @param values  the decrypted parameter data of each run of {@link #runs}, by position
     * @param damaged the rows that are valid but fail authentication, in position order, as the placeholders of the
     *                class comment. Only for the administrator's batch page, marked damaged: their job names are not
     *                authenticated and are never used for a decision, a Jenkins request, the agent or the journal
     * @param intact  every check passed: the batch row's seal verifies, the batch has exactly its stored number of runs
     *                at positions 1..n, every row is valid and authenticates, and a launched batch has a definition
     *                snapshot for every run. Then {@link #runs} holds every run of the batch and {@link #damaged} is
     *                empty
     * @param headerIntact the batch row's seal verifies; when not, {@link #batch} is the row as stored (only for the
     *                administrator's batch page, marked damaged) and every run is damaged
     */
    public record AuthenticatedBatch(BatchRecord batch, List<RunRecord> runs, Map<Integer, RunValues> values,
                                     List<RunRecord> damaged, boolean intact, boolean headerIntact) {
        public AuthenticatedBatch {
            runs = List.copyOf(runs);
            values = Map.copyOf(values);
            damaged = List.copyOf(damaged);
        }

        /** The authenticated jobs, in position order (repeats kept). */
        public List<JobName> jobs() {
            return runs.stream().map(RunRecord::job).toList();
        }

        /** The authenticated run at {@code position}, if there is one. */
        public Optional<RunRecord> run(int position) {
            return runs.stream().filter(r -> r.position() == position).findFirst();
        }

        /** Positions of the {@link #damaged} rows. */
        public java.util.Set<Integer> damagedPositions() {
            java.util.Set<Integer> out = new java.util.TreeSet<>();
            damaged.forEach(r -> out.add(r.position()));
            return out;
        }

        /**
         * Every valid row in position order, authenticated or not, for the administrator's batch page only (where the
         * {@link #damaged} ones are marked and not linked); never for a decision or a request.
         */
        public List<RunRecord> displayRows() {
            List<RunRecord> all = new ArrayList<>(runs);
            all.addAll(damaged);
            all.sort(java.util.Comparator.comparingInt(RunRecord::position));
            return List.copyOf(all);
        }
    }

    /**
     * Reads a batch and authenticates its runs in one transaction (see {@link AuthenticatedBatch}).
     *
     * @return empty if there is no such batch (or its row is invalid)
     * @throws GatewayException VAULT_LOCKED
     */
    public Optional<AuthenticatedBatch> authenticatedBatch(long number) {
        return authenticatedBatch(number, jobs -> true);
    }

    /**
     * {@link #authenticatedBatch(long)} with a check of the stored job names made inside the same read before anything
     * is decrypted: when {@code precheck} refuses the jobs of the valid rows, the result is empty, as for a batch that
     * does not exist, and nothing was decrypted. A batch the check accepts is then authenticated with exactly the job
     * names that were checked (the same values from the same rows), so a caller that also checks
     * {@link AuthenticatedBatch#jobs()} checks the same names again.
     *
     * @throws GatewayException VAULT_LOCKED (also when {@code precheck} would refuse: the vault is checked first)
     */
    public Optional<AuthenticatedBatch> authenticatedBatch(long number,
                                                           java.util.function.Predicate<List<JobName>> precheck) {
        if (number < 1) {
            return Optional.empty();
        }
        // one read transaction (WAL snapshot): the batch row and all run rows are read from the same state of the file
        return tx(true, c -> {
            SecretKey key = key();
            Header h = readHeader(c, key, number);
            if (h == null || h.record() == null) {
                return Optional.<AuthenticatedBatch>empty();
            }
            BatchRecord b = h.record();
            List<Row> rows = new ArrayList<>();
            boolean intact = h.genuine();
            int expected = 0;
            for (Row row : readRows(c, key, h, number)) {
                expected++;
                RunRecord r = row.run();
                if (r == null || r.position() != expected) {
                    intact = false;
                }
                if (r != null) {
                    rows.add(row);
                }
            }
            if (expected != h.runCount()) {
                intact = false; // a run row was removed or added
            }
            if (!precheck.test(rows.stream().map(x -> x.run().job()).toList())) {
                return Optional.<AuthenticatedBatch>empty();
            }
            List<RunRecord> genuine = new ArrayList<>();
            Map<Integer, RunValues> values = new HashMap<>();
            List<RunRecord> damaged = new ArrayList<>();
            for (Row row : rows) {
                RunRecord r = row.run();
                if (!row.sealed()) {
                    intact = false;
                    damaged.add(damagedView(r));
                    continue;
                }
                try {
                    // the job checked above, the job authenticated here and the job returned are this one string
                    RunValues v = decryptRun(key, number, h.batchId(), r.position(), r.job().fullName(), row.values(),
                            row.definitions());
                    if (v.definitions() == null && !b.isDraft()) {
                        intact = false;
                    }
                    genuine.add(r);
                    values.put(r.position(), v);
                } catch (DamagedRunException e) {
                    intact = false;
                    damaged.add(damagedView(r));
                }
            }
            return Optional.of(new AuthenticatedBatch(b, genuine, values, damaged, intact && expected > 0,
                    h.genuine()));
        });
    }

    /**
     * Checks every stored detail of a batch: the batch row, every run row (positions 1..n, valid columns) and the
     * authentication of every encrypted blob, and that a launched batch has a definition snapshot for every run.
     * The answer is about this moment only: code that then uses job names takes them from {@link #authenticatedBatch}
     * instead, which checks and returns them in one read.
     *
     * @return {@code false} if the batch does not exist or anything is damaged
     * @throws GatewayException VAULT_LOCKED
     */
    public boolean verifyIntegrity(long batch) {
        return authenticatedBatch(batch).map(AuthenticatedBatch::intact).orElse(false);
    }

    /**
     * {@link #markSending(long, int, Instant)} with the current system time as the send time.
     */
    public boolean markSending(long batch, int position) {
        return markSending(batch, position, Instant.now());
    }

    /**
     * Atomically marks the trigger POST of a run as (about to be) sent and records {@code sentAt} as its send time
     * ({@code sent_ms}, {@link RunRecord#sentAt}) in the same write. Succeeds only once, only for a PENDING run of a
     * launched batch that is not stop-requested; a caller that gets {@code false} must not send anything. Neither the
     * mark nor the time is ever reset or changed afterwards.
     */
    public boolean markSending(long batch, int position, Instant sentAt) {
        java.util.Objects.requireNonNull(sentAt, "sentAt");
        return tx(true, c -> {
            SecretKey key = key();
            Header h = readHeader(c, key, batch);
            if (h == null || !h.genuine()) {
                return false;
            }
            BatchRecord b = h.record();
            if (b.status() != BatchStatus.RUNNING || b.started() == null || b.stopRequested() != null) {
                return false;
            }
            Row row = readRow(c, key, h, batch, position);
            if (row == null || !row.sealed() || row.run() == null || row.run().status() != RunStatus.PENDING
                    || row.run().sent()) {
                return false;
            }
            try (PreparedStatement ps = c.prepareStatement("UPDATE batch_run SET sent = 1, sent_ms = ? WHERE batch = ?"
                    + " AND position = ? AND status = 'PENDING' AND sent = 0 AND sent_ms IS NULL")) {
                ps.setLong(1, sentAt.toEpochMilli());
                ps.setLong(2, batch);
                ps.setInt(3, position);
                if (ps.executeUpdate() != 1) {
                    return false;
                }
            }
            resealRun(c, key, h.batchId(), batch, position);
            return true;
        });
    }

    /**
     * Records that Jenkins answered 404 for the build of a run (and of the runs merged into it), without touching any
     * other field: a reader of the archive selection may call it while the tracker updates the same run.
     *
     * @return {@code false} if there is no such run with a build
     */
    public boolean markBuildGone(long batch, int position) {
        return tx(true, c -> {
            SecretKey key = key();
            Header h = readHeader(c, key, batch);
            if (h == null || !h.genuine()) {
                return false;
            }
            int changed = 0;
            for (Row row : readRows(c, key, h, batch)) {
                RunRecord r = row.run();
                if (r == null || !row.sealed() || r.build() == null
                        || (r.position() != position && !Integer.valueOf(position).equals(r.mergedWith()))) {
                    continue;
                }
                changed++;
                if (!r.buildGone()) {
                    try (PreparedStatement ps = c.prepareStatement("UPDATE batch_run SET build_gone = 1 WHERE batch = ?"
                            + " AND position = ?")) {
                        ps.setLong(1, batch);
                        ps.setInt(2, r.position());
                        ps.executeUpdate();
                    }
                    resealRun(c, key, h.batchId(), batch, r.position());
                }
            }
            return changed > 0;
        });
    }

    /**
     * Writes the new state of a run.
     *
     * A merge link ({@code mergedWith}), like the queue id, is never removed or changed once stored: an update built
     * from an older read cannot undo it.
     *
     * @throws IllegalStateException    for a transition {@link RunStatus#canBecome} forbids, a queue id (or QUEUED)
     *                                  without the {@code sent} mark, a changed queue id, or an unknown run
     * @throws IllegalArgumentException for invalid values (non-positive ids, a merge link not to an earlier run)
     * @throws DamagedRunException      if the run's or its batch's stored row fails the integrity check (nothing is
     *                                  written)
     * @throws GatewayException         VAULT_LOCKED
     */
    public void updateRun(RunUpdate u) {
        if (u.queueId() != null && u.queueId() <= 0 || u.build() != null && u.build() <= 0) {
            throw new IllegalArgumentException("queue ids and build numbers are positive");
        }
        if (u.mergedWith() != null && (u.mergedWith() < 1 || u.mergedWith() >= u.position())) {
            throw new IllegalArgumentException("a run can only be merged with an earlier run");
        }
        String stagesJson = stagesJson(u.stages());
        String testsJson = testsJson(u.tests());
        tx(true, c -> {
            SecretKey key = key();
            Header h = readHeader(c, key, u.batch());
            Row row = readRow(c, key, h, u.batch(), u.position());
            if (h == null || row == null) {
                throw new IllegalStateException("no such run");
            }
            if (!row.sealed() || row.run() == null) {
                throw new DamagedRunException(u.batch(), u.position());
            }
            RunStatus current = row.run().status();
            boolean sent = row.run().sent();
            Long storedQueueId = row.run().queueId();
            if (!current.canBecome(u.status())) {
                throw new IllegalStateException("run status " + current + " cannot become " + u.status());
            }
            if (!sent && (u.queueId() != null || u.status() == RunStatus.QUEUED || u.status() == RunStatus.UNKNOWN
                    && current == RunStatus.PENDING)) {
                throw new IllegalStateException("a run without a sent trigger has no queue item");
            }
            if (storedQueueId != null && !storedQueueId.equals(u.queueId())) {
                throw new IllegalStateException("the queue id of a run never changes");
            }
            try (PreparedStatement ps = c.prepareStatement("UPDATE batch_run SET job_kind = ?, status = ?, queue_id = ?,"
                    + " build_number = ?, merged_with = COALESCE(merged_with, ?), reason = ?, queue_why = ?, queued_ms = ?,"
                    + " started_ms = ?,"
                    + " finished_ms = ?, estimated_ms = ?, tests_json = ?, stages_json = ?,"
                    + " cancel_sent = MAX(cancel_sent, ?), stop_sent = MAX(stop_sent, ?), build_gone = MAX(build_gone, ?)"
                    + " WHERE batch = ? AND position = ?")) {
                ps.setString(1, u.kind() == null ? null : u.kind().name());
                ps.setString(2, u.status().name());
                setLong(ps, 3, u.queueId());
                setInt(ps, 4, u.build());
                setInt(ps, 5, u.mergedWith());
                ps.setString(6, BatchText.clean(u.reason(), MAX_TEXT_LENGTH));
                ps.setString(7, BatchText.clean(u.queueWhy(), MAX_TEXT_LENGTH));
                setInstant(ps, 8, u.queued());
                setInstant(ps, 9, u.started());
                setInstant(ps, 10, u.finished());
                setLong(ps, 11, u.estimatedMs());
                ps.setString(12, testsJson);
                ps.setString(13, stagesJson);
                ps.setInt(14, u.cancelSent() ? 1 : 0);
                ps.setInt(15, u.stopSent() ? 1 : 0);
                ps.setInt(16, u.buildGone() ? 1 : 0);
                ps.setLong(17, u.batch());
                ps.setInt(18, u.position());
                ps.executeUpdate();
            }
            resealRun(c, key, h.batchId(), u.batch(), u.position());
            return null;
        });
    }

    /**
     * Stores the status and finish time of a launched batch.
     *
     * @throws IllegalArgumentException for {@link BatchStatus#DRAFT} (only {@link #launchDraft} changes a draft)
     * @throws IllegalStateException    for a draft or unknown batch, or ABORTED without a stop request
     */
    public void updateBatchStatus(long batch, BatchStatus newStatus, Instant finished) {
        if (newStatus == BatchStatus.DRAFT) {
            throw new IllegalArgumentException("a launched batch never becomes a draft again");
        }
        tx(true, c -> {
            SecretKey key = key();
            Header h = readHeader(c, key, batch);
            if (h == null || !h.genuine()) {
                throw new IllegalStateException("batch status cannot be set");
            }
            try (PreparedStatement ps = c.prepareStatement("UPDATE batch SET status = ?, finished_ms = ? WHERE number = ?"
                    + " AND started_ms IS NOT NULL AND (? <> 'ABORTED' OR stop_requested_ms IS NOT NULL)"
                    + " AND (stop_requested_ms IS NULL OR ? = 'ABORTED')")) {
                ps.setString(1, newStatus.name());
                setInstant(ps, 2, finished);
                ps.setLong(3, batch);
                ps.setString(4, newStatus.name());
                ps.setString(5, newStatus.name());
                if (ps.executeUpdate() != 1) {
                    throw new IllegalStateException("batch status cannot be set");
                }
            }
            resealHeader(c, key, batch);
            return null;
        });
    }

    /**
     * Stores the final status and finish time of a launched batch, only if it is not finished yet (same rules as
     * {@link #updateBatchStatus}). Exactly one of several concurrent callers gets {@code true}.
     *
     * @return {@code true} if this call finished the batch, {@code false} if it was already finished, is a draft or
     *         unknown, or the status does not fit the stop request (ABORTED exactly when a stop was requested)
     * @throws IllegalArgumentException for {@link BatchStatus#DRAFT} and {@link BatchStatus#RUNNING}
     */
    public boolean finishBatch(long batch, BatchStatus status, Instant finished) {
        if (status == BatchStatus.DRAFT || status == BatchStatus.RUNNING) {
            throw new IllegalArgumentException("a finished batch has a final status");
        }
        return tx(true, c -> {
            SecretKey key = key();
            Header h = readHeader(c, key, batch);
            if (h == null || !h.genuine()) {
                return false;
            }
            try (PreparedStatement ps = c.prepareStatement("UPDATE batch SET status = ?, finished_ms = ? WHERE number = ?"
                    + " AND started_ms IS NOT NULL AND finished_ms IS NULL"
                    + " AND (? <> 'ABORTED' OR stop_requested_ms IS NOT NULL)"
                    + " AND (stop_requested_ms IS NULL OR ? = 'ABORTED')")) {
                ps.setString(1, status.name());
                ps.setLong(2, finished.toEpochMilli());
                ps.setLong(3, batch);
                ps.setString(4, status.name());
                ps.setString(5, status.name());
                if (ps.executeUpdate() != 1) {
                    return false;
                }
            }
            resealHeader(c, key, batch);
            return true;
        });
    }

    /** Numbers of the launched batches that are not finished (tracking looks at these), lowest first. */
    public List<Long> unfinishedBatches() {
        return tx(false, BatchStore::unfinishedNumbers);
    }

    /** As stored (a selection only: whoever uses one of them reads it with its seal checked). */
    private static List<Long> unfinishedNumbers(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT number FROM batch WHERE started_ms IS NOT NULL"
                + " AND finished_ms IS NULL ORDER BY number")) {
            List<Long> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getLong(1));
                }
            }
            return out;
        }
    }

    /**
     * Records a stop request of a launched, unfinished batch and sets its status to ABORTED. Idempotent. A batch that
     * already finished keeps its status.
     *
     * @return {@code true} if this call recorded the request, {@code false} if it was already requested (or the
     *         batch is a draft, finished or unknown)
     */
    public boolean requestStop(long batch, Instant now) {
        return tx(true, c -> {
            SecretKey key = key();
            Header h = readHeader(c, key, batch);
            if (h == null || !h.genuine()) {
                return false;
            }
            try (PreparedStatement ps = c.prepareStatement("UPDATE batch SET stop_requested_ms = ?, status = 'ABORTED'"
                    + " WHERE number = ? AND started_ms IS NOT NULL AND stop_requested_ms IS NULL"
                    + " AND finished_ms IS NULL")) {
                ps.setLong(1, now.toEpochMilli());
                ps.setLong(2, batch);
                if (ps.executeUpdate() != 1) {
                    return false;
                }
            }
            resealHeader(c, key, batch);
            return true;
        });
    }

    /**
     * Launches a draft: stores the resolved values and definition snapshots of every run (re-encrypted), the start
     * time and the confirmation, and sets the status to RUNNING, all in one transaction. The stored data of every
     * run is authenticated first.
     *
     * The delay between runs stored with the draft is kept.
     *
     * @param resolved one entry per run in position order, each with its definitions
     * @throws IllegalStateException if the batch is not a draft (anymore) or the number of runs differs
     * @throws DamagedRunException   if a run's stored data fails the integrity check
     * @throws GatewayException      VAULT_LOCKED
     */
    public void launchDraft(long batch, Instant started, String confirmedBy, List<RunValues> resolved) {
        launchDraft(batch, started, confirmedBy, resolved, false, null, null);
    }

    /**
     * {@link #launchDraft(long, Instant, String, List)} that also stores {@code delaySeconds} as the batch's delay
     * between runs ({@code null}: none), whatever the draft had, in the same transaction (the batch row is resealed with
     * it), and the job kind of every run read for the launch: an agent's draft is saved without reading Jenkins, so its
     * runs have none until then (the batch page tells a freestyle job by it).
     *
     * @param kinds the job kind of every run in position order; a {@code null} entry keeps the stored one
     * @throws IllegalArgumentException for a delay outside {@link NewBatch#MIN_DELAY_SECONDS} to
     *                                  {@link NewBatch#MAX_DELAY_SECONDS}, or kinds not one per run
     */
    public void launchDraft(long batch, Instant started, String confirmedBy, List<RunValues> resolved,
                            Integer delaySeconds, List<JobKind> kinds) {
        if (kinds.size() != resolved.size()) {
            throw new IllegalArgumentException("one job kind per run");
        }
        launchDraft(batch, started, confirmedBy, resolved, true, delaySeconds, kinds);
    }

    private void launchDraft(long batch, Instant started, String confirmedBy, List<RunValues> resolved,
                             boolean setDelay, Integer delaySeconds, List<JobKind> kinds) {
        if (delaySeconds != null && (delaySeconds < NewBatch.MIN_DELAY_SECONDS
                || delaySeconds > NewBatch.MAX_DELAY_SECONDS)) {
            throw new IllegalArgumentException("the delay between runs is " + NewBatch.MIN_DELAY_SECONDS + " to "
                    + NewBatch.MAX_DELAY_SECONDS + " seconds");
        }
        if (resolved.stream().anyMatch(v -> v.definitions() == null)) {
            throw new IllegalArgumentException("a launched run needs its definition snapshot");
        }
        tx(true, c -> {
            SecretKey key = key();
            Header h = readHeader(c, key, batch);
            if (h == null || !h.genuine() || !h.record().isDraft() || h.record().started() != null) {
                throw new IllegalStateException("the batch is not a draft with these runs");
            }
            List<String> jobs = new ArrayList<>();
            for (Row row : readRows(c, key, h, batch)) {
                RunRecord r = row.run();
                int position = jobs.size() + 1;
                if (r == null || !row.sealed() || r.position() != position) {
                    throw new DamagedRunException(batch, position);
                }
                decryptRun(key, batch, h.batchId(), position, r.job().fullName(), row.values(), row.definitions());
                jobs.add(r.job().fullName());
            }
            if (jobs.size() != h.runCount()) {
                throw new DamagedRunException(batch, jobs.size() + 1);
            }
            if (jobs.isEmpty() || jobs.size() != resolved.size()) {
                throw new IllegalStateException("the batch is not a draft with these runs");
            }
            try (PreparedStatement ps = c.prepareStatement("UPDATE batch_run SET values_blob = ?, definitions_blob = ?,"
                    + " job_kind = COALESCE(?, job_kind) WHERE batch = ? AND position = ?")) {
                for (int i = 0; i < jobs.size(); i++) {
                    int position = i + 1;
                    RunValues v = resolved.get(i);
                    JobKind kind = kinds == null ? null : kinds.get(i);
                    ps.setBytes(1, encryptValues(key, batch, h.batchId(), position, jobs.get(i), v.values()));
                    ps.setBytes(2, encryptDefinitions(key, batch, h.batchId(), position, jobs.get(i), v.definitions()));
                    ps.setString(3, kind == null ? null : kind.name());
                    ps.setLong(4, batch);
                    ps.setInt(5, position);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            for (int position = 1; position <= jobs.size(); position++) {
                resealRun(c, key, h.batchId(), batch, position); // the seal covers the new blobs and kinds
            }
            try (PreparedStatement ps = c.prepareStatement("UPDATE batch SET status = 'RUNNING', started_ms = ?,"
                    + " confirmed_by = ? WHERE number = ? AND status = 'DRAFT' AND started_ms IS NULL")) {
                ps.setLong(1, started.toEpochMilli());
                ps.setString(2, BatchText.clean(confirmedBy, 16));
                ps.setLong(3, batch);
                if (ps.executeUpdate() != 1) {
                    throw new IllegalStateException("the batch is not a draft");
                }
            }
            if (setDelay) {
                try (PreparedStatement ps = c.prepareStatement("UPDATE batch SET delay_seconds = ? WHERE number = ?")) {
                    setInt(ps, 1, delaySeconds);
                    ps.setLong(2, batch);
                    ps.executeUpdate();
                }
            }
            resealHeader(c, key, batch);
            return null;
        });
    }

    /**
     * Deletes a batch and its runs. A launched batch whose runs are still tracked (not finished) cannot be deleted; a
     * batch whose row is damaged can always be deleted (it is not tracked).
     *
     * @return {@code true} if deleted, {@code false} if there is no such batch
     * @throws IllegalStateException for a batch that is still running
     * @throws GatewayException      VAULT_LOCKED
     */
    public boolean deleteBatch(long batch) {
        return tx(true, c -> {
            Header h = readHeader(c, key(), batch);
            if (h == null) {
                return false;
            }
            if (h.genuine() && h.record().started() != null && h.record().finished() == null) {
                throw new IllegalStateException("a running batch cannot be deleted");
            }
            putSetting(c, SETTING_JENKINS_PREFIX + batch, null);
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM batch WHERE number = ?")) {
                ps.setLong(1, batch);
                return ps.executeUpdate() == 1;
            }
        });
    }

    /** Whether a launched batch with a delay is still bound to the current Jenkins connection ({@link #jenkinsBinding}). */
    public enum JenkinsBinding {
        /** Bound to exactly this connection URL and Jenkins user name. */
        SAME,
        /** Bound, but the seal does not verify for this connection: the connection was changed (or the seal edited). */
        OTHER,
        /** No binding that can be read (none was stored, or it is malformed), or the batch row is damaged. */
        UNVERIFIABLE
    }

    /**
     * Binds a launched batch to the Jenkins connection it is launched with (decision H21): a seal over the batch number,
     * its random batch id, {@code url} and {@code username} ({@link BatchCrypto#jenkinsContent}), stored once in the
     * {@code ui_setting} row {@value #SETTING_JENKINS_PREFIX}{@code <number>}. The seal grants nothing by itself: it can
     * only confirm the binding, and a batch without a binding that verifies sends nothing more. It is never replaced, so
     * a batch keeps the connection it was launched with.
     *
     * @return {@code true} if stored; {@code false} if the batch does not exist, its row is damaged or it is bound
     *         already
     * @throws GatewayException VAULT_LOCKED
     */
    public boolean bindJenkins(long batch, String url, String username) {
        java.util.Objects.requireNonNull(url, "url");
        java.util.Objects.requireNonNull(username, "username");
        return tx(true, c -> {
            SecretKey key = key();
            Header h = readHeader(c, key, batch);
            if (h == null || !h.genuine() || setting(c, SETTING_JENKINS_PREFIX + batch) != null) {
                return false;
            }
            byte[] seal = BatchCrypto.seal(key, BatchCrypto.JENKINS_PURPOSE,
                    BatchCrypto.jenkinsContent(batch, h.batchId(), url, username));
            putSetting(c, SETTING_JENKINS_PREFIX + batch, java.util.Base64.getEncoder().encodeToString(seal));
            return true;
        });
    }

    /**
     * Whether the batch is bound to the Jenkins connection with this URL and user name ({@link #bindJenkins}): the
     * stored seal must verify for the batch's genuine row and exactly these values.
     *
     * @throws GatewayException VAULT_LOCKED
     */
    public JenkinsBinding jenkinsBinding(long batch, String url, String username) {
        return tx(false, c -> {
            SecretKey key = key();
            Header h = readHeader(c, key, batch);
            String stored = setting(c, SETTING_JENKINS_PREFIX + batch);
            if (h == null || !h.genuine() || stored == null || url == null || username == null) {
                return JenkinsBinding.UNVERIFIABLE;
            }
            byte[] seal;
            try {
                seal = java.util.Base64.getDecoder().decode(stored);
            } catch (IllegalArgumentException e) {
                return JenkinsBinding.UNVERIFIABLE;
            }
            return BatchCrypto.verifySeal(key, BatchCrypto.JENKINS_PURPOSE,
                    BatchCrypto.jenkinsContent(batch, h.batchId(), url, username), seal)
                    ? JenkinsBinding.SAME : JenkinsBinding.OTHER;
        });
    }

    /** Number of unlaunched drafts saved by the agent token with this id. */
    public int countDrafts(String tokenId) {
        return tx(false, c -> countDrafts(c, tokenId));
    }

    private static int countDrafts(Connection c, String tokenId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM batch WHERE status = 'DRAFT'"
                + " AND started_ms IS NULL AND source_token_id = ?")) {
            ps.setString(1, tokenId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    /**
     * Runs that tracking must look at: not merged, PENDING, QUEUED or RUNNING, of launched batches that are not
     * finished; in batch and position order. Only runs whose row and batch row are genuine.
     *
     * @throws GatewayException VAULT_LOCKED
     */
    public List<RunRecord> activeRuns() {
        return tx(false, c -> {
            SecretKey key = key();
            List<RunRecord> out = new ArrayList<>();
            for (long number : unfinishedNumbers(c)) {
                Header h = readHeader(c, key, number);
                if (h == null || !h.genuine() || h.record().started() == null || h.record().finished() != null) {
                    continue;
                }
                for (Row row : readRows(c, key, h, number)) {
                    RunRecord r = row.run();
                    if (r != null && row.sealed() && !r.merged() && (r.status() == RunStatus.PENDING
                            || r.status() == RunStatus.QUEUED || r.status() == RunStatus.RUNNING)) {
                        out.add(r);
                    }
                }
            }
            return out;
        });
    }

    /**
     * Batches matching the query: drafts first, then newest first.
     *
     * @param limit  1..1000
     * @param offset 0..
     */
    public Page<BatchRecord> search(BatchQuery q, int limit, int offset) {
        if (limit < 1 || limit > 1000 || offset < 0) {
            throw new IllegalArgumentException("bad page");
        }
        BatchQuery query = q == null ? BatchQuery.ALL : q;
        StringBuilder sql = new StringBuilder("SELECT " + BATCH_COLUMNS + " FROM batch WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        if (query.status() != null) {
            sql.append(" AND status = ?");
            args.add(query.status().name());
        }
        if (query.source() != null && !query.source().isBlank()) {
            String s = query.source().strip();
            if (s.equals("agent")) {
                sql.append(" AND source LIKE 'agent:%'");
            } else {
                sql.append(" AND source = ?");
                args.add(s);
            }
        }
        if (query.text() != null && !query.text().isBlank()) {
            String like = "%" + escapeLike(query.text().strip()) + "%";
            sql.append(" AND (name LIKE ? ESCAPE '\\' OR EXISTS (SELECT 1 FROM batch_run r WHERE r.batch = number"
                    + " AND r.job LIKE ? ESCAPE '\\'))");
            args.add(like);
            args.add(like);
        }
        sql.append(" ORDER BY (status = 'DRAFT') DESC, number DESC LIMIT ? OFFSET ?");
        args.add(limit + 1);
        args.add(offset);
        return tx(false, c -> {
            List<BatchRecord> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
                bind(ps, args);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        BatchRecord b = readBatch(rs);
                        if (b != null) {
                            out.add(b);
                        }
                    }
                }
            }
            boolean more = out.size() > limit;
            return new Page<>(more ? out.subList(0, limit) : out, offset, limit, more);
        });
    }

    /**
     * Number of runs per status for each of the batches (one query; for list pages). Rows with an unreadable status
     * are not counted; batches without runs are absent.
     *
     * @param batches at most 1000 batch numbers
     */
    public Map<Long, Map<RunStatus, Integer>> runCounts(Collection<Long> batches) {
        if (batches.isEmpty()) {
            return Map.of();
        }
        if (batches.size() > 1000) {
            throw new IllegalArgumentException("too many batches");
        }
        List<Long> numbers = List.copyOf(batches);
        String marks = String.join(", ", java.util.Collections.nCopies(numbers.size(), "?"));
        return tx(false, c -> {
            Map<Long, Map<RunStatus, Integer>> out = new LinkedHashMap<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT batch, status, count(*) FROM batch_run WHERE batch IN ("
                    + marks + ") GROUP BY batch, status")) {
                for (int i = 0; i < numbers.size(); i++) {
                    ps.setLong(i + 1, numbers.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        RunStatus s;
                        try {
                            s = RunStatus.valueOf(rs.getString(2));
                        } catch (IllegalArgumentException | NullPointerException e) {
                            continue;
                        }
                        out.computeIfAbsent(rs.getLong(1), x -> new java.util.EnumMap<>(RunStatus.class))
                                .merge(s, rs.getInt(3), Integer::sum);
                    }
                }
            }
            return out;
        });
    }

    /** Up to {@code chunk} batches with a number below {@code beforeNumber}, newest first. */
    public List<BatchRecord> scanNewestFirst(long beforeNumber, int chunk) {
        if (chunk < 1 || chunk > 1000) {
            throw new IllegalArgumentException("bad chunk size");
        }
        return tx(false, c -> {
            List<BatchRecord> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT " + BATCH_COLUMNS
                    + " FROM batch WHERE number < ? ORDER BY number DESC LIMIT ?")) {
                ps.setLong(1, beforeNumber);
                ps.setInt(2, chunk);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        BatchRecord b = readBatch(rs);
                        if (b != null) {
                            out.add(b);
                        }
                    }
                }
            }
            return out;
        });
    }

    // ===================================================================================== templates

    /**
     * A template whose stored data failed the integrity check (no tag, a tag that does not authenticate its columns
     * and items, or an invalid row). Its name is shown only to identify it for deletion: it may have been edited.
     *
     * @param id      template id
     * @param name    the stored name, cleaned (untrusted text)
     * @param created the stored creation time
     */
    public record DamagedTemplate(long id, String name, Instant created) {
    }

    /**
     * Inserts a template.
     *
     * @return the new id
     * @throws IllegalArgumentException empty name after cleaning, description over 1000 characters, no jobs or more
     *                                  than {@link Limits#MAX_MAX_BATCH_RUNS}
     * @throws GatewayException         VAULT_LOCKED (the template is sealed with the batch key)
     */
    public long insertTemplate(NewTemplate t) {
        return insertTemplate(t, Integer.MAX_VALUE).orElseThrow();
    }

    /**
     * Inserts a template unless {@code maxTemplates} templates exist already (counted in the same transaction, so
     * concurrent saves cannot exceed the maximum). The tag is stored in the same transaction and seals only what this
     * call wrote: if items or a tag already exist for the new id (rows planted by editing the file), or the rows read
     * back differ in any way from the template given (id, name, description, clone link, creation time, the ordered
     * jobs), nothing is saved.
     *
     * @return the new id, or empty when the maximum is reached
     * @throws IllegalArgumentException       as {@link #insertTemplate(NewTemplate)}
     * @throws BatchStoreUnavailableException when the file holds rows for the new id that the gateway did not write
     * @throws GatewayException               VAULT_LOCKED
     */
    public OptionalLong insertTemplate(NewTemplate t, int maxTemplates) {
        String name = cleanName(t.name());
        String description = t.description() == null || t.description().isBlank() ? null : t.description().strip();
        if (description != null && description.length() > MAX_TEMPLATE_DESCRIPTION_LENGTH) {
            throw new IllegalArgumentException("template description too long");
        }
        if (t.jobs().isEmpty() || t.jobs().size() > Limits.MAX_MAX_BATCH_RUNS) {
            throw new IllegalArgumentException("a template has 1.." + Limits.MAX_MAX_BATCH_RUNS + " jobs");
        }
        return tx(true, c -> {
            SecretKey key = key();
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT count(*) FROM template")) {
                if (rs.next() && rs.getLong(1) >= maxTemplates) {
                    return OptionalLong.empty();
                }
            }
            long id;
            String clonedFromName = BatchText.clean(t.clonedFromName(), MAX_NAME_LENGTH);
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO template (name, description, cloned_from,"
                    + " cloned_from_name, created_ms) VALUES (?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, name);
                ps.setString(2, description);
                setLong(ps, 3, t.clonedFrom());
                ps.setString(4, clonedFromName);
                ps.setLong(5, t.created().toEpochMilli());
                ps.executeUpdate();
                try (ResultSet rs = ps.getGeneratedKeys()) {
                    if (!rs.next()) {
                        throw new SQLException("no template id assigned");
                    }
                    id = rs.getLong(1);
                }
            }
            // Items or a tag planted for the id before it was assigned (possible only by editing the file: the
            // gateway's own connection enforces the foreign keys) would be read back and sealed as part of this
            // template: refuse, everything is rolled back.
            requireNoRows(c, "SELECT 1 FROM template_item WHERE template = ? LIMIT 1", id, "template");
            requireNoRows(c, "SELECT 1 FROM template_seal WHERE template = ? LIMIT 1", id, "template");
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO template_item (template, position, job)"
                    + " VALUES (?,?,?)")) {
                int position = 0;
                for (JobName j : t.jobs()) {
                    ps.setLong(1, id);
                    ps.setInt(2, ++position);
                    ps.setString(3, j.fullName());
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            // The tag is computed from the rows read back (so it matches what a later read sees), but only when they are
            // exactly what this call wrote: anything else is refused and nothing is sealed.
            RawTemplate raw = readRawTemplate(c, id);
            if (raw == null || !raw.valid()) {
                throw new IllegalArgumentException("the template cannot be stored as given");
            }
            BatchCrypto.TemplateFields written = new BatchCrypto.TemplateFields(id, name, description, t.clonedFrom(),
                    clonedFromName, t.created().toEpochMilli(), t.jobs().stream().map(JobName::fullName).toList());
            if (!raw.fields().equals(written)) {
                throw unexpectedRows("template", id);
            }
            writeSeal(c, key, raw.fields());
            return OptionalLong.of(id);
        });
    }

    /**
     * Templates whose name contains {@code query} (case-insensitive; {@code null} or blank = all), by name. Only
     * templates that pass the integrity check; see {@link #damagedTemplates} for the others.
     *
     * @throws GatewayException VAULT_LOCKED
     */
    public List<TemplateRecord> templates(String query) {
        return tx(false, c -> {
            SecretKey key = key();
            List<TemplateRecord> out = new ArrayList<>();
            for (long id : templateIds(c, query)) {
                if (readTemplate(c, key, id) instanceof TemplateRecord t) {
                    out.add(t);
                }
            }
            return out;
        });
    }

    /**
     * Templates whose name contains {@code query} and whose stored data fails the integrity check, by name.
     *
     * @throws GatewayException VAULT_LOCKED
     */
    public List<DamagedTemplate> damagedTemplates(String query) {
        return tx(false, c -> {
            SecretKey key = key();
            List<DamagedTemplate> out = new ArrayList<>();
            for (long id : templateIds(c, query)) {
                if (readTemplate(c, key, id) instanceof DamagedTemplate d) {
                    out.add(d);
                }
            }
            return out;
        });
    }

    /** Number of stored templates (damaged ones included). */
    public int templateCount() {
        return tx(false, c -> {
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT count(*) FROM template")) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        });
    }

    /**
     * The template, only if it exists and passes the integrity check (a damaged template is empty here, like an
     * unknown one; {@link #damagedTemplate} tells them apart for the admin UI).
     *
     * @throws GatewayException VAULT_LOCKED
     */
    public Optional<TemplateRecord> template(long id) {
        return tx(false, c -> readTemplate(c, key(), id) instanceof TemplateRecord t ? Optional.of(t)
                : Optional.<TemplateRecord>empty());
    }

    /**
     * The template, only if it exists and fails the integrity check.
     *
     * @throws GatewayException VAULT_LOCKED
     */
    public Optional<DamagedTemplate> damagedTemplate(long id) {
        return tx(false, c -> readTemplate(c, key(), id) instanceof DamagedTemplate d ? Optional.of(d)
                : Optional.<DamagedTemplate>empty());
    }

    /** @return {@code true} if deleted (also a damaged template); batches keep the template's name as text */
    public boolean deleteTemplate(long id) {
        return tx(true, c -> {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM template WHERE id = ?")) {
                ps.setLong(1, id);
                boolean deleted = ps.executeUpdate() == 1;
                damagedWarned.remove(id);
                return deleted;
            }
        });
    }

    /**
     * The newest batch launched from the template whose batch row is genuine, if any (drafts, which were never
     * launched, do not count).
     *
     * @throws GatewayException VAULT_LOCKED
     */
    public Optional<BatchRecord> lastBatchOfTemplate(long templateId) {
        return tx(false, c -> {
            SecretKey key = key();
            List<Long> numbers = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT number FROM batch WHERE template_id = ?"
                    + " AND started_ms IS NOT NULL ORDER BY number DESC")) {
                ps.setLong(1, templateId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        numbers.add(rs.getLong(1));
                    }
                }
            }
            for (long number : numbers) {
                Header h = readHeader(c, key, number);
                if (h != null && h.genuine() && Long.valueOf(templateId).equals(h.record().templateId())
                        && h.record().started() != null) {
                    return Optional.of(h.record());
                }
            }
            return Optional.<BatchRecord>empty();
        });
    }

    // ===================================================================================== cart

    /** Jobs in the cart in order (position 1..n); invalid rows are left out. */
    public List<JobName> cart() {
        return tx(false, BatchStore::readCart);
    }

    /** Appends a job. @return {@code false} if the cart already has {@code max} entries */
    public boolean addToCart(JobName job, int max) {
        return tx(true, c -> {
            List<JobName> cart = readCart(c);
            if (cart.size() >= max) {
                return false;
            }
            cart.add(job);
            writeCart(c, cart);
            return true;
        });
    }

    /** Removes the entry at a 1-based position. @return {@code false} if there is none */
    public boolean removeFromCart(int position) {
        return tx(true, c -> {
            List<JobName> cart = readCart(c);
            if (position < 1 || position > cart.size()) {
                return false;
            }
            cart.remove(position - 1);
            writeCart(c, cart);
            return true;
        });
    }

    /** Inserts a copy of the entry at a 1-based position right after it. @return {@code false} if none or full */
    public boolean duplicateInCart(int position, int max) {
        return tx(true, c -> {
            List<JobName> cart = readCart(c);
            if (position < 1 || position > cart.size() || cart.size() >= max) {
                return false;
            }
            cart.add(position, cart.get(position - 1));
            writeCart(c, cart);
            return true;
        });
    }

    public void clearCart() {
        tx(true, c -> {
            try (Statement st = c.createStatement()) {
                st.execute("DELETE FROM cart_item");
            }
            return null;
        });
    }

    // ===================================================================================== display, UI settings

    /** Job display settings; invalid rows are left out. */
    public DisplaySettings displaySettings() {
        return tx(false, c -> {
            Map<String, Boolean> hidden = new HashMap<>();
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT full_name, hidden FROM job_display")) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    if (name != null && JobName.isValid(name)) {
                        hidden.put(JobName.parse(name).fullName(), rs.getInt(2) == 1);
                    }
                }
            }
            String home = setting(c, SETTING_HOME_FOLDER);
            Optional<JobName> homeFolder = home != null && JobName.isValid(home) ? Optional.of(JobName.parse(home))
                    : Optional.empty();
            return new DisplaySettings(hidden, homeFolder);
        });
    }

    /**
     * Saves display entries (upsert; {@code true} = hidden) and the home folder ({@code null} or blank = the
     * Jenkins root) in one transaction.
     *
     * @throws GatewayException INVALID_ARGUMENT for an invalid job name
     */
    public void saveDisplay(Map<String, Boolean> hidden, String homeFolder) {
        Map<String, Boolean> entries = new HashMap<>();
        hidden.forEach((name, h) -> entries.put(JobName.parse(name).fullName(), Boolean.TRUE.equals(h)));
        String home = homeFolder == null || homeFolder.isBlank() ? null : JobName.parse(homeFolder).fullName();
        tx(true, c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO job_display (full_name, hidden) VALUES (?, ?)"
                    + " ON CONFLICT (full_name) DO UPDATE SET hidden = excluded.hidden")) {
                for (Map.Entry<String, Boolean> e : entries.entrySet()) {
                    ps.setString(1, e.getKey());
                    ps.setInt(2, e.getValue() ? 1 : 0);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            putSetting(c, SETTING_HOME_FOLDER, home);
            return null;
        });
    }

    /** Removes the display entry of one full name. @return {@code true} if there was one */
    public boolean forgetDisplay(String fullName) {
        return tx(true, c -> {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM job_display WHERE full_name = ?")) {
                ps.setString(1, fullName);
                return ps.executeUpdate() == 1;
            }
        });
    }

    /** Batch page poll interval; the default when unset or invalid. */
    public int pollIntervalSeconds() {
        return tx(false, c -> {
            String v = setting(c, SETTING_POLL_INTERVAL);
            try {
                int s = v == null ? DEFAULT_POLL_INTERVAL_SECONDS : Integer.parseInt(v);
                return s < MIN_POLL_INTERVAL_SECONDS || s > MAX_POLL_INTERVAL_SECONDS ? DEFAULT_POLL_INTERVAL_SECONDS : s;
            } catch (NumberFormatException e) {
                return DEFAULT_POLL_INTERVAL_SECONDS;
            }
        });
    }

    /** @throws GatewayException INVALID_ARGUMENT, field {@code pollIntervalSeconds}, outside 3..30 */
    public void setPollInterval(int seconds) {
        if (seconds < MIN_POLL_INTERVAL_SECONDS || seconds > MAX_POLL_INTERVAL_SECONDS) {
            throw GatewayException.invalidArgument("pollIntervalSeconds", "\"Poll interval\" must be between "
                    + MIN_POLL_INTERVAL_SECONDS + " and " + MAX_POLL_INTERVAL_SECONDS + " seconds.");
        }
        tx(true, c -> {
            putSetting(c, SETTING_POLL_INTERVAL, Integer.toString(seconds));
            return null;
        });
    }

    /**
     * The launch form's defaults for the delay between runs; each value is its default when unset or invalid. Display
     * defaults only: they grant nothing and are not enforced.
     */
    public DelayDefaults delayDefaults() {
        return tx(false, c -> new DelayDefaults(
                intSetting(c, SETTING_DELAY_THRESHOLD, DelayDefaults.DEFAULT_THRESHOLD_RUNS,
                        DelayDefaults::validThreshold),
                intSetting(c, SETTING_DEFAULT_DELAY, DelayDefaults.DEFAULT_DELAY_SECONDS, DelayDefaults::validDelay)));
    }

    /**
     * Saves the batch settings of Settings, Batches together, in one transaction: all or nothing.
     *
     * @param delays {@code null} keeps the stored delay defaults
     * @throws GatewayException INVALID_ARGUMENT, field {@code pollIntervalSeconds}, outside 3..30 (nothing is saved)
     */
    public void saveBatchSettings(int pollIntervalSeconds, DelayDefaults delays) {
        if (pollIntervalSeconds < MIN_POLL_INTERVAL_SECONDS || pollIntervalSeconds > MAX_POLL_INTERVAL_SECONDS) {
            throw GatewayException.invalidArgument("pollIntervalSeconds", "\"Poll interval\" must be between "
                    + MIN_POLL_INTERVAL_SECONDS + " and " + MAX_POLL_INTERVAL_SECONDS + " seconds.");
        }
        tx(true, c -> {
            putSetting(c, SETTING_POLL_INTERVAL, Integer.toString(pollIntervalSeconds));
            if (delays != null) {
                putSetting(c, SETTING_DELAY_THRESHOLD, Integer.toString(delays.thresholdRuns()));
                putSetting(c, SETTING_DEFAULT_DELAY, Integer.toString(delays.delaySeconds()));
            }
            return null;
        });
    }

    private static int intSetting(Connection c, String key, int fallback, java.util.function.IntPredicate valid)
            throws SQLException {
        String v = setting(c, key);
        if (v == null) {
            return fallback;
        }
        try {
            int n = Integer.parseInt(v);
            return valid.test(n) ? n : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    // ===================================================================================== internals

    /**
     * For tests: runs {@code hook} at the start of every store method, before the store's lock is taken (so it may
     * edit the file through another connection, as someone with write access to the data volume could).
     */
    void beforeEachTransaction(Runnable hook) {
        this.beforeTransaction = hook;
    }

    private <T> T tx(boolean write, Work<T> work) {
        Runnable hook = beforeTransaction;
        if (hook != null) {
            hook.run();
        }
        lock.lock();
        try {
            if (status != BatchStoreStatus.OK) {
                throw new BatchStoreUnavailableException(unavailableMessage());
            }
            Connection c = db.connection();
            try {
                if (!write) {
                    return work.run(c);
                }
                c.setAutoCommit(false);
                try {
                    T result = work.run(c);
                    c.commit();
                    return result;
                } catch (SQLException | GeneralSecurityException | RuntimeException e) {
                    c.rollback();
                    throw e;
                } finally {
                    c.setAutoCommit(true);
                }
            } catch (SQLException e) {
                if (BatchDatabase.isCorruption(e)) {
                    status = BatchStoreStatus.CORRUPT;
                    reason = "SQLite reported corruption";
                    db.close();
                    log.error("Batch storage reported corruption ({}); every batch feature is off until the gateway "
                            + "is restarted with a restored {}.", BatchDatabase.describe(e), BatchDatabase.FILE_NAME);
                    throw new BatchStoreUnavailableException(unavailableMessage());
                }
                log.warn("Batch storage operation failed ({})", BatchDatabase.describe(e));
                throw new BatchStoreUnavailableException("The batch storage operation failed.");
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("batch encryption failed");
            }
        } finally {
            lock.unlock();
        }
    }

    private SecretKey key() {
        return keys.batchKey().orElseThrow(GatewayException::vaultLocked);
    }

    private static byte[] encryptValues(SecretKey key, long batch, byte[] batchId, int position, String job,
                                        Map<String, String> v) {
        return BatchCrypto.encrypt(key, BatchCrypto.Kind.VALUES, batch, batchId, position, job,
                BatchCrypto.encodeValues(v));
    }

    private static byte[] encryptDefinitions(SecretKey key, long batch, byte[] batchId, int position, String job,
                                             List<ParamDefinition> d) {
        return BatchCrypto.encrypt(key, BatchCrypto.Kind.DEFINITIONS, batch, batchId, position, job,
                BatchCrypto.encodeDefinitions(d));
    }

    private static RunValues decryptRun(SecretKey key, long batch, byte[] batchId, int position, String job,
                                        byte[] values, byte[] definitions) {
        try {
            if (job == null || !JobName.isValid(job) || !JobName.parse(job).fullName().equals(job)) {
                throw new IllegalArgumentException("bad job");
            }
            Map<String, String> v = BatchCrypto.decodeValues(
                    BatchCrypto.decrypt(key, BatchCrypto.Kind.VALUES, batch, batchId, position, job, values));
            List<ParamDefinition> d = definitions == null ? null : BatchCrypto.decodeDefinitions(
                    BatchCrypto.decrypt(key, BatchCrypto.Kind.DEFINITIONS, batch, batchId, position, job, definitions));
            return new RunValues(v, d);
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new DamagedRunException(batch, position);
        }
    }

    // ------------------------------------------------------------------ sealed rows (decision H15)

    /**
     * A batch row as read.
     *
     * @param record   the row, or {@code null} if a column is invalid
     * @param batchId  the stored batch id
     * @param runCount the stored number of runs
     * @param sealed   the seal verified (never without a key)
     */
    private record Header(long number, BatchRecord record, byte[] batchId, long runCount, boolean sealed) {
        boolean genuine() {
            return sealed && record != null;
        }
    }

    /**
     * A run row as read.
     *
     * @param run    the row, or {@code null} if a column is invalid
     * @param sealed its seal verified for its genuine batch row (never without a key)
     */
    private record Row(RunRecord run, byte[] values, byte[] definitions, boolean sealed) {
    }

    /** @param key {@code null}: the seal is not checked; @return {@code null} if there is no such batch row */
    private static Header readHeader(Connection c, SecretKey key, long number) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT " + BATCH_COLUMNS + ", seal FROM batch WHERE number = ?")) {
            ps.setLong(1, number);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                byte[] id = rs.getObject(2) instanceof byte[] b ? b : null;
                Object count = rs.getObject(3);
                long runCount = count instanceof Integer || count instanceof Long ? ((Number) count).longValue() : 0;
                boolean sealed = key != null && id != null && id.length == BatchDatabase.BATCH_ID_BYTES
                        && runCount >= 1 && runCount <= Limits.MAX_MAX_BATCH_RUNS
                        && sealOk(key, BatchCrypto.HEADER_PURPOSE, rs, BATCH_COLUMN_COUNT, BATCH_OPTIONAL, null);
                return new Header(number, readBatch(rs), id, runCount, sealed);
            }
        }
    }

    /** The run rows of a batch in position order; seals are checked against {@code h} (none without key or header). */
    private static List<Row> readRows(Connection c, SecretKey key, Header h, long batch) throws SQLException {
        List<Row> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(ROW_SELECT + " WHERE batch = ? ORDER BY position")) {
            ps.setLong(1, batch);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(row(rs, key, h));
                }
            }
        }
        return out;
    }

    /** @return {@code null} if there is no such run row */
    private static Row readRow(Connection c, SecretKey key, Header h, long batch, int position) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(ROW_SELECT + " WHERE batch = ? AND position = ?")) {
            ps.setLong(1, batch);
            ps.setInt(2, position);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? row(rs, key, h) : null;
            }
        }
    }

    private static Row row(ResultSet rs, SecretKey key, Header h) throws SQLException {
        boolean sealed = key != null && h != null && h.genuine()
                && sealOk(key, BatchCrypto.RUN_STATE_PURPOSE, rs, RUN_COLUMN_COUNT, RUN_OPTIONAL, h.batchId());
        return new Row(readRun(rs), rs.getBytes("values_blob"), rs.getBytes("definitions_blob"), sealed);
    }

    /**
     * The content of a row seal: {@code prefix} (the batch id of a run row) and the first {@code columns} columns of
     * the current row of {@code rs}, each value exactly as stored ({@link BatchCrypto#column}); this is the whole
     * content of version 3. Then each column of {@code optional} (added in version 4) whose value is not NULL, as a
     * tagged extension ({@link BatchCrypto#optionalColumn}). A row without values in the new columns therefore has
     * exactly the content it had in version 3, and its version 3 seal still verifies; a value added, changed or removed
     * in a new column changes the content.
     */
    private static byte[] content(ResultSet rs, int columns, List<String> optional, byte[] prefix)
            throws SQLException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(256);
        try (java.io.DataOutputStream out = new java.io.DataOutputStream(bos)) {
            if (prefix != null) {
                out.writeInt(prefix.length);
                out.write(prefix);
            }
            out.writeInt(columns);
            for (int i = 1; i <= columns; i++) {
                BatchCrypto.column(out, rs.getObject(i));
            }
            for (String name : optional) {
                BatchCrypto.optionalColumn(out, name, rs.getObject(name));
            }
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return bos.toByteArray();
    }

    /** Whether the seal in column {@code seal} authenticates the row; never throws for a bad row. */
    private static boolean sealOk(SecretKey key, String purpose, ResultSet rs, int columns, List<String> optional,
                                  byte[] prefix) throws SQLException {
        try {
            return rs.getObject("seal") instanceof byte[] seal
                    && BatchCrypto.verifySeal(key, purpose, content(rs, columns, optional, prefix), seal);
        } catch (IllegalArgumentException e) {
            return false; // a value of an unexpected type
        }
    }

    /** Seals the batch row again from its columns as now stored (inside the caller's write transaction). */
    private static void resealHeader(Connection c, SecretKey key, long number) throws SQLException {
        byte[] seal;
        try (PreparedStatement ps = c.prepareStatement("SELECT " + BATCH_COLUMNS + " FROM batch WHERE number = ?")) {
            ps.setLong(1, number);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("no such batch");
                }
                seal = BatchCrypto.seal(key, BatchCrypto.HEADER_PURPOSE, content(rs, BATCH_COLUMN_COUNT, BATCH_OPTIONAL,
                        null));
            }
        }
        try (PreparedStatement ps = c.prepareStatement("UPDATE batch SET seal = ? WHERE number = ?")) {
            ps.setBytes(1, seal);
            ps.setLong(2, number);
            ps.executeUpdate();
        }
    }

    /** Seals a run row again from its columns as now stored (inside the caller's write transaction). */
    private static void resealRun(Connection c, SecretKey key, byte[] batchId, long batch, int position)
            throws SQLException {
        byte[] seal;
        try (PreparedStatement ps = c.prepareStatement("SELECT " + RUN_COLUMNS + " FROM batch_run WHERE batch = ?"
                + " AND position = ?")) {
            ps.setLong(1, batch);
            ps.setInt(2, position);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("no such run");
                }
                seal = BatchCrypto.seal(key, BatchCrypto.RUN_STATE_PURPOSE, content(rs, RUN_COLUMN_COUNT, RUN_OPTIONAL,
                        batchId));
            }
        }
        try (PreparedStatement ps = c.prepareStatement("UPDATE batch_run SET seal = ? WHERE batch = ? AND position = ?")) {
            ps.setBytes(1, seal);
            ps.setLong(2, batch);
            ps.setInt(3, position);
            ps.executeUpdate();
        }
    }

    /**
     * What is known of a damaged run: only its place and its stored job name (not authenticated, for display). It is
     * UNKNOWN with every request marked as done and no queue item or build, so nothing is ever sent for it.
     */
    private static RunRecord damagedView(RunRecord r) {
        return new RunRecord(r.batch(), r.position(), r.job(), null, RunStatus.UNKNOWN, true, null, null, null,
                DamagedRunException.DAMAGED_REASON, null, null, null, null, null, null, List.of(), true, true, false,
                null);
    }

    private static String cleanName(String raw) {
        String name = BatchText.clean(raw == null ? "" : raw.strip(), MAX_NAME_LENGTH).strip();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("a name is required");
        }
        return name;
    }

    /** @return the record, or {@code null} (logged) if a column is invalid */
    private static BatchRecord readBatch(ResultSet rs) throws SQLException {
        long number = rs.getLong("number");
        try {
            String name = rs.getString("name");
            String source = rs.getString("source");
            if (name == null || source == null
                    || !(source.equals(UI_SOURCE) || source.startsWith(AGENT_SOURCE_PREFIX))) {
                throw new IllegalArgumentException("bad batch row");
            }
            String rerunKind = rs.getString("rerun_kind");
            Long delay = longOrNull(rs, "delay_seconds");
            if (delay != null && (delay < NewBatch.MIN_DELAY_SECONDS || delay > NewBatch.MAX_DELAY_SECONDS)) {
                throw new IllegalArgumentException("bad delay");
            }
            return new BatchRecord(number, BatchText.clean(name, MAX_NAME_LENGTH),
                    BatchText.clean(source, MAX_SOURCE_LENGTH), rs.getString("source_token_id"),
                    BatchStatus.valueOf(rs.getString("status")), Instant.ofEpochMilli(rs.getLong("created_ms")),
                    instant(rs, "started_ms"), instant(rs, "finished_ms"), instant(rs, "stop_requested_ms"),
                    longOrNull(rs, "rerun_of"),
                    rerunKind == null ? null : RerunKind.ofLabel(rerunKind),
                    longOrNull(rs, "template_id"),
                    BatchText.clean(rs.getString("template_name"), MAX_NAME_LENGTH),
                    BatchText.clean(rs.getString("confirmed_by"), 16),
                    delay == null ? null : delay.intValue());
        } catch (RuntimeException e) {
            log.warn("Batch #{} has an invalid stored row; it is treated as damaged", number);
            return null;
        }
    }

    /** @return the record, or {@code null} (logged) if a column is invalid */
    private static RunRecord readRun(ResultSet rs) throws SQLException {
        long batch = rs.getLong(1);
        int position = rs.getInt(2);
        try {
            String job = rs.getString(3);
            if (job == null) {
                throw new IllegalArgumentException("no job");
            }
            JobName name = JobName.parse(job);
            if (!name.fullName().equals(job) || position < 1) {
                throw new IllegalArgumentException("bad job");
            }
            String kind = rs.getString(4);
            Integer merged = intOrNull(rs, 9);
            if (merged != null && (merged < 1 || merged >= position)) {
                throw new IllegalArgumentException("bad merge link");
            }
            Long queueId = longOrNull(rs, 7);
            Integer build = intOrNull(rs, 8);
            if (queueId != null && queueId <= 0 || build != null && build <= 0) {
                throw new IllegalArgumentException("bad id");
            }
            // a send time without the sent mark is never written by the gateway; its seal fails (damaged run)
            boolean sent = rs.getInt(6) == 1;
            Instant sentAt = instant(rs, "sent_ms");
            return new RunRecord(batch, position, name, kind == null ? null : JobKind.valueOf(kind),
                    RunStatus.valueOf(rs.getString(5)), sent, queueId, build, merged,
                    BatchText.clean(rs.getString(10), MAX_TEXT_LENGTH), BatchText.clean(rs.getString(11), MAX_TEXT_LENGTH),
                    instant(rs, 12), instant(rs, 13), instant(rs, 14), longOrNull(rs, 15),
                    parseTests(rs.getString(16)), parseStages(rs.getString(17)), rs.getInt(18) == 1,
                    rs.getInt(19) == 1, rs.getInt(20) == 1, sentAt);
        } catch (RuntimeException e) {
            log.warn("Run {} of batch #{} has an invalid stored row; it is treated as damaged", position, batch);
            return null;
        }
    }

    /**
     * The stored columns of a template as read, and whether they form a valid template (positions 1..n without gaps,
     * canonical job names, a name, at least one job). Invalid columns are kept as read; such a template is damaged.
     */
    private record RawTemplate(BatchCrypto.TemplateFields fields, boolean valid) {
    }

    /** @return the raw template, or {@code null} if there is no template with this id */
    private static RawTemplate readRawTemplate(Connection c, long id) throws SQLException {
        String name;
        String description;
        Long clonedFrom;
        String clonedFromName;
        long created;
        try (PreparedStatement ps = c.prepareStatement("SELECT name, description, cloned_from, cloned_from_name,"
                + " created_ms FROM template WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                name = rs.getString(1);
                description = rs.getString(2);
                clonedFrom = longOrNull(rs, 3);
                clonedFromName = rs.getString(4);
                created = rs.getLong(5);
            }
        }
        boolean valid = name != null && !BatchText.clean(name, MAX_NAME_LENGTH).isBlank();
        List<String> jobs = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT position, job FROM template_item WHERE template = ?"
                + " ORDER BY position")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String job = rs.getString(2);
                    if (rs.getInt(1) != jobs.size() + 1 || job == null || !JobName.isValid(job)
                            || !JobName.parse(job).fullName().equals(job)) {
                        valid = false;
                    }
                    jobs.add(job == null ? "" : job);
                }
            }
        }
        valid &= !jobs.isEmpty() && jobs.size() <= Limits.MAX_MAX_BATCH_RUNS;
        return new RawTemplate(new BatchCrypto.TemplateFields(id, name == null ? "" : name, description, clonedFrom,
                clonedFromName, created, jobs), valid);
    }

    /**
     * Reads and checks one template.
     *
     * @return a {@link TemplateRecord} if it passes the integrity check, a {@link DamagedTemplate} if not, or
     *         {@code null} if there is no template with this id
     */
    private Object readTemplate(Connection c, SecretKey key, long id) throws SQLException {
        RawTemplate raw = readRawTemplate(c, id);
        if (raw == null) {
            return null;
        }
        BatchCrypto.TemplateFields f = raw.fields();
        byte[] tag = null;
        try (PreparedStatement ps = c.prepareStatement("SELECT tag FROM template_seal WHERE template = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    tag = rs.getBytes(1);
                }
            }
        }
        if (!raw.valid() || tag == null || !BatchCrypto.verifyTemplate(key, f, tag)) {
            warnDamaged(id);
            String name = BatchText.clean(f.name(), MAX_NAME_LENGTH).strip();
            return new DamagedTemplate(id, name.isEmpty() ? "(no name)" : name, Instant.ofEpochMilli(f.createdMs()));
        }
        String description = f.description();
        return new TemplateRecord(id, BatchText.clean(f.name(), MAX_NAME_LENGTH),
                description == null ? null : description.length() > MAX_TEMPLATE_DESCRIPTION_LENGTH
                        ? description.substring(0, MAX_TEMPLATE_DESCRIPTION_LENGTH) : description,
                f.jobs().stream().map(JobName::parse).toList(), f.clonedFrom(),
                BatchText.clean(f.clonedFromName(), MAX_NAME_LENGTH), Instant.ofEpochMilli(f.createdMs()));
    }

    /** Ids of the templates whose name contains {@code query} ({@code null} or blank = all), by name. */
    private static List<Long> templateIds(Connection c, String query) throws SQLException {
        List<Long> ids = new ArrayList<>();
        String sql = "SELECT id FROM template" + (query == null || query.isBlank() ? ""
                : " WHERE name LIKE ? ESCAPE '\\'") + " ORDER BY name COLLATE NOCASE, id";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            if (query != null && !query.isBlank()) {
                ps.setString(1, "%" + escapeLike(query.strip()) + "%");
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.add(rs.getLong(1));
                }
            }
        }
        return ids;
    }

    /** Throws {@link #unexpectedRows} if {@code sql} (one {@code ?} for {@code id}) finds a row. */
    private static void requireNoRows(Connection c, String sql, long id, String what) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    throw unexpectedRows(what, id);
                }
            }
        }
    }

    /**
     * The refusal of a save that found rows it did not write (the file was edited outside the gateway); thrown inside
     * the write transaction, so nothing is stored.
     */
    private static BatchStoreUnavailableException unexpectedRows(String what, long id) {
        log.warn("Batch storage holds rows for the new {} {} that the gateway did not write; nothing was saved", what,
                id);
        return new BatchStoreUnavailableException("Batch storage holds unexpected data (" + BatchDatabase.FILE_NAME
                + " was changed outside the gateway), so nothing was saved. Restore " + BatchDatabase.FILE_NAME
                + " from a backup.");
    }

    private static void writeSeal(Connection c, SecretKey key, BatchCrypto.TemplateFields f) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO template_seal (template, tag) VALUES (?, ?)")) {
            ps.setLong(1, f.id());
            ps.setBytes(2, BatchCrypto.sealTemplate(key, f));
            ps.executeUpdate();
        }
    }

    /** Logs a damaged template at most once per {@link #DAMAGED_WARN_EVERY}, with its id only. */
    private void warnDamaged(long id) {
        long now = nanoTime.getAsLong();
        Long last = damagedWarned.get(id);
        if (last == null || now - last >= DAMAGED_WARN_EVERY.toNanos()) {
            if (last == null && damagedWarned.size() >= DAMAGED_WARN_MAX) {
                // bounded: entries whose interval has passed are dropped; if all are recent, all are (worst case: one
                // more warning per template)
                damagedWarned.values().removeIf(t -> now - t >= DAMAGED_WARN_EVERY.toNanos());
                if (damagedWarned.size() >= DAMAGED_WARN_MAX) {
                    damagedWarned.clear();
                }
            }
            damagedWarned.put(id, now);
            log.warn("Template {} failed the integrity check; it is treated as damaged", id);
        }
    }

    private static List<JobName> readCart(Connection c) throws SQLException {
        List<JobName> out = new ArrayList<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT job FROM cart_item ORDER BY position")) {
            while (rs.next()) {
                String job = rs.getString(1);
                if (job != null && JobName.isValid(job)) {
                    out.add(JobName.parse(job));
                }
            }
        }
        return out;
    }

    private static void writeCart(Connection c, List<JobName> cart) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("DELETE FROM cart_item");
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO cart_item (position, job) VALUES (?, ?)")) {
            int position = 0;
            for (JobName j : cart) {
                ps.setInt(1, ++position);
                ps.setString(2, j.fullName());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private static String setting(Connection c, String key) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT value FROM ui_setting WHERE key = ?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static void putSetting(Connection c, String key, String value) throws SQLException {
        if (value == null) {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM ui_setting WHERE key = ?")) {
                ps.setString(1, key);
                ps.executeUpdate();
            }
            return;
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO ui_setting (key, value) VALUES (?, ?)"
                + " ON CONFLICT (key) DO UPDATE SET value = excluded.value")) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.executeUpdate();
        }
    }

    private static String testsJson(TestSummary t) {
        if (t == null) {
            return null;
        }
        ObjectNode o = MAPPER.createObjectNode();
        o.put("total", t.total());
        o.put("failed", t.failed());
        o.put("skipped", t.skipped());
        return MAPPER.writeValueAsString(o);
    }

    /** Display data: unreadable JSON is shown as "no data", never as an error. */
    private static TestSummary parseTests(String json) {
        if (json == null) {
            return null;
        }
        try {
            JsonNode o = MAPPER.readTree(json);
            if (o.get("total") == null || !o.get("total").isInt() || o.get("failed") == null
                    || !o.get("failed").isInt() || o.get("skipped") == null || !o.get("skipped").isInt()) {
                return null;
            }
            return new TestSummary(o.get("total").intValue(), o.get("failed").intValue(), o.get("skipped").intValue());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String stagesJson(List<StageCell> stages) {
        if (stages.isEmpty()) {
            return null;
        }
        if (stages.size() > MAX_STAGES) {
            throw new IllegalArgumentException("too many stages");
        }
        ArrayNode a = MAPPER.createArrayNode();
        for (StageCell s : stages) {
            ObjectNode o = a.addObject();
            o.put("id", s.id());
            o.put("name", s.name());
            o.put("status", s.status());
            if (s.started() == null) {
                o.putNull("startMs");
            } else {
                o.put("startMs", s.started().toEpochMilli());
            }
            o.put("durationMs", s.durationMs());
            o.put("slow", s.slow());
            if (s.medianMs() == null) {
                o.putNull("medianMs");
            } else {
                o.put("medianMs", s.medianMs());
            }
        }
        return MAPPER.writeValueAsString(a);
    }

    /** Display data: unreadable JSON is shown as "no stages", never as an error. */
    private static List<StageCell> parseStages(String json) {
        if (json == null) {
            return List.of();
        }
        try {
            JsonNode a = MAPPER.readTree(json);
            if (!a.isArray() || a.size() > MAX_STAGES) {
                return List.of();
            }
            List<StageCell> out = new ArrayList<>();
            for (JsonNode o : a) {
                JsonNode start = o.get("startMs");
                JsonNode median = o.get("medianMs");
                out.add(new StageCell(o.path("id").asString(""), o.path("name").asString(""),
                        o.path("status").asString(""),
                        start == null || !start.isIntegralNumber() ? null : Instant.ofEpochMilli(start.longValue()),
                        o.path("durationMs").asLong(0), o.path("slow").asBoolean(false),
                        median == null || !median.isIntegralNumber() ? null : median.longValue()));
            }
            return out;
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static void bind(PreparedStatement ps, List<Object> args) throws SQLException {
        for (int i = 0; i < args.size(); i++) {
            Object a = args.get(i);
            if (a instanceof Integer n) {
                ps.setInt(i + 1, n);
            } else {
                ps.setString(i + 1, (String) a);
            }
        }
    }

    private static Long longOrNull(ResultSet rs, String column) throws SQLException {
        long v = rs.getLong(column);
        return rs.wasNull() ? null : v;
    }

    private static Long longOrNull(ResultSet rs, int column) throws SQLException {
        long v = rs.getLong(column);
        return rs.wasNull() ? null : v;
    }

    private static Integer intOrNull(ResultSet rs, int column) throws SQLException {
        long v = rs.getLong(column);
        if (rs.wasNull()) {
            return null;
        }
        if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("value out of range");
        }
        return (int) v;
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        long v = rs.getLong(column);
        return rs.wasNull() ? null : Instant.ofEpochMilli(v);
    }

    private static Instant instant(ResultSet rs, int column) throws SQLException {
        long v = rs.getLong(column);
        return rs.wasNull() ? null : Instant.ofEpochMilli(v);
    }

    private static void setInstant(PreparedStatement ps, int i, Instant v) throws SQLException {
        if (v == null) {
            ps.setNull(i, Types.INTEGER);
        } else {
            ps.setLong(i, v.toEpochMilli());
        }
    }

    private static void setLong(PreparedStatement ps, int i, Long v) throws SQLException {
        if (v == null) {
            ps.setNull(i, Types.INTEGER);
        } else {
            ps.setLong(i, v);
        }
    }

    private static void setInt(PreparedStatement ps, int i, Integer v) throws SQLException {
        if (v == null) {
            ps.setNull(i, Types.INTEGER);
        } else {
            ps.setInt(i, v);
        }
    }
}
