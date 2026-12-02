package io.jgw.jenkins;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JenkinsCall;
import io.jgw.core.JobName;
import io.jgw.core.StageLog;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code stages.log} and the admin UI's stage log at the cut ends of a node's text (decision D12): the live end of a
 * step that is still running is held back, the partial first line of a node log that Jenkins cut at its start
 * ({@code hasMore}) is left out, and a finished step's log is returned completely.
 */
class StageLogLiveEndTest {

    private static final String PIPE = "/job/demo/job/pipeline-stages";
    private static final String SAFE = "line 1\nTOKEN=";
    private FakeJenkins jenkins;
    private Harness h;

    @BeforeEach
    void setUp() throws Exception {
        jenkins = Fixtures.freestyle(FakeJenkins.http());
        jenkins.json(PIPE + "/api/json", Fixtures.job("demo/pipeline-stages", "org.jenkinsci.plugins.workflow.job.WorkflowJob", "\"buildable\":true"));
        jenkins.json(PIPE + "/3/api/json", "{\"_class\":\"org.jenkinsci.plugins.workflow.job.WorkflowRun\",\"number\":3}");
        h = new Harness(jenkins.baseUrl());
    }

    @AfterEach
    void tearDown() {
        h.close();
        jenkins.close();
    }

    /** Build 3 with status {@code runStatus} and stage 6 whose one step 61 has {@code stepStatus} and {@code text}. */
    private void stage(String runStatus, String stepStatus, String text, boolean hasMore) {
        jenkins.json(PIPE + "/3/wfapi/describe", "{\"id\":\"3\"" + status(runStatus)
                + ",\"stages\":[{\"id\":\"6\",\"name\":\"Build\",\"status\":\"IN_PROGRESS\"}]}");
        jenkins.json(PIPE + "/3/execution/node/6/wfapi/describe",
                "{\"id\":\"6\",\"stageFlowNodes\":[{\"id\":\"61\"" + status(stepStatus) + "}]}");
        jenkins.json(PIPE + "/3/execution/node/61/wfapi/log", "{\"nodeId\":\"61\",\"nodeStatus\":\"SUCCESS\","
                + "\"hasMore\":" + hasMore + ",\"text\":\"" + text.replace("\n", "\\n") + "\"}");
    }

    private static String status(String s) {
        return s == null ? "" : ",\"status\":\"" + s + "\"";
    }

    private Harness.Streamed log() {
        return h.stream("stages.log", Map.of("job", "demo/pipeline-stages", "build", "3", "stage", "6"));
    }

    @Test
    void noByteOfASecretCutByTheLiveEndOfARunningStepIsReturned() {
        for (String secret : LogsLiveEndTest.SECRETS) {
            for (int k = 1; k < secret.length(); k++) {
                stage("IN_PROGRESS", "IN_PROGRESS", SAFE + secret.substring(0, k), false);
                String text = log().text();
                assertThat(SAFE).as(secret.substring(0, 6) + "... cut after " + k).startsWith(text.replaceAll("\n$", ""));
            }
            stage("IN_PROGRESS", "IN_PROGRESS", SAFE + secret + "\nmore", false);
            GatewayException e = h.fail("stages.log", Map.of("job", "demo/pipeline-stages", "build", "3", "stage", "6"));
            assertThat(e.code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
            assertThat(e.secretWithheld()).isTrue();
        }
    }

    @Test
    void aStepWithoutAFinalStatusInARunningBuildCountsAsRunning() {
        for (String stepStatus : new String[] {null, "IN_PROGRESS", "PAUSED_PENDING_INPUT", "SOMETHING_NEW"}) {
            stage("IN_PROGRESS", stepStatus, "done\nprinting " + "x".repeat(10), false);
            assertThat(log().text()).as(String.valueOf(stepStatus)).isEqualTo("done\n");
        }
        // a run without any status is not trusted to be finished either
        stage(null, null, "done\nprinting", false);
        assertThat(log().text()).isEqualTo("done\n");
    }

    @Test
    void aFinishedStepOrBuildIsReturnedCompletely() {
        String text = SAFE + Harness.JENKINS_TOKEN.substring(0, 20);
        for (String stepStatus : new String[] {"SUCCESS", "FAILED", "UNSTABLE", "ABORTED", "NOT_EXECUTED"}) {
            stage("IN_PROGRESS", stepStatus, text, false);
            assertThat(log().text()).as(stepStatus).isEqualTo(text + "\n");
        }
        for (String runStatus : new String[] {"SUCCESS", "FAILED", "UNSTABLE", "ABORTED"}) {
            stage(runStatus, null, text, false);
            assertThat(log().text()).as(runStatus).isEqualTo(text + "\n");
        }
    }

    @Test
    void theCutFirstLineOfALongStepLogIsLeftOut() {
        String secret = Harness.JENKINS_TOKEN;
        for (int k = 1; k < secret.length(); k++) {
            // Jenkins sent only the end of the step's log, starting inside the secret
            stage("SUCCESS", "SUCCESS", secret.substring(k) + " rest of line\nline A\nline B\n", true);
            Harness.Streamed s = log();
            assertThat(s.text()).isEqualTo("line A\nline B\n");
            assertThat(s.header(io.jgw.core.GatewayHeaders.TRUNCATED)).isEqualTo("true");
        }
        stage("SUCCESS", "SUCCESS", "one long line without a line feed", true);
        assertThat(log().text()).isEmpty();
    }

    @Test
    void theAdminUiStageLogHoldsBackTheSame() {
        stage("IN_PROGRESS", "IN_PROGRESS", SAFE + Harness.JENKINS_TOKEN.substring(0, 20), false);
        JenkinsPortImpl port = new JenkinsPortImpl(h.factory);
        JenkinsCall call = new JenkinsCall(h.endpoint, h.limits, h.callDetector(), Instant.now().plusSeconds(30),
                new io.jgw.core.CancellationToken(), new io.jgw.core.MutationTracker());
        StageLog log = port.stageLog(call, JobName.parse("demo/pipeline-stages"), 3, "6", 10_000);
        assertThat(SAFE).startsWith(log.text().replaceAll("\n$", ""));
    }
}
