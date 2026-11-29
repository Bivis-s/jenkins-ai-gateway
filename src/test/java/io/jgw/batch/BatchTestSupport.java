package io.jgw.batch;

import io.jgw.core.BatchKeyProvider;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.ParamDefinition;
import io.jgw.core.ParamKind;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

/** Fixtures for the batch store tests: a fixed test key that can be "locked", and demo batches. */
final class BatchTestSupport {

    static final Instant T0 = Instant.parse("2030-01-01T10:00:00Z");
    static final String TOKEN_ID = "tok-1";

    private BatchTestSupport() {
    }

    static SecretKey testKey(int fill) {
        byte[] k = new byte[32];
        java.util.Arrays.fill(k, (byte) fill);
        return new SecretKeySpec(k, "AES");
    }

    /** A key provider whose key can be removed (vault locked) or replaced. */
    static final class Keys implements BatchKeyProvider {
        final AtomicReference<SecretKey> key = new AtomicReference<>(testKey(7));

        @Override
        public Optional<SecretKey> batchKey() {
            return Optional.ofNullable(key.get());
        }
    }

    static List<ParamDefinition> definitions() {
        return List.of(new ParamDefinition("TARGET", ParamKind.CHOICE, "dev", List.of("dev", "prod"), "Where to deploy"),
                new ParamDefinition("MESSAGE", ParamKind.STRING, "", null, null));
    }

    static NewRun run(String job, String target) {
        return new NewRun(JobName.parse(job), JobKind.PIPELINE, Map.of("TARGET", target, "MESSAGE", "hello"),
                definitions());
    }

    static NewRun draftRun(String job) {
        return new NewRun(JobName.parse(job), JobKind.PIPELINE, Map.of("TARGET", "dev"), null);
    }

    static NewBatch launched(String name) {
        return new NewBatch(name, BatchStore.UI_SOURCE, null, BatchStatus.RUNNING, T0, T0, null, null, null, null,
                "password");
    }

    static NewBatch draft(String name, String tokenId) {
        return new NewBatch(name, BatchStore.AGENT_SOURCE_PREFIX + tokenId, tokenId, BatchStatus.DRAFT, T0, null,
                null, null, null, null, null);
    }

    static Connection raw(Path dir) throws SQLException {
        return DriverManager.getConnection("jdbc:sqlite:" + dir.resolve(BatchDatabase.FILE_NAME).toAbsolutePath());
    }

    static void sql(Path dir, String... statements) throws SQLException {
        try (Connection c = raw(dir); Statement st = c.createStatement()) {
            for (String s : statements) {
                st.execute(s);
            }
        }
    }

    /**
     * Runs {@code statements} on the WAL-mode file {@code db} and leaves them only in its write-ahead log, as a process
     * that was killed before a checkpoint would: the database file, {@code -wal} and {@code -shm} are those of the
     * moment after the statements, before the connection was closed.
     */
    static void pendingWal(Path db, String... statements) throws Exception {
        Path snapshot = java.nio.file.Files.createTempDirectory(db.getParent(), "snapshot");
        String[] suffixes = {"", "-wal", "-shm"};
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement st = c.createStatement()) {
            st.execute("PRAGMA wal_autocheckpoint = 0");
            for (String s : statements) {
                st.execute(s);
            }
            for (String suffix : suffixes) {
                java.nio.file.Files.copy(db.resolveSibling(db.getFileName() + suffix), snapshot.resolve("f" + suffix));
            }
        }
        for (String suffix : suffixes) {
            java.nio.file.Files.copy(snapshot.resolve("f" + suffix), db.resolveSibling(db.getFileName() + suffix),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            java.nio.file.Files.delete(snapshot.resolve("f" + suffix));
        }
        java.nio.file.Files.delete(snapshot);
    }
}
