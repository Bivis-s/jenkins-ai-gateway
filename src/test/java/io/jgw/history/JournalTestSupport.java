package io.jgw.history;

import io.jgw.core.ErrorCode;
import io.jgw.core.JournalEntry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;

/** Shared fixtures: a fake key provider, a settable clock, entry builders, raw JDBC access. */
abstract class JournalTestSupport {

    static final Duration WAIT = Duration.ofSeconds(30);
    static final Instant NOW = Instant.parse("2026-11-17T12:00:00Z");
    /**
     * Fixed retention limits of {@link #journal()} (30 days, 100 MiB): tests of the age and size mechanics use fixed
     * limits through the test constructor; tests of the administrator's settings use {@link #journalWithSettings}.
     */
    static final Duration FIXED_MAX_AGE = Duration.ofDays(30);
    static final long FIXED_MAX_BYTES = 100L * 1024 * 1024;

    @TempDir
    Path dir;

    final AtomicReference<SecretKey> key = new AtomicReference<>(newKey());
    final MutableClock clock = new MutableClock(NOW);
    private final List<SqliteJournal> open = new ArrayList<>();

    @AfterEach
    void closeAll() {
        open.forEach(SqliteJournal::close);
    }

    static SecretKey newKey() {
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        return new SecretKeySpec(b, "AES");
    }

    Supplier<Optional<SecretKey>> keys() {
        return () -> Optional.ofNullable(key.get());
    }

    SqliteJournal journal() {
        return journal(FIXED_MAX_AGE, FIXED_MAX_BYTES);
    }

    SqliteJournal journal(Duration maxAge, long maxBytes) {
        SqliteJournal j = new SqliteJournal(dir, keys(), clock, maxAge, maxBytes);
        open.add(j);
        return j;
    }

    /** A journal whose retention comes from {@code settings} (empty = vault locked). */
    SqliteJournal journalWithSettings(Supplier<Optional<io.jgw.core.GatewaySettings>> settings) {
        SqliteJournal j = new SqliteJournal(dir, keys(), settings, clock);
        open.add(j);
        return j;
    }

    /** Closes {@code j} (simulated shutdown). */
    static void stop(SqliteJournal j) {
        j.close();
    }

    static void flush(SqliteJournal j) {
        if (!j.flush(WAIT)) {
            throw new AssertionError("flush timed out");
        }
    }

    Path dbFile() {
        return dir.resolve(JournalDatabase.FILE_NAME);
    }

    Connection rawConnection() throws SQLException {
        return DriverManager.getConnection("jdbc:sqlite:" + dbFile().toAbsolutePath());
    }

    /** All bytes of every journal file in the data dir (db, WAL, SHM). */
    byte[] rawBytes() throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        try (var files = Files.list(dir)) {
            for (Path p : files.filter(p -> p.getFileName().toString().startsWith("journal.db")).toList()) {
                out.write(Files.readAllBytes(p));
            }
        }
        return out.toByteArray();
    }

    static JournalEntry entry(Instant t, String requestId, String source, String op, String job, ErrorCode status,
                              String error) {
        return new JournalEntry(t, requestId, source, op, job, null, status, 12, error, null);
    }

    static JournalEntry trigger(Instant t, String requestId, String job, Map<String, String> params, Long queueId) {
        return new JournalEntry(t, requestId, "agent:ci-bot", "builds.trigger", job, null, null, 40, null,
                new JournalEntry.Sensitive(params, queueId));
    }

    /** A clock tests can move. */
    static final class MutableClock extends Clock {
        private volatile Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void set(Instant i) {
            now = i;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
