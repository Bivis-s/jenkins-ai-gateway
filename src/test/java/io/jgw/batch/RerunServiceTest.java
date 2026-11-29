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
import io.jgw.core.JobDefinition;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.ParamDefinition;
import io.jgw.core.ParamKind;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Selecting the runs of a rerun (decision H11): only launched, undamaged batches, finished or running; the posted runs must be
 * the selection (or, for a rerun with changes, an ordered subset of it); the journal note says what was done with each
 * change. Also the checks of a draft's stored values before "Launch once".
 */
class RerunServiceTest {

    @TempDir
    Path dir;

    final BatchTestSupport.Keys keys = new BatchTestSupport.Keys();
    BatchStore store;
    RerunService reruns;

    @BeforeEach
    void open() {
        store = new BatchStore(dir, keys);
        reruns = new RerunService(store, null, null); // selection and comparison need neither Jenkins nor launches
    }

    @AfterEach
    void close() {
        store.close();
    }

    private static Consumer<GatewayException> code(ErrorCode code) {
        return e -> assertThat(e.code()).isEqualTo(code);
    }

    /** A finished batch whose runs end with the given statuses. */
    private long finished(RunStatus... statuses) {
        NewRun[] runs = new NewRun[statuses.length];
        for (int i = 0; i < statuses.length; i++) {
            runs[i] = run("team/job" + (i % 2), i % 2 == 0 ? "dev" : "prod");
        }
        long n = store.insertBatch(launched("b"), List.of(runs));
        for (int i = 0; i < statuses.length; i++) {
            RunRecord r = store.runs(n).get(i);
            if (statuses[i].isBuildResult()) {
                assertThat(store.markSending(n, r.position())).isTrue();
                store.updateRun(r.update().status(RunStatus.QUEUED).queueId(100L + i).build());
                r = store.runs(n).get(i);
            }
            store.updateRun(r.update().status(statuses[i]).build());
        }
        store.finishBatch(n, BatchStatus.PARTIAL, T0.plusSeconds(60));
        return n;
    }

