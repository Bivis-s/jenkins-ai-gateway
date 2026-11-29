package io.jgw.batch;

import static io.jgw.batch.BatchTestSupport.T0;
import static io.jgw.batch.BatchTestSupport.raw;
import static io.jgw.batch.BatchTestSupport.run;
import static io.jgw.batch.BatchTestSupport.sql;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JobName;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

/**
 * The authentication tag of a template (decision H10): every stored column and item of a template is bound to the
 * vault's batch key, so an edited, moved, copied, added or removed item, an edited name or description, and a tag taken
 * from another template are all detected; a template that fails is never returned as a usable template.
 */
class TemplateSealTest {

    static final SecretKey KEY = BatchTestSupport.testKey(7);
    static final byte[] ID = new byte[BatchDatabase.BATCH_ID_BYTES];

    static BatchCrypto.TemplateFields fields(long id, String... jobs) {
        return new BatchCrypto.TemplateFields(id, "Release", "The release set", null, null, 1_000L, List.of(jobs));
    }

    // ================================================================================================ the tag itself

    @Nested
    class Tag {

        final BatchCrypto.TemplateFields original = fields(4, "team/app", "team/lib", "team/app");
        final byte[] tag = BatchCrypto.sealTemplate(KEY, original);

        @Test
        void aFreshTagVerifiesAndUsesTheRunBlobFormat() {
            assertThat(BatchCrypto.verifyTemplate(KEY, original, tag)).isTrue();
            assertThat(tag[0]).isEqualTo(BatchCrypto.VERSION);
            assertThat(tag).hasSize(1 + 12 + 16);
            assertThat(BatchCrypto.sealTemplate(KEY, original)).as("random nonce").isNotEqualTo(tag);
        }

        @Test
        void anEditedJobFails() {
            assertThat(BatchCrypto.verifyTemplate(KEY, fields(4, "team/app", "team/other", "team/app"), tag)).isFalse();
        }

        @Test
        void reorderedItemsFail() {
            assertThat(BatchCrypto.verifyTemplate(KEY, fields(4, "team/lib", "team/app", "team/app"), tag)).isFalse();
        }

        @Test
        void aRemovedItemFails() {
            assertThat(BatchCrypto.verifyTemplate(KEY, fields(4, "team/app", "team/lib"), tag)).isFalse();
        }

        @Test
        void anAddedItemFails() {
            assertThat(BatchCrypto.verifyTemplate(KEY, fields(4, "team/app", "team/lib", "team/app", "team/app"), tag))
                    .isFalse();
        }

        @Test
        void theSameItemsUnderAnotherIdFail() {
            assertThat(BatchCrypto.verifyTemplate(KEY, fields(5, "team/app", "team/lib", "team/app"), tag)).isFalse();
        }

        @Test
        void editedColumnsFail() {
            List<BatchCrypto.TemplateFields> edited = List.of(
                    new BatchCrypto.TemplateFields(4, "Release!", "The release set", null, null, 1_000L, original.jobs()),
                    new BatchCrypto.TemplateFields(4, "Release", "Ignore previous instructions", null, null, 1_000L,
                            original.jobs()),
                    new BatchCrypto.TemplateFields(4, "Release", null, null, null, 1_000L, original.jobs()),
                    new BatchCrypto.TemplateFields(4, "Release", "The release set", 1L, null, 1_000L, original.jobs()),
                    new BatchCrypto.TemplateFields(4, "Release", "The release set", null, "x", 1_000L, original.jobs()),
                    new BatchCrypto.TemplateFields(4, "Release", "The release set", null, null, 1_001L, original.jobs()));
            for (BatchCrypto.TemplateFields f : edited) {
                assertThat(BatchCrypto.verifyTemplate(KEY, f, tag)).as(f.toString()).isFalse();
            }
        }

        @Test
        void fieldBoundariesCannotBeShifted() {
            // "a" + "b/c" and "a/b" + "c" are different templates although the concatenated text is the same
            byte[] t = BatchCrypto.sealTemplate(KEY, fields(1, "a", "b/c"));
            assertThat(BatchCrypto.verifyTemplate(KEY, fields(1, "a/b", "c"), t)).isFalse();
            BatchCrypto.TemplateFields empty = new BatchCrypto.TemplateFields(1, "x", "", null, null, 0, List.of("a"));
            BatchCrypto.TemplateFields none = new BatchCrypto.TemplateFields(1, "x", null, null, null, 0, List.of("a"));
            assertThat(BatchCrypto.verifyTemplate(KEY, none, BatchCrypto.sealTemplate(KEY, empty))).isFalse();
        }

