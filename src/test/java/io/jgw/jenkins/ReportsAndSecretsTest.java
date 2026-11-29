package io.jgw.jenkins;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayHeaders;
import io.jgw.core.OperationResult;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Secret scanning of JSON bodies, tests.get, stages.list, stages.log. */
class ReportsAndSecretsTest {

    private static final String PIPE = "/job/demo/job/pipeline-stages";
    private FakeJenkins jenkins;
    private Harness h;

    @BeforeEach
    void setUp() throws Exception {
        jenkins = Fixtures.freestyle(FakeJenkins.http());
        jenkins.json(PIPE + "/api/json", Fixtures.job("demo/pipeline-stages", "org.jenkinsci.plugins.workflow.job.WorkflowJob", "\"buildable\":true"));
        jenkins.json(PIPE + "/2/api/json", "{\"_class\":\"org.jenkinsci.plugins.workflow.job.WorkflowRun\",\"number\":2}");
        jenkins.json(PIPE + "/lastFailedBuild/api/json", "{\"number\":2}");
        jenkins.json(PIPE + "/2/testReport/api/json", """
                {"_class":"hudson.tasks.junit.TestResult","duration":0.124,"failCount":1,"passCount":5,"skipCount":1,"suites":[
                 {"cases":[
                  {"className":"demo.CalculatorTest","duration":0.01,"errorDetails":null,"errorStackTrace":null,"name":"addsNumbers","status":"PASSED"},
                  {"className":"demo.CalculatorTest","duration":0.0,"name":"dividesByZero","status":"SKIPPED"},
                  {"className":"demo.CalculatorTest","duration":0.05,"errorDetails":"%s","errorStackTrace":"java.lang.AssertionError: expected 42 but got 41\\n    at demo.CalculatorTest.answerIs42(CalculatorTest.java:42)","name":"answerIs42","status":"REGRESSION"}]},
                 {"cases":[{"className":"demo.StringUtilsTest","duration":0.001,"name":"a","status":"PASSED"},{"className":"demo.StringUtilsTest","duration":0.001,"name":"b","status":"FIXED"}]}]}"""
                .formatted("expected 42 but got 41 " + "y".repeat(600)));
        jenkins.json(PIPE + "/2/wfapi/describe", """
                {"id":"2","name":"#2","status":"FAILED","stages":[
                 {"id":"6","name":"Build","status":"SUCCESS","startTimeMillis":1794869484291,"durationMillis":383},
                 {"id":"12","name":"Test","status":"FAILED","startTimeMillis":1794869484700,"durationMillis":487,"error":{"message":"x"}},
                 {"id":"23","name":"Declarative: Post Actions","status":"SUCCESS","startTimeMillis":1794869485900,"durationMillis":10}]}""");
        jenkins.json(PIPE + "/2/execution/node/12/wfapi/describe", """
                {"id":"12","name":"Test","stageFlowNodes":[{"id":"13","name":"Shell Script"},{"id":"14","name":"Archive"}]}""");
        jenkins.json(PIPE + "/2/execution/node/13/wfapi/log", """
                {"nodeId":"13","nodeStatus":"FAILED","length":143,"hasMore":false,"text":"+ stages-test.sh\\nRunning tests...\\n\\u001B[31mERROR: assertion failed: expected 42 but got 41\\u001B[0m\\n"}""");
        jenkins.json(PIPE + "/2/execution/node/14/wfapi/log", "{\"nodeId\":\"14\",\"length\":0,\"hasMore\":false}");
        h = new Harness(jenkins.baseUrl());
    }

    @AfterEach
    void tearDown() {
        h.close();
        jenkins.close();
    }