    @Test
    void unknownDraftAndDamagedBatchesAreNeverRerun() {
        assertThatThrownBy(() -> reruns.select(99, RerunKind.ALL, null)).isInstanceOfSatisfying(GatewayException.class,
                code(ErrorCode.NOT_FOUND));
        assertThatThrownBy(() -> reruns.select(0, RerunKind.ALL, null)).isInstanceOfSatisfying(GatewayException.class,
                code(ErrorCode.NOT_FOUND));
        long d = store.insertBatch(draft("d", TOKEN_ID), List.of(draftRun("team/job0")));
        assertThatThrownBy(() -> reruns.select(d, RerunKind.ALL, null)).isInstanceOfSatisfying(GatewayException.class,
                e -> assertThat(e.getMessage()).contains("draft"));
        long damaged = finished(RunStatus.SUCCESS, RunStatus.FAILURE);
        keys.key.set(BatchTestSupport.testKey(8)); // another key: the stored values fail the integrity check
        assertThatThrownBy(() -> reruns.select(damaged, RerunKind.FAILED, null))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.getMessage()).contains("integrity"));
    }

    @Test
    void aRunningBatchCanBeRerunAndOnlyItsEndedRunsCountAsFailed() {
        // run 1 stays PENDING, 2 QUEUED, 3 RUNNING; 4 ends with SUCCESS, 5 with FAILURE, 6 is SKIPPED
        long n = store.insertBatch(launched("r"), List.of(run("team/job0", "dev"), run("team/job1", "prod"),
                run("team/job0", "dev"), run("team/job1", "prod"), run("team/job0", "dev"), run("team/job1", "prod")));
        for (int position = 2; position <= 5; position++) {
            assertThat(store.markSending(n, position)).isTrue();
            store.updateRun(store.runs(n).get(position - 1).update().status(RunStatus.QUEUED).queueId(100L + position)
                    .build());
        }
        store.updateRun(store.runs(n).get(2).update().status(RunStatus.RUNNING).build());
        store.updateRun(store.runs(n).get(3).update().status(RunStatus.SUCCESS).build());
        assertThatThrownBy(() -> reruns.select(n, RerunKind.FAILED, null))
                .isInstanceOfSatisfying(GatewayException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
                    assertThat(e.getMessage()).contains("has failed so far");
                });
        store.updateRun(store.runs(n).get(4).update().status(RunStatus.FAILURE).build());
        store.updateRun(store.runs(n).get(5).update().status(RunStatus.SKIPPED).build());
        BatchRecord before = store.batch(n).orElseThrow();
        List<RunRecord> runsBefore = store.runs(n);

        assertThat(reruns.select(n, RerunKind.FAILED, null).positions()).containsExactly(5, 6);
        assertThat(reruns.select(n, RerunKind.ALL, null).positions()).containsExactly(1, 2, 3, 4, 5, 6);
        assertThat(reruns.select(n, RerunKind.CHANGES, null).positions()).containsExactly(1, 2, 3, 4, 5, 6);
        RerunService.RerunSelection one = reruns.select(n, RerunKind.RUN, 3);
        assertThat(one.positions()).containsExactly(3);
        assertThat(one.runs().getFirst().values().values()).containsEntry("TARGET", "dev");
        assertThat(store.batch(n)).as("the source is not modified").contains(before);
        assertThat(store.runs(n)).isEqualTo(runsBefore);
        assertThat(before.finished()).isNull();

        keys.key.set(BatchTestSupport.testKey(8));
        assertThatThrownBy(() -> reruns.select(n, RerunKind.ALL, null))
                .as("a damaged running batch is refused too")
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.getMessage()).contains("integrity"));
    }

    @Test
    void theKindsSelectTheirRuns() {
        long n = finished(RunStatus.SUCCESS, RunStatus.FAILURE, RunStatus.SKIPPED);
        RerunService.RerunSelection all = reruns.select(n, RerunKind.ALL, null);
        assertThat(all.positions()).containsExactly(1, 2, 3);
        assertThat(all.runs().getFirst().values().values()).containsEntry("TARGET", "dev");
        assertThat(reruns.select(n, RerunKind.CHANGES, null).positions()).containsExactly(1, 2, 3);
        assertThat(reruns.select(n, RerunKind.FAILED, null).positions()).containsExactly(2, 3);
        assertThat(reruns.select(n, RerunKind.RUN, 2).jobs()).containsExactly(JobName.parse("team/job1"));
        assertThatThrownBy(() -> reruns.select(n, RerunKind.RUN, 7)).isInstanceOfSatisfying(GatewayException.class,
                e -> assertThat(e.field()).isEqualTo("run"));
        assertThatThrownBy(() -> reruns.select(n, RerunKind.RUN, null)).isInstanceOf(GatewayException.class);
        long ok = finished(RunStatus.SUCCESS);
        assertThatThrownBy(() -> reruns.select(ok, RerunKind.FAILED, null))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.getMessage()).contains("nothing to rerun"));
        assertThat(store.batch(n).orElseThrow().finished()).as("the source is not modified").isNotNull();
    }

    @Test
    void postedRunsMustMatchTheSelection() {
        long n = finished(RunStatus.SUCCESS, RunStatus.FAILURE, RunStatus.FAILURE);
        RerunService.RerunSelection all = reruns.select(n, RerunKind.ALL, null);
        List<JobName> jobs = all.jobs();
        assertThat(RerunService.matchPosted(all, List.of(1, 2, 3), jobs).positions()).containsExactly(1, 2, 3);
        assertThatThrownBy(() -> RerunService.matchPosted(all, List.of(1, 3), List.of(jobs.get(0), jobs.get(2))))
                .as("only a rerun with changes may remove runs").isInstanceOf(GatewayException.class);
        RerunService.RerunSelection changes = reruns.select(n, RerunKind.CHANGES, null);
        assertThat(RerunService.matchPosted(changes, List.of(1, 3), List.of(jobs.get(0), jobs.get(2))).positions())
                .containsExactly(1, 3);
        assertThatThrownBy(() -> RerunService.matchPosted(changes, List.of(3, 1), List.of(jobs.get(2), jobs.get(0))))
                .as("order").isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> RerunService.matchPosted(changes, List.of(1, 2), List.of(jobs.get(0), jobs.get(0))))
                .as("other jobs").isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> RerunService.matchPosted(changes, List.of(1, 1), List.of(jobs.get(0), jobs.get(0))))
                .as("duplicates").isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> RerunService.matchPosted(changes, List.of(4), List.of(jobs.get(0))))
                .as("unknown position").isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> RerunService.matchPosted(changes, List.of(), List.of()))
                .isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> changes.without(Set.of(1, 2, 3))).isInstanceOf(GatewayException.class);
    }

    @Test
    void anUnchangedRerunSendsTheStoredValuesAndANoteWithoutChanges() {
        long n = finished(RunStatus.SUCCESS, RunStatus.FAILURE);
        RerunService.RerunSelection all = reruns.select(n, RerunKind.ALL, null);
        DriftReport drift = RerunService.drift(all, j -> Optional.of(new JobDefinition(j, JobKind.PIPELINE, true,
                definitions())));
        assertThat(drift.isEmpty()).isTrue();
        LaunchPlan plan = RerunService.unchangedPlan(all, drift);
        assertThat(plan.rerunOf()).isEqualTo(n);
        assertThat(plan.rerunKind()).isEqualTo(RerunKind.ALL);
        assertThat(plan.runs()).extracting(r -> r.values()).containsExactly(
                Map.of("TARGET", "dev", "MESSAGE", "hello"), Map.of("TARGET", "prod", "MESSAGE", "hello"));
        RerunNote note = RerunService.note(all, drift, plan);
        assertThat(note.sourceBatch()).isEqualTo(n);
        assertThat(note.resolutions()).isEmpty();
    }

    @Test
    void aChangedJobIsRefusedForTheUnchangedPathAndTheNoteSaysWhatWasDone() {
        long n = finished(RunStatus.FAILURE, RunStatus.FAILURE, RunStatus.FAILURE);
        RerunService.RerunSelection changes = reruns.select(n, RerunKind.CHANGES, null);
        List<ParamDefinition> now = List.of(
                new ParamDefinition("TARGET", ParamKind.CHOICE, "dev", List.of("dev", "stage"), null),
                new ParamDefinition("REGION", ParamKind.STRING, "eu", null, null));
        DriftReport drift = RerunService.drift(changes, j -> j.fullName().equals("team/job0")
                ? Optional.of(new JobDefinition(j, JobKind.PIPELINE, true, now)) : Optional.empty());
        assertThatThrownBy(() -> RerunService.unchangedPlan(changes, drift)).isInstanceOf(GatewayException.class);
        assertThat(drift.blocksLaunch()).as("every stored TARGET of team/job0 is still a choice").isFalse();

        // run 2 (team/job1) is removed on the form; runs 1 and 3 (team/job0) are launched
        RerunService.RerunSelection kept = RerunService.matchPosted(changes, List.of(1, 3),
                List.of(JobName.parse("team/job0"), JobName.parse("team/job0")));
        DriftReport keptDrift = RerunService.drift(kept, j -> Optional.of(new JobDefinition(j, JobKind.PIPELINE, true,
                now)));
        LaunchPlan plan = new LaunchPlan("", List.of(
                new LaunchPlan.Run(JobName.parse("team/job0"), JobKind.PIPELINE, Map.of("TARGET", "dev", "REGION", "eu"),
                        now, null),
                new LaunchPlan.Run(JobName.parse("team/job0"), JobKind.PIPELINE, Map.of("TARGET", "stage", "REGION", "us"),
                        now, null)), n, RerunKind.CHANGES, null, null);
        RerunNote note = RerunService.note(keptDrift, RerunKind.CHANGES, kept.positions(), plan,
                List.of(changes.runs().get(1)));
        assertThat(note.resolutions()).extracting(RerunNote.Resolution::sourcePosition, RerunNote.Resolution::position,
                RerunNote.Resolution::parameter, RerunNote.Resolution::change, RerunNote.Resolution::action)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(1, 1, "TARGET", "choicesChangedKept", RerunNote.KEPT),
                        org.assertj.core.groups.Tuple.tuple(1, 1, "REGION", "added", RerunNote.DEFAULT_USED),
                        org.assertj.core.groups.Tuple.tuple(1, 1, "MESSAGE", "removed", RerunNote.NOT_SENT),
                        org.assertj.core.groups.Tuple.tuple(3, 2, "TARGET", "choicesChangedKept", RerunNote.OVERRIDDEN),
                        org.assertj.core.groups.Tuple.tuple(3, 2, "REGION", "added", RerunNote.OVERRIDDEN),
                        org.assertj.core.groups.Tuple.tuple(3, 2, "MESSAGE", "removed", RerunNote.NOT_SENT),
                        org.assertj.core.groups.Tuple.tuple(2, null, null, null, RerunNote.RUN_REMOVED));
    }

    @Test
    void draftValuesAreCheckedAgainstTheCurrentDefinitions() {
        long d = store.insertBatch(draft("d", TOKEN_ID), List.of(new NewRun(JobName.parse("team/job0"), JobKind.PIPELINE,
                Map.of("TARGET", "prod"), null), new NewRun(JobName.parse("team/job1"), JobKind.PIPELINE,
                Map.of("NOPE", "x"), null)));
        DraftService drafts = new DraftService(store, null, null);
        DraftService.Draft draft = drafts.draft(d);
        assertThat(draft.jobs()).extracting(JobName::fullName).containsExactly("team/job0", "team/job1");
        List<ParamDefinition> defs = definitions();
        LaunchForms.Prepared prepared = new LaunchForms.Prepared(List.of(
                new LaunchForms.PreparedRun(1, JobName.parse("team/job0"), JobKind.PIPELINE, defs, null, false),
                new LaunchForms.PreparedRun(2, JobName.parse("team/job1"), JobKind.PIPELINE, defs, null, false)),
                ParameterMerge.merge(List.of(new ParameterMerge.RunInput(1, JobName.parse("team/job0"), defs),
                        new ParameterMerge.RunInput(2, JobName.parse("team/job1"), defs))), "k", List.of(), 2, 15);
        List<String> problems = DraftService.problems(prepared, draft);
        assertThat(problems).singleElement().asString().startsWith("team/job1 (run 2)").contains("NOPE")
                .doesNotContain("x\"");
        assertThat(DraftService.formValues(prepared, draft)).containsEntry(1, Map.of("TARGET", "prod", "MESSAGE", ""))
                .containsEntry(2, Map.of("TARGET", "dev", "MESSAGE", ""));
        long launched = finished(RunStatus.SUCCESS);
        assertThatThrownBy(() -> drafts.draft(launched)).isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> drafts.draft(404)).isInstanceOfSatisfying(GatewayException.class,
                code(ErrorCode.NOT_FOUND));
    }
}
