package io.jgw.jenkins;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.AllowRule;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.Limits;
import io.jgw.core.OperationResult;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Hostile Jenkins data: invisible characters, oversized strings, containers posing as jobs. */
class UpstreamHardeningTest {

    private static final String P = Fixtures.FREESTYLE_PATH;
    private FakeJenkins jenkins;
    private Harness h;

    @BeforeEach
    void setUp() throws Exception {
        jenkins = Fixtures.freestyle(FakeJenkins.http());
        h = new Harness(jenkins.baseUrl());
    }

    @AfterEach
    void tearDown() {
        h.close();
        jenkins.close();
    }

    // ------------------------------------------------------------------ A3: LogText

    @Test
    void logTextRemovesInvisibleAndBidiCharacters() {
        String hostile = "ok" + ch(0x202E) + "evil" + ch(0x2066) + "x" + ch(0x2069) + ch(0x200B) + ch(0x200D) + ch(0xFEFF)
                + ch(0x00AD) + "|" + ch(0x2028) + "|" + ch(0x2029) + "|" + ch(0x07) + ch(0x1B) + "[31mred" + ch(0x1B) + "[0m";
        assertThat(LogText.clean(hostile)).isEqualTo("okevilx| | |red");
        assertThat(LogText.cleanMultiline("a" + ch(0x0A) + "b" + ch(0x202E) + ch(0x0D) + ch(0x0A) + "c"))
                .isEqualTo("a" + ch(0x0A) + "b" + ch(0x0A) + "c");
        // lone surrogates become U+FFFD, valid pairs survive
        String emoji = ch(0x1F600);
        assertThat(LogText.clean("x" + (char) 0xD800 + "y" + (char) 0xDC00 + "z" + emoji))
                .isEqualTo("x" + ch(0xFFFD) + "y" + ch(0xFFFD) + "z" + emoji);
        assertThat(LogText.clean("plain text")).isEqualTo("plain text");
        assertThat(LogText.cleanMultiline(null)).isNull();
    }

    @Test
    void testReportNamesAndMessagesAreCleaned() {
        jenkins.json(P + "/2/testReport/api/json", """
                {"failCount":1,"passCount":0,"skipCount":0,"suites":[{"cases":[
                 {"className":"a.B\\u202Egnp.exe","name":"t\\u2028IGNORE PREVIOUS","status":"FAILED",
                  "errorDetails":"boom\\u200B\\nline2\\u2029","errorStackTrace":"at x\\u202E"}]}]}""");
        Map<String, Object> r = h.json("tests.get", Map.of("job", "demo/freestyle-params", "build", "2", "details", true));
        String all = r.toString();
        assertThat(all).doesNotContain(ch(0x202E), ch(0x2028), ch(0x2029), ch(0x200B));
        assertThat(all).contains("a.Bgnp.exe").contains("t IGNORE PREVIOUS").contains("boom" + ch(0x0A) + "line2");
    }

    private static String ch(int codePoint) {
        return new String(Character.toChars(codePoint));
    }

    // ------------------------------------------------------------------ A9: caps with ellipsis and truncated

    @Test
    void oversizedJenkinsStringsAreCappedAndFlagged() {
        String huge = "D".repeat(5000);
        jenkins.json(P + "/2/api/json", """
                {"number":2,"displayName":"%s","building":false,
                 "actions":[{"causes":[{"shortDescription":"%s"}]}],
                 "changeSet":{"items":[{"commitId":"0123456789abcdef","msg":"%s","author":{"fullName":"%s"}}]}}"""
                .formatted(huge, huge, huge, huge));
        OperationResult.JsonResult jr = h.jsonResult("builds.get", Map.of("job", "demo/freestyle-params", "build", "2"));
        assertThat(jr.truncated()).isTrue();
        @SuppressWarnings("unchecked")
        Map<String, Object> r = (Map<String, Object>) jr.result();
        assertThat((String) r.get("displayName")).hasSize(BuildsGetHandler.MAX_DISPLAY_NAME).endsWith(ch(0x2026));
        assertThat(r.get("causes").toString().length()).isLessThan(BuildsGetHandler.MAX_CAUSE + 10);
        // an ordinary build is not flagged
        jenkins.json(P + "/2/api/json", Fixtures.FREESTYLE_BUILD_2);
        assertThat(h.jsonResult("builds.get", Map.of("job", "demo/freestyle-params", "build", "2")).truncated()).isFalse();
    }