    @Test
    void jenkinsTokenInJsonBodyIsWithheld() {
        jenkins.json(Fixtures.FREESTYLE_PATH + "/api/json", Fixtures.freestyle("demo/freestyle-params",
                "\"description\":\"token is " + Harness.JENKINS_TOKEN + "\""));
        assertThat(h.fail("jobs.get", Map.of("job", "demo/freestyle-params")).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
    }

    @Test
    void agentTokenInJsonBodyIsWithheld() {
        jenkins.json("/api/json", "{\"jobs\":[{\"name\":\"demo\"}],\"description\":\"" + Harness.AGENT_TOKEN + "\"}");
        assertThat(h.fail("jobs.list", Map.of()).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
    }

    @Test
    void secretHiddenByJsonEscapesIsCaughtInTheResult() {
        StringBuilder escaped = new StringBuilder();
        for (char c : Harness.JENKINS_TOKEN.toCharArray()) {
            escaped.append(String.format("\\u%04x", (int) c));
        }
        jenkins.json(Fixtures.FREESTYLE_PATH + "/api/json", Fixtures.freestyle("demo/freestyle-params", "\"description\":\"" + escaped + "\""));
        assertThat(h.fail("jobs.get", Map.of("job", "demo/freestyle-params")).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
    }

    @Test
    @SuppressWarnings("unchecked")
    void testsDefaultToFailedCasesWithShortMessages() {
        OperationResult.JsonResult jr = h.jsonResult("tests.get", Map.of("job", "demo/pipeline-stages", "build", "lastFailedBuild"));
        Map<String, Object> r = (Map<String, Object>) jr.result();
        assertThat(r.get("summary")).isEqualTo(Map.of("total", 7L, "passed", 5L, "failed", 1L, "skipped", 1L, "durationMs", 124L));
        List<Map<String, Object>> cases = (List<Map<String, Object>>) r.get("cases");
        assertThat(cases).singleElement().satisfies(c -> {
            assertThat(c).containsEntry("name", "answerIs42").containsEntry("status", "REGRESSION").containsEntry("durationMs", 50L)
                    .doesNotContainKey("errorStackTrace");
            assertThat((String) c.get("errorDetails")).hasSize(TestsGetHandler.SHORT_MESSAGE);
        });
        assertThat(jr.truncated()).isTrue();
        assertThat(r).containsEntry("build", 2);
        assertThat(jenkins.requests()).filteredOn(rq -> rq.path().endsWith("testReport/api/json"))
                .singleElement().satisfies(rq -> assertThat(rq.query()).doesNotContain("errorStackTrace"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void testsWithDetailsAndStatusFilters() {
        Map<String, Object> r = h.json("tests.get", Map.of("job", "demo/pipeline-stages", "build", "2", "details", true));
        assertThat(((List<Map<String, Object>>) r.get("cases")).getFirst().get("errorStackTrace")).asString().contains("answerIs42");
        Map<String, Object> passed = h.json("tests.get", Map.of("job", "demo/pipeline-stages", "build", "2", "status", "passed"));
        assertThat((List<Map<String, Object>>) passed.get("cases")).extracting(c -> c.get("name")).containsExactly("addsNumbers", "a", "b");
        OperationResult.JsonResult all = h.jsonResult("tests.get", Map.of("job", "demo/pipeline-stages", "build", "2", "status", "all", "limit", 2));
        assertThat(all.pagination().total()).isEqualTo(5);
        assertThat(all.pagination().nextOffset()).isEqualTo(2);
    }

    @Test
    void missingTestReportIsUnsupportedAndMissingBuildIsNotFound() {
        assertThat(h.fail("tests.get", Map.of("job", "demo/freestyle-params", "build", "2")).code()).isEqualTo(ErrorCode.UNSUPPORTED_OBJECT);
        assertThat(h.fail("tests.get", Map.of("job", "demo/freestyle-params", "build", "9")).code()).isEqualTo(ErrorCode.NOT_FOUND);
    }

    @Test
    @SuppressWarnings("unchecked")
    void stagesList() {
        Map<String, Object> r = h.json("stages.list", Map.of("job", "demo/pipeline-stages", "build", "2"));
        assertThat(r).containsEntry("status", "FAILED").containsEntry("build", 2);
        List<Map<String, Object>> stages = (List<Map<String, Object>>) r.get("stages");
        assertThat(stages).extracting(s -> s.get("id")).containsExactly("6", "12", "23");
        assertThat(stages.get(1)).containsEntry("name", "Test").containsEntry("status", "FAILED").containsEntry("durationMs", 487L)
                .containsKey("startedAt").doesNotContainKey("error");
    }

    @Test
    void stagesOnFreestyleAreUnsupported() {
        assertThat(h.fail("stages.list", Map.of("job", "demo/freestyle-params", "build", "2")).code()).isEqualTo(ErrorCode.UNSUPPORTED_OBJECT);
        assertThat(h.fail("stages.log", Map.of("job", "demo/freestyle-params", "build", "2", "stage", "6")).code())
                .isEqualTo(ErrorCode.UNSUPPORTED_OBJECT);
    }

    @Test
    void stageLogIsAssembledFromFlowNodes() {
        Harness.Streamed s = h.stream("stages.log", Map.of("job", "demo/pipeline-stages", "build", "2", "stage", "12"));
        assertThat(s.text()).isEqualTo("+ stages-test.sh\nRunning tests...\nERROR: assertion failed: expected 42 but got 41\n");
        assertThat(s.header(GatewayHeaders.TRUNCATED)).isEqualTo("false");
        Harness.Streamed small = h.stream("stages.log", Map.of("job", "demo/pipeline-stages", "build", "2", "stage", "12", "maxBytes", 60));
        assertThat(small.text()).isEqualTo("ERROR: assertion failed: expected 42 but got 41\n");
        assertThat(small.header(GatewayHeaders.TRUNCATED)).isEqualTo("true");
    }

    @Test
    void stageMustBelongToTheBuild() {
        jenkins.json(PIPE + "/2/execution/node/99/wfapi/describe", "{\"id\":\"99\",\"stageFlowNodes\":[]}");
        assertThat(h.fail("stages.log", Map.of("job", "demo/pipeline-stages", "build", "2", "stage", "99")).code())
                .isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(h.fail("stages.log", Map.of("job", "demo/pipeline-stages", "build", "2", "stage", "13")).code())
                .isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(jenkins.requests()).noneMatch(r -> r.path().contains("/execution/node/99") || r.path().contains("/execution/node/13"));
    }

    @Test
    void secretInStageLogIsWithheld() {
        jenkins.json(PIPE + "/2/execution/node/14/wfapi/log", "{\"text\":\"pw " + Harness.JENKINS_TOKEN + "\\n\"}");
        assertThat(h.fail("stages.log", Map.of("job", "demo/pipeline-stages", "build", "2", "stage", "12")).code())
                .isEqualTo(ErrorCode.UPSTREAM_ERROR);
    }
}
