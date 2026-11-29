package io.jgw.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JobName;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** {@link DelaySchedule}: due times, the real-send rule, the 30-minute limit and the estimate for the UI and API. */
class DelayScheduleTest {

    static final Instant T0 = BatchTestSupport.T0;

    private static BatchRecord batch(Integer delay) {
        return new BatchRecord(7, "b", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING, T0, T0, null, null, null, null,
                null, null, "password", delay);
    }

    private static RunRecord run(int position, RunStatus status, boolean sent, Instant sentAt, String reason) {
        return new RunRecord(7, position, JobName.parse("team/a"), null, status, sent, null, null, null, reason, null,
                null, null, null, null, null, List.of(), false, false, false, sentAt);
    }

    private static RunRecord waiting(int position) {
        return run(position, RunStatus.PENDING, false, null, null);
    }

    @Test
    void theFirstRunIsDueAtTheStartAndTheOthersOneDelayAfterTheLastRealSend() {
        assertThat(DelaySchedule.nextDue(batch(60), List.of(waiting(1), waiting(2)))).contains(T0);
        List<RunRecord> runs = List.of(run(1, RunStatus.QUEUED, true, T0.plusSeconds(5), null),
                run(2, RunStatus.UNKNOWN, true, T0.plusSeconds(70), null), waiting(3));
        assertThat(DelaySchedule.nextDue(batch(60), runs)).contains(T0.plusSeconds(130));
    }

    @Test
    void runsThatSentNothingAddNoPause() {
        List<RunRecord> runs = List.of(run(1, RunStatus.QUEUED, true, T0, null),
                run(2, RunStatus.SKIPPED, true, T0.plusSeconds(60), "Disabled in Jenkins"),
                run(3, RunStatus.ERROR, true, T0.plusSeconds(60), "Not sent: Value is not allowed."),
                run(4, RunStatus.ERROR, false, null, BatchLauncher.NOT_SENT_BUSY), waiting(5));
        assertThat(DelaySchedule.nextDue(batch(60), runs)).contains(T0.plusSeconds(60));
        // an error after the POST (Jenkins answered 500) and a run still being sent count as real sends
        assertThat(DelaySchedule.realSend(run(1, RunStatus.ERROR, true, T0, "Jenkins answered with HTTP 500.")))
                .isTrue();
        assertThat(DelaySchedule.realSend(run(1, RunStatus.PENDING, true, T0, null))).isTrue();
        assertThat(DelaySchedule.realSend(run(1, RunStatus.CANCELLED, true, T0, null))).isTrue();
        assertThat(DelaySchedule.realSend(run(1, RunStatus.CANCELLED, false, null, StopService.NOT_SENT))).isFalse();
    }

    @Test
    void aRealSendWithoutASendTimeMakesTheScheduleUnknown() {
        List<RunRecord> runs = List.of(run(1, RunStatus.QUEUED, true, null, null), waiting(2));
        assertThat(DelaySchedule.nextDue(batch(60), runs)).isEmpty();
        assertThat(DelaySchedule.estimate(batch(60), runs, T0).orElseThrow().state())
                .isEqualTo(DelaySchedule.State.UNKNOWN);
        assertThat(DelaySchedule.nextDue(batch(null), List.of(waiting(1)))).isEmpty();
    }

    @Test
    void overdueMeansMoreThanThirtyMinutes() {
        assertThat(DelaySchedule.MAX_OVERDUE).hasMinutes(30);
        assertThat(DelaySchedule.overdue(T0, T0.plus(DelaySchedule.MAX_OVERDUE))).isFalse();
        assertThat(DelaySchedule.overdue(T0, T0.plus(DelaySchedule.MAX_OVERDUE).plusMillis(1))).isTrue();
        assertThat(DelaySchedule.overdue(T0.plusSeconds(10), T0)).isFalse();
    }

