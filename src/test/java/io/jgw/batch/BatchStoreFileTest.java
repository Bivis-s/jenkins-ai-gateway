package io.jgw.batch;

import static io.jgw.batch.BatchTestSupport.TOKEN_ID;
import static io.jgw.batch.BatchTestSupport.draft;
import static io.jgw.batch.BatchTestSupport.draftRun;
import static io.jgw.batch.BatchTestSupport.launched;
import static io.jgw.batch.BatchTestSupport.raw;
import static io.jgw.batch.BatchTestSupport.run;
import static io.jgw.batch.BatchTestSupport.sql;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.core.JobName;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Opening and validation of {@code batches.db} and tampering with its rows (decision H10): a file that is not
 * exactly a store of this version is left untouched and switches the batch features off; edited or swapped rows
 * fail the integrity check instead of being used.
 */
class BatchStoreFileTest {

    @TempDir
    Path dir;

    final BatchTestSupport.Keys keys = new BatchTestSupport.Keys();

    private Path file() {
        return dir.resolve(BatchDatabase.FILE_NAME);
    }

    /** A valid store with one launched batch, one draft and a template, closed. */
    private void createStore() {
        BatchStore s = new BatchStore(dir, keys);
        try {
            s.insertBatch(launched("b"), List.of(run("team/app", "dev"), run("team/lib", "prod")));
            s.insertBatch(draft("d", TOKEN_ID), List.of(draftRun("team/app")));
            s.insertTemplate(new NewTemplate("t", null, List.of(JobName.parse("team/app")), null, null, Instant.now()));
        } finally {
            s.close();
        }
    }

    private void assertRefusedUntouched(BatchStoreStatus expected) throws IOException {
        byte[] before = Files.readAllBytes(file());
        List<String> filesBefore;
        try (var files = Files.list(dir)) {
            filesBefore = files.map(p -> p.getFileName().toString()).sorted().toList();
        }
        BatchStore s = new BatchStore(dir, keys);
        try {
            assertThat(s.status()).isEqualTo(expected);
            assertThat(s.unavailableMessage()).startsWith("Batch storage is unavailable: ")
                    .endsWith(expected == BatchStoreStatus.OLDER_SCHEMA
                            ? "restart the gateway to start with an empty batch storage."
                            : "Restore batches.db from a backup.");
            assertThatThrownBy(() -> s.batch(1)).isInstanceOf(BatchStoreUnavailableException.class);
            assertThatThrownBy(() -> s.insertBatch(launched("x"), List.of(run("a", "dev"))))
                    .isInstanceOf(BatchStoreUnavailableException.class);
            assertThatThrownBy(s::cart).isInstanceOf(BatchStoreUnavailableException.class);
            assertThatThrownBy(() -> s.setPollInterval(5)).isInstanceOf(BatchStoreUnavailableException.class);
        } finally {
            s.close();
        }
        assertThat(s.status()).isEqualTo(expected);
        assertThat(Files.readAllBytes(file())).as("the file is never repaired or re-created").isEqualTo(before);
        try (var files = Files.list(dir)) {
            assertThat(files.map(p -> p.getFileName().toString()).sorted().toList())
                    .as("no -wal or -shm is left behind by the check").isEqualTo(filesBefore);
        }
        assertThat(Files.list(dir).map(p -> p.getFileName().toString()))
                .as("nothing is moved aside").contains(BatchDatabase.FILE_NAME)
                .noneMatch(n -> n.startsWith(BatchDatabase.FILE_NAME + ".") || n.contains("corrupt"));
    }

    // ------------------------------------------------------------------ creation

