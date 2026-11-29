package io.jgw.jenkins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.GatewayHeaders;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code stages.log} stage selection (decision C19): by id, by exact name ({@code stageName}), by the alias
 * {@code stage=firstFailed}; {@code AMBIGUOUS} (409) with the candidates for duplicate names; {@code NOT_FOUND} with the
 * build's stages in the hint; the selected stage in {@code X-Gateway-Stage-*} headers. A refused selection must never
 * reach a flow node of Jenkins.
 */
class StageLogSelectionTest {

    private static final String PIPE = "/job/demo/job/pipeline-stages";
    private FakeJenkins jenkins;
    private Harness h;

    @BeforeEach
    void setUp() throws Exception {
        jenkins = Fixtures.freestyle(FakeJenkins.http());
        jenkins.json(PIPE + "/api/json", Fixtures.job("demo/pipeline-stages", "org.jenkinsci.plugins.workflow.job.WorkflowJob", "\"buildable\":true"));
        jenkins.json(PIPE + "/3/api/json", "{\"_class\":\"org.jenkinsci.plugins.workflow.job.WorkflowRun\",\"number\":3}");
        jenkins.json(PIPE + "/3/wfapi/describe", """
                {"id":"3","name":"#3","status":"FAILED","stages":[
                 {"id":"6","name":"Build","status":"SUCCESS","durationMillis":383},
                 {"id":"12","name":"Deploy","status":"SUCCESS","durationMillis":10},
                 {"id":"20","name":"Unit tests \u00e9","status":"UNSTABLE","durationMillis":10},
                 {"id":"30","name":"Deploy","status":"FAILED","durationMillis":10},
                 {"id":"40","name":"Integration\\r\\nX-Evil: 1","status":"FAILED","durationMillis":10},
                 {"id":"../50","name":"Hostile id","status":"FAILED","durationMillis":10}]}""");
        node("6", "build ok");
        node("12", "deploy staging ok");
        node("20", "some tests unstable");
        node("30", "deploy prod FAILED");
        node("40", "integration FAILED");
        h = new Harness(jenkins.baseUrl());
    }

    private void node(String id, String text) {
        String step = id + "1";
        jenkins.json(PIPE + "/3/execution/node/" + id + "/wfapi/describe",
                "{\"id\":\"" + id + "\",\"stageFlowNodes\":[{\"id\":\"" + step + "\"}]}");
        jenkins.json(PIPE + "/3/execution/node/" + step + "/wfapi/log", "{\"text\":\"" + text + "\\n\",\"hasMore\":false}");
    }

    @AfterEach
    void tearDown() {
        h.close();
        jenkins.close();
    }

    private Harness.Streamed stream(String key, String value) {
        return h.stream("stages.log", Map.of("job", "demo/pipeline-stages", "build", "3", key, value));
    }

    private GatewayException fail(String key, String value) {
        return h.fail("stages.log", Map.of("job", "demo/pipeline-stages", "build", "3", key, value));
    }

    @Test
    void byIdReportsTheStageInHeaders() {
        Harness.Streamed s = stream("stage", "12");
        assertThat(s.text()).isEqualTo("deploy staging ok\n");
        assertThat(s.header(GatewayHeaders.STAGE_ID)).isEqualTo("12");
        assertThat(s.header(GatewayHeaders.STAGE_NAME)).isEqualTo("Deploy");
        assertThat(s.header(GatewayHeaders.STAGE_STATUS)).isEqualTo("SUCCESS");
    }

    @Test
    void firstFailedIsTheFirstFailedStageInBuildOrder() {
        Harness.Streamed s = stream("stage", "firstFailed");
        assertThat(s.text()).isEqualTo("deploy prod FAILED\n");
        assertThat(s.header(GatewayHeaders.STAGE_ID)).isEqualTo("30");
        assertThat(s.header(GatewayHeaders.STAGE_STATUS)).isEqualTo("FAILED");
        // UNSTABLE (id 20) comes earlier but is not FAILED
        assertThat(jenkins.requests()).noneMatch(r -> r.path().contains("/execution/node/20/"));
    }

    @Test
    void firstFailedWithoutAFailedStageIsNotFoundListingTheStages() {
        jenkins.json(PIPE + "/3/wfapi/describe", """
                {"id":"3","status":"SUCCESS","stages":[{"id":"6","name":"Build","status":"SUCCESS"},
                 {"id":"20","name":"Unit tests","status":"UNSTABLE"}]}""");
        jenkins.clearRequests();
        GatewayException e = fail("stage", "firstFailed");
        assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(e.field()).isEqualTo("stage");
        assertThat(e.getMessage()).contains("no stage with status FAILED");
        assertThat(e.hint()).contains("id=6 name=\"Build\" status=SUCCESS").contains("id=20 name=\"Unit tests\" status=UNSTABLE");
        assertThat(jenkins.requests()).noneMatch(r -> r.path().contains("/execution/node/"));
    }

