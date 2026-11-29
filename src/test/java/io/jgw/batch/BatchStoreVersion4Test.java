package io.jgw.batch;

import static io.jgw.batch.BatchTestSupport.T0;
import static io.jgw.batch.BatchTestSupport.TOKEN_ID;
import static io.jgw.batch.BatchTestSupport.draft;
import static io.jgw.batch.BatchTestSupport.draftRun;
import static io.jgw.batch.BatchTestSupport.launched;
import static io.jgw.batch.BatchTestSupport.raw;
import static io.jgw.batch.BatchTestSupport.run;
import static io.jgw.batch.BatchTestSupport.sql;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.core.GatewayException;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@code batches.db} version 4: the delay between runs ({@code batch.delay_seconds}) and the send time of a run
 * ({@code batch_run.sent_ms}), sealed only when present, and the upgrade of a version 3 file without the key.
 */
class BatchStoreVersion4Test {

    @TempDir
    Path dir;

    final BatchTestSupport.Keys keys = new BatchTestSupport.Keys();

    private Path file() {
        return dir.resolve(BatchDatabase.FILE_NAME);
    }

    // ------------------------------------------------------------------ a version 3 file, written the old way

    /** The schema of {@code batches.db} version 3 exactly as release 1.0.0 created it (frozen copy). */
    private static final List<String> V3_SCHEMA = List.of(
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

    private static final String V3_BATCH_COLUMNS = "number, batch_id, run_count, name, source, source_token_id, status,"
            + " created_ms, started_ms, finished_ms, stop_requested_ms, rerun_of, rerun_kind, template_id, template_name,"
            + " confirmed_by";
    private static final String V3_RUN_COLUMNS = "batch, position, job, job_kind, status, sent, queue_id, build_number,"
            + " merged_with, reason, queue_why, queued_ms, started_ms, finished_ms, estimated_ms, tests_json,"
            + " stages_json, cancel_sent, stop_sent, build_gone, values_blob, definitions_blob";

    private static final byte[] ID1 = id(1);
    private static final byte[] ID2 = id(2);

    private static byte[] id(int fill) {
        byte[] b = new byte[BatchDatabase.BATCH_ID_BYTES];
        java.util.Arrays.fill(b, (byte) fill);
        return b;
    }

    /**
     * The seal content of version 3 (frozen copy of its encoding): {@code [len(i32) prefix] count(i32)} and each column
     * as a type byte and its value.
     */
    private static byte[] v3Content(ResultSet rs, int columns, byte[] prefix) throws SQLException, IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bos)) {
            if (prefix != null) {
                out.writeInt(prefix.length);
                out.write(prefix);
            }
            out.writeInt(columns);
            for (int i = 1; i <= columns; i++) {
                switch (rs.getObject(i)) {
                    case null -> out.writeByte(0);
                    case Integer n -> {
                        out.writeByte(1);
                        out.writeLong(n);
                    }
                    case Long n -> {
                        out.writeByte(1);
                        out.writeLong(n);
                    }
                    case String t -> {
                        byte[] b = t.getBytes(StandardCharsets.UTF_8);
                        out.writeByte(2);
                        out.writeInt(b.length);
                        out.write(b);
                    }
                    case byte[] b -> {
                        out.writeByte(3);
                        out.writeInt(b.length);
                        out.write(b);
                    }
                    default -> throw new IllegalStateException("unexpected type in the fixture");
                }
            }
        }
        return bos.toByteArray();
    }

    /**
     * Writes a version 3 {@code batches.db} as release 1.0.0 did: batch #1 launched with two runs (run 1 sent, queued
     * and building, run 2 pending), batch #2 a draft of the agent with one run, and a cart entry; every row sealed with
     * the version 3 seal input.
     */
    private void writeVersion3Store() throws Exception {
        SecretKey key = keys.key.get();
        try (Connection c = raw(dir); Statement st = c.createStatement()) {
            for (String s : V3_SCHEMA) {
                st.execute(s);
            }
            st.execute("INSERT INTO schema_version (version) VALUES (3)");
            st.execute("PRAGMA application_id = " + BatchDatabase.APPLICATION_ID);
            st.execute("PRAGMA user_version = 3");
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO batch (batch_id, run_count, name, source,"
                    + " source_token_id, status, created_ms, started_ms, confirmed_by, seal) VALUES (?,?,?,?,?,?,?,?,?, X'')")) {
                ps.setBytes(1, ID1);
                ps.setInt(2, 2);
                ps.setString(3, "old launch");
                ps.setString(4, BatchStore.UI_SOURCE);
                ps.setString(5, null);
                ps.setString(6, "RUNNING");
                ps.setLong(7, T0.toEpochMilli());
                ps.setLong(8, T0.toEpochMilli());
                ps.setString(9, "password");
                ps.executeUpdate();
                ps.setBytes(1, ID2);
                ps.setInt(2, 1);
                ps.setString(3, "old draft");
                ps.setString(4, BatchStore.AGENT_SOURCE_PREFIX + TOKEN_ID);
                ps.setString(5, TOKEN_ID);
                ps.setString(6, "DRAFT");
                ps.setLong(7, T0.toEpochMilli());
                ps.setNull(8, java.sql.Types.INTEGER);
                ps.setString(9, null);
                ps.executeUpdate();
            }
            insertV3Run(c, key, 1, ID1, 1, "team/app", "dev", true);
            insertV3Run(c, key, 1, ID1, 2, "team/lib", "prod", true);
            insertV3Run(c, key, 2, ID2, 1, "team/app", "dev", false);
            st.execute("UPDATE batch_run SET sent = 1, status = 'RUNNING', queue_id = 41, build_number = 7,"
                    + " queued_ms = " + T0.toEpochMilli() + " WHERE batch = 1 AND position = 1");
            st.execute("INSERT INTO cart_item (position, job) VALUES (1, 'team/app')");
            for (long batch : new long[] {1, 2}) {
                sealV3Header(c, key, batch);
            }
            sealV3Run(c, key, ID1, 1, 1);
            sealV3Run(c, key, ID1, 1, 2);
            sealV3Run(c, key, ID2, 2, 1);
        }
    }

    private static void insertV3Run(Connection c, SecretKey key, long batch, byte[] batchId, int position, String job,
                                    String target, boolean withDefinitions) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO batch_run (batch, position, job, job_kind, status,"
                + " values_blob, definitions_blob, seal) VALUES (?,?,?,?,?,?,?, X'')")) {
            ps.setLong(1, batch);
            ps.setInt(2, position);
            ps.setString(3, job);
            ps.setString(4, "PIPELINE");
            ps.setString(5, "PENDING");
            ps.setBytes(6, BatchCrypto.encrypt(key, BatchCrypto.Kind.VALUES, batch, batchId, position, job,
                    BatchCrypto.encodeValues(Map.of("TARGET", target))));
            ps.setBytes(7, withDefinitions ? BatchCrypto.encrypt(key, BatchCrypto.Kind.DEFINITIONS, batch, batchId,
                    position, job, BatchCrypto.encodeDefinitions(BatchTestSupport.definitions())) : null);
            ps.executeUpdate();
        }
    }

    private static void sealV3Header(Connection c, SecretKey key, long number) throws Exception {
        byte[] seal;
        try (PreparedStatement ps = c.prepareStatement("SELECT " + V3_BATCH_COLUMNS + " FROM batch WHERE number = ?")) {
            ps.setLong(1, number);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                seal = BatchCrypto.seal(key, BatchCrypto.HEADER_PURPOSE, v3Content(rs, 16, null));
            }
        }
        try (PreparedStatement ps = c.prepareStatement("UPDATE batch SET seal = ? WHERE number = ?")) {
            ps.setBytes(1, seal);
            ps.setLong(2, number);
            ps.executeUpdate();
        }
    }

    private static void sealV3Run(Connection c, SecretKey key, byte[] batchId, long batch, int position)
            throws Exception {
        byte[] seal;
        try (PreparedStatement ps = c.prepareStatement("SELECT " + V3_RUN_COLUMNS + " FROM batch_run WHERE batch = ?"
                + " AND position = ?")) {
            ps.setLong(1, batch);
            ps.setInt(2, position);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                seal = BatchCrypto.seal(key, BatchCrypto.RUN_STATE_PURPOSE, v3Content(rs, 22, batchId));
            }
        }
        try (PreparedStatement ps = c.prepareStatement("UPDATE batch_run SET seal = ? WHERE batch = ? AND position = ?")) {
            ps.setBytes(1, seal);
            ps.setLong(2, batch);
            ps.setInt(3, position);
            ps.executeUpdate();
        }
    }

    /** Every batch and run row of the file (all columns), to compare rows before and after the upgrade. */
    private List<String> rows() throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection c = raw(dir); Statement st = c.createStatement()) {
            for (String q : List.of("SELECT " + V3_BATCH_COLUMNS + ", seal FROM batch ORDER BY number",
                    "SELECT " + V3_RUN_COLUMNS + ", seal FROM batch_run ORDER BY batch, position")) {
                try (ResultSet rs = st.executeQuery(q)) {
                    int n = rs.getMetaData().getColumnCount();
                    while (rs.next()) {
                        StringBuilder row = new StringBuilder();
                        for (int i = 1; i <= n; i++) {
                            Object v = rs.getObject(i);
                            row.append(v instanceof byte[] b ? java.util.HexFormat.of().formatHex(b) : String.valueOf(v))
                                    .append('|');
                        }
                        out.add(row.toString());
                    }
                }
            }
        }
        return out;
    }

    private int pragma(String name) throws SQLException {
        try (Connection c = raw(dir); Statement st = c.createStatement(); ResultSet rs = st.executeQuery("PRAGMA " + name)) {
            return rs.getInt(1);
        }
    }

    private List<Long> schemaVersionRows() throws SQLException {
        List<Long> out = new ArrayList<>();
        try (Connection c = raw(dir); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT version FROM schema_version")) {
            while (rs.next()) {
                out.add(rs.getLong(1));
            }
        }
        return out;
    }

    @Test
    void theFrozenVersion3SchemaIsTheBaseOfTheCurrentOne() throws Exception {
        assertThat(BatchDatabase.CREATE_SCHEMA).as("version 3 is the base; version 4 only adds columns")
                .isEqualTo(V3_SCHEMA);
        assertThat(BatchDatabase.referenceSchema(3)).isNotEqualTo(BatchDatabase.referenceSchema());
    }

    @Test
    void aVersion3FileIsUpgradedWithoutTheKeyAndItsRowsStillVerify() throws Exception {
        writeVersion3Store();
        List<String> before = rows();
        keys.key.set(null); // the upgrade runs before the vault is unlocked
        BatchStore s = new BatchStore(dir, keys);
        try {
            assertThat(s.status()).isEqualTo(BatchStoreStatus.OK);
            assertThatThrownBy(() -> s.batch(1)).isInstanceOf(GatewayException.class);
        } finally {
            s.close();
        }
        assertThat(pragma("user_version")).isEqualTo(4);
        assertThat(pragma("application_id")).isEqualTo(BatchDatabase.APPLICATION_ID);
        assertThat(schemaVersionRows()).containsExactly(4L);
        assertThat(rows()).as("no row is rewritten by the upgrade").isEqualTo(before);
        try (Connection c = raw(dir); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT count(*) FROM batch WHERE delay_seconds IS NOT NULL")) {
                assertThat(rs.getInt(1)).isZero();
            }
            try (ResultSet rs = st.executeQuery("SELECT count(*) FROM batch_run WHERE sent_ms IS NOT NULL")) {
                assertThat(rs.getInt(1)).isZero();
            }
        }

        keys.key.set(BatchTestSupport.testKey(7));
        BatchStore t = new BatchStore(dir, keys);
        try {
            assertThat(t.status()).as("an upgraded file is a valid version 4 file").isEqualTo(BatchStoreStatus.OK);
            StoreAssert.intact(t, 1);
            StoreAssert.intact(t, 2);
            BatchRecord b = t.batch(1).orElseThrow();
            assertThat(b.name()).isEqualTo("old launch");
            assertThat(b.delaySeconds()).isNull();
            List<RunRecord> runs = t.runs(1);
            assertThat(runs).extracting(RunRecord::status).containsExactly(RunStatus.RUNNING, RunStatus.PENDING);
            assertThat(runs.get(0).sent()).isTrue();
            assertThat(runs.get(0).queueId()).isEqualTo(41L);
            assertThat(runs.get(0).build()).isEqualTo(7);
            assertThat(runs).extracting(RunRecord::sentAt).containsOnlyNulls();
            assertThat(t.values(1, 2).values()).containsEntry("TARGET", "prod");
            assertThat(t.batch(2).orElseThrow().isDraft()).isTrue();
            assertThat(t.cart()).hasSize(1);

            // the old rows keep working: the pending run is sent with a time, the old sent run is updated
            Instant sentAt = T0.plusSeconds(30);
            assertThat(t.markSending(1, 2, sentAt)).isTrue();
            assertThat(t.runs(1).get(1).sentAt()).isEqualTo(sentAt);
            t.updateRun(t.runs(1).get(0).update().status(RunStatus.SUCCESS).finished(T0.plusSeconds(60)).build());
            StoreAssert.intact(t, 1);
            assertThat(t.runs(1).get(0).sentAt()).isNull();
        } finally {
            t.close();
        }
    }

    @Test
    void anUpgradedFileHasExactlyTheSchemaOfANewFile() throws Exception {
        writeVersion3Store();
        new BatchStore(dir, keys).close();
        java.util.Set<String> upgraded;
        try (Connection c = raw(dir); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT type, name, tbl_name, sql FROM sqlite_master")) {
            upgraded = new java.util.HashSet<>();
            while (rs.next()) {
                upgraded.add(rs.getString(1) + "\u0000" + rs.getString(2) + "\u0000" + rs.getString(3) + "\u0000"
                        + java.util.Objects.toString(rs.getString(4), ""));
            }
        }
        assertThat(upgraded).isEqualTo(BatchDatabase.referenceSchema());
    }

    private void assertRefusedUntouched(BatchStoreStatus expected) throws IOException {
        byte[] before = Files.readAllBytes(file());
        BatchStore s = new BatchStore(dir, keys);
        try {
            assertThat(s.status()).isEqualTo(expected);
            assertThatThrownBy(() -> s.batch(1)).isInstanceOf(BatchStoreUnavailableException.class);
        } finally {
            s.close();
        }
        assertThat(Files.readAllBytes(file())).as("the file is never upgraded, repaired or re-created")
                .isEqualTo(before);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "CREATE TABLE extra (x)",
            "ALTER TABLE batch ADD COLUMN delay_seconds INTEGER",
            "ALTER TABLE batch_run ADD COLUMN sent_ms INTEGER",
            "UPDATE schema_version SET version = 4",
            "INSERT INTO schema_version (version) VALUES (3)",
            "DROP INDEX batch_run_job"})
    void aChangedVersion3FileIsCorruptAndNotUpgraded(String statement) throws Exception {
        writeVersion3Store();
        sql(dir, statement);
        assertRefusedUntouched(BatchStoreStatus.CORRUPT);
        assertThat(pragma("user_version")).isEqualTo(3);
    }

    @Test
    void aVersion4MarkOnAVersion3LayoutIsCorrupt() throws Exception {
        writeVersion3Store();
        sql(dir, "PRAGMA user_version = 4", "UPDATE schema_version SET version = 4");
        assertRefusedUntouched(BatchStoreStatus.CORRUPT);
    }

    @Test
    void aVersion3MarkOnAVersion4LayoutIsCorrupt() throws Exception {
        new BatchStore(dir, keys).close();
        sql(dir, "PRAGMA user_version = 3", "UPDATE schema_version SET version = 3");
        assertRefusedUntouched(BatchStoreStatus.CORRUPT);
        assertThat(pragma("user_version")).isEqualTo(3);
    }

    @ParameterizedTest(name = "version {0}")
    @ValueSource(ints = {5, 6, 100})
    void anUnknownNewerVersionIsStillRefused(int version) throws Exception {
        new BatchStore(dir, keys).close();
        sql(dir, "PRAGMA user_version = " + version, "UPDATE schema_version SET version = " + version);
        assertRefusedUntouched(BatchStoreStatus.NEWER_SCHEMA);
    }

    @ParameterizedTest(name = "version {0}")
    @ValueSource(ints = {1, 2})
    void aPreReleaseVersionOfTheOldLayoutIsStillRefused(int version) throws Exception {
        writeVersion3Store();
        sql(dir, "PRAGMA user_version = " + version, "UPDATE schema_version SET version = " + version);
        assertRefusedUntouched(BatchStoreStatus.OLDER_SCHEMA);
    }

    @Test
    void aVersion3RowEditedBeforeTheUpgradeStillFailsAfterIt() throws Exception {
        writeVersion3Store();
        sql(dir, "UPDATE batch_run SET build_number = 8 WHERE batch = 1 AND position = 1");
        BatchStore s = new BatchStore(dir, keys);
        try {
            assertThat(s.status()).isEqualTo(BatchStoreStatus.OK);
            assertThat(s.verifyIntegrity(1)).isFalse();
            assertThat(s.verifyIntegrity(2)).isTrue();
        } finally {
            s.close();
        }
    }

    // ------------------------------------------------------------------ delay between runs

    private static NewBatch launchedWithDelay(String name, Integer delay) {
        return new NewBatch(name, BatchStore.UI_SOURCE, null, BatchStatus.RUNNING, T0, T0, null, null, null, null,
                "password", delay);
    }

    @ParameterizedTest(name = "{0} s")
    @ValueSource(ints = {1, 60, 3600})
    void aDelayIsStoredSealedAndReadBack(int delay) {
        BatchStore s = new BatchStore(dir, keys);
        try {
            long n = s.insertBatch(launchedWithDelay("d", delay), List.of(run("team/app", "dev"), run("team/lib", "dev")));
            assertThat(s.batch(n).orElseThrow().delaySeconds()).isEqualTo(delay);
            StoreAssert.intact(s, n);
            assertThat(s.search(BatchQuery.ALL, 10, 0).items()).extracting(BatchRecord::delaySeconds)
                    .containsExactly(delay);
            long plain = s.insertBatch(launched("p"), List.of(run("team/app", "dev")));
            assertThat(s.batch(plain).orElseThrow().delaySeconds()).isNull();
        } finally {
            s.close();
        }
        BatchStore again = new BatchStore(dir, keys);
        try {
            assertThat(again.batch(1).orElseThrow().delaySeconds()).isEqualTo(delay);
            // a later write reseals the row with the delay
            assertThat(again.requestStop(1, T0.plusSeconds(5))).isTrue();
            assertThat(again.batch(1).orElseThrow().delaySeconds()).isEqualTo(delay);
            StoreAssert.intact(again, 1);
        } finally {
            again.close();
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(ints = {0, -1, 3601, Integer.MAX_VALUE, Integer.MIN_VALUE})
    void aDelayOutOfRangeIsRefusedNotClamped(int delay) {
        assertThatThrownBy(() -> launchedWithDelay("d", delay)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("1 to 3600");
    }

    @Test
    void aDraftCanCarryADelay() {
        BatchStore s = new BatchStore(dir, keys);
        try {
            NewBatch d = new NewBatch("d", BatchStore.AGENT_SOURCE_PREFIX + TOKEN_ID, TOKEN_ID, BatchStatus.DRAFT, T0,
                    null, null, null, null, null, null, 120);
            long n = s.insertBatch(d, List.of(draftRun("team/app")));
            assertThat(s.batch(n).orElseThrow().delaySeconds()).isEqualTo(120);
            assertThat(draft("x", TOKEN_ID).delaySeconds()).isNull();
        } finally {
            s.close();
        }
    }

    /** Creates batch #1 with a delay of 60 s and batch #2 without one, closed. */
    private void twoBatches() {
        BatchStore s = new BatchStore(dir, keys);
        try {
            s.insertBatch(launchedWithDelay("with", 60), List.of(run("team/app", "dev")));
            s.insertBatch(launched("without"), List.of(run("team/app", "dev")));
        } finally {
            s.close();
        }
    }

    private void assertHeaderDamaged(long damaged, long intact) {
        BatchStore s = new BatchStore(dir, keys);
        try {
            assertThat(s.status()).isEqualTo(BatchStoreStatus.OK);
            assertThat(s.batch(damaged)).as("the batch row fails its seal").isEmpty();
            assertThat(s.verifyIntegrity(damaged)).isFalse();
            assertThat(s.verifyIntegrity(intact)).isTrue();
        } finally {
            s.close();
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"61", "1", "3600", "NULL"})
    void aChangedOrRemovedDelayFailsTheSeal(String value) throws Exception {
        twoBatches();
        sql(dir, "UPDATE batch SET delay_seconds = " + value + " WHERE number = 1");
        assertHeaderDamaged(1, 2);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"60", "1", "'60'", "X'3C'"})
    void anAddedDelayFailsTheSeal(String value) throws Exception {
        twoBatches();
        sql(dir, "UPDATE batch SET delay_seconds = " + value + " WHERE number = 2");
        assertHeaderDamaged(2, 1);
    }

    @Test
    void aDelayAddedToAVersion3RowFailsTheSeal() throws Exception {
        writeVersion3Store();
        new BatchStore(dir, keys).close();
        sql(dir, "UPDATE batch SET delay_seconds = 60 WHERE number = 1");
        assertHeaderDamaged(1, 2);
    }

    // ------------------------------------------------------------------ send time of a run

    @Test
    void markSendingRecordsTheSendTimeOnceAndNeverResetsIt() {
        BatchStore s = new BatchStore(dir, keys);
        try {
            long n = s.insertBatch(launchedWithDelay("d", 5), List.of(run("team/app", "dev"), run("team/lib", "dev")));
            assertThat(s.runs(n)).extracting(RunRecord::sentAt).containsOnlyNulls();
            Instant t1 = T0.plusMillis(1234);
            assertThat(s.markSending(n, 1, t1)).isTrue();
            assertThat(s.markSending(n, 1, t1.plusSeconds(9))).as("only once").isFalse();
            RunRecord r = s.runs(n).getFirst();
            assertThat(r.sent()).isTrue();
            assertThat(r.sentAt()).isEqualTo(t1);
            s.updateRun(r.update().status(RunStatus.QUEUED).queueId(5L).build());
            s.updateRun(s.runs(n).getFirst().update().status(RunStatus.SUCCESS).queueId(5L).build(9)
                    .finished(t1.plusSeconds(60)).build());
            assertThat(s.runs(n).getFirst().sentAt()).as("never reset by an update").isEqualTo(t1);
            assertThat(s.runs(n).get(1).sentAt()).isNull();
            StoreAssert.intact(s, n);

            Instant before = Instant.now();
            assertThat(s.markSending(n, 2)).isTrue();
            assertThat(s.runs(n).get(1).sentAt()).as("the overload records the current time")
                    .isBetween(before.minusMillis(1), Instant.now().plusMillis(1));
            assertThatThrownBy(() -> s.markSending(n, 2, null)).isInstanceOf(NullPointerException.class);
        } finally {
            s.close();
        }
    }

    @Test
    void aStopRequestedBatchRecordsNoSendTime() {
        BatchStore s = new BatchStore(dir, keys);
        try {
            long n = s.insertBatch(launchedWithDelay("d", 5), List.of(run("team/app", "dev")));
            s.requestStop(n, T0.plusSeconds(1));
            assertThat(s.markSending(n, 1, T0.plusSeconds(2))).isFalse();
            assertThat(s.runs(n).getFirst().sentAt()).isNull();
            assertThat(s.runs(n).getFirst().sent()).isFalse();
        } finally {
            s.close();
        }
    }

    /** Batch #1: run 1 sent at T0+1 s, run 2 never sent; closed. */
    private void sentRun() {
        BatchStore s = new BatchStore(dir, keys);
        try {
            s.insertBatch(launchedWithDelay("d", 5), List.of(run("team/app", "dev"), run("team/lib", "dev")));
            assertThat(s.markSending(1, 1, T0.plusSeconds(1))).isTrue();
        } finally {
            s.close();
        }
    }

    private void assertRunDamaged(int damaged) {
        BatchStore s = new BatchStore(dir, keys);
        try {
            assertThat(s.status()).isEqualTo(BatchStoreStatus.OK);
            assertThat(s.batch(1)).as("the batch row itself is intact").isPresent();
            assertThat(s.verifyIntegrity(1)).isFalse();
            RunRecord r = s.runs(1).get(damaged - 1);
            assertThat(r.status()).isEqualTo(RunStatus.UNKNOWN);
            assertThat(r.reason()).isEqualTo(DamagedRunException.DAMAGED_REASON);
            assertThat(r.sentAt()).isNull();
            assertThat(s.markSending(1, damaged, T0.plusSeconds(3))).isFalse();
            assertThat(s.authenticatedBatch(1).orElseThrow().damagedPositions()).containsExactly(damaged);
        } finally {
            s.close();
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"sent_ms + 1", "sent_ms - 1000", "0", "NULL"})
    void aChangedOrRemovedSendTimeFailsTheSeal(String value) throws Exception {
        sentRun();
        sql(dir, "UPDATE batch_run SET sent_ms = " + value + " WHERE batch = 1 AND position = 1");
        assertRunDamaged(1);
    }

    @Test
    void aSendTimeAddedToAnUnsentRunFailsTheSeal() throws Exception {
        sentRun();
        sql(dir, "UPDATE batch_run SET sent_ms = " + T0.plusSeconds(1).toEpochMilli() + " WHERE batch = 1"
                + " AND position = 2");
        assertRunDamaged(2);
    }

    @Test
    void aSendTimeAddedToARunSentByVersion3FailsTheSeal() throws Exception {
        writeVersion3Store();
        new BatchStore(dir, keys).close();
        sql(dir, "UPDATE batch_run SET sent_ms = " + T0.toEpochMilli() + " WHERE batch = 1 AND position = 1");
        BatchStore s = new BatchStore(dir, keys);
        try {
            assertThat(s.verifyIntegrity(1)).isFalse();
            assertThat(s.authenticatedBatch(1).orElseThrow().damagedPositions()).containsExactly(1);
            assertThat(s.verifyIntegrity(2)).isTrue();
        } finally {
            s.close();
        }
    }

    @Test
    void aSendTimeMovedToAnotherRunFailsBothSeals() throws Exception {
        BatchStore s = new BatchStore(dir, keys);
        try {
            s.insertBatch(launchedWithDelay("d", 5), List.of(run("team/app", "dev"), run("team/lib", "dev")));
            assertThat(s.markSending(1, 1, T0.plusSeconds(1))).isTrue();
            assertThat(s.markSending(1, 2, T0.plusSeconds(7))).isTrue();
        } finally {
            s.close();
        }
        sql(dir, "UPDATE batch_run SET sent_ms = CASE position WHEN 1 THEN " + T0.plusSeconds(7).toEpochMilli()
                + " ELSE " + T0.plusSeconds(1).toEpochMilli() + " END WHERE batch = 1");
        BatchStore t = new BatchStore(dir, keys);
        try {
            assertThat(t.authenticatedBatch(1).orElseThrow().damagedPositions()).containsExactlyInAnyOrder(1, 2);
        } finally {
            t.close();
        }
    }

    // ------------------------------------------------------------------ seal encoding

    @Test
    void anOptionalColumnAddsNothingWhenNullAndATaggedEntryOtherwise() throws Exception {
        ByteArrayOutputStream none = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(none)) {
            BatchCrypto.optionalColumn(out, "delay_seconds", null);
        }
        assertThat(none.toByteArray()).isEmpty();
        ByteArrayOutputStream some = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(some)) {
            BatchCrypto.optionalColumn(out, "delay_seconds", 60L);
        }
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(expected)) {
            out.writeByte(5);
            out.writeInt(13);
            out.write("delay_seconds".getBytes(StandardCharsets.UTF_8));
            out.writeByte(1);
            out.writeLong(60);
        }
        assertThat(some.toByteArray()).isEqualTo(expected.toByteArray());
    }

    // ------------------------------------------------------------------ settings

    @Test
    void delayDefaultsHaveDefaultsAndAreSavedWithThePollInterval() throws Exception {
        BatchStore s = new BatchStore(dir, keys);
        try {
            assertThat(s.delayDefaults()).isEqualTo(new DelayDefaults(10, 60)).isEqualTo(DelayDefaults.DEFAULT);
            s.saveBatchSettings(5, new DelayDefaults(2, 3600));
            assertThat(s.pollIntervalSeconds()).isEqualTo(5);
            assertThat(s.delayDefaults()).isEqualTo(new DelayDefaults(2, 3600));
            s.saveBatchSettings(7, new DelayDefaults(1000, 1));
            assertThat(s.delayDefaults()).isEqualTo(new DelayDefaults(1000, 1));
            s.saveBatchSettings(8, null);
            assertThat(s.pollIntervalSeconds()).isEqualTo(8);
            assertThat(s.delayDefaults()).as("null keeps the stored values").isEqualTo(new DelayDefaults(1000, 1));
            assertThatThrownBy(() -> s.saveBatchSettings(2, new DelayDefaults(20, 20)))
                    .isInstanceOf(GatewayException.class);
            assertThat(s.pollIntervalSeconds()).isEqualTo(8);
            assertThat(s.delayDefaults()).as("nothing is saved").isEqualTo(new DelayDefaults(1000, 1));
            assertThat(s.delayDefaults()).as("the key is not needed").isNotNull();
        } finally {
            s.close();
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"1", "1001", "0", "-5", "abc", "", "10.5", "99999999999"})
    void anUnreadableStoredThresholdFallsBackToItsDefault(String stored) throws Exception {
        new BatchStore(dir, keys).close();
        sql(dir, "INSERT INTO ui_setting (key, value) VALUES ('" + BatchStore.SETTING_DELAY_THRESHOLD + "', '" + stored
                + "')", "INSERT INTO ui_setting (key, value) VALUES ('" + BatchStore.SETTING_DEFAULT_DELAY + "', '30')");
        BatchStore s = new BatchStore(dir, keys);
        try {
            assertThat(s.delayDefaults()).isEqualTo(new DelayDefaults(10, 30));
        } finally {
            s.close();
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"0", "3601", "-1", "x", ""})
    void anUnreadableStoredDelayFallsBackToItsDefault(String stored) throws Exception {
        new BatchStore(dir, keys).close();
        sql(dir, "INSERT INTO ui_setting (key, value) VALUES ('" + BatchStore.SETTING_DELAY_THRESHOLD + "', '25')",
                "INSERT INTO ui_setting (key, value) VALUES ('" + BatchStore.SETTING_DEFAULT_DELAY + "', '" + stored
                        + "')");
        BatchStore s = new BatchStore(dir, keys);
        try {
            assertThat(s.delayDefaults()).isEqualTo(new DelayDefaults(25, 60));
        } finally {
            s.close();
        }
    }

    @Test
    void delayDefaultsAreValidatedAtTheirBounds() {
        assertThat(new DelayDefaults(2, 1)).isNotNull();
        assertThat(new DelayDefaults(1000, 3600)).isNotNull();
        for (int[] bad : new int[][] {{1, 60}, {1001, 60}, {0, 60}, {10, 0}, {10, 3601}, {10, -1}}) {
            assertThatThrownBy(() -> new DelayDefaults(bad[0], bad[1])).as(java.util.Arrays.toString(bad))
                    .isInstanceOf(GatewayException.class)
                    .satisfies(e -> assertThat(((GatewayException) e).code())
                            .isEqualTo(io.jgw.core.ErrorCode.INVALID_ARGUMENT));
        }
    }

    /** Small assertions on a store. */
    private static final class StoreAssert {
        static void intact(BatchStore s, long batch) {
            assertThat(s.verifyIntegrity(batch)).as("batch " + batch + " passes the integrity check").isTrue();
            assertThat(s.authenticatedBatch(batch).orElseThrow().damagedPositions()).isEmpty();
        }
    }
}
