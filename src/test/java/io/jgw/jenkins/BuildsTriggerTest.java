package io.jgw.jenkins;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.AllowRule;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.Limits;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** builds.trigger: acceptance criterion 7, always asserting what reached Jenkins. */
class BuildsTriggerTest {

    private static final String P = Fixtures.FREESTYLE_PATH;
    private FakeJenkins jenkins;
    private Harness h;

    @BeforeEach
    void setUp() throws Exception {
        jenkins = Fixtures.freestyle(FakeJenkins.http());
        jenkins.on("POST", P + "/buildWithParameters", ex -> FakeJenkins.respond(ex, 201, null, "",
                "Location", "http://evil.example:1/queue/item/21/"));
        h = new Harness(jenkins.baseUrl());
    }

    @AfterEach
    void tearDown() {
        h.close();
        jenkins.close();
    }

    private static Map<String, Object> trigger(Map<String, Object> params) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("job", "demo/freestyle-params");
        m.put("parameters", params);
        return m;
    }

    private void assertRejected(Map<String, Object> params, ErrorCode code, String field) {
        GatewayException e = h.fail("builds.trigger", trigger(params));
        assertThat(e.code()).isEqualTo(code);
        assertThat(e.field()).isEqualTo(field);
        assertThat(jenkins.requests("POST")).as("no POST may reach Jenkins").isEmpty();
        assertThat(h.lastMutations.sent()).as("a refused trigger must not consume the hourly budget").isFalse();
    }

    @Test
    void unknownParameterIsRejected() {
        assertRejected(Map.of("BOGUS", "1"), ErrorCode.INVALID_ARGUMENT, "parameters.BOGUS");
    }

    @Test
    void unsupportedParameterTypesAreRejected() {
        assertRejected(Map.of("SECRET_PW", "x"), ErrorCode.UNSUPPORTED_OBJECT, "parameters.SECRET_PW");
        assertRejected(Map.of("DEPLOY_CREDENTIALS", "x"), ErrorCode.UNSUPPORTED_OBJECT, "parameters.DEPLOY_CREDENTIALS");
    }

    @Test
    void badChoiceAndBooleanAreRejected() {
        assertRejected(Map.of("TARGET", "nope"), ErrorCode.INVALID_ARGUMENT, "parameters.TARGET");
        assertRejected(Map.of("TARGET", "PROD"), ErrorCode.INVALID_ARGUMENT, "parameters.TARGET");
        assertRejected(Map.of("FLAG", "maybe"), ErrorCode.INVALID_ARGUMENT, "parameters.FLAG");
    }

    @Test
    void tooLongValueIsRejected() {
        // the core validator already caps at 4096; the handler re-checks against the same limit
        GatewayException e = h.fail("builds.trigger", trigger(Map.of("GREETING", "x".repeat(Limits.TRIGGER_PARAMETER_MAX_LENGTH + 1))));
        assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
        assertThat(jenkins.requests()).isEmpty();
    }

    @Test
    void constraintViolatedByPassedValue() {
        h.rules(new AllowRule("demo/**", true, true, false, Map.of("TARGET", List.of("dev", "staging")), ""));
        assertRejected(Map.of("TARGET", "prod"), ErrorCode.FORBIDDEN, "parameters.TARGET");
    }

    @Test
    void constraintViolatedByDefaultValue() {
        h.rules(new AllowRule("demo/**", true, true, false, Map.of("GREETING", List.of("hi", "hey")), ""));
        assertRejected(Map.of(), ErrorCode.FORBIDDEN, "parameters.GREETING");
        assertRejected(Map.of("TARGET", "dev"), ErrorCode.FORBIDDEN, "parameters.GREETING");
    }

    @Test
    void constraintOnMissingOrSecretParameterFailsClosed() {
        h.rules(new AllowRule("demo/**", true, true, false, Map.of("DOES_NOT_EXIST", List.of("a")), ""));
        assertRejected(Map.of(), ErrorCode.FORBIDDEN, "parameters.DOES_NOT_EXIST");
        h.rules(new AllowRule("demo/**", true, true, false, Map.of("SECRET_PW", List.of("default-secret-pw")), ""));
        assertRejected(Map.of(), ErrorCode.FORBIDDEN, "parameters.SECRET_PW");
    }

    @Test
    void notBuildableIsRejected() {
        jenkins.json(P + "/api/json", Fixtures.freestyle("demo/freestyle-params", "\"buildable\":false,\"disabled\":true"));
        assertRejected(Map.of(), ErrorCode.UNSUPPORTED_OBJECT, "job");
        jenkins.json(P + "/api/json", Fixtures.job("demo/freestyle-params",
                "org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject", "\"buildable\":true"));
        assertRejected(Map.of(), ErrorCode.UNSUPPORTED_OBJECT, "job");
    }

    @Test
    void choiceErrorDoesNotEchoTheChoices() {
        GatewayException e = h.fail("builds.trigger", trigger(Map.of("TARGET", "nope")));
        assertThat(e.getMessage() + " " + e.hint()).doesNotContain("staging").doesNotContain("prod").contains("jobs.get");
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void containerWithAnUnknownClassIsDetectedStructurally() {
        // a plugin folder type the gateway does not know by class: the "jobs" property gives it away
        jenkins.json(P + "/api/json", Fixtures.job("demo/freestyle-params", "com.example.CustomFolder",
                "\"buildable\":true,\"jobs\":[{\"name\":\"child\"}]"));
        assertRejected(Map.of(), ErrorCode.UNSUPPORTED_OBJECT, "job");
        jenkins.json(P + "/api/json", Fixtures.job("demo/freestyle-params", "com.example.CustomFolder",
                "\"buildable\":true,\"jobs\":[]"));
        assertRejected(Map.of(), ErrorCode.UNSUPPORTED_OBJECT, "job");
        // the probe is part of the single job request
        assertThat(jenkins.requests()).allSatisfy(r -> assertThat(r.query()).contains("jobs"));
    }

    @Test
    void parametersNamedLikeJenkinsRequestControlsAreRefused() {
        for (String name : List.of("delay", "token", "json", "Submit", "cause")) {
            jenkins.json(P + "/api/json", Fixtures.freestyle("demo/freestyle-params", """
                    "buildable":true,"property":[{"_class":"hudson.model.ParametersDefinitionProperty","parameterDefinitions":[
                     {"_class":"hudson.model.StringParameterDefinition","defaultParameterValue":{"value":"d"},"name":"%s","type":"StringParameterDefinition"}]}]"""
                    .formatted(name)));
            assertRejected(Map.of(name, "0sec"), ErrorCode.UNSUPPORTED_OBJECT, "parameters." + name);
            // also when the name only enters the form as a pinned (constrained) default
            h.rules(new AllowRule("demo/**", true, true, false, Map.of(name, List.of("d")), ""));
            assertRejected(Map.of(), ErrorCode.UNSUPPORTED_OBJECT, "parameters." + name);
            h.rules(AllowRule.of("demo/**", true, true, false));
        }
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void hostileCrumbFieldIsAnUpstreamErrorWithoutResend() {
        for (String field : List.of("Authorization", "Host", "Cookie", "Content-Length", "X-Forwarded-For", "Proxy-Authorization",
                "Sec-Fetch-Site", "Bad Header", "Jenkins-Crumb\r\nX-Evil: 1", "")) {
            jenkins.clearRequests();
            jenkins.json("/crumbIssuer/api/json", "{\"crumb\":\"abc123\",\"crumbRequestField\":\"" + field.replace("\r", "\\r")
                    .replace("\n", "\\n") + "\"}");
            jenkins.on("POST", P + "/buildWithParameters", ex ->
                    FakeJenkins.respond(ex, 403, "text/html", "<html>No valid crumb was included in the request</html>"));
            GatewayException e = h.fail("builds.trigger", trigger(Map.of()));
            assertThat(e.code()).as(field).isIn(ErrorCode.UPSTREAM_ERROR, ErrorCode.UPSTREAM_AUTH);
            assertThat(e.getMessage()).doesNotContain(field.isEmpty() ? "\u0000" : field);
            assertThat(jenkins.requests("POST")).as(field).hasSize(1); // never re-sent with the hostile header
        }
        // a crumb value with control characters is refused as well
        jenkins.clearRequests();
        jenkins.json("/crumbIssuer/api/json", "{\"crumb\":\"abc\\r\\nX-Evil: 1\",\"crumbRequestField\":\"Jenkins-Crumb\"}");
        assertThat(h.fail("builds.trigger", trigger(Map.of())).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
        assertThat(jenkins.requests("POST")).hasSize(1);
    }

    @Test
    void validTriggerPostsOnceAndParsesQueueIdFromHostileLocation() {
        h.rules(new AllowRule("demo/**", true, true, false, Map.of("TARGET", List.of("dev", "staging")), ""));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("GREETING", "hi there & more=1");
        params.put("FLAG", true);
        params.put("NOTES", "a\nb");
        Map<String, Object> r = h.json("builds.trigger", trigger(params));
        assertThat(r).containsEntry("outcome", "queued").containsEntry("queueId", 21L).containsEntry("build", null);
        assertThat(h.lastMutations.sent()).as("a sent trigger is charged").isTrue();
        List<FakeJenkins.Recorded> posts = jenkins.requests("POST");
        assertThat(posts).hasSize(1);
        FakeJenkins.Recorded post = posts.getFirst();
        assertThat(post.header("Content-Type")).startsWith("application/x-www-form-urlencoded");
        Map<String, String> form = form(post.bodyText());
        // the checked default of the constrained TARGET parameter is pinned explicitly
        assertThat(form).containsExactlyInAnyOrderEntriesOf(Map.of("GREETING", "hi there & more=1", "FLAG", "true",
                "NOTES", "a\nb", "TARGET", "dev"));
        assertThat(jenkins.requests()).noneMatch(rq -> rq.path().contains("queue")); // Location never followed
    }

    @Test
    void jobWithoutParametersUsesBuildEndpoint() {
        jenkins.json("/job/demo/job/plain/api/json", Fixtures.freestyle("demo/plain", "\"buildable\":true,\"property\":[{}]"));
        jenkins.on("POST", "/job/demo/job/plain/build", ex -> FakeJenkins.respond(ex, 201, null, "", "Location", "/queue/item/7/"));
        Map<String, Object> r = h.json("builds.trigger", Map.of("job", "demo/plain"));
        assertThat(r).containsEntry("queueId", 7L);
        assertThat(jenkins.requests("POST")).extracting(FakeJenkins.Recorded::path).containsExactly("/job/demo/job/plain/build");
        assertThat(jenkins.requests("POST").getFirst().body()).isEmpty();
    }

    @Test
    void timeoutAfterSendIsUnknownAndNeverRetried() {
        h.limits = Harness.limits(2, Limits.DEFAULT_LOG_CHUNK_BYTES, Limits.DEFAULT_LOG_SCAN_BYTES, Limits.DEFAULT_ARTIFACT_MAX_BYTES);
        jenkins.on("POST", P + "/buildWithParameters", ex -> {
            Thread.sleep(5000);
            FakeJenkins.respond(ex, 201, null, "", "Location", "/queue/item/9/");
        });
        Map<String, Object> r = h.json("builds.trigger", trigger(Map.of("GREETING", "x")));
        assertThat(r.get("outcome")).isEqualTo("unknown");
        assertThat(h.lastMutations.sent()).as("outcome unknown stays charged").isTrue();
        assertThat((String) r.get("hint")).contains("builds.list");
        assertThat(jenkins.requests("POST")).hasSize(1);
    }

    @Test
    void crumbIsFetchedAndPostRetriedOnceAfterCrumb403() {
        AtomicInteger calls = new AtomicInteger();
        jenkins.json("/crumbIssuer/api/json", "{\"crumb\":\"abc123\",\"crumbRequestField\":\"Jenkins-Crumb\"}");
        jenkins.on("POST", P + "/buildWithParameters", ex -> {
            if (calls.incrementAndGet() == 1 || ex.getRequestHeaders().getFirst("Jenkins-Crumb") == null) {
                FakeJenkins.respond(ex, 403, "text/html", "<html>No valid crumb was included in the request</html>");
            } else {
                FakeJenkins.respond(ex, 201, null, "", "Location", "/queue/item/33/");
            }
        });
        Map<String, Object> r = h.json("builds.trigger", trigger(Map.of()));
        assertThat(r).containsEntry("queueId", 33L);
        List<FakeJenkins.Recorded> posts = jenkins.requests("POST");
        assertThat(posts).hasSize(2);
        assertThat(posts.get(0).header("Jenkins-Crumb")).isNull();
        assertThat(posts.get(1).header("Jenkins-Crumb")).isEqualTo("abc123");
    }

    @Test
    void non_crumb403IsUpstreamAuthWithoutRetry() {
        jenkins.on("POST", P + "/buildWithParameters", ex -> FakeJenkins.respond(ex, 403, "text/html", "Access denied"));
        assertThat(h.fail("builds.trigger", trigger(Map.of())).code()).isEqualTo(ErrorCode.UPSTREAM_AUTH);
        assertThat(jenkins.requests("POST")).hasSize(1);
        assertThat(jenkins.requests()).noneMatch(r -> r.path().startsWith("/crumbIssuer"));
    }

    @Test
    void jobNotFoundIsNotCharged() {
        GatewayException e = h.fail("builds.trigger", Map.of("job", "demo/missing"));
        assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(jenkins.requests("POST")).isEmpty();
        assertThat(h.lastMutations.sent()).isFalse();
    }

    @Test
    void disabledJobConflictIsUnsupported() {
        jenkins.on("POST", P + "/buildWithParameters", ex -> FakeJenkins.respond(ex, 409, "text/html", "disabled"));
        assertThat(h.fail("builds.trigger", trigger(Map.of())).code()).isEqualTo(ErrorCode.UNSUPPORTED_OBJECT);
        assertThat(jenkins.requests("POST")).hasSize(1);
        assertThat(h.lastMutations.sent()).as("an error after the POST was sent stays charged").isTrue();
    }

    @Test
    void waitForStartPollsTheQueueItem() {
        AtomicInteger polls = new AtomicInteger();
        jenkins.on("GET", "/queue/item/21/api/json", ex -> FakeJenkins.respond(ex, 200, "application/json",
                polls.incrementAndGet() < 2
                        ? "{\"id\":21,\"why\":\"In the quiet period\",\"task\":{\"url\":\"http://x/job/demo/job/freestyle-params/\"}}"
                        : "{\"id\":21,\"cancelled\":false,\"executable\":{\"number\":5},\"task\":{\"url\":\"http://x/job/demo/job/freestyle-params/\"}}"));
        long t0 = System.nanoTime();
        Map<String, Object> r = h.json("builds.trigger", Map.of("job", "demo/freestyle-params", "waitForStartSeconds", 10));
        assertThat(r).containsEntry("outcome", "started").containsEntry("build", 5L).containsEntry("queueId", 21L);
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(6));
    }

    @Test
    void queueIdParsing() {
        assertThat(BuildsTriggerHandler.queueId("http://evil.example:1/queue/item/21/")).contains(21L);
        assertThat(BuildsTriggerHandler.queueId("/jenkins/queue/item/5")).contains(5L);
        assertThat(BuildsTriggerHandler.queueId("http://h/queue/item/5/../../job/x/")).isEmpty();
        assertThat(BuildsTriggerHandler.queueId("http://h/queue/item/abc/")).isEmpty();
        assertThat(BuildsTriggerHandler.queueId("http://h/queue/item/5/x")).isEmpty();
        assertThat(BuildsTriggerHandler.queueId("javascript:alert(1)")).isEmpty();
        assertThat(BuildsTriggerHandler.queueId(null)).isEmpty();
    }

    private static Map<String, String> form(String body) {
        Map<String, String> m = new LinkedHashMap<>();
        for (String pair : body.split("&")) {
            String[] kv = pair.split("=", 2);
            m.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8), URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
        }
        return m;
    }
}
