package io.jgw.history;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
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
 * The SQLite file {@code <data>/journal.db}: opening, validation, schema creation, moving a broken file aside,
 * owner-only permissions and size on disk. Not thread-safe: {@link SqliteJournal} uses it under its lock.
 *
 * <p>Schema (version 3, {@code PRAGMA user_version}; {@code PRAGMA application_id} identifies the file): the table
 * {@code journal} plus indexes, and the one-row table {@code journal_stats} with the persisted loss counters
 * (records dropped, rows evicted early by the size limit). On open an existing file must be exactly that: right
 * application id and version, {@code quick_check} ok, no unexpected schema objects (triggers, views, extra
 * tables), expected columns. Otherwise:
 * <ul>
 *   <li>another version of <i>our</i> file, older (pre-release builds, decision E21) or newer: left untouched,
 *       journal unavailable ({@link Outcome#OLDER_SCHEMA}, {@link Outcome#NEWER_SCHEMA});</li>
 *   <li>corrupt, foreign or edited structure: renamed to {@code journal.db.corrupt-<UTC timestamp>} (at most
 *       {@value #MAX_CORRUPT_COPIES} kept) and a fresh journal is started. Acceptable for a journal (unlike the
 *       vault): it holds no policy, and losing history is preferable to stopping the gateway.</li>
 * </ul>
 */
final class JournalDatabase implements AutoCloseable {

    static final String FILE_NAME = "journal.db";
    /** The only version read and written; files of other versions are left untouched (decision E21). */
    static final int SCHEMA_VERSION = 3;
    /** "JGWJ". */
    static final int APPLICATION_ID = 0x4A47574A;
    static final int MAX_CORRUPT_COPIES = 3;

    /** Columns of {@code journal}. */
    static final List<String> COLUMNS = List.of("id", "time_ms", "request_id", "source", "operation", "job",
            "build", "status", "duration_ms", "error", "details_state", "details", "batch");

    /** The schema: the {@code journal} table and its indexes, then the {@code journal_stats} table and its row. */
    static final List<String> CREATE_SCHEMA = List.of(
            "CREATE TABLE journal ("
                    + "id INTEGER PRIMARY KEY,"
                    + "time_ms INTEGER NOT NULL,"
                    + "request_id TEXT,"
                    + "source TEXT NOT NULL,"
                    + "operation TEXT NOT NULL,"
                    + "job TEXT,"
                    + "build TEXT,"
                    + "status TEXT NOT NULL,"
                    + "duration_ms INTEGER NOT NULL,"
                    + "error TEXT,"
                    + "details_state INTEGER NOT NULL,"
                    + "details BLOB,"
                    + "batch INTEGER)",
            "CREATE INDEX journal_time ON journal(time_ms)",
            "CREATE INDEX journal_operation ON journal(operation, time_ms)",
            "CREATE INDEX journal_status ON journal(status, time_ms)",
            "CREATE INDEX journal_source ON journal(source, time_ms)",
            "CREATE INDEX journal_job ON journal(job, time_ms)",
            "CREATE INDEX journal_batch ON journal(batch, time_ms)",
            "CREATE TABLE journal_stats ("
                    + "id INTEGER PRIMARY KEY CHECK (id = 1),"
                    + "dropped INTEGER NOT NULL DEFAULT 0,"
                    + "dropped_important INTEGER NOT NULL DEFAULT 0,"
                    + "evicted INTEGER NOT NULL DEFAULT 0,"
                    + "evicted_important INTEGER NOT NULL DEFAULT 0)",
            "INSERT INTO journal_stats (id) VALUES (1)");

    static final List<String> STATS_COLUMNS = List.of("id", "dropped", "dropped_important", "evicted",
            "evicted_important");

    private static final Set<String> EXPECTED_OBJECTS = Set.of("table:journal", "index:journal_time",
            "index:journal_operation", "index:journal_status", "index:journal_source", "index:journal_job",
            "index:journal_batch", "table:journal_stats");

    /** SQLite primary result codes that mean "this file is broken / not ours". */
    private static final Set<Integer> CORRUPTION_CODES = Set.of(11 /* CORRUPT */, 26 /* NOTADB */, 24 /* FORMAT */);

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(ZoneOffset.UTC);
    private static final Logger log = LoggerFactory.getLogger(JournalDatabase.class);

    enum Outcome { OPENED, OLDER_SCHEMA, NEWER_SCHEMA, FAILED }

    private final Path dir;
    private final Path file;
    private Connection conn;
    private Object fileKey;
    private boolean incrementalVacuum;

    JournalDatabase(Path dir) {
        this.dir = dir.toAbsolutePath().normalize();
        this.file = this.dir.resolve(FILE_NAME);
    }

    Path file() {
        return file;
    }

    Connection connection() {
        return conn;
    }

    boolean isOpen() {
        return conn != null;
    }

    boolean incrementalVacuum() {
        return incrementalVacuum;
    }

    static boolean isCorruption(SQLException e) {
        return CORRUPTION_CODES.contains(e.getErrorCode() & 0xFF);
    }

    /** Opens (creating or replacing as described in the class comment). Never throws. */
    Outcome open(boolean forceMoveAside, long nowMs) {
        try {
            createDataDirectory(dir);
            if (forceMoveAside && Files.exists(file)) {
                moveAside(nowMs, "it reported corruption");
            }
            boolean fresh = !Files.exists(file) || Files.size(file) == 0;
            if (fresh) {
                createOwnerOnly(file);
                return createSchema();
            }
            Outcome o = openExisting(nowMs);
            if (o == null) {
                // moved aside: start a new file
                createOwnerOnly(file);
                return createSchema();
            }
            return o;
        } catch (IOException | SQLException | RuntimeException e) {
            log.warn("Journal database could not be opened ({}); the journal is unavailable for now.", describe(e));
            close();
            return Outcome.FAILED;
        }
    }

    /** @return {@code null} if the file was moved aside and a fresh one must be created */
    private Outcome openExisting(long nowMs) throws IOException, SQLException {
        boolean walExisted = Files.exists(sibling("-wal"));
        boolean shmExisted = Files.exists(sibling("-shm"));
        try {
            // checked on a read-only connection: closing a writing connection would fold a pending write-ahead log
            // into the file, so a refused file (and its -wal) would no longer be what was found
            Object before = currentFileKey();
            connect(true);
            int appId = intPragma("application_id");
            int version = intPragma("user_version");
            if (appId == APPLICATION_ID && version > SCHEMA_VERSION) {
                log.warn("Journal database has schema version {}, newer than supported ({}); the file is left "
                        + "untouched and the journal is unavailable.", version, SCHEMA_VERSION);
                close();
                removeSideFilesOfTheCheck(walExisted, shmExisted);
                return Outcome.NEWER_SCHEMA;
            }
            if (appId == APPLICATION_ID && version >= 1 && version < SCHEMA_VERSION) {
                log.warn("Journal database has schema version {} of a pre-release build, which this version does not "
                        + "read; the file is left untouched and the journal is unavailable. Move {} away to start a "
                        + "new journal.", version, FILE_NAME);
                close();
                removeSideFilesOfTheCheck(walExisted, shmExisted);
                return Outcome.OLDER_SCHEMA;
            }
            String problem = validate(appId, version);
            if (problem == null) {
                close();
                connect(false);
                if (!Objects.equals(before, fileKey)) {
                    log.warn("Journal database was replaced while it was being opened; the journal is unavailable "
                            + "for now.");
                    close();
                    return Outcome.FAILED;
                }
                if (version == 0) {
                    return createSchema();
                }
                configure();
                return Outcome.OPENED;
            }
            close();
            removeSideFilesOfTheCheck(walExisted, shmExisted);
            moveAside(nowMs, problem);
            return null;
        } catch (SQLException e) {
            close();
            removeSideFilesOfTheCheck(walExisted, shmExisted);
            if (!isCorruption(e)) {
                throw e;
            }
            moveAside(nowMs, "it is not a valid SQLite database");
            return null;
        }
    }

    /** @return a description of the problem, or {@code null} if the file is a valid journal of this version */
    private String validate(int appId, int version) throws SQLException {
        if (version == 0 && appId == 0 && schemaObjects().isEmpty()) {
            return null; // empty database (e.g. created but never initialized): adopt it
        }
        if (appId != APPLICATION_ID || version != SCHEMA_VERSION) {
            return "it is not a journal database of this gateway";
        }
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("PRAGMA quick_check(1)")) {
            if (!rs.next() || !"ok".equalsIgnoreCase(rs.getString(1))) {
                return "its integrity check failed";
            }
        }
        if (!schemaObjects().equals(EXPECTED_OBJECTS)) {
            return "its schema objects were changed";
        }
        if (!columns("journal").equals(COLUMNS)) {
            return "its table layout was changed";
        }
        if (!columns("journal_stats").equals(STATS_COLUMNS)) {
            return "its table layout was changed";
        }
        return null;
    }

    /** {@code table} is a constant, never input. */
    private List<String> columns(String table) throws SQLException {
        List<String> cols = new ArrayList<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                cols.add(rs.getString("name"));
            }
        }
        return cols;
    }

    /** Re-creates the single counters row if it was deleted outside the gateway (counters restart at zero). */
    void ensureStatsRow() throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("INSERT OR IGNORE INTO journal_stats (id) VALUES (1)");
        }
    }

    private Set<String> schemaObjects() throws SQLException {
        Set<String> s = new HashSet<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT type, name FROM sqlite_master")) {
            while (rs.next()) {
                s.add(rs.getString(1) + ":" + rs.getString(2));
            }
        }
        return s;
    }

    private Outcome createSchema() throws SQLException {
        if (conn == null) {
            connect(false);
        }
        if (!schemaObjects().isEmpty() || intPragma("user_version") != 0) {
            throw new SQLException("Journal database is not empty");
        }
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA auto_vacuum = INCREMENTAL"); // must precede the first table
        }
        configure();
        conn.setAutoCommit(false);
        try (Statement st = conn.createStatement()) {
            for (String sql : CREATE_SCHEMA) {
                st.execute(sql);
            }
            st.execute("PRAGMA application_id = " + APPLICATION_ID);
            st.execute("PRAGMA user_version = " + SCHEMA_VERSION);
            conn.commit();
        } catch (SQLException e) {
            conn.rollback();
            throw e;
        } finally {
            conn.setAutoCommit(true);
        }
        incrementalVacuum = intPragma("auto_vacuum") == 2;
        restrictSideFiles();
        log.info("Journal database created.");
        return Outcome.OPENED;
    }

    /**
     * @param readOnly for the checks of an existing file: reads the database and a pending write-ahead log without
     *                 changing either (measured: SQLite may still create an empty {@code -wal} and create or rebuild
     *                 the {@code -shm} index, which holds no data; created ones are removed after a refusal)
     */
    private void connect(boolean readOnly) throws SQLException {
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(readOnly);
        conn = config.createConnection("jdbc:sqlite:" + file);
        try (Statement st = conn.createStatement()) {
            // Schema content comes from a file that may have been edited: do not trust it to run functions.
            st.execute("PRAGMA trusted_schema = OFF");
            st.execute("PRAGMA busy_timeout = 5000");
        }
        fileKey = currentFileKey();
    }

    private void configure() throws SQLException {
        try (Statement st = conn.createStatement()) {
            String mode;
            try (ResultSet rs = st.executeQuery("PRAGMA journal_mode = WAL")) {
                mode = rs.next() ? rs.getString(1) : "?";
            }
            if (!"wal".equalsIgnoreCase(mode)) {
                log.info("Journal database runs in '{}' journal mode (WAL is not available on this volume).", mode);
            }
            st.execute("PRAGMA synchronous = NORMAL");
            st.execute("PRAGMA foreign_keys = OFF");
        }
        incrementalVacuum = intPragma("auto_vacuum") == 2;
        restrictSideFiles();
    }

    int intPragma(String name) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("PRAGMA " + name)) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    /** Bytes on disk: the database file plus its WAL. */
    long sizeOnDisk() {
        return sizeOf(file) + sizeOf(sibling("-wal"));
    }

    /** {@code true} if the file at our path is no longer the one we opened (deleted or replaced). */
    boolean fileReplaced() {
        if (conn == null) {
            return false;
        }
        if (!Files.exists(file)) {
            return true;
        }
        Object now = currentFileKey();
        return fileKey != null && now != null && !fileKey.equals(now);
    }

    @Override
    public void close() {
        if (conn != null) {
            try {
                conn.close();
            } catch (SQLException e) {
                log.debug("Closing the journal database failed ({})", describe(e));
            }
            conn = null;
        }
    }

    private void moveAside(long nowMs, String reason) throws IOException {
        close();
        String suffix = ".corrupt-" + TS.format(Instant.ofEpochMilli(nowMs));
        Path target = file.resolveSibling(FILE_NAME + suffix);
        for (int i = 1; Files.exists(target); i++) {
            target = file.resolveSibling(FILE_NAME + suffix + "-" + i);
        }
        Files.move(file, target, StandardCopyOption.REPLACE_EXISTING);
        Path wal = sibling("-wal");
        if (Files.exists(wal)) {
            Files.move(wal, target.resolveSibling(target.getFileName() + "-wal"), StandardCopyOption.REPLACE_EXISTING);
        }
        Files.deleteIfExists(sibling("-shm"));
        log.warn("Journal database was moved aside to {} because {}; a new journal was started. The journal is "
                + "not a source of policy, so no access rights are affected.", target.getFileName(), reason);
        pruneCorruptCopies();
    }

    private void pruneCorruptCopies() {
        List<Path> copies = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, FILE_NAME + ".corrupt-*")) {
            for (Path p : ds) {
                if (!p.getFileName().toString().endsWith("-wal")) {
                    copies.add(p);
                }
            }
        } catch (IOException e) {
            return;
        }
        copies.sort((a, b) -> Long.compare(lastModified(a), lastModified(b)));
        for (int i = 0; i < copies.size() - MAX_CORRUPT_COPIES; i++) {
            try {
                Files.deleteIfExists(copies.get(i));
                Files.deleteIfExists(copies.get(i).resolveSibling(copies.get(i).getFileName() + "-wal"));
            } catch (IOException e) {
                log.debug("Could not delete an old corrupt journal copy");
            }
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
            log.debug("Could not remove the side files of a refused journal file");
        }
    }

    private Object currentFileKey() {
        try {
            return Files.readAttributes(file, BasicFileAttributes.class).fileKey();
        } catch (IOException e) {
            return null;
        }
    }

    private static long sizeOf(Path p) {
        try {
            return Files.exists(p) ? Files.size(p) : 0L;
        } catch (IOException e) {
            return 0L;
        }
    }

    private static long lastModified(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    // ------------------------------------------------------------------ owner-only permissions (best effort)

    /**
     * Creates the data directory if it does not exist yet (the vault usually does that first): missing parents
     * normally, the data directory itself owner-only (POSIX 700). An existing directory is left unchanged.
     */
    private static void createDataDirectory(Path dir) throws IOException {
        if (Files.isDirectory(dir)) {
            return;
        }
        Path parent = dir.toAbsolutePath().getParent();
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

    /** SQLite creates -wal/-shm with the database file's mode on POSIX; on Windows restrict them explicitly. */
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
            log.debug("Could not restrict permissions of a journal file");
        }
    }

    /** Exception summary safe for logs: type and SQLite code, never SQL text or values. */
    static String describe(Throwable e) {
        if (e instanceof SQLException s) {
            return "SQLException code " + s.getErrorCode();
        }
        return e.getClass().getSimpleName();
    }
}
