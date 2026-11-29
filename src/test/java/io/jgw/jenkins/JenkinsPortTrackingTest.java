package io.jgw.jenkins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.core.BuildInfo;
import io.jgw.core.CancellationToken;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JenkinsCall;
import io.jgw.core.JobName;
import io.jgw.core.Limits;
import io.jgw.core.MutationOutcome;
import io.jgw.core.MutationTracker;
import io.jgw.core.QueueItemState;
import io.jgw.core.StageInfo;
import io.jgw.core.StageLog;
import io.jgw.core.TestSummary;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Batch tracking and stopping through {@link JenkinsPortImpl} against the fake Jenkins: queue items, builds, stages
 * and stage history are read; a queue item is cancelled only when Jenkins reports it waiting for the expected job
 * (decision H7), a build is stopped only while running (decision C12), each with exactly one POST that is never
 * retried (AGENTS.md §2 invariant 7). Every test checks what reached the fake Jenkins.
 */
class JenkinsPortTrackingTest {

    private static final String APP = "/job/team/job/app";

    private FakeJenkins jenkins;
    private JenkinsPortImpl port;

    @BeforeEach
    void setUp() throws Exception {
        jenkins = FakeJenkins.http();
        jenkins.json("/job/team/api/json", Fixtures.job("team", "com.cloudbees.hudson.plugins.folder.Folder", "\"jobs\":[]"));
        jenkins.json(APP + "/api/json", Fixtures.job("team/app", "org.jenkinsci.plugins.workflow.job.WorkflowJob",
                "\"buildable\":true,\"builds\":[{\"number\":7,\"queueId\":31},{\"number\":6,\"queueId\":30}]"));
        port = new JenkinsPortImpl(new JenkinsClientFactory());
    }

    @AfterEach
    void tearDown() {
        jenkins.close();
    }

    private JenkinsCall call() {
        Limits limits = Harness.limits(10, Limits.DEFAULT_LOG_CHUNK_BYTES, Limits.DEFAULT_LOG_SCAN_BYTES,
                Limits.DEFAULT_ARTIFACT_MAX_BYTES);
        return new JenkinsCall(Harness.endpoint(jenkins.baseUrl(), null), limits, Harness.detector(),
                Instant.now().plus(Duration.ofSeconds(10)), new CancellationToken(), new MutationTracker());
    }

    private static final JobName JOB = JobName.parse("team/app", "job");

    private String item(long id, String extra) {
        return "{\"id\":" + id + ",\"task\":{\"url\":\"" + jenkins.baseUrl() + "/job/team/job/app/\"}" + extra + "}";
    }

    private String otherItem(long id) {
        return "{\"id\":" + id + ",\"why\":\"w\",\"task\":{\"url\":\"" + jenkins.baseUrl() + "/job/other/\"}}";
    }

    // ------------------------------------------------------------------------------- reads

