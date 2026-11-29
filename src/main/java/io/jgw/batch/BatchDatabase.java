package io.jgw.batch;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.sqlite.SQLiteConfig;

/**
 * The SQLite file {@code <data>/batches.db}: opening, validation, schema creation and owner-only permissions. Not
 * thread-safe: {@link BatchStore} uses it under its lock.
 *
 * <p>Identification: {@code PRAGMA application_id} = {@value #APPLICATION_ID} ("JGWB"), {@code PRAGMA user_version}
 * = {@value #SCHEMA_VERSION}, and the one-row table {@code schema_version} with the same version. An existing file
 * must carry exactly these, pass {@code quick_check}, contain exactly the schema objects of
 * {@link #CREATE_SCHEMA} with the same definitions (no extra tables, indexes, triggers or views, no edited
 * columns), and pass {@code foreign_key_check} (no run, template item or template tag whose batch or template does
 * not exist: the gateway writes only with foreign keys enforced, so such a row was written by something else). Unlike
 * the journal, a file that fails any check is <b>never moved aside or re-created</b> (decision
 * H10): it stays untouched and the store reports {@link BatchStoreStatus#CORRUPT},
 * {@link BatchStoreStatus#OLDER_SCHEMA}, {@link BatchStoreStatus#NEWER_SCHEMA} or {@link BatchStoreStatus#UNAVAILABLE}.
 * Only a missing (or empty) file is created, with numbering starting at 1. An existing file is checked on a read-only
 * connection, so nothing is written to it, or to a pending write-ahead log, before it passed validation.
 *
 * <p><b>Versions.</b> Version {@value #SCHEMA_VERSION} is read. A file of version {@value #UPGRADABLE_VERSION} (the
 * format of release 1.0.0, decision E21) is first validated exactly like before, against {@link #CREATE_SCHEMA} alone,
 * and then upgraded in place in one transaction by {@link #UPGRADE_TO_4}: two nullable columns are added with
 * {@code ALTER TABLE ... ADD COLUMN}, no row is rewritten, and the version records become {@value #SCHEMA_VERSION}.
 * The upgrade needs no key (it runs before the vault is unlocked): the row seals of version 3 stay valid because the
 * new columns enter a seal only when they are not NULL ({@code BatchStore}). A file of an older version (written by a
 * pre-release build, decision E21) or a newer one is never opened, upgraded or downgraded. A new file is created as
 * {@link #CREATE_SCHEMA} followed by {@link #UPGRADE_TO_4}, so that a created and an upgraded file have exactly the
 * same schema text (SQLite stores the edited {@code CREATE TABLE} text of an added column).
 */
final class BatchDatabase implements AutoCloseable {

    static final String FILE_NAME = "batches.db";
    static final int SCHEMA_VERSION = 4;
    /** The only older version that is upgraded (to {@value #SCHEMA_VERSION}); anything older is refused. */
    static final int UPGRADABLE_VERSION = 3;
    /** "JGWB". */
    static final int APPLICATION_ID = 0x4A475742;

