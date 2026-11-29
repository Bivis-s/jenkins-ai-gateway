package io.jgw.history;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import io.jgw.core.ErrorCode;
import io.jgw.core.JournalEntry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Acceptance criterion 10: changing the SQLite file never widens rights. The journal has no API that could feed an
 * authorization decision (see {@link JournalBoundaryTest}); these tests show that tampering with, deleting or
 * replacing {@code journal.db} never throws into {@code record(...)}, never yields plaintext details, and at
 * worst makes the journal report itself unavailable or start over.
 */
class JournalTamperTest extends JournalTestSupport {

    @Test
    void tamperedBlobIsUnreadable() throws Exception {
        long id = seedTrigger("rq", Map.of("P", "value"));
        try (Connection c = rawConnection(); Statement st = c.createStatement()) {
            byte[] blob;
            try (ResultSet rs = st.executeQuery("SELECT details FROM journal WHERE id = " + id)) {
                blob = rs.getBytes(1);
            }
            blob[blob.length - 3] ^= 0x01;
            try (PreparedStatement ps = c.prepareStatement("UPDATE journal SET details = ? WHERE id = ?")) {
                ps.setBytes(1, blob);
                ps.setLong(2, id);
                ps.executeUpdate();
            }
        }
        SqliteJournal j = journal();
        assertThat(j.details(id).status()).isEqualTo(JournalDetails.Status.UNREADABLE);
        assertThat(j.details(id).parametersIfAvailable()).isEmpty();
    }