    @Test
    void queueItemStates() {
        jenkins.json("/queue/item/11/api/json", item(11, ",\"why\":\"Waiting for next available executor\""));
        jenkins.json("/queue/item/12/api/json", item(12, ",\"executable\":{\"number\":5}"));
        jenkins.json("/queue/item/13/api/json", item(13, ",\"cancelled\":true"));
        QueueItemState waiting = port.queueItem(call(), 11);
        assertThat(waiting.state()).isEqualTo(QueueItemState.State.WAITING);
        assertThat(waiting.why()).isEqualTo("Waiting for next available executor");
        assertThat(waiting.job()).contains(JOB);
        assertThat(port.queueItem(call(), 12)).isEqualTo(new QueueItemState(QueueItemState.State.STARTED, null, 5,
                java.util.Optional.of(JOB)));
        assertThat(port.queueItem(call(), 13).state()).isEqualTo(QueueItemState.State.CANCELLED);
        assertThat(port.queueItem(call(), 14).state()).as("404").isEqualTo(QueueItemState.State.GONE);
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void anItemThatLeftTheQueueWithoutABuildIsLeftForTheBatchCodeOnly() {
        // measured: for a few milliseconds after an executor takes an item, Jenkins reports a LeftItem that is neither
        // cancelled nor has an executable (integration/jenkins/API-NOTES.md, summary item 17)
        String left = item(15, ",\"_class\":\"hudson.model.Queue$LeftItem\",\"why\":null,\"cancelled\":false,"
                + "\"executable\":null");
        jenkins.json("/queue/item/15/api/json", left);
        assertThat(port.queueItem(call(), 15)).isEqualTo(new QueueItemState(QueueItemState.State.LEFT, null, null,
                java.util.Optional.of(JOB)));
        // a waiting item of any other class stays WAITING
        jenkins.json("/queue/item/16/api/json", item(16, ",\"_class\":\"hudson.model.Queue$BlockedItem\","
                + "\"why\":\"Build #4 is already in progress (ETA: N/A)\""));
        assertThat(port.queueItem(call(), 16).state()).isEqualTo(QueueItemState.State.WAITING);
        // what the agent sees through queue.get is unchanged: such an item is reported as waiting
        assertThat(QueueGetHandler.state(Json.parse(left.getBytes(java.nio.charset.StandardCharsets.UTF_8))).state())
                .isEqualTo("waiting");
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void aBuildIsFoundByItsQueueIdAmongTheRecentBuilds() {
        assertThat(port.buildByQueueId(call(), JOB, 31)).isEqualTo(OptionalInt.of(7));
        assertThat(port.buildByQueueId(call(), JOB, 99)).isEmpty();
        assertThat(port.buildByQueueId(call(), JobName.parse("team/gone", "job"), 31)).isEmpty();
        assertThat(java.net.URLDecoder.decode(jenkins.requests("GET").getFirst().query(),
                java.nio.charset.StandardCharsets.UTF_8)).contains("builds[number,queueId]{0,100}");
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void buildStagesAndHistory() {
        jenkins.json(APP + "/5/api/json", "{\"number\":5,\"building\":false,\"result\":\"UNSTABLE\","
                + "\"timestamp\":1893492000000,\"duration\":30000,\"estimatedDuration\":40000,"
                + "\"actions\":[{},{\"totalCount\":12,\"failCount\":2,\"skipCount\":1}]}");
        jenkins.json(APP + "/5/wfapi/describe", "{\"id\":\"5\",\"stages\":[{\"id\":\"6\",\"name\":\"Build\\nline\","
                + "\"status\":\"SUCCESS\",\"startTimeMillis\":1893492000000,\"durationMillis\":1000},"
                + "{\"id\":\"x/../1\",\"name\":\"Odd\",\"status\":\"WEIRD\",\"durationMillis\":5}]}");
        jenkins.json(APP + "/wfapi/runs", "[{\"id\":\"4\",\"status\":\"SUCCESS\",\"stages\":[{\"name\":\"Build\","
                + "\"status\":\"SUCCESS\",\"durationMillis\":100}]},{\"id\":\"9\",\"status\":\"IN_PROGRESS\","
                + "\"stages\":[{\"name\":\"Build\",\"status\":\"IN_PROGRESS\",\"durationMillis\":999}]},"
                + "{\"id\":\"8\",\"status\":\"FAILED\",\"stages\":[{\"name\":\"Build\",\"status\":\"FAILED\","
                + "\"durationMillis\":300},{\"name\":\"Deploy\",\"status\":\"NOT_EXECUTED\",\"durationMillis\":0}]}]");

        BuildInfo b = port.build(call(), JOB, 5).orElseThrow();
        assertThat(b.result()).isEqualTo("UNSTABLE");
        assertThat(b.building()).isFalse();
        assertThat(b.durationMs()).isEqualTo(30_000);
        assertThat(b.estimatedDurationMs()).isEqualTo(40_000);
        assertThat(b.tests()).isEqualTo(new TestSummary(12, 2, 1));
        assertThat(port.build(call(), JOB, 6)).as("404").isEmpty();
        assertThat(port.build(call(), JobName.parse("team/gone", "job"), 5)).isEmpty();

        List<StageInfo> stages = port.stages(call(), JOB, 5).orElseThrow();
        assertThat(stages).extracting(StageInfo::name).containsExactly("Build line", "Odd");
        assertThat(stages.get(0).id()).isEqualTo("6");
        assertThat(stages.get(1).id()).as("an id that is not a node id is dropped").isNull();
        assertThat(stages.get(1).status()).isNull();
        assertThat(port.stages(call(), JOB, 6)).as("no wfapi").isEmpty();

        // completed runs only, newest first, neither running nor skipped stages
        Map<String, List<Long>> history = port.recentStageDurations(call(), JOB, 5);
        assertThat(history).containsOnly(Map.entry("Build", List.of(300L, 100L)));
        assertThat(port.recentStageDurations(call(), JOB, 1)).containsOnly(Map.entry("Build", List.of(300L)));
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void aStageLogIsReadOnlyForANodeOfTheBuild() {
        jenkins.json(APP + "/5/api/json", "{\"number\":5,\"building\":false,\"result\":\"SUCCESS\"}");
        jenkins.json(APP + "/5/wfapi/describe", "{\"id\":\"5\",\"status\":\"SUCCESS\",\"stages\":[{\"id\":\"6\","
                + "\"name\":\"Build\",\"status\":\"SUCCESS\"}]}");
        jenkins.json(APP + "/5/execution/node/6/wfapi/describe", "{\"id\":\"6\",\"stageFlowNodes\":[{\"id\":\"7\"}]}");
        jenkins.json(APP + "/5/execution/node/7/wfapi/log", "{\"text\":\"line 1\\nline 2\\n\",\"hasMore\":false}");
        StageLog log = port.stageLog(call(), JOB, 5, "6", 1024);
        assertThat(log.text()).isEqualTo("line 1\nline 2\n");
        assertThat(log.truncated()).isFalse();
        assertThat(log.status()).isEqualTo("SUCCESS");

        assertThatThrownBy(() -> port.stageLog(call(), JOB, 5, "9", 1024)).isInstanceOfSatisfying(GatewayException.class,
                e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND));
        int before = jenkins.requests().size();
        for (String bad : List.of("../6", "firstFailed", "6/../../x", "")) {
            assertThatThrownBy(() -> port.stageLog(call(), JOB, 5, bad, 1024)).as(bad)
                    .isInstanceOfSatisfying(GatewayException.class,
                            e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT));
        }
        assertThat(jenkins.requests()).as("refused before any request").hasSize(before);
    }

    // ------------------------------------------------------------------------------- cancel

    @Test
    void aWaitingItemOfTheExpectedJobIsCancelledWithOnePost() {
        jenkins.json("/queue/item/21/api/json", item(21, ",\"why\":\"w\""));
        jenkins.on("POST", "/queue/cancelItem", ex -> FakeJenkins.respond(ex, 204, null, ""));
        assertThat(port.cancelQueueItem(call(), 21, JOB)).isEqualTo(MutationOutcome.SENT);
        List<FakeJenkins.Recorded> posts = jenkins.requests("POST");
        assertThat(posts).hasSize(1);
        assertThat(posts.getFirst().path()).isEqualTo("/queue/cancelItem");
        assertThat(posts.getFirst().query()).isEqualTo("id=21");
    }

    @Test
    void noCancelForAnotherJobAStartedItemOrAnUnknownItem() {
        jenkins.json("/queue/item/22/api/json", otherItem(22));
        jenkins.json("/queue/item/23/api/json", item(23, ",\"executable\":{\"number\":5}"));
        jenkins.json("/queue/item/24/api/json", item(24, ",\"cancelled\":true"));
        jenkins.json("/queue/item/25/api/json", "{\"id\":25,\"why\":\"w\"}");
        jenkins.on("POST", "/queue/cancelItem", ex -> FakeJenkins.respond(ex, 204, null, ""));
        assertThat(port.cancelQueueItem(call(), 22, JOB)).isEqualTo(MutationOutcome.JOB_MISMATCH);
        assertThat(port.cancelQueueItem(call(), 25, JOB)).as("no task").isEqualTo(MutationOutcome.JOB_MISMATCH);
        assertThat(port.cancelQueueItem(call(), 23, JOB)).isEqualTo(MutationOutcome.ALREADY_LEFT_QUEUE);
        assertThat(port.cancelQueueItem(call(), 24, JOB)).isEqualTo(MutationOutcome.ALREADY_LEFT_QUEUE);
        assertThat(port.cancelQueueItem(call(), 26, JOB)).as("404").isEqualTo(MutationOutcome.ALREADY_LEFT_QUEUE);
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void noCancelForAnItemThatLeftTheQueueWithoutABuild() {
        jenkins.json("/queue/item/33/api/json", item(33, ",\"_class\":\"hudson.model.Queue$LeftItem\","
                + "\"cancelled\":false,\"executable\":null"));
        jenkins.on("POST", "/queue/cancelItem", ex -> FakeJenkins.respond(ex, 500, "text/html", "Oops!"));
        assertThat(port.cancelQueueItem(call(), 33, JOB)).isEqualTo(MutationOutcome.ALREADY_LEFT_QUEUE);
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void aFailedCancelIsNeverRetried() {
        jenkins.json("/queue/item/27/api/json", item(27, ",\"why\":\"w\""));
        jenkins.on("POST", "/queue/cancelItem", ex -> FakeJenkins.respond(ex, 503, "text/plain", "boom"));
        assertThatThrownBy(() -> port.cancelQueueItem(call(), 27, JOB)).isInstanceOf(GatewayException.class);
        assertThat(jenkins.requests("POST")).hasSize(1);
        jenkins.on("POST", "/queue/cancelItem", ex -> FakeJenkins.respond(ex, 404, "text/plain", ""));
        assertThat(port.cancelQueueItem(call(), 27, JOB)).isEqualTo(MutationOutcome.ALREADY_LEFT_QUEUE);
        assertThat(jenkins.requests("POST")).hasSize(2);
        assertThatThrownBy(() -> port.cancelQueueItem(call(), 0, JOB)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aCancelAnsweredWith500IsAnItemThatLeftTheQueueAndIsNotSentAgain() {
        // Jenkins answers 500 when the item left the queue between the read and the POST (API-NOTES, item 14)
        jenkins.json("/queue/item/28/api/json", item(28, ",\"why\":\"w\""));
        jenkins.on("POST", "/queue/cancelItem", ex -> FakeJenkins.respond(ex, 500, "text/html", "Oops!"));
        assertThat(port.cancelQueueItem(call(), 28, JOB)).isEqualTo(MutationOutcome.ALREADY_LEFT_QUEUE);
        List<FakeJenkins.Recorded> posts = jenkins.requests("POST");
        assertThat(posts).hasSize(1);
        assertThat(posts.getFirst().path()).isEqualTo("/queue/cancelItem");
        assertThat(posts.getFirst().query()).isEqualTo("id=28");
    }

    @Test
    void otherFailedCancelAnswersStillFailWithOnePost() {
        jenkins.json("/queue/item/29/api/json", item(29, ",\"why\":\"w\""));
        int posts = 0;
        for (int status : List.of(400, 401, 403, 405, 409, 501, 502, 503, 504)) {
            jenkins.on("POST", "/queue/cancelItem", ex -> FakeJenkins.respond(ex, status, "text/plain", "no"));
            assertThatThrownBy(() -> port.cancelQueueItem(call(), 29, JOB)).as("HTTP " + status)
                    .isInstanceOfSatisfying(GatewayException.class,
                            e -> assertThat(e.code()).isIn(ErrorCode.UPSTREAM_ERROR, ErrorCode.UPSTREAM_AUTH));
            posts++;
            assertThat(jenkins.requests("POST")).as("one POST for HTTP " + status).hasSize(posts);
        }
    }

    @Test
    void a500ForAnItemOfAnotherJobOrNotWaitingIsNeverReached() {
        // the ownership checks before the POST are unchanged: no POST at all, whatever the POST would answer
        jenkins.json("/queue/item/31/api/json", otherItem(31));
        jenkins.json("/queue/item/32/api/json", item(32, ",\"executable\":{\"number\":5}"));
        jenkins.on("POST", "/queue/cancelItem", ex -> FakeJenkins.respond(ex, 500, "text/html", "Oops!"));
        assertThat(port.cancelQueueItem(call(), 31, JOB)).isEqualTo(MutationOutcome.JOB_MISMATCH);
        assertThat(port.cancelQueueItem(call(), 32, JOB)).isEqualTo(MutationOutcome.ALREADY_LEFT_QUEUE);
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    // ------------------------------------------------------------------------------- stop

    @Test
    void aRunningBuildIsStoppedWithOnePostAndAFinishedOneGetsNone() {
        jenkins.json(APP + "/5/api/json", "{\"number\":5,\"building\":true}");
        jenkins.json(APP + "/4/api/json", "{\"number\":4,\"building\":false,\"result\":\"SUCCESS\"}");
        jenkins.on("POST", APP + "/5/stop", FakeJenkins.redirect(302, "/job/team/job/app/5/"));
        assertThat(port.stopBuild(call(), JOB, 5)).isEqualTo(MutationOutcome.SENT);
        assertThat(port.stopBuild(call(), JOB, 4)).isEqualTo(MutationOutcome.NOT_RUNNING);
        assertThat(port.stopBuild(call(), JOB, 3)).as("unknown build").isEqualTo(MutationOutcome.NOT_RUNNING);
        List<FakeJenkins.Recorded> posts = jenkins.requests("POST");
        assertThat(posts).extracting(FakeJenkins.Recorded::path).containsExactly(APP + "/5/stop");
    }

    @Test
    void stopRefusesFoldersAndUnknownJobsWithoutAPost() {
        assertThatThrownBy(() -> port.stopBuild(call(), JobName.parse("team", "job"), 1))
                .isInstanceOfSatisfying(GatewayException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.UNSUPPORTED_OBJECT));
        assertThatThrownBy(() -> port.stopBuild(call(), JobName.parse("team/gone", "job"), 1))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND));
        assertThat(jenkins.requests("POST")).isEmpty();
    }
}