    @Test
    void byUniqueNameIsCaseSensitiveAndExact() {
        Harness.Streamed s = h.stream("stages.log", Map.of("job", "demo/pipeline-stages", "build", "3",
                "stageName", "Unit tests \u00e9"));
        assertThat(s.text()).isEqualTo("some tests unstable\n");
        assertThat(s.header(GatewayHeaders.STAGE_ID)).isEqualTo("20");
        assertThat(s.header(GatewayHeaders.STAGE_STATUS)).isEqualTo("UNSTABLE");
        // non-ASCII name is percent-encoded UTF-8, decodable back to the exact name
        assertThat(s.header(GatewayHeaders.STAGE_NAME)).isEqualTo("Unit%20tests%20%C3%A9");
        assertThat(URLDecoder.decode(s.header(GatewayHeaders.STAGE_NAME), StandardCharsets.UTF_8)).isEqualTo("Unit tests \u00e9");

        jenkins.clearRequests();
        GatewayException lower = fail("stageName", "build");
        assertThat(lower.code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(lower.field()).isEqualTo("stageName");
        assertThat(lower.hint()).startsWith("Stages of build 3: ").contains("id=6 name=\"Build\"").contains("id=30 name=\"Deploy\"");
        assertThat(fail("stageName", "Build ").code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(jenkins.requests()).noneMatch(r -> r.path().contains("/execution/node/"));
    }

    @Test
    void duplicateNamesAreAmbiguousWithCandidatesAndNoNodeRequest() {
        jenkins.clearRequests();
        GatewayException e = fail("stageName", "Deploy");
        assertThat(e.code()).isEqualTo(ErrorCode.AMBIGUOUS);
        assertThat(e.httpStatus()).isEqualTo(409);
        assertThat(e.field()).isEqualTo("stageName");
        assertThat(e.getMessage()).isEqualTo("2 stages of build 3 have this name.");
        assertThat(e.hint()).isEqualTo("Candidates: id=12 name=\"Deploy\" status=SUCCESS; id=30 name=\"Deploy\" status=FAILED. "
                + "Repeat the call with stage=<id>.");
        assertThat(jenkins.requests()).noneMatch(r -> r.path().contains("/execution/node/"));
        // the suggested call works
        assertThat(stream("stage", "30").text()).isEqualTo("deploy prod FAILED\n");
    }

    @Test
    void unknownIdIsNotFoundWithTheStageListAndAHostileIdIsNeverListedOrRequested() {
        jenkins.clearRequests();
        GatewayException e = fail("stage", "99");
        assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(e.getMessage()).isEqualTo("The build has no stage with this id.");
        assertThat(e.hint()).contains("id=6").contains("id=12").contains("id=20").contains("id=30").contains("id=40")
                .doesNotContain("../50").doesNotContain("Hostile id");
        assertThat(jenkins.requests()).noneMatch(r -> r.path().contains("/execution/node/"));
    }

    @Test
    void controlCharactersInStageNamesNeverReachAHeader() {
        Harness.Streamed s = stream("stage", "40");
        String name = s.header(GatewayHeaders.STAGE_NAME);
        assertThat(name).doesNotContain("\r").doesNotContain("\n").matches("[A-Za-z0-9._~%-]*");
        assertThat(URLDecoder.decode(name, StandardCharsets.UTF_8)).doesNotContain("\r").startsWith("Integration");
    }

    @Test
    void longNamesAreCutAtACharacterBoundaryInTheHeader() {
        String encoded = StagesLogHandler.encodeHeader("\u00e9".repeat(400)); // 6 chars each
        assertThat(encoded.length()).isLessThanOrEqualTo(StagesLogHandler.MAX_ENCODED_NAME).isEqualTo(996);
        assertThat(encoded).endsWith("%C3%A9");
        assertThat(StagesLogHandler.encodeHeader("a b/c\u0000")).isEqualTo("a%20b%2Fc%00");
    }

    @Test
    void secretInAStageNameIsWithheld() {
        jenkins.json(PIPE + "/3/wfapi/describe", "{\"id\":\"3\",\"stages\":[{\"id\":\"6\",\"name\":\"x "
                + Harness.JENKINS_TOKEN + "\",\"status\":\"FAILED\"}]}");
        node("6", "ok");
        GatewayException e = catchThrowableOfType(GatewayException.class,
                () -> h.call("stages.log", Map.of("job", "demo/pipeline-stages", "build", "3", "stage", "6")));
        assertThat(e.code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
    }

    @Test
    void stageAndStageNameAreExclusiveAndOneIsRequired() {
        GatewayException both = catchThrowableOfType(GatewayException.class, () -> h.call("stages.log",
                Map.of("job", "demo/pipeline-stages", "build", "3", "stage", "6", "stageName", "Build")));
        assertThat(both.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
        assertThat(both.field()).isEqualTo("stageName");
        GatewayException none = catchThrowableOfType(GatewayException.class, () -> h.call("stages.log",
                Map.of("job", "demo/pipeline-stages", "build", "3")));
        assertThat(none.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
        assertThat(none.field()).isEqualTo("stage");
        GatewayException tooLong = catchThrowableOfType(GatewayException.class, () -> h.call("stages.log",
                Map.of("job", "demo/pipeline-stages", "build", "3", "stageName", "x".repeat(257))));
        assertThat(tooLong.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
        GatewayException badAlias = catchThrowableOfType(GatewayException.class, () -> h.call("stages.log",
                Map.of("job", "demo/pipeline-stages", "build", "3", "stage", "first failed")));
        assertThat(badAlias.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
        assertThat(jenkins.requests()).isEmpty();
    }
}