    @Test
    void theEstimateSpacesTheWaitingRunsFromTheNextDueTime() {
        List<RunRecord> runs = List.of(run(1, RunStatus.QUEUED, true, T0, null), waiting(2),
                run(3, RunStatus.SKIPPED, true, T0, "Disabled in Jenkins"), waiting(4), waiting(5));
        DelaySchedule.Estimate e = DelaySchedule.estimate(batch(60), runs, T0.plusSeconds(10)).orElseThrow();
        assertThat(e.state()).isEqualTo(DelaySchedule.State.SCHEDULED);
        assertThat(e.due()).isEqualTo(T0.plusSeconds(60));
        assertThat(e.sendTimes()).containsExactly(Map.entry(2, T0.plusSeconds(60)), Map.entry(4, T0.plusSeconds(120)),
                Map.entry(5, T0.plusSeconds(180)));

        // past the due time (being sent, or waiting for an unlock): counted from now
        DelaySchedule.Estimate behind = DelaySchedule.estimate(batch(60), runs, T0.plusSeconds(100)).orElseThrow();
        assertThat(behind.state()).isEqualTo(DelaySchedule.State.BEHIND);
        assertThat(behind.sendTimes()).containsExactly(Map.entry(2, T0.plusSeconds(100)),
                Map.entry(4, T0.plusSeconds(160)), Map.entry(5, T0.plusSeconds(220)));

        // more than 30 minutes late: none of them will be sent
        DelaySchedule.Estimate overdue = DelaySchedule.estimate(batch(60), runs,
                T0.plusSeconds(60).plus(DelaySchedule.MAX_OVERDUE).plusSeconds(1)).orElseThrow();
        assertThat(overdue.state()).isEqualTo(DelaySchedule.State.OVERDUE);
        assertThat(overdue.sendTimes()).isEmpty();

        // nothing sent yet: the first is due at the start
        DelaySchedule.Estimate fresh = DelaySchedule.estimate(batch(30), List.of(waiting(1), waiting(2)), T0)
                .orElseThrow();
        assertThat(fresh.sendTimes()).containsExactly(Map.entry(1, T0), Map.entry(2, T0.plusSeconds(30)));
    }

    /**
     * A wall clock set back behind the stored times: the next run is due at most one delay from now (at now when nothing
     * was sent), for the launcher and for the estimate shown in the UI and the API; otherwise the due time is unchanged.
     */
    @Test
    void theDueTimeIsCappedByTheCurrentTime() {
        List<RunRecord> runs = List.of(run(1, RunStatus.QUEUED, true, T0, null), waiting(2), waiting(3));
        Instant back = T0.minusSeconds(3600);
        assertThat(DelaySchedule.nextDue(batch(60), runs)).as("as stored").contains(T0.plusSeconds(60));
        assertThat(DelaySchedule.nextDue(batch(60), runs, back)).contains(back.plusSeconds(60));
        assertThat(DelaySchedule.nextDue(batch(60), runs, T0.plusSeconds(10))).as("not capped")
                .contains(T0.plusSeconds(60));
        assertThat(DelaySchedule.nextDue(batch(60), runs, T0)).as("exactly the cap").contains(T0.plusSeconds(60));
        assertThat(DelaySchedule.nextDue(batch(60), List.of(waiting(1)), back)).as("nothing sent: now")
                .contains(back);
        assertThat(DelaySchedule.nextDue(batch(60), List.of(waiting(1)), T0.plusSeconds(5))).contains(T0);
        assertThat(DelaySchedule.nextDue(batch(60), List.of(run(1, RunStatus.QUEUED, true, null, null), waiting(2)),
                back)).isEmpty();

        DelaySchedule.Estimate e = DelaySchedule.estimate(batch(60), runs, back).orElseThrow();
        assertThat(e.state()).isEqualTo(DelaySchedule.State.SCHEDULED);
        assertThat(e.due()).isEqualTo(back.plusSeconds(60));
        assertThat(e.sendTimes()).containsExactly(Map.entry(2, back.plusSeconds(60)),
                Map.entry(3, back.plusSeconds(120)));
    }

    @Test
    void noEstimateWithoutADelayOrWaitingRunsOrForAStoppedBatch() {
        assertThat(DelaySchedule.estimate(batch(null), List.of(waiting(1)), T0)).isEmpty();
        assertThat(DelaySchedule.estimate(batch(60), List.of(run(1, RunStatus.QUEUED, true, T0, null)), T0)).isEmpty();
        BatchRecord stopped = new BatchRecord(7, "b", BatchStore.UI_SOURCE, null, BatchStatus.ABORTED, T0, T0, null,
                T0, null, null, null, null, "password", 60);
        assertThat(DelaySchedule.estimate(stopped, List.of(waiting(1)), T0)).isEmpty();
        BatchRecord draft = new BatchRecord(7, "b", BatchStore.UI_SOURCE, null, BatchStatus.DRAFT, T0, null, null,
                null, null, null, null, null, null, 60);
        assertThat(DelaySchedule.estimate(draft, List.of(waiting(1)), T0)).isEmpty();
    }

    @Test
    void aPlanChecksTheDelayRange() {
        LaunchPlan plan = LaunchPlan.of("x", List.of());
        assertThat(plan.delaySeconds()).isNull();
        assertThat(plan.withDelay(1).delaySeconds()).isEqualTo(1);
        assertThat(plan.withDelay(3600).delaySeconds()).isEqualTo(3600);
        for (int bad : new int[] {0, -1, 3601}) {
            assertThatThrownBy(() -> plan.withDelay(bad)).isInstanceOfSatisfying(GatewayException.class, e -> {
                assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
                assertThat(e.field()).isEqualTo("delaySeconds");
            });
        }
        assertThat(new LaunchPlan("x", List.of(), null, null, null, null).delaySeconds()).isNull();
    }
}
