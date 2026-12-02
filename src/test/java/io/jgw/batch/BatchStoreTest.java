package io.jgw.batch;

import static io.jgw.batch.BatchTestSupport.T0;
import static io.jgw.batch.BatchTestSupport.TOKEN_ID;
import static io.jgw.batch.BatchTestSupport.definitions;
import static io.jgw.batch.BatchTestSupport.draft;
import static io.jgw.batch.BatchTestSupport.draftRun;
import static io.jgw.batch.BatchTestSupport.launched;
import static io.jgw.batch.BatchTestSupport.run;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.Limits;
import io.jgw.core.TestSummary;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Batches, runs, templates, cart and UI settings in {@code batches.db} (decision H10). */
class BatchStoreTest {

    @TempDir
    Path dir;

    final BatchTestSupport.Keys keys = new BatchTestSupport.Keys();
    BatchStore store;

    @BeforeEach
    void open() {
        store = new BatchStore(dir, keys);
        assertThat(store.status()).isEqualTo(BatchStoreStatus.OK);
        assertThat(store.unavailableMessage()).isNull();
    }

    @AfterEach
    void close() {
        store.close();
    }

    private long launchedBatch(String name, NewRun... runs) {
        return store.insertBatch(launched(name), List.of(runs));
    }

    private RunRecord runAt(long batch, int position) {
        return store.runs(batch).stream().filter(r -> r.position() == position).findFirst().orElseThrow();
    }

    // ------------------------------------------------------------------ insert and read