    /**
     * Decision E21: details in the format of a pre-release build (a journal of schema 3 written before the release)
     * are reported as unavailable in an unsupported format and logged as such, never as a failed authentication.
     * Any other unknown format byte is still a failed authentication.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {1, 3})
    void detailsInThePreReleaseFormatAreUnsupportedNotTampered(int formatByte) throws Exception {
        long id = seedTrigger("rq", Map.of("P", "value"));
        try (Connection c = rawConnection()) {
            byte[] b = blob(c, id);
            b[0] = (byte) formatByte;
            try (PreparedStatement ps = c.prepareStatement("UPDATE journal SET details = ? WHERE id = ?")) {
                ps.setBytes(1, b);
                ps.setLong(2, id);
                ps.executeUpdate();
            }
        }
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logged =
                new ch.qos.logback.core.read.ListAppender<>();
        logged.start();
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(SqliteJournal.class);
        logger.addAppender(logged);
        try {
            JournalDetails d = journal().details(id);
            assertThat(d.parametersIfAvailable()).isEmpty();
            List<String> messages = logged.list.stream().map(e -> e.getFormattedMessage()).toList();
            if (formatByte == 1) {
                assertThat(d.status()).isEqualTo(JournalDetails.Status.UNSUPPORTED_FORMAT);
                assertThat(messages).anyMatch(m -> m.contains("format of a pre-release build"))
                        .noneMatch(m -> m.contains("failed authentication"));
            } else {
                assertThat(d.status()).isEqualTo(JournalDetails.Status.UNREADABLE);
                assertThat(messages).anyMatch(m -> m.contains("failed authentication"));
            }
        } finally {
            logger.detachAppender(logged);
        }
    }

    @Test
    void blobsSwappedBetweenRowsAreUnreadable() throws Exception {
        SqliteJournal j = journal();
        j.record(trigger(NOW, "rq-a", "team/a", Map.of("P", "for-a"), 1L));
        j.record(trigger(NOW, "rq-b", "team/b", Map.of("P", "for-b"), 2L));
        flush(j);
        long a = SqliteJournalTest.rowId(j, "rq-a");
        long b = SqliteJournalTest.rowId(j, "rq-b");
        stop(j);
        try (Connection c = rawConnection()) {
            byte[] blobA = blob(c, a);
            byte[] blobB = blob(c, b);
            try (PreparedStatement ps = c.prepareStatement("UPDATE journal SET details = ? WHERE id = ?")) {
                ps.setBytes(1, blobB);
                ps.setLong(2, a);
                ps.executeUpdate();
                ps.setBytes(1, blobA);
                ps.setLong(2, b);
                ps.executeUpdate();
            }
        }
        SqliteJournal again = journal();
        assertThat(again.details(a).status()).isEqualTo(JournalDetails.Status.UNREADABLE);
        assertThat(again.details(b).status()).isEqualTo(JournalDetails.Status.UNREADABLE);
    }

    @Test
    void editedRowMetadataInvalidatesDetails() throws Exception {
        long id = seedTrigger("rq", Map.of("P", "value"));
        try (Connection c = rawConnection(); Statement st = c.createStatement()) {
            st.executeUpdate("UPDATE journal SET job = 'team/other' WHERE id = " + id);
        }
        SqliteJournal j = journal();
        assertThat(j.search(null, 10, 0).rows().getFirst().job()).isEqualTo("team/other"); // shown as data
        assertThat(j.details(id).status()).isEqualTo(JournalDetails.Status.UNREADABLE);
    }

    @Test
    void forgedRowsAreJustDataAndNeverYieldPlaintextDetails() throws Exception {
        seedTrigger("genuine", Map.of("P", "v"));
        try (Connection c = rawConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO journal"
                + " (time_ms, request_id, source, operation, job, build, status, duration_ms, error, details_state,"
                + " details) VALUES (?, ?, 'ui', 'policy.grant', '<script>alert(1)</script>', NULL, 'OK', 0,"
                + " ?, ?, ?)")) {
            Object[][] forged = {
                {"forged-plain", 1, "P=plaintext-in-clear".getBytes(StandardCharsets.UTF_8)},
                {"forged-none", 0, "P=plaintext-in-clear".getBytes(StandardCharsets.UTF_8)},
                {"forged-state", 7, new byte[] {1, 2, 3}},
                {"forged-format", 1, new byte[] {2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0}},
            };
            for (Object[] f : forged) {
                ps.setLong(1, NOW.toEpochMilli());
                ps.setString(2, (String) f[0]);
                ps.setString(3, "error with \u0000control and jgw_" + "x".repeat(30) + " " + "y".repeat(5000));
                ps.setInt(4, (Integer) f[1]);
                ps.setBytes(5, (byte[]) f[2]);
                ps.executeUpdate();
            }
        }
        SqliteJournal j = journal();
        JournalPage page = j.search(null, 50, 0);
        assertThat(page.rows()).hasSize(5);
        JournalRow plain = page.rows().stream().filter(r -> "forged-plain".equals(r.requestId())).findFirst().orElseThrow();
        assertThat(plain.job()).isEqualTo("<script>alert(1)</script>"); // returned as-is: the UI escapes
        assertThat(plain.error()).hasSize(TextSanitizer.MAX_ERROR).doesNotContain("\u0000").doesNotContain("jgw_xxx");
        assertThat(j.details(plain.id()).status()).isEqualTo(JournalDetails.Status.UNREADABLE);
        assertThat(j.details(SqliteJournalTest.rowId(j, "forged-none")).status())
                .isEqualTo(JournalDetails.Status.NONE);
        long weird = SqliteJournalTest.rowId(j, "forged-state");
        assertThat(page.rows().stream().filter(r -> r.id() == weird).findFirst().orElseThrow().details())
                .isEqualTo(JournalRow.DetailsState.UNKNOWN);
        assertThat(j.details(weird).status()).isEqualTo(JournalDetails.Status.UNREADABLE);
        assertThat(j.details(SqliteJournalTest.rowId(j, "forged-format")).status())
                .isEqualTo(JournalDetails.Status.UNREADABLE);
        assertThat(j.details(SqliteJournalTest.rowId(j, "genuine")).status())
                .isEqualTo(JournalDetails.Status.AVAILABLE);
    }

    @Test
    void garbageFileIsMovedAsideAndANewJournalStarts() throws Exception {
        Files.createDirectories(dir);
        byte[] garbage = "this is not a database, just junk bytes ".repeat(200).getBytes(StandardCharsets.UTF_8);
        Files.write(dbFile(), garbage);
        SqliteJournal j = journal();
        assertThatCode(() -> j.record(entry(NOW, "after", "ui", "jobs.list", null, null, null)))
                .doesNotThrowAnyException();
        flush(j);
        assertThat(SqliteJournalTest.ids(j.search(null, 10, 0))).containsExactly("after");
        List<Path> aside = corruptCopies();
        assertThat(aside).hasSize(1);
        assertThat(Files.readAllBytes(aside.getFirst())).isEqualTo(garbage);
    }

    @Test
    void damagedPagesAreMovedAside() throws Exception {
        SqliteJournal first = journal();
        for (int i = 0; i < 300; i++) {
            first.record(entry(NOW, "r" + i, "ui", "jobs.list", "job-" + i, null, "x".repeat(200)));
        }
        flush(first);
        stop(first);
        byte[] bytes = Files.readAllBytes(dbFile());
        for (int i = 4096 * 2; i < bytes.length; i += 7) { // keep the header page, scribble over the rest
            bytes[i] = (byte) 0xA5;
        }
        Files.write(dbFile(), bytes);

        SqliteJournal j = journal();
        assertThatCode(() -> j.record(entry(NOW, "fresh", "ui", "jobs.list", null, null, null)))
                .doesNotThrowAnyException();
        flush(j);
        assertThat(SqliteJournalTest.ids(j.search(null, 10, 0))).containsExactly("fresh");
        assertThat(corruptCopies()).hasSize(1);
    }

    @Test
    void unexpectedSchemaObjectsAreTreatedAsTampering() throws Exception {
        seedTrigger("old", Map.of("P", "v"));
        try (Connection c = rawConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE leak (v BLOB)");
            st.execute("CREATE TRIGGER t AFTER INSERT ON journal BEGIN INSERT INTO leak VALUES (NEW.details); END");
        }
        SqliteJournal j = journal();
        j.record(entry(NOW, "new", "ui", "jobs.list", null, null, null));
        flush(j);
        assertThat(SqliteJournalTest.ids(j.search(null, 10, 0))).containsExactly("new");
        assertThat(corruptCopies()).hasSize(1);
        try (Connection c = rawConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM sqlite_master WHERE type IN ('trigger', 'table')")) {
            assertThat(rs.getInt(1)).as("journal + journal_stats, no leak table, no trigger").isEqualTo(2);
        }
    }

    @Test
    void foreignSqliteDatabaseIsMovedAside() throws Exception {
        Files.createDirectories(dir);
        try (Connection c = rawConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE something (x)");
            st.execute("INSERT INTO something VALUES ('keep me')");
        }
        SqliteJournal j = journal();
        j.record(entry(NOW, "ok", "ui", "jobs.list", null, null, null));
        flush(j);
        assertThat(SqliteJournalTest.ids(j.search(null, 10, 0))).containsExactly("ok");
        assertThat(corruptCopies()).hasSize(1);
    }

    @Test
    void newerSchemaVersionMakesTheJournalUnavailableAndLeavesTheFileAlone() throws Exception {
        seedTrigger("old", Map.of("P", "v"));
        try (Connection c = rawConnection(); Statement st = c.createStatement()) {
            st.execute("PRAGMA user_version = " + (JournalDatabase.SCHEMA_VERSION + 1));
        }
        byte[] before = Files.readAllBytes(dbFile());

        SqliteJournal j = journal();
        assertThatCode(() -> {
            for (int i = 0; i < 50; i++) {
                j.record(trigger(NOW, "dropped" + i, "job", Map.of("P", "v"), 1L));
            }
        }).doesNotThrowAnyException();
        flush(j);
        assertThat(j.availability()).isEqualTo(JournalAvailability.NEWER_SCHEMA);
        JournalPage page = j.search(null, 10, 0);
        assertThat(page.available()).isFalse();
        assertThat(page.availability()).isEqualTo(JournalAvailability.NEWER_SCHEMA);
        assertThat(page.rows()).isEmpty();
        assertThat(j.details(1).status()).isEqualTo(JournalDetails.Status.JOURNAL_UNAVAILABLE);
        assertThat(j.facets().availability()).isEqualTo(JournalAvailability.NEWER_SCHEMA);
        stop(j);
        assertThat(Files.readAllBytes(dbFile())).isEqualTo(before);
        assertThat(corruptCopies()).isEmpty();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {1, 2})
    void olderSchemaVersionMakesTheJournalUnavailableAndLeavesTheFileAlone(int version) throws Exception {
        seedTrigger("old", Map.of("P", "v"));
        try (Connection c = rawConnection(); Statement st = c.createStatement()) {
            st.execute("PRAGMA user_version = " + version);
        }
        byte[] before = Files.readAllBytes(dbFile());

        SqliteJournal j = journal();
        assertThatCode(() -> j.record(trigger(NOW, "dropped", "job", Map.of("P", "v"), 1L))).doesNotThrowAnyException();
        flush(j);
        assertThat(j.availability()).isEqualTo(JournalAvailability.OLDER_SCHEMA);
        JournalPage page = j.search(null, 10, 0);
        assertThat(page.available()).isFalse();
        assertThat(page.rows()).isEmpty();
        assertThat(j.details(1).status()).isEqualTo(JournalDetails.Status.JOURNAL_UNAVAILABLE);
        stop(j);
        assertThat(Files.readAllBytes(dbFile())).isEqualTo(before);
        assertThat(corruptCopies()).isEmpty();
        try (var files = Files.list(dir)) {
            assertThat(files.map(p -> p.getFileName().toString())).containsExactly(JournalDatabase.FILE_NAME);
        }
    }

    /**
     * Decision E21: a journal of another version whose version change is still only in its write-ahead log is
     * recognized from that log and left as found: the database file and the {@code -wal} keep their bytes, through the
     * journal's first open and a later retry.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {2, 4})
    void anotherVersionWithAPendingWriteAheadLogIsLeftAsFound(int version) throws Exception {
        seedTrigger("old", Map.of("P", "v"));
        Path wal = dir.resolve(JournalDatabase.FILE_NAME + "-wal");
        Path snapshot = Files.createTempDirectory(dir, "snapshot");
        String[] suffixes = {"", "-wal", "-shm"};
        try (Connection c = rawConnection(); Statement st = c.createStatement()) {
            st.execute("PRAGMA wal_autocheckpoint = 0");
            st.execute("DELETE FROM journal");
            st.execute("PRAGMA user_version = " + version);
            for (String suffix : suffixes) {
                Files.copy(dir.resolve(JournalDatabase.FILE_NAME + suffix), snapshot.resolve("f" + suffix));
            }
        }
        for (String suffix : suffixes) { // as left by a process killed before a checkpoint
            Files.move(snapshot.resolve("f" + suffix), dir.resolve(JournalDatabase.FILE_NAME + suffix),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        Files.delete(snapshot);
        byte[] db = Files.readAllBytes(dbFile());
        byte[] log = Files.readAllBytes(wal);
        assertThat(log).as("the change is only in the write-ahead log").isNotEmpty();
        JournalAvailability expected = version > JournalDatabase.SCHEMA_VERSION ? JournalAvailability.NEWER_SCHEMA
                : JournalAvailability.OLDER_SCHEMA;

        SqliteJournal j = journal();
        j.record(trigger(NOW, "dropped", "job", Map.of("P", "v"), 1L));
        flush(j);
        assertThat(j.availability()).isEqualTo(expected);
        stop(j);
        for (int retry = 0; retry < 2; retry++) { // what the journal does again after its backoff
            JournalDatabase d = new JournalDatabase(dir);
            assertThat(d.open(false, NOW.toEpochMilli()).name()).isEqualTo(expected.name());
            assertThat(d.isOpen()).isFalse();
        }
        assertThat(Files.readAllBytes(dbFile())).isEqualTo(db);
        assertThat(Files.readAllBytes(wal)).isEqualTo(log);
        assertThat(corruptCopies()).isEmpty();
    }

    @Test
    void deletedOrReplacedFileBetweenRunsStartsOver() throws Exception {
        seedTrigger("first", Map.of("P", "v"));
        Files.delete(dbFile());
        SqliteJournal j = journal();
        j.record(entry(NOW, "second", "ui", "jobs.list", null, null, null));
        flush(j);
        assertThat(SqliteJournalTest.ids(j.search(null, 10, 0))).containsExactly("second");
        stop(j);

        // replaced by an older copy of a genuine journal: adopted, it is only history
        Path copy = dir.resolve("copy.db");
        Files.copy(dbFile(), copy);
        SqliteJournal k = journal();
        k.record(entry(NOW.plusSeconds(1), "third", "ui", "jobs.list", null, null, null));
        flush(k);
        stop(k);
        Files.copy(copy, dbFile(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        SqliteJournal l = journal();
        assertThat(SqliteJournalTest.ids(l.search(null, 10, 0))).containsExactly("second");
    }

    @Test
    void corruptCopiesAreCapped() throws Exception {
        Files.createDirectories(dir);
        for (int i = 0; i < JournalDatabase.MAX_CORRUPT_COPIES + 2; i++) {
            Files.write(dbFile(), ("junk" + i).repeat(500).getBytes(StandardCharsets.UTF_8));
            clock.set(NOW.plusSeconds(i));
            SqliteJournal j = journal();
            flush(j);
            stop(j);
        }
        assertThat(corruptCopies()).hasSizeLessThanOrEqualTo(JournalDatabase.MAX_CORRUPT_COPIES);
    }

    @Test
    void unreadableDataDirectoryKeepsRecordSafe() throws Exception {
        Path notADir = dir.resolve("file-not-dir");
        Files.writeString(notADir, "x");
        SqliteJournal j = new SqliteJournal(notADir, keys(), clock, FIXED_MAX_AGE, FIXED_MAX_BYTES);
        try {
            assertThatCode(() -> j.record(new JournalEntry(NOW, "r", "ui", "jobs.list", null, null,
                    ErrorCode.FORBIDDEN, 1, null, null))).doesNotThrowAnyException();
            flush(j);
            assertThat(j.search(null, 10, 0).availability()).isEqualTo(JournalAvailability.UNAVAILABLE);
            assertThat(j.details(1).status()).isEqualTo(JournalDetails.Status.JOURNAL_UNAVAILABLE);
            assertThat(j.facets().availability()).isEqualTo(JournalAvailability.UNAVAILABLE);
        } finally {
            j.close();
        }
    }

    // ------------------------------------------------------------------------------------------- helpers

    /** Records one trigger with details, shuts the journal down and returns the row id. */
    private long seedTrigger(String requestId, Map<String, String> params) {
        SqliteJournal j = journal();
        j.record(trigger(NOW, requestId, "team/app", params, 42L));
        flush(j);
        long id = SqliteJournalTest.rowId(j, requestId);
        assertThat(j.details(id).status()).isEqualTo(JournalDetails.Status.AVAILABLE);
        stop(j);
        return id;
    }

    private static byte[] blob(Connection c, long id) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("SELECT details FROM journal WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.getBytes(1);
            }
        }
    }

    private List<Path> corruptCopies() throws Exception {
        try (var s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().startsWith("journal.db.corrupt-")
                    && !p.getFileName().toString().endsWith("-wal")).toList();
        }
    }
}