    /**
     * The schema; validation compares an existing file with exactly these objects. {@code batch.batch_id} (random,
     * {@value #BATCH_ID_BYTES} bytes), {@code batch.run_count} and the {@code seal} columns authenticate the batch rows
     * and the state of every run ({@link BatchCrypto#seal}, decision H15); {@code template_seal} holds the tag of
     * each template.
     */
    static final List<String> CREATE_SCHEMA = List.of(
            "CREATE TABLE schema_version (version INTEGER NOT NULL)",
            "CREATE TABLE batch ("
                    + "number INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "batch_id BLOB NOT NULL,"
                    + "run_count INTEGER NOT NULL,"
                    + "name TEXT NOT NULL,"
                    + "source TEXT NOT NULL,"
                    + "source_token_id TEXT,"
                    + "status TEXT NOT NULL,"
                    + "created_ms INTEGER NOT NULL,"
                    + "started_ms INTEGER,"
                    + "finished_ms INTEGER,"
                    + "stop_requested_ms INTEGER,"
                    + "rerun_of INTEGER,"
                    + "rerun_kind TEXT,"
                    + "template_id INTEGER,"
                    + "template_name TEXT,"
                    + "confirmed_by TEXT,"
                    + "seal BLOB NOT NULL)",
            "CREATE INDEX batch_status ON batch(status, number)",
            "CREATE INDEX batch_template ON batch(template_id, number)",
            "CREATE TABLE batch_run ("
                    + "batch INTEGER NOT NULL REFERENCES batch(number) ON DELETE CASCADE,"
                    + "position INTEGER NOT NULL,"
                    + "job TEXT NOT NULL,"
                    + "job_kind TEXT,"
                    + "status TEXT NOT NULL,"
                    + "sent INTEGER NOT NULL DEFAULT 0,"
                    + "queue_id INTEGER,"
                    + "build_number INTEGER,"
                    + "merged_with INTEGER,"
                    + "reason TEXT,"
                    + "queue_why TEXT,"
                    + "queued_ms INTEGER,"
                    + "started_ms INTEGER,"
                    + "finished_ms INTEGER,"
                    + "estimated_ms INTEGER,"
                    + "tests_json TEXT,"
                    + "stages_json TEXT,"
                    + "cancel_sent INTEGER NOT NULL DEFAULT 0,"
                    + "stop_sent INTEGER NOT NULL DEFAULT 0,"
                    + "build_gone INTEGER NOT NULL DEFAULT 0,"
                    + "values_blob BLOB NOT NULL,"
                    + "definitions_blob BLOB,"
                    + "seal BLOB NOT NULL,"
                    + "PRIMARY KEY (batch, position))",
            "CREATE INDEX batch_run_job ON batch_run(job)",
            "CREATE TABLE template ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "name TEXT NOT NULL,"
                    + "description TEXT,"
                    + "cloned_from INTEGER,"
                    + "cloned_from_name TEXT,"
                    + "created_ms INTEGER NOT NULL)",
            "CREATE TABLE template_item ("
                    + "template INTEGER NOT NULL REFERENCES template(id) ON DELETE CASCADE,"
                    + "position INTEGER NOT NULL,"
                    + "job TEXT NOT NULL,"
                    + "PRIMARY KEY (template, position))",
            "CREATE TABLE cart_item (position INTEGER PRIMARY KEY, job TEXT NOT NULL)",
            "CREATE TABLE job_display (full_name TEXT PRIMARY KEY, hidden INTEGER NOT NULL CHECK (hidden IN (0,1)))",
            "CREATE TABLE ui_setting (key TEXT PRIMARY KEY, value TEXT NOT NULL)",
            "CREATE TABLE template_seal ("
                    + "template INTEGER PRIMARY KEY REFERENCES template(id) ON DELETE CASCADE,"
                    + "tag BLOB NOT NULL)");

    /**
     * Version 4: the delay between the runs of a batch ({@code batch.delay_seconds}, NULL = none) and the moment the
     * trigger POST of a run was, or may have been, sent ({@code batch_run.sent_ms}, NULL = never sent or sent before
     * version 4). Run on a new file after {@link #CREATE_SCHEMA}, and on a validated version 3 file as its upgrade.
     */
    static final List<String> UPGRADE_TO_4 = List.of(
            "ALTER TABLE batch ADD COLUMN delay_seconds INTEGER",
            "ALTER TABLE batch_run ADD COLUMN sent_ms INTEGER");

    /** Length of {@code batch.batch_id}. */
    static final int BATCH_ID_BYTES = 16;

    /** Column order of {@code batch_run} (also checked by validation through the table definition). */
    static final List<String> RUN_COLUMNS = List.of("batch", "position", "job", "job_kind", "status", "sent",
            "queue_id", "build_number", "merged_with", "reason", "queue_why", "queued_ms", "started_ms", "finished_ms",
            "estimated_ms", "tests_json", "stages_json", "cancel_sent", "stop_sent", "build_gone", "values_blob",
            "definitions_blob", "seal", "sent_ms");

    /** SQLite primary result codes that mean "this file is broken / not ours". */
    private static final Set<Integer> CORRUPTION_CODES = Set.of(11 /* CORRUPT */, 26 /* NOTADB */, 24 /* FORMAT */);

    private static final Logger log = LoggerFactory.getLogger(BatchDatabase.class);

    /** Result of {@link #open()}: the status and, unless OK, a short reason that is safe to show. */
    record Opened(BatchStoreStatus status, String reason) {
    }

    private final Path dir;
    private final Path file;
    private Connection conn;
    /** While an existing file is checked: whether its {@code -wal} and {@code -shm} existed before. */
    private boolean[] sideFilesBefore;

    BatchDatabase(Path dir) {
        this.dir = dir.toAbsolutePath().normalize();
        this.file = this.dir.resolve(FILE_NAME);
    }

    Path file() {
        return file;
    }

    Connection connection() {
        return conn;
    }

    static boolean isCorruption(SQLException e) {
        return CORRUPTION_CODES.contains(e.getErrorCode() & 0xFF);
    }