    @Test
    void insertedBatchReadsBackWithEncryptedValues() {
        long n = launchedBatch(" Deploy\u0007 all ", run("team/app/main", "dev"), run("team/app/main", "prod"),
                run("team/lib", "dev"));
        assertThat(n).isEqualTo(1);
        BatchRecord b = store.batch(n).orElseThrow();
        assertThat(b.name()).isEqualTo("Deploy all");
        assertThat(b.status()).isEqualTo(BatchStatus.RUNNING);
        assertThat(b.started()).isEqualTo(T0);
        assertThat(b.isDraft()).isFalse();
        assertThat(b.fromAgent()).isFalse();
        assertThat(b.confirmedBy()).isEqualTo("password");

        List<RunRecord> runs = store.runs(n);
        assertThat(runs).extracting(RunRecord::position).containsExactly(1, 2, 3);
        assertThat(runs).extracting(r -> r.job().fullName()).containsExactly("team/app/main", "team/app/main", "team/lib");
        assertThat(runs).allSatisfy(r -> {
            assertThat(r.status()).isEqualTo(RunStatus.PENDING);
            assertThat(r.sent()).isFalse();
            assertThat(r.kind()).isEqualTo(JobKind.PIPELINE);
            assertThat(r.stages()).isEmpty();
        });
        RunValues v = store.values(n, 2);
        assertThat(v.values()).containsExactly(Map.entry("MESSAGE", "hello"), Map.entry("TARGET", "prod"));
        assertThat(v.definitions()).isEqualTo(definitions());
        assertThat(v.toString()).doesNotContain("prod").doesNotContain("hello");
        assertThat(store.verifyIntegrity(n)).isTrue();
        assertThat(store.batch(99)).isEmpty();
        assertThat(store.verifyIntegrity(99)).isFalse();
        assertThatThrownBy(() -> store.values(n, 4)).isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------ one authenticated read (decision H10)

    @Test
    void anAuthenticatedReadReturnsOnlyRunsWhoseJobAuthenticatesInThatRead() throws Exception {
        long n = launchedBatch("b", run("team/a", "dev"), run("team/b", "prod"));
        BatchStore.AuthenticatedBatch ok = store.authenticatedBatch(n).orElseThrow();
        assertThat(ok.intact()).isTrue();
        assertThat(ok.jobs()).extracting(JobName::fullName).containsExactly("team/a", "team/b");
        assertThat(ok.values().get(2).values()).containsEntry("TARGET", "prod");
        assertThat(ok.damaged()).isEmpty();

        BatchTestSupport.sql(dir, "UPDATE batch_run SET job = 'team/forged' WHERE batch = " + n + " AND position = 1");
        BatchStore.AuthenticatedBatch edited = store.authenticatedBatch(n).orElseThrow();
        assertThat(edited.intact()).isFalse();
        assertThat(edited.jobs()).extracting(JobName::fullName).containsExactly("team/b");
        assertThat(edited.run(1)).isEmpty();
        assertThat(edited.values()).containsOnlyKeys(2);
        assertThat(edited.damagedPositions()).containsExactly(1);
        assertThat(edited.displayRows()).extracting(RunRecord::position).containsExactly(1, 2);
        assertThat(store.verifyIntegrity(n)).isFalse();

        // a gap (a deleted row) makes the batch damaged too, while the rows left still authenticate
        BatchTestSupport.sql(dir, "UPDATE batch_run SET job = 'team/a' WHERE batch = " + n + " AND position = 1",
                "DELETE FROM batch_run WHERE batch = " + n + " AND position = 1");
        BatchStore.AuthenticatedBatch gap = store.authenticatedBatch(n).orElseThrow();
        assertThat(gap.intact()).isFalse();
        assertThat(gap.jobs()).extracting(JobName::fullName).containsExactly("team/b");
        assertThat(store.authenticatedBatch(99)).isEmpty();
        assertThat(store.authenticatedBatch(0)).isEmpty();
    }

    @Test
    void thePrecheckSeesTheNamesThatAreThenAuthenticatedAndARefusalLooksLikeNoBatch() throws Exception {
        long n = launchedBatch("b", run("team/a", "dev"), run("team/b", "dev"));
        List<List<JobName>> seen = new ArrayList<>();
        assertThat(store.authenticatedBatch(n, jobs -> {
            seen.add(jobs);
            return false;
        })).isEmpty();
        assertThat(store.authenticatedBatch(n, jobs -> {
            seen.add(jobs);
            return true;
        })).get().extracting(BatchStore.AuthenticatedBatch::jobs).isEqualTo(seen.get(1));
        assertThat(seen).hasSize(2).allSatisfy(j -> assertThat(j).extracting(JobName::fullName)
                .containsExactly("team/a", "team/b"));

        // an edited name passes a precheck that accepts it, but is not returned: it does not authenticate
        BatchTestSupport.sql(dir, "UPDATE batch_run SET job = 'team/forged' WHERE batch = " + n + " AND position = 2");
        BatchStore.AuthenticatedBatch a = store.authenticatedBatch(n, jobs -> true).orElseThrow();
        assertThat(a.intact()).isFalse();
        assertThat(a.jobs()).extracting(JobName::fullName).containsExactly("team/a");

        keys.key.set(null);
        assertThatThrownBy(() -> store.authenticatedBatch(n, jobs -> false)).as("locked is never 'damaged'")
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.VAULT_LOCKED));
    }

    /** Whatever is stored before a read, the read returns a run only under the job that authenticates it. */
    @Test
    void aJobEditedBeforeEveryReadIsNeverReturnedAsAuthenticated() throws Exception {
        long n = launchedBatch("b", run("team/a", "dev"));
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        store.beforeEachTransaction(() -> {
            try {
                BatchTestSupport.sql(dir, "UPDATE batch_run SET job = '" + (calls.incrementAndGet() % 2 == 0
                        ? "team/a" : "team/forged") + "' WHERE batch = " + n);
            } catch (java.sql.SQLException e) {
                throw new IllegalStateException(e);
            }
        });
        for (int i = 0; i < 6; i++) {
            BatchStore.AuthenticatedBatch a = store.authenticatedBatch(n).orElseThrow();
            if (a.intact()) {
                assertThat(a.jobs()).extracting(JobName::fullName).containsExactly("team/a");
            } else {
                assertThat(a.jobs()).isEmpty();
                assertThat(a.damaged()).extracting(r -> r.job().fullName()).containsExactly("team/forged");
            }
        }
        store.beforeEachTransaction(null);
    }

    @Test
    void valuesAreNotStoredInPlainText() throws Exception {
        long n = launchedBatch("b", new NewRun(JobName.parse("team/app"), JobKind.PIPELINE,
                Map.of("TARGET", "plain-text-marker-value"), definitions()));
        store.close();
        byte[] file = java.nio.file.Files.readAllBytes(dir.resolve(BatchDatabase.FILE_NAME));
        assertThat(new String(file, java.nio.charset.StandardCharsets.ISO_8859_1))
                .doesNotContain("plain-text-marker-value").doesNotContain("Where to deploy");
        store = new BatchStore(dir, keys);
        assertThat(store.values(n, 1).values()).containsEntry("TARGET", "plain-text-marker-value");
    }

    @Test
    void invalidBatchesAreRejectedBeforeWriting() {
        assertThatThrownBy(() -> store.insertBatch(launched("b"), List.of())).isInstanceOf(IllegalArgumentException.class);
        List<NewRun> tooMany = new ArrayList<>();
        for (int i = 0; i <= Limits.MAX_MAX_BATCH_RUNS; i++) {
            tooMany.add(run("team/app", "dev"));
        }
        assertThatThrownBy(() -> store.insertBatch(launched("b"), tooMany)).isInstanceOf(IllegalArgumentException.class);
        assertThat(store.insertBatch(launched("max"), tooMany.subList(0, Limits.MAX_MAX_BATCH_RUNS))).isEqualTo(1);
        assertThatThrownBy(() -> store.insertBatch(launched(" \u0007 "), List.of(run("a", "dev"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.insertBatch(new NewBatch("b", "ui", null, BatchStatus.DRAFT, T0, T0, null, null,
                null, null, null), List.of(draftRun("a")))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.insertBatch(new NewBatch("b", "ui", null, BatchStatus.RUNNING, T0, null, null,
                null, null, null, null), List.of(run("a", "dev")))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.insertBatch(new NewBatch("b", "ui", null, BatchStatus.SUCCESS, T0, T0, null,
                null, null, null, null), List.of(run("a", "dev")))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.insertBatch(launched("b"), List.of(draftRun("a"))))
                .as("a launched run needs its definition snapshot").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.insertBatch(new NewBatch("b", "admin", null, BatchStatus.RUNNING, T0, T0, null,
                null, null, null, null), List.of(run("a", "dev")))).isInstanceOf(IllegalArgumentException.class);
        assertThat(store.search(BatchQuery.ALL, 10, 0).items()).hasSize(1);
    }

    @Test
    void lockedVaultRefusesEveryBatchReadAndWriteButNotTheDisplayLists() throws Exception {
        long n = launchedBatch("b", run("team/app", "dev"));
        RunRecord run = store.runs(n).getFirst();
        byte[] before = java.nio.file.Files.readAllBytes(dir.resolve(BatchDatabase.FILE_NAME));
        keys.key.set(null);
        java.util.function.Consumer<org.assertj.core.api.ThrowableAssert.ThrowingCallable> locked = call -> assertThatThrownBy(call)
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.VAULT_LOCKED));
        locked.accept(() -> store.insertBatch(launched("c"), List.of(run("a", "dev"))));
        locked.accept(() -> store.values(n, 1));
        locked.accept(() -> store.verifyIntegrity(n));
        locked.accept(() -> store.batch(n));
        locked.accept(() -> store.runs(n));
        locked.accept(() -> store.activeRuns());
        locked.accept(() -> store.authenticatedJobs(n, List.of(1)));
        locked.accept(() -> store.markSending(n, 1));
        locked.accept(() -> store.markBuildGone(n, 1));
        locked.accept(() -> store.requestStop(n, Instant.now()));
        locked.accept(() -> store.finishBatch(n, BatchStatus.FAILED, Instant.now()));
        locked.accept(() -> store.updateRun(run.update().status(RunStatus.ERROR).build()));
        locked.accept(() -> store.deleteBatch(n));
        // display lists and selections only: every batch they name is read again with its seals checked
        assertThat(store.search(BatchQuery.ALL, 10, 0).items()).hasSize(1);
        assertThat(store.unfinishedBatches()).containsExactly(n);
        assertThat(store.runCounts(List.of(n))).containsKey(n);
        assertThat(store.unverifiedBatch(n)).isPresent();
        assertThat(java.nio.file.Files.readAllBytes(dir.resolve(BatchDatabase.FILE_NAME)))
                .as("nothing was written while locked").isEqualTo(before);
    }

    @Test
    void anotherKeyCannotReadTheValues() {
        long n = launchedBatch("b", run("team/app", "dev"));
        keys.key.set(BatchTestSupport.testKey(8));
        assertThatThrownBy(() -> store.values(n, 1)).isInstanceOfSatisfying(DamagedRunException.class, e -> {
            assertThat(e.batch()).isEqualTo(n);
            assertThat(e.position()).isEqualTo(1);
            assertThat(e.getMessage()).isEqualTo(DamagedRunException.MESSAGE);
        });
        assertThat(store.verifyIntegrity(n)).isFalse();
    }

    @Test
    void numbersStartAtOneAndAreNeverReused() {
        long a = launchedBatch("a", run("x", "dev"));
        long b = store.insertBatch(draft("b", TOKEN_ID), List.of(draftRun("x")));
        assertThat(List.of(a, b)).containsExactly(1L, 2L);
        assertThat(store.deleteBatch(b)).isTrue();
        assertThat(store.runs(b)).isEmpty();
        assertThat(store.deleteBatch(b)).isFalse();
        assertThat(store.insertBatch(draft("c", TOKEN_ID), List.of(draftRun("x")))).isEqualTo(3);
        store.close();
        store = new BatchStore(dir, keys);
        assertThat(store.insertBatch(draft("d", TOKEN_ID), List.of(draftRun("x")))).isEqualTo(4);
    }

    // ------------------------------------------------------------------ sending and transitions

    @Test
    void markSendingSucceedsOnceAndNeverForDraftsOrStoppedBatches() {
        long n = launchedBatch("b", run("a", "dev"), run("b", "dev"));
        assertThat(store.markSending(n, 1)).isTrue();
        assertThat(store.markSending(n, 1)).as("a second sender must not send").isFalse();
        assertThat(runAt(n, 1).sent()).isTrue();
        assertThat(store.markSending(n, 3)).isFalse();

        long d = store.insertBatch(draft("d", TOKEN_ID), List.of(draftRun("a")));
        assertThat(store.markSending(d, 1)).isFalse();

        assertThat(store.requestStop(n, T0.plusSeconds(5))).isTrue();
        assertThat(store.requestStop(n, T0.plusSeconds(6))).isFalse();
        assertThat(store.markSending(n, 2)).as("nothing is sent after a stop request").isFalse();
        BatchRecord b = store.batch(n).orElseThrow();
        assertThat(b.status()).isEqualTo(BatchStatus.ABORTED);
        assertThat(b.stopRequested()).isEqualTo(T0.plusSeconds(5));
        assertThat(store.requestStop(d, T0)).as("a draft cannot be stopped").isFalse();
    }

    @Test
    void runTransitionsFollowTheStateMachine() {
        long n = launchedBatch("b", run("a", "dev"), run("a", "dev"));
        RunRecord r = runAt(n, 1);
        assertThatThrownBy(() -> store.updateRun(r.update().status(RunStatus.QUEUED).queueId(7L).build()))
                .as("no queue item without the sent mark").isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.updateRun(r.update().queueId(7L).build())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.updateRun(r.update().status(RunStatus.UNKNOWN).build()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.updateRun(r.update().status(RunStatus.SUCCESS).build()))
                .isInstanceOf(IllegalStateException.class);

        assertThat(store.markSending(n, 1)).isTrue();
        store.updateRun(runAt(n, 1).update().status(RunStatus.QUEUED).queueId(7L).queued(T0).queueWhy("Waiting\u001b[0m")
                .build());
        RunRecord queued = runAt(n, 1);
        assertThat(queued.status()).isEqualTo(RunStatus.QUEUED);
        assertThat(queued.queueId()).isEqualTo(7L);
        assertThat(queued.queueWhy()).isEqualTo("Waiting[0m");
        assertThatThrownBy(() -> store.updateRun(queued.update().queueId(8L).build()))
                .as("the queue id never changes").isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.updateRun(queued.update().queueId(null).build()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.updateRun(queued.update().status(RunStatus.PENDING).build()))
                .isInstanceOf(IllegalStateException.class);

        store.updateRun(queued.update().status(RunStatus.RUNNING).build(3).started(T0.plusSeconds(10))
                .stages(List.of(new StageCell("6", "Build", "SUCCESS", T0, 1500, false, 1200L)))
                .cancelSent(true).build());
        RunRecord running = runAt(n, 1);
        assertThat(running.build()).isEqualTo(3);
        assertThat(running.stages()).containsExactly(new StageCell("6", "Build", "SUCCESS", T0, 1500, false, 1200L));
        assertThat(running.cancelSent()).isTrue();
        store.updateRun(running.update().cancelSent(false).status(RunStatus.FAILURE).finished(T0.plusSeconds(60))
                .tests(new TestSummary(10, 2, 1)).build());
        RunRecord done = runAt(n, 1);
        assertThat(done.cancelSent()).as("sent marks never go back").isTrue();
        assertThat(done.tests()).isEqualTo(new TestSummary(10, 2, 1));
        assertThat(done.status().terminal()).isTrue();
        assertThatThrownBy(() -> store.updateRun(done.update().status(RunStatus.RUNNING).build()))
                .isInstanceOf(IllegalStateException.class);
        store.updateRun(done.update().buildGone(true).build()); // same status: other fields may change

        RunRecord second = runAt(n, 2);
        assertThatThrownBy(() -> store.updateRun(second.update().mergedWith(2).build()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.updateRun(second.update().mergedWith(0).build()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.updateRun(running.update().build(0).build()))
                .isInstanceOf(IllegalArgumentException.class);
        store.updateRun(second.update().status(RunStatus.SKIPPED).mergedWith(1).reason("merged").build());
        assertThat(runAt(n, 2).merged()).isTrue();
        assertThatThrownBy(() -> store.updateRun(new RunUpdate(n, 9, null, RunStatus.PENDING, null, null, null, null,
                null, null, null, null, null, null, List.of(), false, false, false)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void batchStatusUpdatesAndDeletion() {
        long n = launchedBatch("b", run("a", "dev"));
        long d = store.insertBatch(draft("d", TOKEN_ID), List.of(draftRun("a")));
        assertThatThrownBy(() -> store.updateBatchStatus(n, BatchStatus.DRAFT, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.updateBatchStatus(d, BatchStatus.FAILED, T0))
                .as("only a launch changes a draft").isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.updateBatchStatus(n, BatchStatus.ABORTED, T0))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.deleteBatch(n)).as("a running batch is kept").isInstanceOf(IllegalStateException.class);

        store.updateBatchStatus(n, BatchStatus.SUCCESS, T0.plusSeconds(90));
        assertThat(store.batch(n).orElseThrow().finished()).isEqualTo(T0.plusSeconds(90));
        assertThat(store.deleteBatch(n)).isTrue();
        assertThat(store.deleteBatch(d)).isTrue();

        long s = launchedBatch("s", run("a", "dev"));
        store.requestStop(s, T0);
        assertThatThrownBy(() -> store.updateBatchStatus(s, BatchStatus.SUCCESS, T0))
                .as("a stopped batch stays aborted").isInstanceOf(IllegalStateException.class);
        store.updateBatchStatus(s, BatchStatus.ABORTED, T0.plusSeconds(1));
        assertThat(store.batch(s).orElseThrow().status()).isEqualTo(BatchStatus.ABORTED);
    }

    @Test
    void activeRunsAreUnmergedUnfinishedRunsOfLaunchedBatches() {
        long a = launchedBatch("a", run("x", "dev"), run("y", "dev"), run("z", "dev"));
        store.insertBatch(draft("d", TOKEN_ID), List.of(draftRun("x")));
        long done = launchedBatch("done", run("x", "dev"));
        store.updateRun(runAt(done, 1).update().status(RunStatus.CANCELLED).build());
        store.updateBatchStatus(done, BatchStatus.FAILED, T0);
        store.updateRun(runAt(a, 2).update().status(RunStatus.SKIPPED).mergedWith(1).build());
        store.updateRun(runAt(a, 3).update().status(RunStatus.ERROR).build());
        assertThat(store.activeRuns()).extracting(RunRecord::batch, RunRecord::position)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(a, 1));
    }

    // ------------------------------------------------------------------ drafts

    @Test
    void draftsAreCountedPerTokenAndLaunchedOnce() {
        long d1 = store.insertBatch(draft("d1", TOKEN_ID), List.of(draftRun("team/app"), draftRun("team/lib")));
        store.insertBatch(draft("d2", TOKEN_ID), List.of(draftRun("team/app")));
        store.insertBatch(draft("other", "tok-2"), List.of(draftRun("team/app")));
        assertThat(store.countDrafts(TOKEN_ID)).isEqualTo(2);
        assertThat(store.countDrafts("tok-2")).isEqualTo(1);
        assertThat(store.countDrafts("tok-3")).isZero();
        BatchRecord b = store.batch(d1).orElseThrow();
        assertThat(b.isDraft()).isTrue();
        assertThat(b.fromAgent()).isTrue();
        assertThat(b.status()).isEqualTo(BatchStatus.DRAFT);
        assertThat(store.values(d1, 1).definitions()).isNull();
        assertThat(store.verifyIntegrity(d1)).isTrue();

        RunValues r1 = new RunValues(Map.of("TARGET", "prod", "MESSAGE", ""), definitions());
        RunValues r2 = new RunValues(Map.of("TARGET", "dev"), definitions());
        assertThatThrownBy(() -> store.launchDraft(d1, T0, "password", List.of(r1)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.launchDraft(d1, T0, "password", List.of(r1, new RunValues(Map.of(), null))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(store.batch(d1).orElseThrow().isDraft()).isTrue();

        store.launchDraft(d1, T0.plusSeconds(3), "window", List.of(r1, r2));
        BatchRecord launched = store.batch(d1).orElseThrow();
        assertThat(launched.status()).isEqualTo(BatchStatus.RUNNING);
        assertThat(launched.started()).isEqualTo(T0.plusSeconds(3));
        assertThat(launched.confirmedBy()).isEqualTo("window");
        assertThat(store.values(d1, 1)).isEqualTo(r1);
        assertThat(store.verifyIntegrity(d1)).isTrue();
        assertThat(store.countDrafts(TOKEN_ID)).isEqualTo(1);
        assertThatThrownBy(() -> store.launchDraft(d1, T0, "password", List.of(r1, r2)))
                .as("a draft is launched once").isInstanceOf(IllegalStateException.class);
    }

    @Test
    void theDraftLimitOfATokenHoldsUnderConcurrentInserts() throws Exception {
        store.insertBatch(draft("other", "tok-2"), List.of(draftRun("team/app")));
        store.insertBatch(draft("first", TOKEN_ID), List.of(draftRun("team/app")));
        int max = 3;
        int callers = 16;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(callers);
        try {
            java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
            List<java.util.concurrent.Future<java.util.OptionalLong>> results = new java.util.ArrayList<>();
            for (int i = 0; i < callers; i++) {
                String name = "d" + i;
                results.add(pool.submit(() -> {
                    go.await();
                    return store.insertDraft(draft(name, TOKEN_ID), List.of(draftRun("team/app")), max);
                }));
            }
            go.countDown();
            int saved = 0;
            for (var r : results) {
                saved += r.get(30, java.util.concurrent.TimeUnit.SECONDS).isPresent() ? 1 : 0;
            }
            assertThat(saved).as("only the room left under the limit").isEqualTo(max - 1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(store.countDrafts(TOKEN_ID)).isEqualTo(max);
        assertThat(store.countDrafts("tok-2")).as("other tokens do not count").isEqualTo(1);
        assertThat(store.insertDraft(draft("late", "tok-2"), List.of(draftRun("team/app")), max)).isPresent();
        assertThatThrownBy(() -> store.insertDraft(launchedLikeDraft(), List.of(draftRun("team/app")), max))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static NewBatch launchedLikeDraft() {
        return new NewBatch("ui draft", "ui", null, BatchStatus.DRAFT, T0, null, null, null, null, null, null);
    }

    /** Decision H15: every write of the store reseals what it changed; the batch authenticates after each one. */
    @Test
    void theWholeLifecycleAuthenticatesAfterEveryUpdate() {
        long n = launchedBatch("life", run("team/a", "dev"), run("team/b", "dev"), run("team/c", "dev"));
        java.util.function.Consumer<String> intact = step -> {
            assertThat(store.verifyIntegrity(n)).as(step).isTrue();
            BatchStore.AuthenticatedBatch a = store.authenticatedBatch(n).orElseThrow();
            assertThat(a.intact()).as(step).isTrue();
            assertThat(a.damagedPositions()).as(step).isEmpty();
        };
        intact.accept("inserted");
        for (int p = 1; p <= 3; p++) {
            assertThat(store.markSending(n, p)).isTrue();
            intact.accept("sending " + p);
            store.updateRun(store.runs(n).get(p - 1).update().status(RunStatus.QUEUED).queueId(100L + p)
                    .queued(T0).queueWhy("waiting").build());
            intact.accept("queued " + p);
        }
        store.updateRun(store.runs(n).get(0).update().status(RunStatus.RUNNING).build(7).started(T0)
                .estimatedMs(1000L).stages(List.of(new StageCell("6", "Build", "SUCCESS", T0, 1500, false, 1200L)))
                .build());
        intact.accept("running");
        store.updateRun(store.runs(n).get(1).update().status(RunStatus.QUEUED).mergedWith(1).build());
        intact.accept("merged");
        assertThat(store.requestStop(n, T0.plusSeconds(5))).isTrue();
        intact.accept("stop requested");
        store.updateRun(store.runs(n).get(2).update().status(RunStatus.CANCELLED).cancelSent(true).finished(T0)
                .build());
        intact.accept("cancelled");
        store.updateRun(store.runs(n).get(0).update().stopSent(true).build());
        intact.accept("stop sent");
        assertThat(store.markBuildGone(n, 1)).isTrue();
        intact.accept("build gone");
        store.updateRun(store.runs(n).get(0).update().status(RunStatus.ABORTED).finished(T0.plusSeconds(9))
                .tests(new TestSummary(3, 1, 0)).reason("aborted").build());
        store.updateRun(store.runs(n).get(1).update().status(RunStatus.ABORTED).finished(T0.plusSeconds(9)).build());
        intact.accept("finished runs");
        assertThat(store.finishBatch(n, BatchStatus.ABORTED, T0.plusSeconds(10))).isTrue();
        intact.accept("finished batch");
        store.close();
        store = new BatchStore(dir, keys);
        intact.accept("reopened");
    }

    // ------------------------------------------------------------------ search and scan

    @Test
    void searchPutsDraftsFirstAndFilters() {
        long a = launchedBatch("Nightly deploy", run("team/app/main", "dev"));
        long d = store.insertBatch(draft("Agent draft", TOKEN_ID), List.of(draftRun("team/lib")));
        long b = launchedBatch("100% coverage", run("team/web", "dev"));
        long c = launchedBatch("other", run("ops/backup", "dev"));

        assertThat(store.search(BatchQuery.ALL, 10, 0).items()).extracting(BatchRecord::number)
                .containsExactly(d, c, b, a);
        Page<BatchRecord> p1 = store.search(BatchQuery.ALL, 2, 0);
        assertThat(p1.hasMore()).isTrue();
        assertThat(p1.items()).extracting(BatchRecord::number).containsExactly(d, c);
        Page<BatchRecord> p2 = store.search(BatchQuery.ALL, 2, 2);
        assertThat(p2.hasMore()).isFalse();
        assertThat(p2.items()).extracting(BatchRecord::number).containsExactly(b, a);

        assertThat(store.search(new BatchQuery(null, "agent", null), 10, 0).items()).extracting(BatchRecord::number)
                .containsExactly(d);
        assertThat(store.search(new BatchQuery(null, "ui", null), 10, 0).items()).hasSize(3);
        assertThat(store.search(new BatchQuery(BatchStatus.DRAFT, null, null), 10, 0).items()).hasSize(1);
        assertThat(store.search(new BatchQuery(null, null, "TEAM/APP"), 10, 0).items()).extracting(BatchRecord::number)
                .containsExactly(a);
        assertThat(store.search(new BatchQuery(null, null, "deploy"), 10, 0).items()).extracting(BatchRecord::number)
                .containsExactly(a);
        assertThat(store.search(new BatchQuery(null, null, "%"), 10, 0).items()).as("LIKE wildcards are literal")
                .extracting(BatchRecord::number).containsExactly(b);
        assertThat(store.search(new BatchQuery(null, null, "_"), 10, 0).items()).isEmpty();
        assertThatThrownBy(() -> store.search(BatchQuery.ALL, 0, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.search(BatchQuery.ALL, 1001, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.search(BatchQuery.ALL, 10, -1)).isInstanceOf(IllegalArgumentException.class);

        assertThat(store.scanNewestFirst(Long.MAX_VALUE, 2)).extracting(BatchRecord::number).containsExactly(c, b);
        assertThat(store.scanNewestFirst(b, 10)).extracting(BatchRecord::number).containsExactly(d, a);
        assertThatThrownBy(() -> store.scanNewestFirst(10, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------ templates, cart, display, settings

    @Test
    void templatesKeepTheirJobsAndBatchesKeepTheTemplateName() {
        List<JobName> jobs = List.of(JobName.parse("team/app"), JobName.parse("team/lib"), JobName.parse("team/app"));
        long id = store.insertTemplate(new NewTemplate("Release", "  The release set  ", jobs, null, null, T0));
        long other = store.insertTemplate(new NewTemplate("nightly", null, List.of(JobName.parse("x")), id, "Release", T0));
        TemplateRecord t = store.template(id).orElseThrow();
        assertThat(t.jobs()).isEqualTo(jobs);
        assertThat(t.description()).isEqualTo("The release set");
        assertThat(store.templates(null)).extracting(TemplateRecord::id).containsExactly(other, id);
        assertThat(store.templates("REL")).extracting(TemplateRecord::id).containsExactly(id);
        assertThat(store.template(other).orElseThrow().clonedFromName()).isEqualTo("Release");
        assertThat(store.templateCount()).isEqualTo(2);

        assertThatThrownBy(() -> store.insertTemplate(new NewTemplate("x", "d".repeat(1001), jobs, null, null, T0)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.insertTemplate(new NewTemplate("x", null, List.of(), null, null, T0)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.insertTemplate(new NewTemplate(" ", null, jobs, null, null, T0)))
                .isInstanceOf(IllegalArgumentException.class);

        long n = store.insertBatch(new NewBatch("From template", "ui", null, BatchStatus.RUNNING, T0, T0, null, null,
                id, "Release", "password"), List.of(run("team/app", "dev")));
        assertThat(store.lastBatchOfTemplate(id)).map(BatchRecord::number).contains(n);
        assertThat(store.deleteTemplate(id)).isTrue();
        assertThat(store.deleteTemplate(id)).isFalse();
        assertThat(store.template(id)).isEmpty();
        assertThat(store.batch(n).orElseThrow().templateName()).isEqualTo("Release");
    }

    @Test
    void cartKeepsOrderAndRespectsTheMaximum() {
        JobName a = JobName.parse("team/a");
        JobName b = JobName.parse("team/b");
        assertThat(store.addToCart(a, 3)).isTrue();
        assertThat(store.addToCart(b, 3)).isTrue();
        assertThat(store.duplicateInCart(1, 3)).isTrue();
        assertThat(store.cart()).containsExactly(a, a, b);
        assertThat(store.addToCart(b, 3)).isFalse();
        assertThat(store.duplicateInCart(1, 3)).isFalse();
        assertThat(store.duplicateInCart(4, 10)).isFalse();
        assertThat(store.removeFromCart(2)).isTrue();
        assertThat(store.removeFromCart(0)).isFalse();
        assertThat(store.removeFromCart(3)).isFalse();
        assertThat(store.cart()).containsExactly(a, b);
        store.clearCart();
        assertThat(store.cart()).isEmpty();
    }

    @Test
    void displaySettingsAndPollInterval() {
        assertThat(store.displaySettings().hidden()).isEmpty();
        assertThat(store.displaySettings().homeFolder()).isEmpty();
        store.saveDisplay(Map.of("team/old", true, "team/new", false), "team");
        DisplaySettings s = store.displaySettings();
        assertThat(s.hidden()).containsEntry("team/old", true).containsEntry("team/new", false);
        assertThat(s.homeFolder()).contains(JobName.parse("team"));
        store.saveDisplay(Map.of("team/old", false), " ");
        assertThat(store.displaySettings().hidden()).containsEntry("team/old", false);
        assertThat(store.displaySettings().homeFolder()).isEmpty();
        assertThat(store.forgetDisplay("team/old")).isTrue();
        assertThat(store.forgetDisplay("team/old")).isFalse();
        assertThatThrownBy(() -> store.saveDisplay(Map.of("../etc", true), null)).isInstanceOf(GatewayException.class);

        assertThat(store.pollIntervalSeconds()).isEqualTo(BatchStore.DEFAULT_POLL_INTERVAL_SECONDS);
        store.setPollInterval(3);
        assertThat(store.pollIntervalSeconds()).isEqualTo(3);
        store.setPollInterval(30);
        assertThat(store.pollIntervalSeconds()).isEqualTo(30);
        for (int bad : new int[] {2, 31, -1}) {
            assertThatThrownBy(() -> store.setPollInterval(bad)).isInstanceOfSatisfying(GatewayException.class,
                    e -> assertThat(e.field()).isEqualTo("pollIntervalSeconds"));
        }
        assertThat(store.pollIntervalSeconds()).isEqualTo(30);
    }

    @Test
    void aClosedStoreRefusesEverything() {
        store.close();
        assertThat(store.status()).isEqualTo(BatchStoreStatus.UNAVAILABLE);
        assertThat(store.unavailableMessage()).contains(BatchDatabase.FILE_NAME);
        assertThatThrownBy(() -> store.batch(1)).isInstanceOf(BatchStoreUnavailableException.class);
        assertThatThrownBy(() -> store.cart()).isInstanceOf(BatchStoreUnavailableException.class);
    }

    @Test
    void timestampsAreStoredToTheMillisecond() {
        Instant created = Instant.parse("2030-01-01T10:00:00.123456Z");
        long n = store.insertBatch(new NewBatch("t", "ui", null, BatchStatus.RUNNING, created, created, null, null,
                null, null, "password"), List.of(run("a", "dev")));
        assertThat(store.batch(n).orElseThrow().created()).isEqualTo(Instant.parse("2030-01-01T10:00:00.123Z"));
    }
}
