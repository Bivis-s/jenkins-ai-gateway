package io.jgw.history;

import io.jgw.core.GatewaySettings;
import io.jgw.core.GatewaySettingsProvider;
import io.jgw.core.JournalEntry;
import io.jgw.core.JournalKeyProvider;
import io.jgw.core.JournalRecorder;
import io.jgw.core.JournalRetention;
import io.jgw.core.VaultLockListener;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import javax.crypto.SecretKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The journal: SQLite file {@code <data-dir>/journal.db}, one table, schema version in
 * {@code PRAGMA user_version}; see {@link JournalDatabase} for the file handling.
 *
 * <p><b>Writing.</b> {@link #record} sanitizes the entry and encrypts its sensitive details on the caller thread
 * (so the vault state at the time of the event decides whether details are kept), then hands the row to a
 * bounded queue. A single daemon writer thread inserts rows in batches, in one transaction per batch. Recording
 * never throws. Ordinary records may use at most {@value #QUEUE_CAPACITY} queue slots and are dropped when those
 * are taken; {@linkplain JournalImportance important} records (triggers, stops, admin events) additionally have
 * {@value #IMPORTANT_RESERVE} reserved slots, and only when even those are full does the caller wait up to
 * {@value #IMPORTANT_OFFER_WAIT_MS} ms before the record is dropped. A dropped record (also: database unavailable,
 * write error) is counted; the counts are persisted in the database and shown on the History screen
 * ({@link #lossStats()}), and a rate-limited warning without record contents is logged.
 *
 * <p><b>Retention (decision E18).</b> The administrator's settings in the vault ({@link GatewaySettings}): an age
 * limit (Forever by default: nothing is deleted by age; or 1 year, 90 or 30 days) and a size cap on database + WAL
 * (default 1 GiB). The settings are read through {@link GatewaySettingsProvider} and the last value seen is kept, so
 * a locked vault keeps the rules it had. While they were never seen (vault locked since the gateway started) nothing
 * is deleted by age and the cap is the largest allowed one ({@link GatewaySettings#MAX_JOURNAL_MAX_BYTES}): nothing
 * is deleted on a guess. Checked when the database is opened, every {@value #SIZE_CHECK_EVERY} inserts (size),
 * hourly (age and size), after an unlock and after the settings were changed. Size: the oldest <i>ordinary</i> rows
 * are deleted first; important rows only once no ordinary row is left. Rows deleted by the size cap are counted
 * (persisted, shown on the Journal screen); deletion by age is the configured rule and is not counted. The space is
 * reclaimed with {@code PRAGMA incremental_vacuum} plus a WAL checkpoint.
 *
 * <p><b>Export.</b> {@link #export} streams the matching rows oldest first in pages of {@value #EXPORT_PAGE} rows,
 * holding the database lock only while a page is read; decrypting and writing happen outside it. One export runs at
 * a time.
 *
 * <p><b>Never a source of policy.</b> This class exposes recording and display queries only. A deleted, edited,
 * replaced or corrupt file can at worst make the journal unavailable or lose history (see
 * {@link JournalDatabase}); details are only ever returned after AES-GCM authentication.
 */
@Component
public class SqliteJournal implements JournalRecorder, JournalQueryService, VaultLockListener {

    /** Rows per page of an export. */
    static final int EXPORT_PAGE = 1000;
    /** Queue slots ordinary records may use. */
    static final int QUEUE_CAPACITY = 10_000;
    /** Further slots only important records may use. */
    static final int IMPORTANT_RESERVE = 2_000;
    /** How long recording an important record may wait when even the reserve is full. */
    static final long IMPORTANT_OFFER_WAIT_MS = 2_000;
    /** Slots for maintenance tasks (flush, retention, open, stop). */
    private static final int TASK_SLOTS = 64;
    static final int BATCH = 256;
    static final int SIZE_CHECK_EVERY = 200;
    static final int MAX_OFFSET = 10_000_000;
    private static final long AGE_CHECK_INTERVAL_MS = TimeUnit.HOURS.toMillis(1);
    private static final long FILE_CHECK_INTERVAL_MS = TimeUnit.SECONDS.toMillis(10);
    private static final long REOPEN_BACKOFF_MS = TimeUnit.SECONDS.toMillis(30);
    private static final long WARN_INTERVAL_MS = TimeUnit.MINUTES.toMillis(1);
    private static final long MAX_FUTURE_SKEW_MS = TimeUnit.DAYS.toMillis(1);
    private static final long QUERY_LOCK_WAIT_MS = 5_000;

    static final int DETAILS_NONE = 0;
    static final int DETAILS_ENCRYPTED = 1;
    static final int DETAILS_NOT_STORED_LOCKED = 2;

    private static final String INSERT = "INSERT INTO journal (time_ms, request_id, source, operation, job, build,"
            + " status, duration_ms, error, details_state, details, batch) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)";
    private static final String ROW_COLUMNS = "id, time_ms, request_id, source, operation, job, build, status,"
            + " duration_ms, error, details_state, batch";

    private static final Logger log = LoggerFactory.getLogger(SqliteJournal.class);

    private sealed interface Work permits PendingRow, Task, Stop {
    }

    /** A sanitized, ready-to-insert row. {@code details} is ciphertext or {@code null}. */
    private record PendingRow(long timeMs, String requestId, String source, String operation, String job,
                              String build, String status, long durationMs, String error, int detailsState,
                              byte[] details, boolean important, Long batch) implements Work {
    }

    private record Task(Runnable action) implements Work {
    }

    private record Stop() implements Work {
    }

    /**
     * Retention rules in effect.
     *
     * @param maxAge    {@code null} = no deletion by age
     * @param maxBytes  size cap of database + WAL
     * @param retention the administrator's setting, {@code null} while unknown or for fixed test limits
     */
    record Retention(Duration maxAge, long maxBytes, JournalRetention retention) {
    }

    private final Path dataDir;
    private final Supplier<Optional<SecretKey>> keys;
    private final Supplier<Optional<GatewaySettings>> settings;
    /** Fixed limits (tests) instead of the settings, or {@code null}. */
    private final Retention fixed;
    private final Clock clock;
    private final Semaphore exports = new Semaphore(1);
    /** The last settings seen; kept while the vault is locked. */
    private volatile GatewaySettings lastSettings;

    private final LinkedBlockingQueue<Work> queue =
            new LinkedBlockingQueue<>(QUEUE_CAPACITY + IMPORTANT_RESERVE + TASK_SLOTS);
    /** Ordinary rows currently in the queue (bounded by {@link #QUEUE_CAPACITY}). */
    private final AtomicInteger ordinaryQueued = new AtomicInteger();
    private final Thread writer;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, Long> lastWarn = new ConcurrentHashMap<>();
    /** Dropped by this process since start (all / important). */
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong droppedImportant = new AtomicLong();
    /** Dropped but not yet added to the persisted counters (all / important). */
    private final AtomicLong unpersistedDropped = new AtomicLong();
    private final AtomicLong unpersistedDroppedImportant = new AtomicLong();

    // guarded by lock
    private JournalDatabase db;
    private boolean forceMoveAside;
    private long nextOpenAttemptMs;
    private int insertsSinceSizeCheck;
    private boolean closed;

    private volatile JournalAvailability availability = JournalAvailability.UNAVAILABLE;
    private volatile boolean stopping;

    // writer thread only
    private long nextAgeCheckMs;
    private long nextFileCheckMs;

    @Autowired
    public SqliteJournal(@Value("${gateway.data-dir:./data}") String dataDir,
                         ObjectProvider<JournalKeyProvider> keyProviders,
                         ObjectProvider<GatewaySettingsProvider> settingsProviders) {
        this(Path.of(dataDir), () -> {
            JournalKeyProvider p = keyProviders.getIfUnique();
            return p == null ? Optional.empty() : p.journalKey();
        }, () -> {
            GatewaySettingsProvider p = settingsProviders.getIfUnique();
            return p == null ? Optional.empty() : p.current();
        }, Clock.systemUTC());
    }

    /** For tests: injectable key source, settings source and clock. */
    SqliteJournal(Path dataDir, Supplier<Optional<SecretKey>> keys, Supplier<Optional<GatewaySettings>> settings,
                  Clock clock) {
        this(dataDir, keys, settings, null, clock);
    }

    /** For tests: fixed retention limits (they may be below the bounds of the settings). */
    SqliteJournal(Path dataDir, Supplier<Optional<SecretKey>> keys, Clock clock, Duration maxAge, long maxBytes) {
        this(dataDir, keys, Optional::empty, new Retention(maxAge, maxBytes, null), clock);
    }

    private SqliteJournal(Path dataDir, Supplier<Optional<SecretKey>> keys,
                          Supplier<Optional<GatewaySettings>> settings, Retention fixed, Clock clock) {
        this.dataDir = dataDir;
        this.keys = keys;
        this.settings = settings;
        this.fixed = fixed;
        this.clock = clock;
        this.nextAgeCheckMs = monotonicMs() + AGE_CHECK_INTERVAL_MS;
        this.nextFileCheckMs = monotonicMs() + FILE_CHECK_INTERVAL_MS;
        queue.add(new Task(this::openNow)); // open (with retention) in the background, not on the startup path
        writer = new Thread(this::writerLoop, "jgw-journal-writer");
        writer.setDaemon(true);
        writer.start();
    }

    // ============================================================================================ recording

    @Override
    public void record(JournalEntry entry) {
        if (entry == null || stopping) {
            return;
        }
        PendingRow row;
        try {
            row = prepare(entry);
        } catch (RuntimeException e) {
            countDropped(1, JournalImportance.isImportant(entry.operation()) ? 1 : 0);
            warn("record", "Journal record could not be prepared ({}); it was dropped.", e.getClass().getSimpleName());
            return;
        }
        if (row.important() ? enqueueImportant(row) : enqueueOrdinary(row)) {
            return;
        }
        countDropped(1, row.important() ? 1 : 0);
        warn(row.important() ? "queue-important" : "queue", "Journal queue is full; {} records are being dropped "
                + "({} so far).", row.important() ? "important" : "ordinary", dropped.get());
    }

    private boolean enqueueOrdinary(PendingRow row) {
        if (ordinaryQueued.incrementAndGet() <= QUEUE_CAPACITY && queue.offer(row)) {
            return true;
        }
        ordinaryQueued.decrementAndGet();
        return false;
    }

    /** Uses the reserved slots; waits briefly only when even those are taken. */
    private boolean enqueueImportant(PendingRow row) {
        if (queue.offer(row)) {
            return true;
        }
        try {
            return queue.offer(row, IMPORTANT_OFFER_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void countDropped(long n, long important) {
        dropped.addAndGet(n);
        unpersistedDropped.addAndGet(n);
        if (important > 0) {
            droppedImportant.addAndGet(important);
            unpersistedDroppedImportant.addAndGet(important);
        }
    }

    private PendingRow prepare(JournalEntry e) {
        long now = clock.millis();
        long t;
        try {
            t = e.time().toEpochMilli();
        } catch (ArithmeticException ex) {
            t = now;
        }
        if (t < 0 || t > now + MAX_FUTURE_SKEW_MS) {
            t = now;
        }
        String requestId = TextSanitizer.clean(e.requestId(), TextSanitizer.MAX_REQUEST_ID);
        String source = TextSanitizer.clean(e.source(), TextSanitizer.MAX_SOURCE);
        String operation = TextSanitizer.clean(e.operation(), TextSanitizer.MAX_OPERATION);
        String job = TextSanitizer.clean(e.job(), TextSanitizer.MAX_JOB);
        String build = TextSanitizer.clean(e.build(), TextSanitizer.MAX_BUILD);
        String status = TextSanitizer.clean(e.statusText(), TextSanitizer.MAX_STATUS);
        String error = TextSanitizer.clean(e.error(), TextSanitizer.MAX_ERROR);
        long duration = Math.max(0L, e.durationMs());
        Long batch = e.batch() != null && e.batch() > 0 ? e.batch() : null;

        int state = DETAILS_NONE;
        byte[] blob = null;
        if (DetailsCodec.hasContent(e.sensitive())) {
            state = DETAILS_NOT_STORED_LOCKED;
            Optional<SecretKey> key = currentKey();
            if (key.isPresent()) {
                try {
                    blob = DetailsCodec.encrypt(key.get(), e.sensitive(),
                            DetailsCodec.aad(DetailsCodec.FORMAT_V2, t, requestId, source, operation, job, build, batch));
                    state = DETAILS_ENCRYPTED;
                } catch (GeneralSecurityException | RuntimeException ex) {
                    warn("encrypt", "Journal details could not be encrypted ({}); the record is stored without "
                            + "details.", ex.getClass().getSimpleName());
                }
            }
        }
        return new PendingRow(t, requestId, source, operation, job, build, status, duration, error, state, blob,
                JournalImportance.isImportant(operation), batch);
    }

    /** The journal key, only if it is a usable 256-bit AES key. Never cached (it may be destroyed on lock). */
    private Optional<SecretKey> currentKey() {
        try {
            Optional<SecretKey> k = keys.get();
            if (k == null || k.isEmpty()) {
                return Optional.empty();
            }
            byte[] enc = k.get().getEncoded();
            boolean ok = enc != null && enc.length == 32 && "AES".equalsIgnoreCase(k.get().getAlgorithm());
            if (enc != null) {
                Arrays.fill(enc, (byte) 0);
            }
            return ok ? k : Optional.empty();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    // ============================================================================================ writer thread

    private void writerLoop() {
        List<Work> batch = new ArrayList<>(BATCH);
        while (true) {
            Work first;
            try {
                first = queue.poll(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                first = queue.poll();
                if (first == null) {
                    return;
                }
            }
            try {
                if (first != null) {
                    batch.add(first);
                    queue.drainTo(batch, BATCH - 1);
                    boolean stop = process(batch);
                    batch.clear();
                    if (stop) {
                        return;
                    }
                }
                housekeeping();
            } catch (RuntimeException e) {
                batch.clear();
                warn("writer", "Journal writer failed ({}); continuing.", e.getClass().getSimpleName());
            }
        }
    }

    /** @return {@code true} on {@link Stop} */
    private boolean process(List<Work> batch) {
        List<PendingRow> rows = new ArrayList<>(batch.size());
        for (Work w : batch) {
            if (w instanceof PendingRow r && !r.important()) {
                ordinaryQueued.decrementAndGet(); // off the queue: frees an ordinary slot
            }
        }
        for (Work w : batch) {
            switch (w) {
                case PendingRow r -> rows.add(r);
                case Task t -> {
                    insert(rows);
                    rows.clear();
                    try {
                        t.action().run();
                    } catch (RuntimeException e) {
                        warn("task", "Journal maintenance task failed ({}).", e.getClass().getSimpleName());
                    }
                }
                case Stop s -> {
                    insert(rows);
                    return true;
                }
            }
        }
        insert(rows);
        return false;
    }

    private void insert(List<PendingRow> rows) {
        if (rows.isEmpty()) {
            return;
        }
        long important = rows.stream().filter(PendingRow::important).count();
        lock.lock();
        try {
            if (!ensureOpen()) {
                countDropped(rows.size(), important);
                warn("unavailable", "Journal is unavailable; records are being dropped ({} so far).", dropped.get());
                return;
            }
            Connection c = db.connection();
            long persistDropped = unpersistedDropped.get();
            long persistDroppedImportant = unpersistedDroppedImportant.get();
            try {
                c.setAutoCommit(false);
                try (PreparedStatement ps = c.prepareStatement(INSERT)) {
                    for (PendingRow r : rows) {
                        ps.setLong(1, r.timeMs());
                        setText(ps, 2, r.requestId());
                        ps.setString(3, r.source());
                        ps.setString(4, r.operation());
                        setText(ps, 5, r.job());
                        setText(ps, 6, r.build());
                        ps.setString(7, r.status());
                        ps.setLong(8, r.durationMs());
                        setText(ps, 9, r.error());
                        ps.setInt(10, r.detailsState());
                        if (r.details() == null) {
                            ps.setNull(11, Types.BLOB);
                        } else {
                            ps.setBytes(11, r.details());
                        }
                        if (r.batch() == null) {
                            ps.setNull(12, Types.INTEGER);
                        } else {
                            ps.setLong(12, r.batch());
                        }
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                addToStats(c, persistDropped, persistDroppedImportant, 0, 0);
                c.commit();
                unpersistedDropped.addAndGet(-persistDropped);
                unpersistedDroppedImportant.addAndGet(-persistDroppedImportant);
            } catch (SQLException e) {
                rollbackQuietly(c);
                countDropped(rows.size(), important);
                failure(e, "write", true);
                warn("dropped", "Journal records were dropped ({} so far).", dropped.get());
                return;
            } finally {
                autoCommitQuietly(c);
            }
            insertsSinceSizeCheck += rows.size();
            if (insertsSinceSizeCheck >= SIZE_CHECK_EVERY) {
                enforceSize();
            }
        } finally {
            lock.unlock();
        }
    }

    private void housekeeping() {
        long now = monotonicMs();
        if (now >= nextFileCheckMs) {
            nextFileCheckMs = now + FILE_CHECK_INTERVAL_MS;
            lock.lock();
            try {
                if (db != null && db.fileReplaced()) {
                    log.warn("journal.db was deleted or replaced while open; reopening it.");
                    closeDb();
                    nextOpenAttemptMs = 0;
                }
                if (db == null && !closed && now >= nextOpenAttemptMs) {
                    ensureOpen();
                }
                if (db != null && unpersistedDropped.get() > 0) {
                    persistDropCounts();
                }
            } finally {
                lock.unlock();
            }
        }
        if (now >= nextAgeCheckMs) {
            nextAgeCheckMs = now + AGE_CHECK_INTERVAL_MS;
            lock.lock();
            try {
                if (ensureOpen()) {
                    enforceRetention();
                }
            } finally {
                lock.unlock();
            }
        }
    }

    private void openNow() {
        lock.lock();
        try {
            ensureOpen();
        } finally {
            lock.unlock();
        }
    }

    // ============================================================================================ db lifecycle

    /** Caller holds the lock. Opens the database if needed (and allowed by the backoff). */
    private boolean ensureOpen() {
        if (closed) {
            availability = JournalAvailability.UNAVAILABLE;
            return false;
        }
        if (db != null) {
            return true;
        }
        long now = monotonicMs();
        if (now < nextOpenAttemptMs) {
            return false;
        }
        JournalDatabase d = new JournalDatabase(dataDir);
        JournalDatabase.Outcome o = d.open(forceMoveAside, clock.millis());
        forceMoveAside = false;
        switch (o) {
            case OPENED -> {
                db = d;
                try {
                    db.ensureStatsRow();
                } catch (SQLException e) {
                    failure(e, "open", true);
                    return false;
                }
                availability = JournalAvailability.AVAILABLE;
                insertsSinceSizeCheck = 0;
                enforceRetention();
                return db != null;
            }
            case NEWER_SCHEMA -> availability = JournalAvailability.NEWER_SCHEMA;
            case OLDER_SCHEMA -> availability = JournalAvailability.OLDER_SCHEMA;
            case FAILED -> availability = JournalAvailability.UNAVAILABLE;
        }
        nextOpenAttemptMs = now + REOPEN_BACKOFF_MS;
        return false;
    }

    /**
     * Caller holds the lock. Corruption: close and reopen at once (the file is moved aside). Other errors on the
     * write path: close and retry after a backoff. Query errors that are not corruption leave the db open.
     */
    private void failure(SQLException e, String what, boolean writePath) {
        warn("sql-" + what, "Journal {} failed ({}).", what, JournalDatabase.describe(e));
        if (JournalDatabase.isCorruption(e)) {
            closeDb();
            forceMoveAside = true;
            nextOpenAttemptMs = 0;
            availability = JournalAvailability.UNAVAILABLE;
        } else if (writePath) {
            closeDb();
            nextOpenAttemptMs = monotonicMs() + REOPEN_BACKOFF_MS;
            availability = JournalAvailability.UNAVAILABLE;
        }
    }

    private void closeDb() {
        if (db != null) {
            db.close();
            db = null;
        }
    }

    // ============================================================================================ retention

    /** Caller holds the lock and the db is open. */
    private void enforceRetention() {
        if (db == null) {
            return;
        }
        Retention r = retention();
        if (r.maxAge() != null) {
            long cutoff = clock.millis() - r.maxAge().toMillis();
            try (PreparedStatement ps = db.connection().prepareStatement("DELETE FROM journal WHERE time_ms < ?")) {
                ps.setLong(1, cutoff);
                int n = ps.executeUpdate();
                if (n > 0) {
                    log.info("Journal retention: removed {} records older than {} days.", n, r.maxAge().toDays());
                    reclaim();
                }
            } catch (SQLException e) {
                failure(e, "retention", true);
                return;
            }
        }
        enforceSize();
    }

    /**
     * The rules in effect: fixed test limits, else the current settings (remembered), else the last settings seen,
     * else (never seen) no age limit and the largest cap.
     */
    Retention retention() {
        if (fixed != null) {
            return fixed;
        }
        GatewaySettings s = null;
        try {
            Optional<GatewaySettings> current = settings.get();
            if (current != null && current.isPresent()) {
                s = current.get();
                lastSettings = s;
            }
        } catch (RuntimeException e) {
            // treated like a locked vault
        }
        if (s == null) {
            s = lastSettings;
        }
        if (s == null) {
            return new Retention(null, GatewaySettings.MAX_JOURNAL_MAX_BYTES, null);
        }
        return new Retention(s.journalRetention().maxAge().orElse(null), s.journalMaxBytes(), s.journalRetention());
    }

    /**
     * Caller holds the lock. Deletes the oldest rows until the files are below 90% of the limit: ordinary rows
     * first, important rows ({@link JournalImportance}) only when no ordinary row is left. Every deleted row is
     * counted in {@code journal_stats} in the same transaction as the delete.
     */
    private void enforceSize() {
        insertsSinceSizeCheck = 0;
        long maxBytes = retention().maxBytes();
        if (db == null || db.sizeOnDisk() <= maxBytes) {
            return;
        }
        try {
            reclaim();
            long size = db.sizeOnDisk();
            long target = maxBytes - maxBytes / 10;
            long removed = 0;
            long removedImportant = 0;
            for (int i = 0; i < 50 && size > target; i++) {
                long rows = count(null);
                if (rows == 0) {
                    break;
                }
                double fraction = Math.min(1.0, (double) (size - target) / size + 0.01);
                long n = Math.max(1L, (long) Math.ceil(rows * fraction));
                boolean important = count("NOT " + JournalImportance.SQL_IS_IMPORTANT) == 0;
                long deleted = evictOldest(n, important);
                removed += deleted;
                if (important) {
                    removedImportant += deleted;
                }
                reclaim();
                size = db.sizeOnDisk();
            }
            if (removed > 0) {
                log.warn("Journal retention: size limit reached, removed {} oldest records early ({} of them "
                        + "trigger/stop/admin records).", removed, removedImportant);
            }
        } catch (SQLException e) {
            failure(e, "retention", true);
        }
    }

    /** Deletes the {@code n} oldest ordinary (or important) rows and counts them, in one transaction. */
    private long evictOldest(long n, boolean important) throws SQLException {
        String where = important ? JournalImportance.SQL_IS_IMPORTANT : "NOT " + JournalImportance.SQL_IS_IMPORTANT;
        Connection c = db.connection();
        c.setAutoCommit(false);
        try {
            long deleted;
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM journal WHERE id IN (SELECT id FROM journal"
                    + " WHERE " + where + " ORDER BY time_ms, id LIMIT ?)")) {
                ps.setLong(1, n);
                deleted = ps.executeUpdate();
            }
            addToStats(c, 0, 0, deleted, important ? deleted : 0);
            c.commit();
            return deleted;
        } catch (SQLException e) {
            rollbackQuietly(c);
            throw e;
        } finally {
            autoCommitQuietly(c);
        }
    }

    /** Adds to the persisted loss counters (inside the caller's transaction, if any). No-op for all zeros. */
    private static void addToStats(Connection c, long dropped, long droppedImportant, long evicted,
                                   long evictedImportant) throws SQLException {
        if (dropped == 0 && droppedImportant == 0 && evicted == 0 && evictedImportant == 0) {
            return;
        }
        try (PreparedStatement ps = c.prepareStatement("UPDATE journal_stats SET dropped = dropped + ?,"
                + " dropped_important = dropped_important + ?, evicted = evicted + ?,"
                + " evicted_important = evicted_important + ? WHERE id = 1")) {
            ps.setLong(1, dropped);
            ps.setLong(2, droppedImportant);
            ps.setLong(3, evicted);
            ps.setLong(4, evictedImportant);
            ps.executeUpdate();
        }
    }

    /** Caller holds the lock and the db is open. Persists drop counts not written yet. */
    private void persistDropCounts() {
        long d = unpersistedDropped.get();
        long di = unpersistedDroppedImportant.get();
        if (d == 0 && di == 0) {
            return;
        }
        try {
            addToStats(db.connection(), d, di, 0, 0);
            unpersistedDropped.addAndGet(-d);
            unpersistedDroppedImportant.addAndGet(-di);
        } catch (SQLException e) {
            failure(e, "write", true);
        }
    }

    private void reclaim() throws SQLException {
        try (Statement st = db.connection().createStatement()) {
            if (db.incrementalVacuum()) {
                // Each step of this pragma frees one page, and the driver's execute() runs only the first step
                // (it returns no result set to step through), so repeat until the free list is empty.
                long free = freelistCount(st);
                while (free > 0) {
                    st.execute("PRAGMA incremental_vacuum(" + free + ")");
                    long after = freelistCount(st);
                    if (after >= free) {
                        break; // no progress: give up instead of looping
                    }
                    free = after;
                }
            } else {
                st.execute("VACUUM");
            }
            try (ResultSet rs = st.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
                while (rs.next()) {
                    // consume
                }
            }
        }
    }

    private static long freelistCount(Statement st) throws SQLException {
        try (ResultSet rs = st.executeQuery("PRAGMA freelist_count")) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    /** {@code where} is {@code null} or built from constants only. */
    private long count(String where) throws SQLException {
        try (Statement st = db.connection().createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM journal" + (where == null ? "" : " WHERE " + where))) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    // ============================================================================================ queries

    @Override
    public JournalPage search(JournalFilter filter, int limit, int offset) {
        int lim = Math.clamp(limit, 1, MAX_LIMIT);
        int off = Math.clamp(offset, 0, MAX_OFFSET);
        JournalFilter f = filter == null ? JournalFilter.all() : filter;
        StringBuilder sql = new StringBuilder("SELECT ").append(ROW_COLUMNS).append(" FROM journal");
        List<Object> args = new ArrayList<>();
        List<String> where = conditions(f, args);
        if (!where.isEmpty()) {
            sql.append(" WHERE ").append(String.join(" AND ", where));
        }
        sql.append(" ORDER BY time_ms DESC, id DESC LIMIT ? OFFSET ?");
        args.add((long) lim + 1);
        args.add((long) off);

        if (!lockForQuery()) {
            return JournalPage.unavailable(JournalAvailability.UNAVAILABLE, off, lim);
        }
        try {
            if (!ensureOpen()) {
                return JournalPage.unavailable(availability, off, lim);
            }
            List<JournalRow> rows = new ArrayList<>();
            try (PreparedStatement ps = db.connection().prepareStatement(sql.toString())) {
                bind(ps, args);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rows.add(mapRow(rs));
                    }
                }
            }
            boolean more = rows.size() > lim;
            return new JournalPage(JournalAvailability.AVAILABLE, more ? rows.subList(0, lim) : rows, off, lim, more);
        } catch (SQLException | RuntimeException e) {
            if (e instanceof SQLException s) {
                failure(s, "query", false);
            } else {
                warn("query", "Journal query failed ({}).", e.getClass().getSimpleName());
            }
            return JournalPage.unavailable(JournalAvailability.UNAVAILABLE, off, lim);
        } finally {
            lock.unlock();
        }
    }

    /** The WHERE conditions of a filter; their values are appended to {@code args} (bound, never concatenated). */
    private static List<String> conditions(JournalFilter f, List<Object> args) {
        List<String> where = new ArrayList<>();
        if (f.operation() != null) {
            where.add("operation = ?");
            args.add(f.operation());
        }
        if (f.status() != null) {
            where.add("status = ?");
            args.add(f.status());
        }
        if (f.source() != null) {
            where.add("source = ?");
            args.add(f.source());
        }
        if (f.job() != null) {
            switch (f.jobMatch()) {
                case EXACT -> {
                    where.add("job = ?");
                    args.add(f.job());
                }
                case PREFIX -> {
                    where.add("job LIKE ? ESCAPE '\\'");
                    args.add(escapeLike(f.job()) + "%");
                }
                case CONTAINS -> {
                    where.add("job LIKE ? ESCAPE '\\'");
                    args.add("%" + escapeLike(f.job()) + "%");
                }
            }
        }
        if (f.batch() != null) {
            where.add("batch = ?");
            args.add(f.batch());
        }
        if (f.from() != null) {
            where.add("time_ms >= ?");
            args.add(epochMs(f.from()));
        }
        if (f.to() != null) {
            where.add("time_ms < ?");
            args.add(epochMs(f.to()));
        }
        return where;
    }

    private static void bind(PreparedStatement ps, List<Object> args) throws SQLException {
        for (int i = 0; i < args.size(); i++) {
            Object a = args.get(i);
            if (a instanceof Long l) {
                ps.setLong(i + 1, l);
            } else {
                ps.setString(i + 1, (String) a);
            }
        }
    }

    private static JournalRow mapRow(ResultSet rs) throws SQLException {
        JournalRow.DetailsState details = switch (rs.getInt("details_state")) {
            case DETAILS_NONE -> JournalRow.DetailsState.NONE;
            case DETAILS_ENCRYPTED -> JournalRow.DetailsState.ENCRYPTED;
            case DETAILS_NOT_STORED_LOCKED -> JournalRow.DetailsState.NOT_STORED_VAULT_LOCKED;
            default -> JournalRow.DetailsState.UNKNOWN;
        };
        // Re-sanitize on read: the file may have been edited outside the gateway.
        return new JournalRow(rs.getLong("id"), Instant.ofEpochMilli(rs.getLong("time_ms")),
                read(rs, "request_id", TextSanitizer.MAX_REQUEST_ID),
                nonNull(read(rs, "source", TextSanitizer.MAX_SOURCE)),
                nonNull(read(rs, "operation", TextSanitizer.MAX_OPERATION)),
                read(rs, "job", TextSanitizer.MAX_JOB),
                read(rs, "build", TextSanitizer.MAX_BUILD),
                nonNull(read(rs, "status", TextSanitizer.MAX_STATUS)),
                rs.getLong("duration_ms"),
                read(rs, "error", TextSanitizer.MAX_ERROR),
                details,
                batchNumber(rs));
    }

    /** The batch number of a row; a value that is not a positive integer (an edited file) reads as none. */
    private static Long batchNumber(ResultSet rs) throws SQLException {
        Object v = rs.getObject("batch");
        if (v instanceof Number n && !(v instanceof Double) && !(v instanceof Float) && n.longValue() > 0) {
            return n.longValue();
        }
        return null;
    }

    @Override
    public JournalDetails details(long id) {
        long timeMs;
        String requestId;
        String source;
        String operation;
        String job;
        String build;
        Long batch;
        int state;
        byte[] blob;
        if (!lockForQuery()) {
            return JournalDetails.of(JournalDetails.Status.JOURNAL_UNAVAILABLE);
        }
        try {
            if (!ensureOpen()) {
                return JournalDetails.of(JournalDetails.Status.JOURNAL_UNAVAILABLE);
            }
            try (PreparedStatement ps = db.connection().prepareStatement("SELECT time_ms, request_id, source,"
                    + " operation, job, build, details_state, details, batch FROM journal WHERE id = ?")) {
                ps.setLong(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return JournalDetails.of(JournalDetails.Status.NOT_FOUND);
                    }
                    timeMs = rs.getLong(1);
                    requestId = rs.getString(2);
                    source = rs.getString(3);
                    operation = rs.getString(4);
                    job = rs.getString(5);
                    build = rs.getString(6);
                    state = rs.getInt(7);
                    blob = rs.getBytes(8);
                    batch = batchNumber(rs);
                }
            }
        } catch (SQLException | RuntimeException e) {
            if (e instanceof SQLException s) {
                failure(s, "query", false);
            }
            return JournalDetails.of(JournalDetails.Status.JOURNAL_UNAVAILABLE);
        } finally {
            lock.unlock();
        }
        switch (state) {
            case DETAILS_NONE -> {
                return JournalDetails.of(JournalDetails.Status.NONE);
            }
            case DETAILS_NOT_STORED_LOCKED -> {
                return JournalDetails.of(JournalDetails.Status.NOT_STORED_VAULT_LOCKED);
            }
            case DETAILS_ENCRYPTED -> {
                // decrypted below
            }
            default -> {
                return JournalDetails.of(JournalDetails.Status.UNREADABLE);
            }
        }
        if (DetailsCodec.preRelease(blob)) {
            warn("format", PRE_RELEASE_DETAILS, "shown as unavailable");
            return JournalDetails.of(JournalDetails.Status.UNSUPPORTED_FORMAT);
        }
        Optional<SecretKey> key = currentKey();
        if (key.isEmpty()) {
            return JournalDetails.of(JournalDetails.Status.VAULT_LOCKED);
        }
        try {
            DetailsCodec.Decoded d = decrypt(key.get(), blob, timeMs, requestId, source, operation, job, build, batch);
            return new JournalDetails(JournalDetails.Status.AVAILABLE, d.parameters(), d.queueId(), d.document());
        } catch (GeneralSecurityException | RuntimeException e) {
            warn("auth", "Journal details of a record failed authentication (edited row, swapped data or another "
                    + "key); shown as unreadable.");
            return JournalDetails.of(JournalDetails.Status.UNREADABLE);
        }
    }

    /** Decrypts and authenticates the details of a row; the identifying columns are the raw stored values. */
    private static DetailsCodec.Decoded decrypt(SecretKey key, byte[] blob, long timeMs, String requestId,
                                                String source, String operation, String job, String build, Long batch)
            throws GeneralSecurityException {
        byte format = DetailsCodec.format(blob);
        if (format == 0) {
            throw new GeneralSecurityException("Unexpected journal details format");
        }
        return DetailsCodec.decrypt(key, blob,
                DetailsCodec.aad(format, timeMs, requestId, source, operation, job, build, batch));
    }

    @Override
    public JournalFacets facets() {
        if (!lockForQuery()) {
            return JournalFacets.unavailable(JournalAvailability.UNAVAILABLE);
        }
        try {
            if (!ensureOpen()) {
                return JournalFacets.unavailable(availability);
            }
            return new JournalFacets(JournalAvailability.AVAILABLE,
                    distinct("operation", TextSanitizer.MAX_OPERATION),
                    distinct("status", TextSanitizer.MAX_STATUS),
                    distinct("source", TextSanitizer.MAX_SOURCE));
        } catch (SQLException | RuntimeException e) {
            if (e instanceof SQLException s) {
                failure(s, "query", false);
            }
            return JournalFacets.unavailable(JournalAvailability.UNAVAILABLE);
        } finally {
            lock.unlock();
        }
    }

    /** {@code column} is one of three constants, never user input. */
    private List<String> distinct(String column, int max) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Statement st = db.connection().createStatement();
             ResultSet rs = st.executeQuery("SELECT DISTINCT " + column + " FROM journal WHERE " + column
                     + " IS NOT NULL ORDER BY 1 LIMIT " + JournalFacets.MAX_VALUES)) {
            while (rs.next()) {
                out.add(TextSanitizer.clean(rs.getString(1), max));
            }
        }
        return out;
    }

    @Override
    public JournalAvailability availability() {
        if (availability != JournalAvailability.AVAILABLE && !closed && lock.tryLock()) {
            try {
                ensureOpen();
            } finally {
                lock.unlock();
            }
        }
        return availability;
    }

    @Override
    public JournalLossStats lossStats() {
        if (!lockForQuery()) {
            return new JournalLossStats(false, unpersistedDropped.get(), unpersistedDroppedImportant.get(), 0, 0);
        }
        try {
            // read under the lock: persisting moves counts from "unpersisted" to the table under the same lock
            long d = unpersistedDropped.get();
            long di = unpersistedDroppedImportant.get();
            if (!ensureOpen()) {
                return new JournalLossStats(false, d, di, 0, 0);
            }
            try (Statement st = db.connection().createStatement();
                 ResultSet rs = st.executeQuery("SELECT dropped, dropped_important, evicted, evicted_important"
                         + " FROM journal_stats WHERE id = 1")) {
                if (!rs.next()) {
                    return new JournalLossStats(false, d, di, 0, 0);
                }
                // display only; the file may have been edited, so never negative
                return new JournalLossStats(true, d + Math.max(0, rs.getLong(1)), di + Math.max(0, rs.getLong(2)),
                        Math.max(0, rs.getLong(3)), Math.max(0, rs.getLong(4)));
            }
        } catch (SQLException | RuntimeException e) {
            if (e instanceof SQLException s) {
                failure(s, "query", false);
            }
            return new JournalLossStats(false, unpersistedDropped.get(), unpersistedDroppedImportant.get(), 0, 0);
        } finally {
            lock.unlock();
        }
    }

    private boolean lockForQuery() {
        try {
            return lock.tryLock(QUERY_LOCK_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    // ============================================================================================ export

    /** A row read for an export: display values (sanitized) and the raw values the details are bound to. */
    private record ExportRow(long id, long timeMs, JournalRow shown, String rawRequestId, String rawSource,
                             String rawOperation, String rawJob, String rawBuild, int state, byte[] blob) {
    }

    @Override
    public JournalExportResult export(JournalFilter filter, JournalExportFormat format, OutputStream out)
            throws IOException {
        JournalFilter f = filter == null ? JournalFilter.all() : filter;
        if (!exports.tryAcquire()) {
            throw new JournalExportRefusedException(JournalExportRefusedException.Reason.BUSY);
        }
        try {
            if (availability() != JournalAvailability.AVAILABLE) {
                throw new JournalExportRefusedException(JournalExportRefusedException.Reason.UNAVAILABLE);
            }
            JournalExportWriter writer = new JournalExportWriter(format, out);
            writer.header();
            long rows = 0;
            long afterTime = Long.MIN_VALUE;
            long afterId = Long.MIN_VALUE;
            while (true) {
                List<ExportRow> page = exportPage(f, afterTime, afterId);
                if (page == null) {
                    writer.flush();
                    return new JournalExportResult(rows, false);
                }
                Optional<SecretKey> key = currentKey();
                for (ExportRow r : page) {
                    writer.write(exported(r, key));
                    rows++;
                }
                writer.flush();
                if (page.size() < EXPORT_PAGE) {
                    return new JournalExportResult(rows, true);
                }
                ExportRow last = page.getLast();
                afterTime = last.timeMs();
                afterId = last.id();
            }
        } finally {
            exports.release();
        }
    }

    /** One page after the (time, id) position, oldest first; {@code null} if the journal is unavailable. */
    private List<ExportRow> exportPage(JournalFilter f, long afterTime, long afterId) {
        List<Object> args = new ArrayList<>();
        List<String> where = conditions(f, args);
        where.add("(time_ms > ? OR (time_ms = ? AND id > ?))");
        args.add(afterTime);
        args.add(afterTime);
        args.add(afterId);
        String sql = "SELECT " + ROW_COLUMNS + ", details FROM journal WHERE " + String.join(" AND ", where)
                + " ORDER BY time_ms, id LIMIT " + EXPORT_PAGE;
        if (!lockForQuery()) {
            return null;
        }
        try {
            if (!ensureOpen()) {
                return null;
            }
            List<ExportRow> rows = new ArrayList<>(EXPORT_PAGE);
            try (PreparedStatement ps = db.connection().prepareStatement(sql)) {
                bind(ps, args);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rows.add(new ExportRow(rs.getLong("id"), rs.getLong("time_ms"), mapRow(rs),
                                rs.getString("request_id"), rs.getString("source"), rs.getString("operation"),
                                rs.getString("job"), rs.getString("build"), rs.getInt("details_state"),
                                rs.getBytes("details")));
                    }
                }
            }
            return rows;
        } catch (SQLException | RuntimeException e) {
            if (e instanceof SQLException s) {
                failure(s, "query", false);
            } else {
                warn("query", "Journal export query failed ({}).", e.getClass().getSimpleName());
            }
            return null;
        } finally {
            lock.unlock();
        }
    }

    /** The exported form of a row; details that cannot be decrypted become the "unavailable" marker. */
    private JournalExportWriter.Row exported(ExportRow r, Optional<SecretKey> key) {
        JournalRow s = r.shown();
        tools.jackson.databind.JsonNode details = switch (r.state()) {
            case DETAILS_NONE -> null;
            case DETAILS_ENCRYPTED -> {
                if (key.isEmpty()) {
                    yield JournalExportWriter.unavailable();
                }
                if (DetailsCodec.preRelease(r.blob())) {
                    warn("format", PRE_RELEASE_DETAILS, "exported as unavailable");
                    yield JournalExportWriter.unavailable();
                }
                try {
                    DetailsCodec.Decoded d = decrypt(key.get(), r.blob(), r.timeMs(), r.rawRequestId(),
                            r.rawSource(), r.rawOperation(), r.rawJob(), r.rawBuild(), s.batch());
                    yield JournalExportWriter.details(d.parameters(), d.queueId(), d.document());
                } catch (GeneralSecurityException | RuntimeException e) {
                    warn("auth", "Journal details of a record failed authentication (edited row, swapped data or "
                            + "another key); exported as unavailable.");
                    yield JournalExportWriter.unavailable();
                }
            }
            default -> JournalExportWriter.unavailable();
        };
        return new JournalExportWriter.Row(s.time(), s.requestId(), s.source(), s.operation(), s.job(), s.build(),
                s.batch(), s.status(), s.durationMs(), s.error(), details);
    }

    // ============================================================================================ retention info

    @Override
    public JournalUsage usage() {
        Retention r = retention();
        JournalRetention setting = fixed != null ? null : r.retention();
        if (!lockForQuery()) {
            return new JournalUsage(false, 0, r.maxBytes(), setting);
        }
        try {
            if (!ensureOpen()) {
                return new JournalUsage(false, 0, r.maxBytes(), setting);
            }
            return new JournalUsage(true, db.sizeOnDisk(), r.maxBytes(), setting);
        } catch (RuntimeException e) {
            return new JournalUsage(false, 0, r.maxBytes(), setting);
        } finally {
            lock.unlock();
        }
    }

    /** Applies changed retention settings soon (in the background, after pending writes). Never throws. */
    @Override
    public void retentionSettingsChanged() {
        if (stopping) {
            return;
        }
        queue.offer(new Task(this::retentionNow));
    }

    /** The rules may have become known or changed: apply them soon. */
    @Override
    public void onUnlock() {
        retentionSettingsChanged();
    }

    /** Nothing to do: the last settings seen stay in effect while the vault is locked. */
    @Override
    public void onLock() {
    }

    private void retentionNow() {
        lock.lock();
        try {
            if (ensureOpen()) {
                enforceRetention();
            }
        } finally {
            lock.unlock();
        }
    }

    // ============================================================================================ shutdown / tests

    @PreDestroy
    public void close() {
        if (stopping) {
            return;
        }
        stopping = true;
        try {
            if (!queue.offer(new Stop(), 1, TimeUnit.SECONDS)) {
                writer.interrupt();
            }
            writer.join(5_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        lock.lock();
        try {
            closed = true;
            closeDb();
            availability = JournalAvailability.UNAVAILABLE;
        } finally {
            lock.unlock();
        }
    }

    /** Waits until everything queued so far is written. For tests. */
    boolean flush(Duration timeout) {
        CountDownLatch latch = new CountDownLatch(1);
        try {
            if (!queue.offer(new Task(latch::countDown), timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                return false;
            }
            return latch.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Runs age and size retention now (after pending writes). For tests. */
    boolean runRetention(Duration timeout) {
        CountDownLatch latch = new CountDownLatch(1);
        Runnable r = () -> {
            try {
                retentionNow();
            } finally {
                latch.countDown();
            }
        };
        try {
            return queue.offer(new Task(r), timeout.toMillis(), TimeUnit.MILLISECONDS)
                    && latch.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Number of records dropped so far by this instance (queue full or journal unavailable). */
    long droppedRecords() {
        return dropped.get();
    }

    /** Number of important records dropped so far by this instance. */
    long droppedImportantRecords() {
        return droppedImportant.get();
    }

    /**
     * Queues {@code action} for the writer thread (tests: e.g. a task that blocks the writer so the queue fills).
     */
    boolean submitTask(Runnable action, Duration timeout) {
        try {
            return queue.offer(new Task(action), timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    // ============================================================================================ helpers

    static String escapeLike(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' || c == '%' || c == '_') {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static long epochMs(Instant i) {
        try {
            return i.toEpochMilli();
        } catch (ArithmeticException e) {
            return i.isBefore(Instant.EPOCH) ? Long.MIN_VALUE : Long.MAX_VALUE;
        }
    }

    private static String read(ResultSet rs, String column, int max) throws SQLException {
        return TextSanitizer.clean(rs.getString(column), max);
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    private static void setText(PreparedStatement ps, int i, String v) throws SQLException {
        if (v == null) {
            ps.setNull(i, Types.VARCHAR);
        } else {
            ps.setString(i, v);
        }
    }

    private static void rollbackQuietly(Connection c) {
        try {
            c.rollback();
        } catch (SQLException | RuntimeException e) {
            // connection may already be broken
        }
    }

    private static void autoCommitQuietly(Connection c) {
        try {
            if (!c.isClosed()) {
                c.setAutoCommit(true);
            }
        } catch (SQLException | RuntimeException e) {
            // ignore
        }
    }

    private static final String PRE_RELEASE_DETAILS = "Journal details of a record are in the format of a pre-release "
            + "build, which this version does not read; {}.";

    private void warn(String key, String message, Object... args) {
        long now = monotonicMs();
        Long prev = lastWarn.get(key);
        if (prev == null || now - prev >= WARN_INTERVAL_MS) {
            lastWarn.put(key, now);
            log.warn(message, args);
        }
    }

    private static final long NANO_BASE = System.nanoTime();

    /** Milliseconds since class load, monotonic (backoffs and intervals must not depend on the injected clock). */
    private static long monotonicMs() {
        return (System.nanoTime() - NANO_BASE) / 1_000_000L;
    }
}