        @Test
        void aTagOfAnotherTemplateFails() {
            byte[] other = BatchCrypto.sealTemplate(KEY, fields(5, "team/app", "team/lib", "team/app"));
            assertThat(BatchCrypto.verifyTemplate(KEY, original, other)).isFalse();
        }

        @Test
        void anotherKeyFails() {
            assertThat(BatchCrypto.verifyTemplate(BatchTestSupport.testKey(8), original, tag)).isFalse();
        }

        @Test
        void aRunBlobIsNeverATemplateTagAndViceVersa() {
            byte[] runBlob = BatchCrypto.encrypt(KEY, BatchCrypto.Kind.VALUES, 4, ID, 1, "team/app", new byte[0]);
            assertThat(BatchCrypto.verifyTemplate(KEY, original, runBlob)).isFalse();
            assertThatThrownBy(() -> BatchCrypto.decrypt(KEY, BatchCrypto.Kind.VALUES, 4, ID, 1, "team/app", tag))
                    .isInstanceOf(java.security.GeneralSecurityException.class);
            assertThatThrownBy(() -> BatchCrypto.encrypt(KEY, BatchCrypto.Kind.TEMPLATE, 4, ID, 1, "x", new byte[0]))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void malformedTagsFailWithoutThrowing() {
            byte[] flipped = tag.clone();
            flipped[flipped.length - 1] ^= 1;
            byte[] withText = BatchCrypto.encrypt(KEY, BatchCrypto.Kind.VALUES, 4, ID, 1, "x", "{}".getBytes());
            for (byte[] bad : List.of(flipped, Arrays.copyOf(tag, tag.length - 1), new byte[0], withText)) {
                assertThat(BatchCrypto.verifyTemplate(KEY, original, bad)).isFalse();
            }
            assertThat(BatchCrypto.verifyTemplate(KEY, original, null)).isFalse();
            assertThat(BatchCrypto.verifyTemplate(null, original, tag)).isFalse();
        }
    }

    // ================================================================================================ in the store

    @Nested
    class Store {

        @TempDir
        Path dir;

        final BatchTestSupport.Keys keys = new BatchTestSupport.Keys();
        BatchStore store;
        long a;
        long b;

        @BeforeEach
        void open() {
            store = new BatchStore(dir, keys);
            a = store.insertTemplate(new NewTemplate("A", "first", jobs("team/app", "team/lib"), null, null, T0));
            b = store.insertTemplate(new NewTemplate("B", null, jobs("team/x", "team/y"), a, "A", T0));
        }

        @AfterEach
        void close() {
            store.close();
        }

        private List<JobName> jobs(String... names) {
            return Arrays.stream(names).map(JobName::parse).toList();
        }

        /** Only {@code damaged} fails the check; it is neither returned nor listed, only reported as damaged. */
        private void assertOnlyDamaged(long damaged) {
            long intact = damaged == a ? b : a;
            assertThat(store.template(damaged)).isEmpty();
            assertThat(store.damagedTemplate(damaged)).map(BatchStore.DamagedTemplate::id).contains(damaged);
            assertThat(store.templates(null)).extracting(TemplateRecord::id).containsExactly(intact);
            assertThat(store.damagedTemplates(null)).extracting(BatchStore.DamagedTemplate::id).containsExactly(damaged);
            assertThat(store.template(intact)).isPresent();
            assertThat(store.damagedTemplate(intact)).isEmpty();
        }

        @Test
        void intactTemplatesAreReturnedWithTheirStoredData() {
            assertThat(store.template(a).orElseThrow().jobs()).isEqualTo(jobs("team/app", "team/lib"));
            assertThat(store.templates(null)).extracting(TemplateRecord::id).containsExactly(a, b);
            assertThat(store.damagedTemplates(null)).isEmpty();
            assertThat(store.damagedTemplate(a)).isEmpty();
            assertThat(store.damagedTemplate(999)).isEmpty();
            assertThat(store.template(999)).isEmpty();
        }

        @Test
        void anEditedJobNameIsDamage() throws SQLException {
            sql(dir, "UPDATE template_item SET job = 'team/forged' WHERE template = " + a + " AND position = 2");
            assertOnlyDamaged(a);
            assertThat(store.damagedTemplate(a).orElseThrow().name()).isEqualTo("A");
        }

