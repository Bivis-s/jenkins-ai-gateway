package io.jgw.history;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.ErrorCode;
import io.jgw.core.JournalEntry;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Audit records must not silently disappear under a flood: important records get reserved queue
 * capacity, the size limit evicts ordinary rows first, and every drop or early eviction is counted persistently.
 */
class JournalLossTest extends JournalTestSupport {

    private static JournalEntry ordinary(String requestId) {
        return entry(NOW, requestId, "agent:a", "jobs.list", "job", null, null);
    }

    private static JournalEntry important(String requestId) {
        return entry(NOW, requestId, "ui", "admin.rule.add", "subject", null, null);
    }

    /** Blocks the writer thread until the returned latch is released. */
    private static CountDownLatch blockWriter(SqliteJournal j) throws InterruptedException {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        assertThat(j.submitTask(() -> {
            started.countDown();
            try {
                release.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, WAIT)).isTrue();
        assertThat(started.await(30, TimeUnit.SECONDS)).isTrue();
        return release;
    }

    private long countWhere(String where) throws Exception {
        try (Connection c = rawConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM journal WHERE " + where)) {
            return rs.getLong(1);
        }
    }

    // ------------------------------------------------------------------------------------------- predicate

    @Test
    void importancePredicateInJavaAndSqlAgree() throws Exception {
        List<String> important = List.of("builds.trigger", "builds.stop", "admin.unlock", "admin.rule.add",
                "admin.unauthenticated-summary", "admin.");
        List<String> ordinary = List.of("jobs.list", "builds.get", "logs.get", "help", "status",
                "api.unauthenticated-summary", "ADMIN.unlock", "Admin.lock", "admin", "builds.trigger2",
                "xadmin.unlock", "builds.Stop", " builds.trigger");
        important.forEach(op -> assertThat(JournalImportance.isImportant(op)).as(op).isTrue());
        ordinary.forEach(op -> assertThat(JournalImportance.isImportant(op)).as(op).isFalse());
        assertThat(JournalImportance.isImportant(null)).isFalse();

        SqliteJournal j = journal();
        List<String> all = new ArrayList<>(important);
        all.addAll(ordinary);
        for (String op : all) {
            j.record(entry(NOW, op, "ui", op, null, null, null));
        }
        flush(j);
        Set<String> sqlImportant = new HashSet<>();
        try (Connection c = rawConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT operation FROM journal WHERE " + JournalImportance.SQL_IS_IMPORTANT)) {
            while (rs.next()) {
                sqlImportant.add(rs.getString(1));
            }
        }
        // the sanitizer may trim the leading-space variant; whatever is stored must be classified the same way
        Set<String> javaImportant = new HashSet<>();
        for (JournalRow r : j.search(null, JournalQueryService.MAX_LIMIT, 0).rows()) {
            if (JournalImportance.isImportant(r.operation())) {
                javaImportant.add(r.operation());
            }
        }
        assertThat(sqlImportant).isEqualTo(javaImportant).containsExactlyInAnyOrderElementsOf(important);
    }

    // ------------------------------------------------------------------------------------------- queue

    @Test
    void fullQueueDropsOrdinaryRecordsButKeepsImportantOnesAndCountsEveryDrop() throws Exception {
        SqliteJournal j = journal();
        flush(j);
        CountDownLatch release = blockWriter(j);
        try {
            for (int i = 0; i < SqliteJournal.QUEUE_CAPACITY; i++) {
                j.record(ordinary("o" + i));
            }
            assertThat(j.droppedRecords()).isZero();
            // a flood of ordinary records cannot take the reserved slots
            for (int i = 0; i < 500; i++) {
                j.record(ordinary("flood" + i));
            }
            assertThat(j.droppedRecords()).isEqualTo(500);
            for (int i = 0; i < SqliteJournal.IMPORTANT_RESERVE; i++) {
                j.record(important("imp" + i));
            }
            assertThat(j.droppedImportantRecords()).isZero();
            assertThat(j.droppedRecords()).isEqualTo(500);
        } finally {
            release.countDown();
        }
        flush(j);
        assertThat(countWhere("operation = 'admin.rule.add'")).isEqualTo(SqliteJournal.IMPORTANT_RESERVE);
        assertThat(countWhere("operation = 'jobs.list'")).isEqualTo(SqliteJournal.QUEUE_CAPACITY);
        JournalLossStats loss = j.lossStats();
        assertThat(loss.available()).isTrue();
        assertThat(loss.dropped()).isEqualTo(500);
        assertThat(loss.droppedImportant()).isZero();
        assertThat(loss.any()).isTrue();

        // persisted: a restarted journal still reports the loss
        stop(j);
        SqliteJournal again = journal();
        flush(again);
        assertThat(again.lossStats()).isEqualTo(new JournalLossStats(true, 500, 0, 0, 0));
    }

    @Test
    void importantRecordWaitsBrieflyWhenEvenTheReserveIsFullThenIsDroppedAndCounted() throws Exception {
        SqliteJournal j = journal();
        flush(j);
        CountDownLatch release = blockWriter(j);
        long waited;
        try {
            int i = 0;
            // fill every slot (ordinary + reserve + task slots) with important records
            while (j.droppedImportantRecords() == 0 && i < SqliteJournal.QUEUE_CAPACITY + SqliteJournal.IMPORTANT_RESERVE + 100) {
                long t0 = System.nanoTime();
                j.record(important("imp" + i++));
                waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                if (j.droppedImportantRecords() > 0) {
                    assertThat(waited).isGreaterThanOrEqualTo(SqliteJournal.IMPORTANT_OFFER_WAIT_MS - 100);
                }
            }
            assertThat(j.droppedImportantRecords()).isEqualTo(1);
            assertThat(j.droppedRecords()).isEqualTo(1);
        } finally {
            release.countDown();
        }
        flush(j);
        JournalLossStats loss = j.lossStats();
        assertThat(loss.dropped()).isEqualTo(1);
        assertThat(loss.droppedImportant()).isEqualTo(1);
    }

    // ------------------------------------------------------------------------------------------- size retention

    @Test
    void sizeRetentionEvictsOrdinaryRowsBeforeImportantOnesAndCountsThem() throws Exception {
        long limit = 256 * 1024;
        SqliteJournal j = journal(Duration.ofDays(30), limit);
        String filler = "e".repeat(900);
        int n = 1500;
        for (int i = 0; i < n; i++) {
            String op = i % 10 == 0 ? (i % 20 == 0 ? "builds.trigger" : "admin.rule.add") : "jobs.list";
            j.record(new JournalEntry(NOW.minusSeconds(n - i), "r" + i, "ui", op, "job", null, ErrorCode.TIMEOUT, 1,
                    filler, null));
        }
        flush(j);
        assertThat(j.runRetention(WAIT)).isTrue();
        // every important row survived although it is older than the ordinary rows that remain
        assertThat(countWhere(JournalImportance.SQL_IS_IMPORTANT)).isEqualTo(n / 10);
        assertThat(countWhere("NOT " + JournalImportance.SQL_IS_IMPORTANT)).isLessThan(n - n / 10);
        JournalLossStats loss = j.lossStats();
        assertThat(loss.evicted()).isPositive();
        assertThat(loss.evictedImportant()).isZero();
        long evictedOrdinary = loss.evicted();
        long ordinaryLeft = countWhere("NOT " + JournalImportance.SQL_IS_IMPORTANT);
        assertThat(evictedOrdinary).isEqualTo(n - n / 10 - ordinaryLeft);

        // only important rows now: they are evicted (and counted) once no ordinary row is left
        for (int i = 0; i < n; i++) {
            j.record(new JournalEntry(NOW.minusSeconds(n - i), "x" + i, "ui", "admin.rule.add", "job", null, null, 1,
                    filler, null));
        }
        flush(j);
        assertThat(j.runRetention(WAIT)).isTrue();
        assertThat(countWhere("NOT " + JournalImportance.SQL_IS_IMPORTANT)).isZero();
        loss = j.lossStats();
        assertThat(loss.evictedImportant()).isPositive();
        // the ordinary rows left over from the first round went first, then the oldest important ones
        assertThat(loss.evicted()).isEqualTo(evictedOrdinary + ordinaryLeft + loss.evictedImportant());
        assertThat(Files.size(dbFile())).isLessThanOrEqualTo(limit);
    }

    @Test
    void ageRetentionIsNotCountedAsEarlyEviction() {
        SqliteJournal j = journal();
        j.record(entry(NOW.minus(Duration.ofDays(31)), "old", "ui", "jobs.list", null, null, null));
        j.record(entry(NOW, "new", "ui", "jobs.list", null, null, null));
        flush(j);
        assertThat(j.runRetention(WAIT)).isTrue();
        assertThat(SqliteJournalTest.ids(j.search(null, 10, 0))).containsExactly("new");
        assertThat(j.lossStats()).isEqualTo(new JournalLossStats(true, 0, 0, 0, 0));
        assertThat(j.lossStats().any()).isFalse();
    }

    // ------------------------------------------------------------------------------------------- schema

    @Test
    void deletedCountersRowIsRecreatedAndAnEditedStatsTableIsMovedAside() throws Exception {
        SqliteJournal j = journal();
        j.record(ordinary("a"));
        flush(j);
        stop(j);
        try (Connection c = rawConnection(); Statement st = c.createStatement()) {
            st.execute("DELETE FROM journal_stats");
        }
        SqliteJournal second = journal();
        flush(second);
        assertThat(second.lossStats()).isEqualTo(new JournalLossStats(true, 0, 0, 0, 0));
        assertThat(SqliteJournalTest.ids(second.search(null, 10, 0))).containsExactly("a");
        stop(second);

        try (Connection c = rawConnection(); Statement st = c.createStatement()) {
            st.execute("ALTER TABLE journal_stats ADD COLUMN extra INTEGER");
        }
        SqliteJournal third = journal();
        third.record(ordinary("b"));
        flush(third);
        assertThat(SqliteJournalTest.ids(third.search(null, 10, 0))).containsExactly("b");
        try (var files = Files.list(dir)) {
            assertThat(files.map(p -> p.getFileName().toString())).anyMatch(f -> f.contains(".corrupt-"));
        }
    }
}