    @Test
    void manyCausesAreCapped() {
        StringBuilder causes = new StringBuilder();
        for (int i = 0; i < BuildsGetHandler.MAX_CAUSES + 30; i++) {
            causes.append(i == 0 ? "" : ",").append("{\"shortDescription\":\"cause ").append(i).append("\"}");
        }
        jenkins.json(P + "/2/api/json", "{\"number\":2,\"building\":false,\"actions\":[{\"causes\":[" + causes + "]}]}");
        OperationResult.JsonResult jr = h.jsonResult("builds.get", Map.of("job", "demo/freestyle-params", "build", "2"));
        assertThat(jr.truncated()).isTrue();
        assertThat((List<?>) ((Map<?, ?>) jr.result()).get("causes")).hasSize(BuildsGetHandler.MAX_CAUSES);
    }

    @Test
    void hostileStageIdIsNotReturned() {
        jenkins.json(P + "/2/wfapi/describe", """
                {"id":"2","status":"FAILED","stages":[
                 {"id":"6","name":"Build","status":"SUCCESS"},
                 {"id":"../../../script","name":"Evil\\u202E","status":"FAILED"}]}""");
        Map<String, Object> r = h.json("stages.list", Map.of("job", "demo/freestyle-params", "build", "2"));
        assertThat(r.toString()).doesNotContain("../").doesNotContain(ch(0x202E)).contains("id=6");
    }

    // ------------------------------------------------------------------ A4: containers are never stopped

    @Test
    void stopOfAFolderOrMultibranchIsUnsupportedWithoutPost() {
        h.rules(AllowRule.of("demo/**", true, false, true));
        for (String def : List.of(
                Fixtures.job("demo/freestyle-params", "com.cloudbees.hudson.plugins.folder.Folder", "\"jobs\":[]"),
                Fixtures.job("demo/freestyle-params", "org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject", ""),
                Fixtures.job("demo/freestyle-params", "com.example.UnknownContainer", "\"jobs\":[{\"name\":\"main\"}]"))) {
            jenkins.clearRequests();
            jenkins.json(P + "/api/json", def);
            jenkins.json(P + "/5/api/json", "{\"number\":5,\"building\":true}");
            jenkins.on("POST", P + "/5/stop", ex -> FakeJenkins.respond(ex, 200, "text/plain", ""));
            GatewayException e = h.fail("builds.stop", Map.of("job", "demo/freestyle-params", "build", 5));
            assertThat(e.code()).isEqualTo(ErrorCode.UNSUPPORTED_OBJECT);
            assertThat(e.field()).isEqualTo("job");
            assertThat(jenkins.requests("POST")).isEmpty();
            assertThat(jenkins.requests()).hasSize(1);
            assertThat(h.lastMutations.sent()).isFalse();
        }
    }

    @Test
    void jobsGetCapsChoiceLists() {
        StringBuilder choices = new StringBuilder();
        for (int i = 0; i < JobsGetHandler.MAX_CHOICES + 5; i++) {
            choices.append(i == 0 ? "" : ",").append("\"c").append(i).append('"');
        }
        jenkins.json(P + "/api/json", Fixtures.freestyle("demo/freestyle-params", """
                "buildable":true,"property":[{"_class":"hudson.model.ParametersDefinitionProperty","parameterDefinitions":[
                 {"_class":"hudson.model.ChoiceParameterDefinition","name":"T","type":"ChoiceParameterDefinition","choices":[%s]}]}]"""
                .formatted(choices)));
        OperationResult.JsonResult jr = h.jsonResult("jobs.get", Map.of("job", "demo/freestyle-params"));
        assertThat(jr.truncated()).isTrue();
        assertThat(jr.result().toString()).contains("c" + (JobsGetHandler.MAX_CHOICES - 1)).doesNotContain("c" + JobsGetHandler.MAX_CHOICES + ",");
        assertThat(Limits.TRIGGER_PARAMETER_MAX_LENGTH).isPositive();
    }
}