    /** Opens, validates or creates the file. Never throws; on failure nothing is left open. */
    Opened open() {
        try {
            createDataDirectory(dir);
            boolean fresh = !Files.exists(file) || Files.size(file) == 0;
            if (fresh) {
                if (Files.exists(sibling("-wal")) && Files.size(sibling("-wal")) > 0) {
                    return fail(BatchStoreStatus.CORRUPT, "its write-ahead log exists without the database file");
                }
                createOwnerOnly(file);
                connect(false);
                createSchema();
                return new Opened(BatchStoreStatus.OK, null);
            }
            // Every check runs on a read-only connection: closing a writing connection would fold a pending
            // write-ahead log into the file, so a refused file (and its -wal) would no longer be what was found.
            Object before = fileKey(file);
            sideFilesBefore = new boolean[] {Files.exists(sibling("-wal")), Files.exists(sibling("-shm"))};
            connect(true);
            int appId = intPragma("application_id");
            int version = intPragma("user_version");
            if (appId == APPLICATION_ID && version > SCHEMA_VERSION) {
                return fail(BatchStoreStatus.NEWER_SCHEMA, "it was written by a newer version of the gateway");
            }
            if (appId == APPLICATION_ID && version >= 1 && version < UPGRADABLE_VERSION) {
                return fail(BatchStoreStatus.OLDER_SCHEMA, "it was written by a pre-release build, whose format this "
                        + "version does not read");
            }
            boolean empty = appId == 0 && version == 0 && schemaObjects().isEmpty();
            String problem = empty ? null : validate(appId, version);
            if (problem != null) {
                return fail(BatchStoreStatus.CORRUPT, problem);
            }
            close();
            sideFilesBefore = null;
            connect(false);
            if (!Objects.equals(before, fileKey(file))) {
                return fail(BatchStoreStatus.UNAVAILABLE, "it was replaced while it was being opened");
            }
            if (empty) {
                createSchema(); // an empty database (created but never initialized) holds no data
            } else {
                configure();
                if (version == UPGRADABLE_VERSION) {
                    String failed = upgrade();
                    if (failed != null) {
                        return fail(BatchStoreStatus.UNAVAILABLE, failed);
                    }
                }
            }
            return new Opened(BatchStoreStatus.OK, null);
        } catch (SQLException e) {
            return isCorruption(e) ? fail(BatchStoreStatus.CORRUPT, "it is not a valid SQLite database")
                    : fail(BatchStoreStatus.UNAVAILABLE, "it could not be opened (" + describe(e) + ")");
        } catch (IOException | RuntimeException e) {
            return fail(BatchStoreStatus.UNAVAILABLE, "it could not be opened (" + describe(e) + ")");
        }
    }

    private Opened fail(BatchStoreStatus status, String reason) {
        close();
        if (sideFilesBefore != null) {
            removeSideFilesOfTheCheck(sideFilesBefore[0], sideFilesBefore[1]);
            sideFilesBefore = null;
        }
        if (status == BatchStoreStatus.OLDER_SCHEMA) {
            log.error("Batch storage {} is unavailable because {}. The file is left untouched and every batch feature "
                    + "is off; move {} out of the data directory and restart the gateway to start with an empty batch "
                    + "storage.", FILE_NAME, reason, FILE_NAME);
        } else {
            log.error("Batch storage {} is unavailable because {}. The file is left untouched and every batch feature "
                    + "is off; restore {} from a backup and restart the gateway.", FILE_NAME, reason, FILE_NAME);
        }
        return new Opened(status, reason);
    }

