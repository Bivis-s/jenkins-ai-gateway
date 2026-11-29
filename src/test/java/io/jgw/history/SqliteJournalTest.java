package io.jgw.history;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import io.jgw.core.ErrorCode;
import io.jgw.core.JournalEntry;
import io.jgw.history.JournalFilter.JobMatch;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class SqliteJournalTest extends JournalTestSupport {

    @Test
    void recordAndQueryWithEveryFilter() {
        SqliteJournal j = journal();
        j.record(entry(NOW.minusSeconds(50), "r1", "agent:alpha", "jobs.list", null, null, null));
        j.record(entry(NOW.minusSeconds(40), "r2", "agent:alpha", "builds.get", "team/app", null, null));
        j.record(entry(NOW.minusSeconds(30), "r3", "agent:beta", "builds.get", "team/app-legacy", ErrorCode.NOT_FOUND,
                "Build not found."));
        j.record(entry(NOW.minusSeconds(20), "r4", "anonymous", "jobs.get", "other/app", ErrorCode.UNAUTHORIZED,
                "Missing or invalid agent token."));
        j.record(entry(NOW.minusSeconds(10), "r5", "ui", "admin.unlock", null, ErrorCode.FORBIDDEN, null));
        flush(j);

        assertThat(ids(j.search(JournalFilter.all(), 50, 0))).containsExactly("r5", "r4", "r3", "r2", "r1");
        assertThat(ids(j.search(JournalFilter.all().withOperation("builds.get"), 50, 0))).containsExactly("r3", "r2");
        assertThat(ids(j.search(JournalFilter.all().withStatus("OK"), 50, 0))).containsExactly("r2", "r1");
        assertThat(ids(j.search(JournalFilter.all().withStatus("NOT_FOUND"), 50, 0))).containsExactly("r3");
        assertThat(ids(j.search(JournalFilter.all().withSource("agent:alpha"), 50, 0))).containsExactly("r2", "r1");
        assertThat(ids(j.search(JournalFilter.all().withJob("team/app", JobMatch.EXACT), 50, 0))).containsExactly("r2");
        assertThat(ids(j.search(JournalFilter.all().withJob("team/", JobMatch.PREFIX), 50, 0)))
                .containsExactly("r3", "r2");
        assertThat(ids(j.search(JournalFilter.all().withJob("APP", JobMatch.CONTAINS), 50, 0)))
                .containsExactly("r4", "r3", "r2");
        assertThat(ids(j.search(JournalFilter.all().withTimeRange(NOW.minusSeconds(40), NOW.minusSeconds(20)), 50, 0)))
                .as("from inclusive, to exclusive").containsExactly("r3", "r2");
        assertThat(ids(j.search(JournalFilter.all().withOperation("builds.get").withSource("agent:beta")
                .withStatus("NOT_FOUND").withJob("legacy", null), 50, 0))).containsExactly("r3");

        JournalRow r3 = j.search(JournalFilter.all().withStatus("NOT_FOUND"), 1, 0).rows().getFirst();
        assertThat(r3.time()).isEqualTo(NOW.minusSeconds(30));
        assertThat(r3.source()).isEqualTo("agent:beta");
        assertThat(r3.job()).isEqualTo("team/app-legacy");
        assertThat(r3.error()).isEqualTo("Build not found.");
        assertThat(r3.durationMs()).isEqualTo(12);
        assertThat(r3.details()).isEqualTo(JournalRow.DetailsState.NONE);

        JournalFacets facets = j.facets();
        assertThat(facets.availability()).isEqualTo(JournalAvailability.AVAILABLE);
        assertThat(facets.operations()).containsExactly("admin.unlock", "builds.get", "jobs.get", "jobs.list");
        assertThat(facets.statuses()).containsExactly("FORBIDDEN", "NOT_FOUND", "OK", "UNAUTHORIZED");
        assertThat(facets.sources()).containsExactly("agent:alpha", "agent:beta", "anonymous", "ui");
    }

    @Test
    void paginationAndOrdering() {
        SqliteJournal j = journal();
        for (int i = 0; i < 25; i++) {
            j.record(entry(NOW.minusSeconds(100 - i), "r" + i, "ui", "jobs.list", null, null, null));
        }
        // same timestamp: newer id first
        j.record(entry(NOW, "same-a", "ui", "jobs.list", null, null, null));
        j.record(entry(NOW, "same-b", "ui", "jobs.list", null, null, null));
        flush(j);

        JournalPage p1 = j.search(null, 10, 0);
        assertThat(p1.available()).isTrue();
        assertThat(p1.hasMore()).isTrue();
        assertThat(ids(p1)).startsWith("same-b", "same-a", "r24", "r23").hasSize(10);
        JournalPage p3 = j.search(null, 10, 20);
        assertThat(ids(p3)).containsExactly("r6", "r5", "r4", "r3", "r2", "r1", "r0");
        assertThat(p3.hasMore()).isFalse();
        assertThat(j.search(null, 10, 27).rows()).isEmpty();

        assertThat(j.search(null, 0, -5)).satisfies(p -> {
            assertThat(p.limit()).isEqualTo(1);
            assertThat(p.offset()).isZero();
        });
        assertThat(j.search(null, 100_000, 0).limit()).isEqualTo(JournalQueryService.MAX_LIMIT);
    }

    @Test
    void likeWildcardsAndSqlInjectionAreLiteral() throws Exception {
        String injection = "x'; DROP TABLE journal; --";
        SqliteJournal j = journal();
        for (String job : List.of("a%b", "a_b", "axb", "a\\b", "aXXb", injection, "say \"hi\" OR 1=1")) {
            j.record(entry(NOW, job, "ui", "jobs.get", job, null, null));
        }
        j.record(entry(NOW, "inj-op", injection, injection, null, null, injection));
        flush(j);

        assertThat(ids(j.search(JournalFilter.all().withJob("%", JobMatch.CONTAINS), 50, 0))).containsExactly("a%b");
        assertThat(ids(j.search(JournalFilter.all().withJob("_", JobMatch.CONTAINS), 50, 0))).containsExactly("a_b");
        assertThat(ids(j.search(JournalFilter.all().withJob("a\\", JobMatch.PREFIX), 50, 0))).containsExactly("a\\b");
        assertThat(ids(j.search(JournalFilter.all().withJob("a%", JobMatch.PREFIX), 50, 0))).containsExactly("a%b");
        assertThat(ids(j.search(JournalFilter.all().withJob("a_b", JobMatch.EXACT), 50, 0))).containsExactly("a_b");
        assertThat(ids(j.search(JournalFilter.all().withJob(injection, JobMatch.CONTAINS), 50, 0)))
                .containsExactly(injection);
        assertThat(ids(j.search(JournalFilter.all().withJob("' OR '1'='1", JobMatch.EXACT), 50, 0))).isEmpty();
        assertThat(ids(j.search(JournalFilter.all().withOperation(injection), 50, 0))).containsExactly("inj-op");
        assertThat(ids(j.search(JournalFilter.all().withSource(injection).withStatus("' OR 1=1 --"), 50, 0))).isEmpty();
        JournalRow stored = j.search(JournalFilter.all().withOperation(injection), 1, 0).rows().getFirst();
        assertThat(stored.source()).isEqualTo(injection);
        assertThat(stored.error()).isEqualTo(injection);
        assertThat(j.search(null, 50, 0).rows()).hasSize(8);
    }

    @Test
    void encryptedDetailsRoundTripAndNeverInClearOnDisk() throws Exception {
        SqliteJournal j = journal();
        Map<String, String> params = new LinkedHashMap<>();
        params.put("BRANCH", "feature/SECRET-BRANCH-VALUE-1234");
        params.put("NOTES", "line one\nline two\twith tab");
        params.put("EMPTY", "");
        j.record(trigger(NOW, "rq-1", "team/app", params, 4711L));
        j.record(trigger(NOW, "rq-2", "team/app", Map.of(), 99L));
        flush(j);

        List<JournalRow> rows = j.search(null, 10, 0).rows();
        assertThat(rows).allSatisfy(r -> assertThat(r.details()).isEqualTo(JournalRow.DetailsState.ENCRYPTED));
        JournalDetails d = j.details(rowId(j, "rq-1"));
        assertThat(d.status()).isEqualTo(JournalDetails.Status.AVAILABLE);
        assertThat(d.parameters()).containsExactly(Map.entry("BRANCH", "feature/SECRET-BRANCH-VALUE-1234"),
                Map.entry("EMPTY", ""), Map.entry("NOTES", "line one\nline two\twith tab"));
        assertThat(d.queueId()).isEqualTo(4711L);
        assertThat(d.toString()).doesNotContain("SECRET-BRANCH");
        assertThat(j.details(rowId(j, "rq-2"))).satisfies(x -> {
            assertThat(x.parameters()).isEmpty();
            assertThat(x.queueId()).isEqualTo(99L);
        });
        assertThat(j.details(123_456L).status()).isEqualTo(JournalDetails.Status.NOT_FOUND);

        // the live files (db + WAL) never contain the value
        assertThat(new String(rawBytes(), StandardCharsets.ISO_8859_1)).doesNotContain("SECRET-BRANCH-VALUE")
                .doesNotContain("line two");
        stop(j);
        assertThat(new String(rawBytes(), StandardCharsets.ISO_8859_1)).doesNotContain("SECRET-BRANCH-VALUE")
                .doesNotContain("BRANCH");
        try (Connection c = rawConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT details FROM journal")) {
            while (rs.next()) {
                byte[] blob = rs.getBytes(1);
                assertThat(blob[0]).as("new records use details format 2 (journal schema 3)").isEqualTo(DetailsCodec.FORMAT_V2);
                assertThat(new String(blob, StandardCharsets.ISO_8859_1)).doesNotContain("SECRET").doesNotContain("4711");
            }
        }
    }

    @Test
    void lockedVaultDropsDetailsAndHidesExistingOnes() {
        SqliteJournal j = journal();
        j.record(trigger(NOW.minusSeconds(5), "while-unlocked", "team/app", Map.of("P", "v1"), 1L));
        var saved = key.getAndSet(null); // vault locked
        j.record(trigger(NOW, "while-locked", "team/app", Map.of("P", "v2"), 2L));
        flush(j);

        long lockedRow = rowId(j, "while-locked");
        assertThat(j.search(null, 10, 0).rows().getFirst().details())
                .isEqualTo(JournalRow.DetailsState.NOT_STORED_VAULT_LOCKED);
        assertThat(j.details(lockedRow).status()).isEqualTo(JournalDetails.Status.NOT_STORED_VAULT_LOCKED);
        assertThat(j.details(rowId(j, "while-unlocked")).status()).isEqualTo(JournalDetails.Status.VAULT_LOCKED);
        assertThat(j.details(rowId(j, "while-unlocked")).parametersIfAvailable()).isEmpty();

        key.set(saved); // unlocked again: old details readable, dropped ones stay dropped
        assertThat(j.details(rowId(j, "while-unlocked")).parameters()).containsEntry("P", "v1");
        assertThat(j.details(lockedRow).status()).isEqualTo(JournalDetails.Status.NOT_STORED_VAULT_LOCKED);
    }

    @Test
    void wrongOrInvalidKeyNeverYieldsDetails() {
        SqliteJournal j = journal();
        j.record(trigger(NOW, "rq", "team/app", Map.of("P", "v"), null));
        flush(j);
        long id = rowId(j, "rq");
        key.set(newKey()); // e.g. a different vault
        assertThat(j.details(id).status()).isEqualTo(JournalDetails.Status.UNREADABLE);
        key.set(new javax.crypto.spec.SecretKeySpec(new byte[16], "AES")); // not AES-256: treated as no key
        assertThat(j.details(id).status()).isEqualTo(JournalDetails.Status.VAULT_LOCKED);
        j.record(trigger(NOW, "rq-weak", "team/app", Map.of("P", "v"), null));
        flush(j);
        assertThat(j.details(rowId(j, "rq-weak")).status()).isEqualTo(JournalDetails.Status.NOT_STORED_VAULT_LOCKED);
    }

    @Test
    void retentionByAge() {
        SqliteJournal j = journal(Duration.ofDays(30), FIXED_MAX_BYTES);
        j.record(entry(NOW.minus(Duration.ofDays(40)), "old", "ui", "jobs.list", null, null, null));
        j.record(entry(NOW.minus(Duration.ofDays(29)), "recent", "ui", "jobs.list", null, null, null));
        j.record(entry(NOW, "now", "ui", "jobs.list", null, null, null));
        assertThat(j.runRetention(WAIT)).isTrue();
        assertThat(ids(j.search(null, 50, 0))).containsExactly("now", "recent");

        clock.set(NOW.plus(Duration.ofDays(2)));
        assertThat(j.runRetention(WAIT)).isTrue();
        assertThat(ids(j.search(null, 50, 0))).containsExactly("now");
    }

    @Test
    void retentionByAgeRunsAtStartup() {
        SqliteJournal j = journal();
        j.record(entry(NOW.minus(Duration.ofDays(10)), "a", "ui", "jobs.list", null, null, null));
        j.record(entry(NOW, "b", "ui", "jobs.list", null, null, null));
        flush(j);
        stop(j);
        clock.set(NOW.plus(Duration.ofDays(25)));
        SqliteJournal again = journal();
        flush(again);
        assertThat(ids(again.search(null, 50, 0))).containsExactly("b");
    }

    @Test
    void retentionBySizeDeletesOldestAndShrinksTheFile() throws Exception {
        long limit = 256 * 1024;
        SqliteJournal j = journal(Duration.ofDays(30), limit);
        String filler = "e".repeat(900);
        int n = 1500; // ~1.5 MB of rows
        for (int i = 0; i < n; i++) {
            j.record(entry(NOW.minusSeconds(n - i), "r" + i, "ui", "jobs.list", "job-" + i, ErrorCode.TIMEOUT,
                    filler + i));
        }
        flush(j);
        assertThat(j.runRetention(WAIT)).isTrue();

        long size = Files.size(dbFile()) + sizeOrZero(dir.resolve("journal.db-wal"));
        assertThat(size).isLessThanOrEqualTo(limit);
        List<String> remaining = ids(j.search(null, 500, 0));
        assertThat(remaining).isNotEmpty().first().isEqualTo("r" + (n - 1));
        assertThat(remaining).doesNotContain("r0", "r1", "r100");
        assertThat(remaining.size()).isLessThan(n / 2);
        // the size check also runs on its own every SIZE_CHECK_EVERY inserts
        for (int i = 0; i < 3 * SqliteJournal.SIZE_CHECK_EVERY; i++) {
            j.record(entry(NOW, "more" + i, "ui", "jobs.list", null, null, filler));
        }
        flush(j);
        assertThat(Files.size(dbFile())).isLessThanOrEqualTo(limit + 64 * 1024);
    }

    @Test
    void concurrentRecordingLosesNothing() throws Exception {
        SqliteJournal j = journal();
        int threads = 8;
        int per = 300;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        for (int t = 0; t < threads; t++) {
            int tt = t;
            pool.submit(() -> {
                start.await();
                for (int i = 0; i < per; i++) {
                    j.record(trigger(NOW, "t" + tt + "-" + i, "job-" + tt, Map.of("I", "" + i), (long) i));
                }
                return null;
            });
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();
        flush(j);
        assertThat(j.droppedRecords()).isZero();
        int total = 0;
        for (int off = 0; ; off += JournalQueryService.MAX_LIMIT) {
            JournalPage p = j.search(null, JournalQueryService.MAX_LIMIT, off);
            total += p.rows().size();
            if (!p.hasMore()) {
                break;
            }
        }
        assertThat(total).isEqualTo(threads * per);
        assertThat(j.details(rowId(j, "t3-17")).parameters()).containsEntry("I", "17");
    }

    @Test
    void fieldsAreTruncatedCleanedAndTokensScrubbed() {
        SqliteJournal j = journal();
        String token = "jgw_" + "A1b2C3d4E5f6G7h8I9j0_-xyz";
        String error = "bad\u0000token‮ " + token + " end\r\nnext" + "x".repeat(5000);
        j.record(new JournalEntry(NOW, "r\u0007id", "agent:bot\u0001", "jobs.get", "j".repeat(10_000), "#1\n2",
                ErrorCode.UNAUTHORIZED, -5, error, null));
        // token split by a control character is still caught after stripping
        j.record(new JournalEntry(NOW.plusMillis(1), "r2", "ui", "jobs.get", null, null, ErrorCode.UNAUTHORIZED, 0,
                "jgw_ABCDEFGHIJ\u0000KLMNOPQRSTUVWXYZ", null));
        flush(j);

        List<JournalRow> rows = j.search(null, 10, 0).rows();
        JournalRow r = rows.get(1);
        assertThat(r.requestId()).isEqualTo("rid");
        assertThat(r.source()).isEqualTo("agent:bot");
        assertThat(r.job()).hasSize(TextSanitizer.MAX_JOB).endsWith("…");
        assertThat(r.build()).isEqualTo("#1 2");
        assertThat(r.durationMs()).isZero();
        assertThat(r.error()).hasSize(TextSanitizer.MAX_ERROR)
                .startsWith("badtoken jgw_[REDACTED] end  next")
                .doesNotContain(token).doesNotContain("\u0000").doesNotContain("‮");
        assertThat(rows.get(0).error()).isEqualTo("jgw_[REDACTED]");
        assertThat(j.search(JournalFilter.all().withJob("j".repeat(5000), JobMatch.PREFIX), 10, 0).rows()).hasSize(1);
    }

    @Test
    void tokensInParameterValuesAreScrubbedToo() {
        SqliteJournal j = journal();
        j.record(trigger(NOW, "rq", "team/app", Map.of("TOKEN", "jgw_abcdefghijklmnopqrstuvwxyz0123"), null));
        flush(j);
        assertThat(j.details(rowId(j, "rq")).parameters()).containsEntry("TOKEN", "jgw_[REDACTED]");
    }

    @Test
    void persistsAcrossRestart() {
        SqliteJournal j = journal();
        j.record(trigger(NOW, "before-restart", "team/app", Map.of("P", "v"), 5L));
        flush(j);
        stop(j);
        j.record(entry(NOW, "after-close", "ui", "jobs.list", null, null, null)); // ignored, no exception

        SqliteJournal again = journal();
        assertThat(ids(again.search(null, 10, 0))).containsExactly("before-restart");
        assertThat(again.details(rowId(again, "before-restart")).parameters()).containsEntry("P", "v");
        again.record(entry(NOW.plusSeconds(1), "second-run", "ui", "jobs.list", null, null, null));
        flush(again);
        assertThat(ids(again.search(null, 10, 0))).containsExactly("second-run", "before-restart");
    }

    @Test
    void recordNeverThrows() {
        SqliteJournal j = new SqliteJournal(dir, () -> {
            throw new IllegalStateException("vault exploded");
        }, clock, FIXED_MAX_AGE, FIXED_MAX_BYTES);
        try {
            assertThatCode(() -> {
                j.record(null);
                j.record(trigger(NOW, "rq", "job", Map.of("P", "v"), 1L));
                j.record(new JournalEntry(Instant.MAX, null, "ui", "x", null, null, null, Long.MIN_VALUE, null, null));
                j.record(new JournalEntry(Instant.MIN, null, "ui", "y", null, null, null, 0, null, null));
            }).doesNotThrowAnyException();
            flush(j);
            List<JournalRow> rows = j.search(null, 10, 0).rows();
            assertThat(rows).hasSize(3);
            assertThat(rows).allSatisfy(r -> assertThat(r.time()).isEqualTo(NOW)); // bogus times replaced
            assertThat(rows).filteredOn(r -> "rq".equals(r.requestId())).singleElement()
                    .satisfies(r -> assertThat(r.details()).isEqualTo(JournalRow.DetailsState.NOT_STORED_VAULT_LOCKED));
        } finally {
            j.close();
        }
        assertThatCode(() -> j.record(entry(NOW, "x", "ui", "jobs.list", null, null, null))).doesNotThrowAnyException();
        assertThat(j.search(null, 10, 0).available()).isFalse();
        assertThat(j.availability()).isEqualTo(JournalAvailability.UNAVAILABLE);
    }

    @Test
    void dbFileIsOwnerOnlyWhereSupported() throws Exception {
        SqliteJournal j = journal();
        flush(j);
        if (dbFile().getFileSystem().supportedFileAttributeViews().contains("posix")) {
            assertThat(java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(dbFile())))
                    .isEqualTo("rw-------");
        } else {
            var view = Files.getFileAttributeView(dbFile(), java.nio.file.attribute.AclFileAttributeView.class);
            if (view != null) {
                assertThat(view.getAcl()).singleElement()
                        .satisfies(e -> assertThat(e.principal()).isEqualTo(view.getOwner()));
            }
        }
        try (Connection c = rawConnection(); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("PRAGMA user_version")) {
                assertThat(rs.getInt(1)).isEqualTo(JournalDatabase.SCHEMA_VERSION);
            }
            try (ResultSet rs = st.executeQuery("SELECT count(*) FROM sqlite_master WHERE type = 'table'")) {
                assertThat(rs.getInt(1)).as("journal + journal_stats").isEqualTo(2);
            }
        }
    }

    // ------------------------------------------------------------------------------------------- helpers

    static List<String> ids(JournalPage page) {
        assertThat(page.available()).as("journal available").isTrue();
        List<String> out = new ArrayList<>();
        page.rows().forEach(r -> out.add(r.requestId()));
        return out;
    }

    static long rowId(SqliteJournal j, String requestId) {
        Optional<JournalRow> row = j.search(null, JournalQueryService.MAX_LIMIT, 0).rows().stream()
                .filter(r -> requestId.equals(r.requestId())).findFirst();
        if (row.isEmpty()) {
            for (int off = JournalQueryService.MAX_LIMIT; row.isEmpty(); off += JournalQueryService.MAX_LIMIT) {
                JournalPage p = j.search(null, JournalQueryService.MAX_LIMIT, off);
                row = p.rows().stream().filter(r -> requestId.equals(r.requestId())).findFirst();
                if (!p.hasMore()) {
                    break;
                }
            }
        }
        return row.orElseThrow().id();
    }

    static long sizeOrZero(java.nio.file.Path p) throws Exception {
        return Files.exists(p) ? Files.size(p) : 0;
    }
}