    @Test
    void aMissingFileIsCreatedAsAnIdentifiedStore() throws Exception {
        BatchStore s = new BatchStore(dir, keys);
        s.close();
        assertThat(Files.size(file())).isPositive();
        try (Connection c = raw(dir); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("PRAGMA application_id")) {
                assertThat(rs.getInt(1)).isEqualTo(BatchDatabase.APPLICATION_ID).isEqualTo(0x4A475742);
            }
            try (ResultSet rs = st.executeQuery("PRAGMA user_version")) {
                assertThat(rs.getInt(1)).isEqualTo(BatchDatabase.SCHEMA_VERSION).isEqualTo(4);
            }
            try (ResultSet rs = st.executeQuery("SELECT version FROM schema_version")) {
                assertThat(rs.getLong(1)).isEqualTo(4);
            }
        }
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file()))).isEqualTo("rw-------");
        }
        BatchStore again = new BatchStore(dir, keys);
        try {
            assertThat(again.status()).isEqualTo(BatchStoreStatus.OK);
        } finally {
            again.close();
        }
    }

    @Test
    void anEmptyFileOrDatabaseIsAdopted() throws Exception {
        Files.write(file(), new byte[0]);
        BatchStore s = new BatchStore(dir, keys);
        assertThat(s.status()).isEqualTo(BatchStoreStatus.OK);
        s.close();

        Files.delete(file());
        sql(dir, "CREATE TABLE t (x)", "DROP TABLE t"); // an initialized SQLite file without any objects
        assertThat(Files.size(file())).isPositive();
        BatchStore t = new BatchStore(dir, keys);
        try {
            assertThat(t.status()).isEqualTo(BatchStoreStatus.OK);
            assertThat(t.insertBatch(launched("b"), List.of(run("a", "dev")))).isEqualTo(1);
        } finally {
            t.close();
        }
    }

    @Test
    void aValidStoreIsReopenedWithItsData() {
        createStore();
        BatchStore s = new BatchStore(dir, keys);
        try {
            assertThat(s.status()).isEqualTo(BatchStoreStatus.OK);
            assertThat(s.search(BatchQuery.ALL, 10, 0).items()).hasSize(2);
            assertThat(s.verifyIntegrity(1)).isTrue();
            assertThat(s.verifyIntegrity(2)).isTrue();
            assertThat(s.templateCount()).isEqualTo(1);
        } finally {
            s.close();
        }
    }

    // ------------------------------------------------------------------ refused files

    @Test
    void aFileThatIsNotSqliteIsCorrupt() throws IOException {
        Files.writeString(file(), "this is not a database, but it must be kept as it is ".repeat(200));
        assertRefusedUntouched(BatchStoreStatus.CORRUPT);
    }

    @Test
    void aTruncatedStoreIsRefused() throws IOException {
        createStore();
        byte[] full = Files.readAllBytes(file());
        Files.write(file(), java.util.Arrays.copyOf(full, 100));
        BatchStore s = new BatchStore(dir, keys);
        try {
            assertThat(s.status()).isNotEqualTo(BatchStoreStatus.OK);
        } finally {
            s.close();
        }
        assertThat(Files.size(file())).isEqualTo(100);
    }

    @Test
    void aForeignSqliteDatabaseIsCorrupt() throws Exception {
        sql(dir, "CREATE TABLE notes (id INTEGER PRIMARY KEY, text TEXT)", "INSERT INTO notes (text) VALUES ('keep me')");
        assertRefusedUntouched(BatchStoreStatus.CORRUPT);
    }

    @Test
    void aForeignApplicationIdIsCorrupt() throws Exception {
        createStore();
        sql(dir, "PRAGMA application_id = 1234");
        assertRefusedUntouched(BatchStoreStatus.CORRUPT);
    }

    @Test
    void aNewerSchemaIsReportedAsSuch() throws Exception {
        createStore();
        sql(dir, "PRAGMA user_version = " + (BatchDatabase.SCHEMA_VERSION + 1));
        assertRefusedUntouched(BatchStoreStatus.NEWER_SCHEMA);
    }

    /** Files of pre-release builds (versions 1 and 2) are never upgraded (decision E21). */
    @ParameterizedTest(name = "version {0}")
    @ValueSource(ints = {1, 2})
    void anOlderSchemaIsRefusedAndLeftUntouched(int version) throws Exception {
        createStore();
        sql(dir, "PRAGMA user_version = " + version, "UPDATE schema_version SET version = " + version);
        assertRefusedUntouched(BatchStoreStatus.OLDER_SCHEMA);
    }

    /** The layout a pre-release build wrote at version 2 (no batch id, run count or row seals). */
    @Test
    void aPreReleaseVersion2LayoutIsRefusedAndLeftUntouched() throws Exception {
        createStore();
        sql(dir, "ALTER TABLE batch_run DROP COLUMN seal", "ALTER TABLE batch DROP COLUMN seal",
                "ALTER TABLE batch DROP COLUMN run_count", "ALTER TABLE batch DROP COLUMN batch_id",
                "PRAGMA user_version = 2", "UPDATE schema_version SET version = 2");
        assertRefusedUntouched(BatchStoreStatus.OLDER_SCHEMA);
    }

    /**
     * Decision E21: a refused file whose last changes are still only in its write-ahead log (the version change, a new
     * table) is recognized from that log and left as found: the database file and the {@code -wal} keep their bytes,
     * also when it is opened again.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"OLDER_SCHEMA:PRAGMA user_version = 2", "NEWER_SCHEMA:PRAGMA user_version = 5",
            "CORRUPT:CREATE TABLE extra (x)"})
    void aRefusedFileWithAPendingWriteAheadLogIsLeftAsFound(String testCase) throws Exception {
        createStore();
        String[] parts = testCase.split(":", 2);
        BatchStoreStatus expected = BatchStoreStatus.valueOf(parts[0]);
        BatchTestSupport.pendingWal(file(), "INSERT INTO cart_item (position, job) VALUES (1, 'team/app')", parts[1]);
        Path wal = dir.resolve(BatchDatabase.FILE_NAME + "-wal");
        byte[] db = Files.readAllBytes(file());
        byte[] log = Files.readAllBytes(wal);
        assertThat(log).as("the change is only in the write-ahead log").isNotEmpty();
        for (int attempt = 0; attempt < 2; attempt++) {
            BatchStore s = new BatchStore(dir, keys);
            assertThat(s.status()).isEqualTo(expected);
            s.close();
            assertThat(Files.readAllBytes(file())).isEqualTo(db);
            assertThat(Files.readAllBytes(wal)).isEqualTo(log);
        }
    }

    @Test
    void anAcceptedFileWithAPendingWriteAheadLogIsReadWithIt() throws Exception {
        createStore();
        BatchTestSupport.pendingWal(file(), "INSERT INTO cart_item (position, job) VALUES (1, 'team/app')");
        BatchStore s = new BatchStore(dir, keys);
        try {
            assertThat(s.status()).isEqualTo(BatchStoreStatus.OK);
            assertThat(s.cart()).containsExactly(JobName.parse("team/app"));
            assertThat(s.verifyIntegrity(1)).isTrue();
        } finally {
            s.close();
        }
    }

    @Test
    void anOlderOrMissingUserVersionIsCorrupt() throws Exception {
        createStore();
        sql(dir, "PRAGMA user_version = 0");
        assertRefusedUntouched(BatchStoreStatus.CORRUPT);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "ALTER TABLE batch ADD COLUMN extra TEXT",
            "CREATE TABLE extra (x)",
            "CREATE INDEX extra_idx ON batch_run(status)",
            "CREATE VIEW extra_view AS SELECT * FROM batch",
            "CREATE TRIGGER extra_trg AFTER INSERT ON batch BEGIN DELETE FROM batch_run; END",
            "DROP INDEX batch_run_job",
            "DROP TABLE cart_item",
            "UPDATE schema_version SET version = 5",
            "UPDATE schema_version SET version = 3",
            "UPDATE schema_version SET version = 1",
            "INSERT INTO schema_version (version) VALUES (2)",
            "DROP TABLE template_seal",
            "DELETE FROM schema_version"})
    void aChangedSchemaIsCorrupt(String statement) throws Exception {
        createStore();
        sql(dir, statement);
        assertRefusedUntouched(BatchStoreStatus.CORRUPT);
    }

    @Test
    void aRecreatedTableWithTheSameColumnsButOtherConstraintsIsCorrupt() throws Exception {
        createStore();
        sql(dir, "DROP TABLE job_display",
                "CREATE TABLE job_display (full_name TEXT PRIMARY KEY, hidden INTEGER NOT NULL)");
        assertRefusedUntouched(BatchStoreStatus.CORRUPT);
    }

    @Test
    void aWriteAheadLogWithoutTheDatabaseIsCorrupt() throws IOException {
        Files.writeString(dir.resolve(BatchDatabase.FILE_NAME + "-wal"), "left-over log");
        BatchStore s = new BatchStore(dir, keys);
        try {
            assertThat(s.status()).isEqualTo(BatchStoreStatus.CORRUPT);
        } finally {
            s.close();
        }
        assertThat(file()).doesNotExist();
        assertThat(Files.readString(dir.resolve(BatchDatabase.FILE_NAME + "-wal"))).isEqualTo("left-over log");
    }

    @Test
    void aDataDirectoryThatIsAFileMakesTheStoreUnavailable() throws IOException {
        Path notADir = Files.writeString(dir.resolve("data"), "x");
        BatchStore s = new BatchStore(notADir, keys);
        try {
            assertThat(s.status()).isEqualTo(BatchStoreStatus.UNAVAILABLE);
            assertThatThrownBy(() -> s.batch(1)).isInstanceOf(BatchStoreUnavailableException.class);
        } finally {
            s.close();
        }
    }

    // ------------------------------------------------------------------ tampered rows

    private BatchStore openTampered(String... statements) throws SQLException {
        createStore();
        sql(dir, statements);
        BatchStore s = new BatchStore(dir, keys);
        assertThat(s.status()).isEqualTo(BatchStoreStatus.OK);
        return s;
    }

    @Test
    void anEditedJobNameFailsTheIntegrityCheck() throws Exception {
        BatchStore s = openTampered("UPDATE batch_run SET job = 'team/other' WHERE batch = 1 AND position = 1");
        try {
            assertThat(s.runs(1)).extracting(r -> r.job().fullName()).containsExactly("team/other", "team/lib");
            assertThatThrownBy(() -> s.values(1, 1)).isInstanceOf(DamagedRunException.class);
            assertThat(s.values(1, 2).values()).containsEntry("TARGET", "prod");
            assertThat(s.verifyIntegrity(1)).isFalse();
            assertThat(s.verifyIntegrity(2)).isTrue();
        } finally {
            s.close();
        }
    }

    @Test
    void swappedOrCopiedBlobsFailTheIntegrityCheck() throws Exception {
        createStore();
        try (Connection c = raw(dir)) {
            byte[] v1 = blob(c, "values_blob", 1, 1);
            byte[] v2 = blob(c, "values_blob", 1, 2);
            byte[] d1 = blob(c, "definitions_blob", 1, 1);
            setBlob(c, "values_blob", 1, 1, v2);
            setBlob(c, "values_blob", 1, 2, v1);
            setBlob(c, "values_blob", 2, 1, v1); // the same job at the same position, but another batch
            setBlob(c, "definitions_blob", 2, 1, d1);
        }
        BatchStore s = new BatchStore(dir, keys);
        try {
            assertThatThrownBy(() -> s.values(1, 1)).isInstanceOf(DamagedRunException.class);
            assertThatThrownBy(() -> s.values(1, 2)).isInstanceOf(DamagedRunException.class);
            assertThatThrownBy(() -> s.values(2, 1)).isInstanceOf(DamagedRunException.class);
            assertThat(s.verifyIntegrity(1)).isFalse();
            assertThat(s.verifyIntegrity(2)).isFalse();
            assertThatThrownBy(() -> s.launchDraft(2, Instant.now(), "password",
                    List.of(new RunValues(java.util.Map.of(), BatchTestSupport.definitions()))))
                    .as("a damaged draft is never launched").isInstanceOf(DamagedRunException.class);
            assertThat(s.batch(2).orElseThrow().isDraft()).isTrue();
        } finally {
            s.close();
        }
    }

    /** Decision H15: both blobs are sealed with the run row, so the draft-era blob put back after the launch fails. */
    @ParameterizedTest
    @ValueSource(strings = {"values_blob", "definitions_blob"})
    void aDraftBlobRestoredAfterTheLaunchFailsTheRunSeal(String column) throws Exception {
        createStore();
        byte[] draftBlob;
        try (Connection c = raw(dir)) {
            draftBlob = blob(c, column, 2, 1);
        }
        BatchStore s = new BatchStore(dir, keys);
        try {
            s.launchDraft(2, Instant.now(), "password",
                    List.of(new RunValues(java.util.Map.of("TARGET", "prod"), BatchTestSupport.definitions())));
            assertThat(s.verifyIntegrity(2)).isTrue();
            assertThat(s.values(2, 1).values()).containsEntry("TARGET", "prod");
        } finally {
            s.close();
        }
        try (Connection c = raw(dir)) {
            setBlob(c, column, 2, 1, draftBlob);
        }
        BatchStore t = new BatchStore(dir, keys);
        try {
            assertThat(t.verifyIntegrity(2)).isFalse();
            assertThatThrownBy(() -> t.values(2, 1)).isInstanceOf(DamagedRunException.class);
            assertThat(t.authenticatedJobs(2, List.of(1))).isEmpty();
            assertThat(t.runs(2)).singleElement().satisfies(r -> assertThat(r.status()).isEqualTo(RunStatus.UNKNOWN));
            assertThat(t.markSending(2, 1)).as("nothing is ever sent for it").isFalse();
        } finally {
            t.close();
        }
    }

    @Test
    void definitionsSwappedForValuesFailTheIntegrityCheck() throws Exception {
        BatchStore s = openTampered("UPDATE batch_run SET values_blob = definitions_blob WHERE batch = 1 AND position = 1");
        try {
            assertThatThrownBy(() -> s.values(1, 1)).isInstanceOf(DamagedRunException.class);
        } finally {
            s.close();
        }
    }

    @Test
    void aRemovedDefinitionSnapshotOfALaunchedRunIsDamage() throws Exception {
        BatchStore s = openTampered("UPDATE batch_run SET definitions_blob = NULL WHERE batch = 1 AND position = 2");
        try {
            assertThat(s.verifyIntegrity(1)).isFalse();
        } finally {
            s.close();
        }
    }

    @Test
    void aMissingRunPositionIsDamage() throws Exception {
        BatchStore s = openTampered("DELETE FROM batch_run WHERE batch = 1 AND position = 1");
        try {
            assertThat(s.verifyIntegrity(1)).isFalse();
        } finally {
            s.close();
        }
    }

    @Test
    void invalidRowsAreLeftOutOfReads() throws Exception {
        BatchStore s = openTampered(
                "UPDATE batch_run SET status = 'BOGUS' WHERE batch = 1 AND position = 2",
                "UPDATE batch SET source = 'admin' WHERE number = 2",
                "UPDATE template_item SET job = '../x'",
                "INSERT INTO cart_item (position, job) VALUES (1, 'team/app'), (2, '/bad//name')",
                "INSERT INTO job_display (full_name, hidden) VALUES ('..', 1)",
                "INSERT INTO ui_setting (key, value) VALUES ('poll_interval_seconds', '999')",
                "UPDATE batch_run SET stages_json = 'not json', tests_json = '{\"total\":-1}' WHERE batch = 1 AND position = 1");
        try {
            assertThat(s.runs(1)).extracting(RunRecord::position).containsExactly(1);
            RunRecord r = s.runs(1).getFirst();
            assertThat(r.stages()).isEmpty();
            assertThat(r.tests()).isNull();
            assertThat(s.verifyIntegrity(1)).isFalse();
            assertThat(s.batch(2)).isEmpty();
            assertThat(s.verifyIntegrity(2)).isFalse();
            assertThat(s.search(BatchQuery.ALL, 10, 0).items()).extracting(BatchRecord::number).containsExactly(1L);
            assertThat(s.templates(null)).isEmpty();
            assertThat(s.cart()).containsExactly(JobName.parse("team/app"));
            assertThat(s.displaySettings().hidden()).isEmpty();
            assertThat(s.pollIntervalSeconds()).isEqualTo(BatchStore.DEFAULT_POLL_INTERVAL_SECONDS);
        } finally {
            s.close();
        }
    }

    private static byte[] blob(Connection c, String column, long batch, int position) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT " + column + " FROM batch_run WHERE batch = ? AND position = ?")) {
            ps.setLong(1, batch);
            ps.setInt(2, position);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getBytes(1);
            }
        }
    }

    private static void setBlob(Connection c, String column, long batch, int position, byte[] v) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE batch_run SET " + column + " = ? WHERE batch = ? AND position = ?")) {
            ps.setBytes(1, v);
            ps.setLong(2, batch);
            ps.setInt(3, position);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
    }
}