    /** @return a description of the problem, or {@code null} if the file is a valid store of this version */
    private String validate(int appId, int version) throws SQLException {
        if (appId != APPLICATION_ID || version != SCHEMA_VERSION && version != UPGRADABLE_VERSION) {
            return "it is not a batch store of this gateway";
        }
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("PRAGMA quick_check(1)")) {
            if (!rs.next() || !"ok".equalsIgnoreCase(rs.getString(1))) {
                return "its integrity check failed";
            }
        }
        if (!schemaObjects().equals(referenceSchema(version))) {
            return "its schema was changed";
        }
        // The gateway writes only with foreign keys enforced, so a row whose batch or template does not exist was
        // written by something else (for example rows planted for an id that is not assigned yet). Read-only check.
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("PRAGMA foreign_key_check")) {
            if (rs.next()) {
                return "it contains rows of batches or templates that do not exist";
            }
        }
        List<Long> versions = new ArrayList<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT version FROM schema_version")) {
            while (rs.next()) {
                versions.add(rs.getLong(1));
            }
        }
        if (!versions.equals(List.of((long) version))) {
            return "its schema version record does not match";
        }
        return null;
    }

    /** {@code type:name:table:sql} of every schema object (autoindexes have no SQL). */
    private Set<String> schemaObjects() throws SQLException {
        return schemaObjects(conn);
    }

    private static Set<String> schemaObjects(Connection c) throws SQLException {
        Set<String> s = new HashSet<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT type, name, tbl_name, sql FROM sqlite_master")) {
            while (rs.next()) {
                s.add(rs.getString(1) + "\u0000" + rs.getString(2) + "\u0000" + rs.getString(3) + "\u0000"
                        + Objects.toString(rs.getString(4), ""));
            }
        }
        return s;
    }

    /** The schema objects of a fresh in-memory store, the only accepted shape of an existing file. */
    static Set<String> referenceSchema() throws SQLException {
        return referenceSchema(SCHEMA_VERSION);
    }

    /** The schema objects of an in-memory store of {@code version} ({@value #UPGRADABLE_VERSION} or the current one). */
    static Set<String> referenceSchema(int version) throws SQLException {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite::memory:");
             Statement st = c.createStatement()) {
            for (String sql : statements(version)) {
                st.execute(sql);
            }
            return schemaObjects(c);
        }
    }

    /** The statements that create a store of {@code version}. */
    private static List<String> statements(int version) {
        List<String> all = new ArrayList<>(CREATE_SCHEMA);
        if (version == SCHEMA_VERSION) {
            all.addAll(UPGRADE_TO_4);
        } else if (version != UPGRADABLE_VERSION) {
            throw new IllegalArgumentException("no schema for version " + version);
        }
        return all;
    }

    /**
     * Upgrades a validated version 3 file (open for writing) to version 4 in one transaction: checks inside the
     * transaction that it is still exactly a version 3 store, adds the columns of {@link #UPGRADE_TO_4} and sets both
     * version records. Nothing else is written; on any failure the transaction is rolled back and the file is unchanged.
     *
     * @return {@code null} when upgraded, else the reason (safe to show)
     */
    private String upgrade() throws SQLException {
        conn.setAutoCommit(false);
        try (Statement st = conn.createStatement()) {
            List<Long> versions = new ArrayList<>();
            try (ResultSet rs = st.executeQuery("SELECT version FROM schema_version")) {
                while (rs.next()) {
                    versions.add(rs.getLong(1));
                }
            }
            if (intPragma("application_id") != APPLICATION_ID || intPragma("user_version") != UPGRADABLE_VERSION
                    || !versions.equals(List.of((long) UPGRADABLE_VERSION))
                    || !schemaObjects().equals(referenceSchema(UPGRADABLE_VERSION))) {
                conn.rollback();
                return "it changed while it was being upgraded";
            }
            for (String sql : UPGRADE_TO_4) {
                st.execute(sql);
            }
            st.execute("UPDATE schema_version SET version = " + SCHEMA_VERSION);
            st.execute("PRAGMA user_version = " + SCHEMA_VERSION);
            conn.commit();
        } catch (SQLException | RuntimeException e) {
            conn.rollback();
            if (e instanceof SQLException s && isCorruption(s)) {
                throw s;
            }
            return "it could not be upgraded from version " + UPGRADABLE_VERSION + " to " + SCHEMA_VERSION + " ("
                    + describe(e) + ")";
        } finally {
            conn.setAutoCommit(true);
        }
        restrictSideFiles();
        log.info("Batch storage {} upgraded from version {} to {}.", FILE_NAME, UPGRADABLE_VERSION, SCHEMA_VERSION);
        return null;
    }

    private void createSchema() throws SQLException {
        if (!schemaObjects().isEmpty()) {
            throw new SQLException("Batch database is not empty");
        }
        configure();
        conn.setAutoCommit(false);
        try (Statement st = conn.createStatement()) {
            for (String sql : statements(SCHEMA_VERSION)) {
                st.execute(sql);
            }
            st.execute("INSERT INTO schema_version (version) VALUES (" + SCHEMA_VERSION + ")");
            st.execute("PRAGMA application_id = " + APPLICATION_ID);
            st.execute("PRAGMA user_version = " + SCHEMA_VERSION);
            conn.commit();
        } catch (SQLException e) {
            conn.rollback();
            throw e;
        } finally {
            conn.setAutoCommit(true);
        }
        restrictSideFiles();
        log.info("Batch storage {} created.", FILE_NAME);
    }

    /**
     * @param readOnly for the checks of an existing file: reads the database and a pending write-ahead log without
     *                 changing either (measured: SQLite may still create an empty {@code -wal} and create or rebuild
     *                 the {@code -shm} index, which holds no data; created ones are removed after a refusal)
     */
    private void connect(boolean readOnly) throws SQLException {
        // IMMEDIATE: a write transaction takes the write lock when it begins, so that the rows it checks (seals) cannot
        // change before it writes, and a concurrent writer is waited for (busy_timeout) instead of failing when a read
        // transaction tries to write
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(readOnly);
        config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        conn = config.createConnection("jdbc:sqlite:" + file);
        try (Statement st = conn.createStatement()) {
            // Schema content comes from a file that may have been edited: do not trust it to run functions.
            st.execute("PRAGMA trusted_schema = OFF");
            st.execute("PRAGMA busy_timeout = 5000");
        }
    }

    /** Called only for a new or validated file: the first statements that may write to it. */
    private void configure() throws SQLException {
        try (Statement st = conn.createStatement()) {
            String mode;
            try (ResultSet rs = st.executeQuery("PRAGMA journal_mode = WAL")) {
                mode = rs.next() ? rs.getString(1) : "?";
            }
            if (!"wal".equalsIgnoreCase(mode)) {
                log.info("Batch storage runs in '{}' journal mode (WAL is not available on this volume).", mode);
            }
            // FULL: the "sent" mark written before a trigger POST must survive a power loss
            st.execute("PRAGMA synchronous = FULL");
            st.execute("PRAGMA foreign_keys = ON");
        }
        restrictSideFiles();
    }

    int intPragma(String name) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("PRAGMA " + name)) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    @Override
    public void close() {
        if (conn != null) {
            try {
                conn.close();
            } catch (SQLException e) {
                log.debug("Closing the batch database failed ({})", describe(e));
            }
            conn = null;
        }
    }

    private Path sibling(String suffix) {
        return file.resolveSibling(FILE_NAME + suffix);
    }

    /**
     * After a refused check (connection closed): removes the {@code -shm} and an empty {@code -wal} that the read-only
     * connection created, so that a refused file is left as found. An existing {@code -wal} is never touched.
     */
    private void removeSideFilesOfTheCheck(boolean walExisted, boolean shmExisted) {
        try {
            Path wal = sibling("-wal");
            if (!walExisted && Files.exists(wal) && Files.size(wal) == 0) {
                Files.delete(wal);
            }
            if (!shmExisted) {
                Files.deleteIfExists(sibling("-shm"));
            }
        } catch (IOException e) {
            log.debug("Could not remove the side files of a refused batch storage file");
        }
    }

    /** The identity of the file on disk (inode), or {@code null} if it cannot be read. */
    static Object fileKey(Path p) {
        try {
            return Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes.class).fileKey();
        } catch (IOException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ owner-only permissions (best effort, E8)

    private static void createDataDirectory(Path dir) throws IOException {
        if (Files.isDirectory(dir)) {
            return;
        }
        Path parent = dir.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try {
            if (dir.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(EnumSet.of(PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)));
            } else {
                Files.createDirectory(dir);
            }
        } catch (FileAlreadyExistsException e) {
            if (!Files.isDirectory(dir)) {
                throw e;
            }
        }
    }

    private static void createOwnerOnly(Path p) throws IOException {
        if (Files.exists(p)) {
            restrict(p);
            return;
        }
        if (p.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.createFile(p, PosixFilePermissions.asFileAttribute(
                    EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)));
        } else {
            Files.createFile(p);
            restrict(p);
        }
    }

    private void restrictSideFiles() {
        restrict(file);
        for (String s : new String[] {"-wal", "-shm"}) {
            Path p = sibling(s);
            if (Files.exists(p)) {
                restrict(p);
            }
        }
    }

    private static void restrict(Path p) {
        try {
            if (p.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.setPosixFilePermissions(p, EnumSet.of(PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE));
                return;
            }
            AclFileAttributeView view = Files.getFileAttributeView(p, AclFileAttributeView.class);
            if (view == null) {
                return;
            }
            UserPrincipal owner = view.getOwner();
            List<AclEntry> acl = view.getAcl();
            if (acl.size() == 1 && Objects.equals(acl.getFirst().principal(), owner)) {
                return;
            }
            view.setAcl(List.of(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build()));
        } catch (IOException | RuntimeException e) {
            log.debug("Could not restrict permissions of a batch storage file");
        }
    }

    /** Exception summary safe for logs and the UI: type and SQLite code, never SQL text, values or paths. */
    static String describe(Throwable e) {
        if (e instanceof SQLException s) {
            return "SQLite code " + s.getErrorCode();
        }
        return e.getClass().getSimpleName();
    }
}