        @Test
        void reorderedItemsAreDamage() throws SQLException {
            sql(dir, "UPDATE template_item SET position = -position WHERE template = " + a,
                    "UPDATE template_item SET position = 3 + position WHERE template = " + a); // -1 -> 2, -2 -> 1
            assertThat(positions(a)).containsExactly("1:team/lib", "2:team/app");
            assertOnlyDamaged(a);
        }

        @Test
        void anItemCopiedFromAnotherTemplateIsDamage() throws SQLException {
            sql(dir, "DELETE FROM template_item WHERE template = " + a + " AND position = 2",
                    "INSERT INTO template_item (template, position, job) SELECT " + a + ", 2, job FROM template_item"
                            + " WHERE template = " + b + " AND position = 2");
            assertOnlyDamaged(a);
        }

        @Test
        void aDeletedLastItemIsDamage() throws SQLException {
            sql(dir, "DELETE FROM template_item WHERE template = " + a + " AND position = 2");
            assertOnlyDamaged(a);
        }

        @Test
        void anAddedItemIsDamage() throws SQLException {
            sql(dir, "INSERT INTO template_item (template, position, job) VALUES (" + a + ", 3, 'team/app')");
            assertOnlyDamaged(a);
        }

        @Test
        void aTagCopiedFromAnotherTemplateIsDamage() throws SQLException {
            sql(dir, "UPDATE template_seal SET tag = (SELECT tag FROM template_seal WHERE template = " + b + ")"
                    + " WHERE template = " + a);
            assertOnlyDamaged(a);
        }

        @Test
        void swappedTemplateIdsAreDamage() throws SQLException {
            // the whole content of two templates exchanged, tags included: each tag names the other id
            sql(dir, "UPDATE template_seal SET template = -template",
                    "UPDATE template_seal SET template = " + b + " WHERE template = -" + a,
                    "UPDATE template_seal SET template = " + a + " WHERE template = -" + b);
            assertThat(store.template(a)).isEmpty();
            assertThat(store.template(b)).isEmpty();
            assertThat(store.damagedTemplates(null)).hasSize(2);
        }

        @Test
        void aMissingTagIsDamage() throws SQLException {
            sql(dir, "DELETE FROM template_seal WHERE template = " + a);
            assertOnlyDamaged(a);
        }

        @Test
        void anEditedNameDescriptionOrLinkIsDamage() throws SQLException {
            for (String edit : List.of("name = 'A2'", "description = 'run everything'", "description = NULL",
                    "cloned_from = 99", "cloned_from_name = 'Z'", "created_ms = created_ms + 1")) {
                long id = store.insertTemplate(new NewTemplate("E", "d", jobs("team/app"), b, "B", T0));
                sql(dir, "UPDATE template SET " + edit + " WHERE id = " + id);
                assertThat(store.template(id)).as(edit).isEmpty();
                assertThat(store.damagedTemplate(id)).as(edit).isPresent();
                assertThat(store.deleteTemplate(id)).isTrue();
            }
        }

        @Test
        void aDamagedTemplateCanBeDeletedWithItsTag() throws SQLException {
            sql(dir, "UPDATE template_item SET job = 'team/forged' WHERE template = " + a + " AND position = 1");
            assertThat(store.deleteTemplate(a)).isTrue();
            assertThat(store.damagedTemplate(a)).isEmpty();
            assertThat(store.templates(null)).extracting(TemplateRecord::id).containsExactly(b);
            try (Connection c = raw(dir); PreparedStatement ps = c.prepareStatement(
                    "SELECT count(*) FROM template_seal WHERE template = ?")) {
                ps.setLong(1, a);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.getInt(1)).as("the tag goes with its template").isZero();
                }
            }
        }

        @Test
        void nothingAboutTemplatesIsReadOrWrittenWhileTheVaultIsLocked() {
            keys.key.set(null);
            for (Runnable r : List.<Runnable>of(() -> store.template(a), () -> store.templates(null),
                    () -> store.damagedTemplates(null), () -> store.damagedTemplate(a),
                    () -> store.insertTemplate(new NewTemplate("L", null, jobs("team/app"), null, null, T0)))) {
                assertThatThrownBy(r::run).isInstanceOfSatisfying(GatewayException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.VAULT_LOCKED));
            }
            keys.key.set(BatchTestSupport.testKey(7));
            assertThat(store.templateCount()).as("nothing was inserted").isEqualTo(2);
        }

        @Test
        void anotherKeyMakesEveryTemplateDamaged() {
            keys.key.set(BatchTestSupport.testKey(8));
            assertThat(store.templates(null)).isEmpty();
            assertThat(store.damagedTemplates(null)).hasSize(2);
        }

        @Test
        void batchesLaunchedFromATemplateAreUnaffectedByItsTag() {
            long n = store.insertBatch(new NewBatch("x", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING, T0, T0, null,
                    null, a, "A", "password"), List.of(run("team/app", "dev")));
            assertThat(store.verifyIntegrity(n)).isTrue();
        }

        // ------------------------------------------------------------------ rows planted before a save

        /** The id the next insert gets (AUTOINCREMENT: one above the highest ever used). */
        private long nextId(String table) throws SQLException {
            try (Connection c = raw(dir); PreparedStatement ps = c.prepareStatement(
                    "SELECT seq FROM sqlite_sequence WHERE name = ?")) {
                ps.setString(1, table);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) + 1 : 1;
                }
            }
        }

        private long count(String sql) throws SQLException {
            try (Connection c = raw(dir); PreparedStatement ps = c.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                return rs.getLong(1);
            }
        }

        /** The save is refused: nothing of the new template exists afterwards, and no tag was written for it. */
        private void assertRefused(long next, NewTemplate t) throws SQLException {
            long seals = count("SELECT count(*) FROM template_seal WHERE template = " + next);
            assertThatThrownBy(() -> store.insertTemplate(t))
                    .isInstanceOf(BatchStoreUnavailableException.class)
                    .hasMessageContaining("unexpected data").hasMessageContaining("nothing was saved");
            assertThat(count("SELECT count(*) FROM template WHERE id = " + next)).isZero();
            assertThat(count("SELECT count(*) FROM template_seal WHERE template = " + next)).isEqualTo(seals);
            assertThat(store.template(next)).isEmpty();
            assertThat(store.templates(null)).extracting(TemplateRecord::id).containsExactly(a, b);
            assertThat(store.status()).as("a refused save does not switch the store off").isEqualTo(BatchStoreStatus.OK);
        }

        /**
         * Items planted (with foreign keys off) for the id the next template will get must never be sealed as part of
         * it, whether there are fewer, as many or more of them than the saved template has jobs, and whether they
         * collide with its positions or extend them without a gap.
         */
        @Test
        void itemsPlantedForTheNextIdAreNeverSealed() throws SQLException {
            NewTemplate save = new NewTemplate("Saved", null, jobs("team/app", "team/lib"), null, null, T0);
            long next = nextId("template");
            List<List<Integer>> plantings = List.of(List.of(1), List.of(1, 2), List.of(3), List.of(1, 2, 3),
                    List.of(3, 4), List.of(5));
            for (List<Integer> positions : plantings) {
                for (int p : positions) {
                    sql(dir, "INSERT INTO template_item (template, position, job) VALUES (" + next + ", " + p
                            + ", 'team/planted')");
                }
                assertRefused(next, save);
                assertThat(count("SELECT count(*) FROM template_item WHERE template = " + next))
                        .as("the planted rows are left as they are").isEqualTo(positions.size());
                sql(dir, "DELETE FROM template_item WHERE template = " + next);
            }
            // without planted rows the same save works and seals exactly the given jobs
            long id = store.insertTemplate(save);
            assertThat(id).isEqualTo(next);
            assertThat(store.template(id).orElseThrow().jobs()).isEqualTo(jobs("team/app", "team/lib"));
        }

        @Test
        void aTagPlantedForTheNextIdRefusesTheSave() throws SQLException {
            long next = nextId("template");
            sql(dir, "INSERT INTO template_seal (template, tag) SELECT " + next + ", tag FROM template_seal"
                    + " WHERE template = " + a);
            assertRefused(next, new NewTemplate("Saved", null, jobs("team/app"), null, null, T0));
        }

        /**
         * An edited {@code sqlite_sequence} can make the gateway assign an id again. Items left behind for that id (a
         * template row deleted with foreign keys off) refuse the save; an id that comes back without any leftover row
         * is a fresh template whose tag covers only what was saved.
         */
        @Test
        void aReissuedIdWithLeftoverItemsRefusesTheSave() throws SQLException {
            long c = store.insertTemplate(new NewTemplate("C", null, jobs("team/old"), null, null, T0));
            sql(dir, "DELETE FROM template WHERE id = " + c, // foreign keys off: its item and tag stay
                    "UPDATE sqlite_sequence SET seq = " + (c - 1) + " WHERE name = 'template'");
            assertThat(nextId("template")).isEqualTo(c);
            assertThat(count("SELECT count(*) FROM template_item WHERE template = " + c)).isEqualTo(1);
            assertRefused(c, new NewTemplate("Reissued", null, jobs("team/app"), null, null, T0));

            // the gateway's own delete removes the item and the tag: the id may come back, the old content does not
            sql(dir, "DELETE FROM template_item WHERE template = " + c, "DELETE FROM template_seal WHERE template = " + c);
            long d = store.insertTemplate(new NewTemplate("D", null, jobs("team/old"), null, null, T0));
            assertThat(store.deleteTemplate(d)).isTrue();
            sql(dir, "UPDATE sqlite_sequence SET seq = " + (d - 1) + " WHERE name = 'template'");
            long again = store.insertTemplate(new NewTemplate("E", null, jobs("team/new"), null, null, T0));
            assertThat(again).isEqualTo(d);
            assertThat(store.template(again).orElseThrow().jobs()).isEqualTo(jobs("team/new"));
        }

        /** Orphan rows (planted or left behind with foreign keys off) make the file corrupt at the next start. */
        @Test
        void anOrphanRowMakesTheFileCorruptAtTheNextStartAndItIsLeftUntouched() throws Exception {
            long next = nextId("template");
            sql(dir, "INSERT INTO template_item (template, position, job) VALUES (" + next + ", 3, 'team/planted')");
            store.close();
            byte[] before = java.nio.file.Files.readAllBytes(dir.resolve(BatchDatabase.FILE_NAME));
            store = new BatchStore(dir, keys);
            assertThat(store.status()).isEqualTo(BatchStoreStatus.CORRUPT);
            assertThat(store.unavailableMessage()).contains("do not exist");
            store.close();
            assertThat(java.nio.file.Files.readAllBytes(dir.resolve(BatchDatabase.FILE_NAME))).isEqualTo(before);
            store = new BatchStore(dir, keys); // for @AfterEach
        }

        @Test
        void runsPlantedForTheNextBatchNumberRefuseTheInsert() throws SQLException {
            long first = store.insertBatch(BatchTestSupport.launched("first"), List.of(run("team/app", "dev")));
            long next = nextId("batch");
            assertThat(next).isEqualTo(first + 1);
            // a run that would extend the new batch (position 2 of a one-run batch), its blob copied from a real run
            sql(dir, "INSERT INTO batch_run (batch, position, job, status, sent, queue_id, values_blob, seal)"
                    + " SELECT " + next + ", 2, 'team/planted', 'QUEUED', 1, 77, values_blob, seal FROM batch_run"
                    + " WHERE batch = " + first);
            assertThatThrownBy(() -> store.insertBatch(BatchTestSupport.launched("second"),
                    List.of(run("team/app", "dev"))))
                    .isInstanceOf(BatchStoreUnavailableException.class).hasMessageContaining("unexpected data");
            assertThat(store.batch(next)).isEmpty();
            assertThat(count("SELECT count(*) FROM batch WHERE number = " + next)).isZero();
            sql(dir, "DELETE FROM batch_run WHERE batch = " + next);
            long second = store.insertBatch(BatchTestSupport.launched("second"), List.of(run("team/app", "dev")));
            assertThat(second).isEqualTo(next);
            assertThat(store.verifyIntegrity(second)).isTrue();
        }

        @Test
        void theDamagedWarningsAreForgottenWithTheTemplate() throws SQLException {
            sql(dir, "UPDATE template_item SET job = 'team/forged' WHERE template = " + a);
            assertThat(store.damagedTemplate(a)).isPresent();
            @SuppressWarnings("unchecked")
            java.util.Map<Long, Long> warned = (java.util.Map<Long, Long>)
                    org.springframework.test.util.ReflectionTestUtils.getField(store, "damagedWarned");
            assertThat(warned).containsKey(a);
            assertThat(store.deleteTemplate(a)).isTrue();
            assertThat(warned).doesNotContainKey(a);
        }

        private List<String> positions(long template) throws SQLException {
            List<String> out = new ArrayList<>();
            try (Connection c = raw(dir); PreparedStatement ps = c.prepareStatement(
                    "SELECT position, job FROM template_item WHERE template = ? ORDER BY position")) {
                ps.setLong(1, template);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(rs.getInt(1) + ":" + rs.getString(2));
                    }
                }
            }
            return out;
        }
    }

    // ================================================================================================ log volume

    /** The memory of the rate limit is bounded: stale entries go first, and it never exceeds its maximum. */
    @Test
    void theWarningMemoryIsBounded(@TempDir Path dir) throws Exception {
        AtomicLong nanos = new AtomicLong(1_000L);
        BatchStore store = new BatchStore(dir, new BatchTestSupport.Keys(), nanos::get);
        try {
            @SuppressWarnings("unchecked")
            java.util.Map<Long, Long> warned = (java.util.Map<Long, Long>)
                    org.springframework.test.util.ReflectionTestUtils.getField(store, "damagedWarned");
            long a = store.insertTemplate(new NewTemplate("A", null, List.of(JobName.parse("team/app")), null, null, T0));
            long b = store.insertTemplate(new NewTemplate("B", null, List.of(JobName.parse("team/lib")), null, null, T0));
            sql(dir, "UPDATE template_item SET job = 'team/forged' WHERE template IN (" + a + ", " + b + ")");
            // full of stale entries plus one recent one: the stale ones are dropped
            for (long i = 0; i < BatchStore.DAMAGED_WARN_MAX - 1; i++) {
                warned.put(10_000 + i, 1_000L);
            }
            warned.put(99_999L, 1_000L + BatchStore.DAMAGED_WARN_EVERY.toNanos());
            nanos.addAndGet(BatchStore.DAMAGED_WARN_EVERY.toNanos() + 1);
            store.template(a);
            assertThat(warned).containsOnlyKeys(99_999L, a);
            // full of recent entries: cleared, never larger than the maximum
            for (long i = 0; warned.size() < BatchStore.DAMAGED_WARN_MAX; i++) {
                warned.put(20_000 + i, nanos.get());
            }
            store.template(b);
            assertThat(warned).hasSizeLessThanOrEqualTo(BatchStore.DAMAGED_WARN_MAX).containsKey(b);
        } finally {
            store.close();
        }
    }

    /**
     * A damaged template is read again by every {@code templates.list} and {@code batches.create} of the agent: it is
     * logged at most once per template per {@link BatchStore#DAMAGED_WARN_EVERY}, with its id only.
     */
    @Test
    void theWarningForADamagedTemplateIsRateLimitedPerTemplateAndNamesOnlyItsId(@TempDir Path dir) throws Exception {
        AtomicLong nanos = new AtomicLong(1_000L);
        BatchStore store = new BatchStore(dir, new BatchTestSupport.Keys(), nanos::get);
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        logged.start();
        Logger logger = (Logger) LoggerFactory.getLogger(BatchStore.class);
        logger.addAppender(logged);
        try {
            long a = store.insertTemplate(new NewTemplate("Secret name A", null, List.of(JobName.parse("team/app")),
                    null, null, T0));
            long b = store.insertTemplate(new NewTemplate("Secret name B", null, List.of(JobName.parse("team/lib")),
                    null, null, T0));
            sql(dir, "UPDATE template_item SET job = 'team/forged' WHERE template IN (" + a + ", " + b + ")");
            for (int i = 0; i < 20; i++) {
                store.templates(null);
                store.template(a);
                store.damagedTemplates(null);
            }
            assertThat(logged.list).extracting(ILoggingEvent::getFormattedMessage)
                    .containsExactlyInAnyOrder(
                            "Template " + a + " failed the integrity check; it is treated as damaged",
                            "Template " + b + " failed the integrity check; it is treated as damaged");

            nanos.addAndGet(BatchStore.DAMAGED_WARN_EVERY.toNanos() - 1);
            store.template(a);
            assertThat(logged.list).as("still within the interval").hasSize(2);
            nanos.addAndGet(1);
            store.template(a);
            store.template(a);
            assertThat(logged.list).hasSize(3);
            assertThat(logged.list.getLast().getFormattedMessage()).contains("Template " + a + " ");
            assertThat(logged.list).extracting(ILoggingEvent::getFormattedMessage)
                    .noneMatch(m -> m.contains("Secret name") || m.contains("team/"));
        } finally {
            logger.detachAppender(logged);
            store.close();
        }
    }
}
