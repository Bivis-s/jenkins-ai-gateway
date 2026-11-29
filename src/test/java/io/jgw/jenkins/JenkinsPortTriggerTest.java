package io.jgw.jenkins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.core.CancellationToken;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JenkinsCall;
import io.jgw.core.JobName;
import io.jgw.core.Limits;
import io.jgw.core.MutationTracker;
import io.jgw.core.TriggerOutcome;
import io.jgw.core.TriggerParameters;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link JenkinsPortImpl#trigger} as used by batch launches (mode ALL_SUPPORTED): skips without any POST, refusals
 * without any POST, exactly one POST otherwise, never retried (AGENTS.md §2 invariant 7), always asserting what
 * reached the fake Jenkins.
 */
class JenkinsPortTriggerTest {

    private static final String CLEAN = "/job/demo/job/clean";
    private static final String CLEAN_DEF = Fixtures.freestyle("demo/clean", """
            "buildable":true,"property":[{"_class":"hudson.model.ParametersDefinitionProperty","parameterDefinitions":[
             {"_class":"hudson.model.StringParameterDefinition","defaultParameterValue":{"value":"hello"},"name":"GREETING","type":"StringParameterDefinition"},
             {"_class":"hudson.model.StringParameterDefinition","name":"EMPTY","type":"StringParameterDefinition"},
             {"_class":"hudson.model.BooleanParameterDefinition","defaultParameterValue":{"value":true},"name":"FLAG","type":"BooleanParameterDefinition"},
             {"_class":"hudson.model.ChoiceParameterDefinition","name":"TARGET","type":"ChoiceParameterDefinition","choices":["dev","prod"]}]}]""");

    private FakeJenkins jenkins;
    private JenkinsPortImpl port;
    private MutationTracker mutations;

    @BeforeEach
    void setUp() throws Exception {
        jenkins = Fixtures.freestyle(FakeJenkins.http());
        jenkins.json(CLEAN + "/api/json", CLEAN_DEF);
        jenkins.json("/job/demo/job/off/api/json", Fixtures.freestyle("demo/off", "\"buildable\":false"));
        jenkins.json("/job/demo/api/json", Fixtures.job("demo", "com.cloudbees.hudson.plugins.folder.Folder", "\"jobs\":[]"));
        jenkins.on("POST", CLEAN + "/buildWithParameters", ex -> FakeJenkins.respond(ex, 201, null, "",
                "Location", "http://elsewhere.example/queue/item/41/"));
        port = new JenkinsPortImpl(new JenkinsClientFactory());
        mutations = new MutationTracker();
    }

    @AfterEach
    void tearDown() {
        jenkins.close();
    }

    private JenkinsCall call(int timeoutSeconds) {
        Limits limits = Harness.limits(timeoutSeconds, Limits.DEFAULT_LOG_CHUNK_BYTES, Limits.DEFAULT_LOG_SCAN_BYTES,
                Limits.DEFAULT_ARTIFACT_MAX_BYTES);
        return new JenkinsCall(Harness.endpoint(jenkins.baseUrl(), null), limits, Harness.detector(),
                Instant.now().plus(Duration.ofSeconds(timeoutSeconds)), new CancellationToken(), mutations);
    }

    private TriggerOutcome trigger(String job, Map<String, String> values) {
        return port.trigger(call(10), JobName.parse(job, "job"), values, null, TriggerParameters.Mode.ALL_SUPPORTED,
                "runs[0].parameters.");
    }

    @Test
    void sendsEverySupportedValueInOnePost() {
        TriggerOutcome o = trigger("demo/clean", Map.of("TARGET", "prod"));
        assertThat(o).isInstanceOf(TriggerOutcome.Queued.class);
        assertThat(((TriggerOutcome.Queued) o).queueId()).isEqualTo(41L);
        assertThat(((TriggerOutcome.Queued) o).sent()).containsOnly(Map.entry("TARGET", "prod"),
                Map.entry("GREETING", "hello"), Map.entry("EMPTY", ""), Map.entry("FLAG", "true"));
        List<FakeJenkins.Recorded> posts = jenkins.requests("POST");
        assertThat(posts).hasSize(1);
        assertThat(posts.getFirst().bodyText()).contains("TARGET=prod").contains("GREETING=hello").contains("EMPTY=")
                .contains("FLAG=true");
        assertThat(mutations.sent()).isTrue();
    }

    @Test
    void skipsWithoutAnyPost() {
        assertThat(trigger("demo/off", Map.of())).isEqualTo(new TriggerOutcome.Skipped(TriggerOutcome.SkipReason.DISABLED));
        assertThat(trigger("demo/missing", Map.of())).isEqualTo(new TriggerOutcome.Skipped(TriggerOutcome.SkipReason.NOT_FOUND));
        assertThat(trigger("demo", Map.of())).isEqualTo(new TriggerOutcome.Skipped(TriggerOutcome.SkipReason.CONTAINER));
        // password and credentials parameters keep a job out of batches
        assertThat(trigger("demo/freestyle-params", Map.of()))
                .isEqualTo(new TriggerOutcome.Skipped(TriggerOutcome.SkipReason.UNSUPPORTED));
        assertThat(jenkins.requests("POST")).isEmpty();
        assertThat(mutations.sent()).isFalse();
    }

    @Test
    void refusedValuesSendNothing() {
        TriggerOutcome o = trigger("demo/clean", Map.of("TARGET", "staging"));
        assertThat(o).isInstanceOf(TriggerOutcome.Refused.class);
        GatewayException e = ((TriggerOutcome.Refused) o).error();
        assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
        assertThat(e.field()).isEqualTo("runs[0].parameters.TARGET");
        assertThat(e.getMessage()).doesNotContain("prod");
        assertThat(trigger("demo/clean", Map.of("NOPE", "1"))).isInstanceOf(TriggerOutcome.Refused.class);
        assertThat(trigger("demo/clean", Map.of("FLAG", "yes"))).isInstanceOf(TriggerOutcome.Refused.class);
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void timeoutAfterSendingIsUnknownAndNeverRetried() {
        jenkins.on("POST", CLEAN + "/buildWithParameters", ex -> {
            Thread.sleep(5000);
            FakeJenkins.respond(ex, 201, null, "", "Location", "/queue/item/9/");
        });
        TriggerOutcome o = port.trigger(call(2), JobName.parse("demo/clean", "job"), Map.of(), null,
                TriggerParameters.Mode.ALL_SUPPORTED, "");
        assertThat(o).isInstanceOf(TriggerOutcome.Unknown.class);
        assertThat(jenkins.requests("POST")).hasSize(1);
        assertThat(mutations.sent()).isTrue();
    }

    @Test
    void crumbChallengeIsAnsweredOnceThenQueued() {
        AtomicInteger n = new AtomicInteger();
        jenkins.json("/crumbIssuer/api/json", "{\"crumb\":\"abc123\",\"crumbRequestField\":\"Jenkins-Crumb\"}");
        jenkins.on("POST", CLEAN + "/buildWithParameters", ex -> {
            if (n.incrementAndGet() == 1) {
                FakeJenkins.respond(ex, 403, "text/html", "<html>No valid crumb was included in the request</html>");
            } else {
                FakeJenkins.respond(ex, 201, null, "", "Location", "/queue/item/5/");
            }
        });
        assertThat(trigger("demo/clean", Map.of())).isInstanceOf(TriggerOutcome.Queued.class);
        assertThat(jenkins.requests("POST")).hasSize(2);
    }

    @Test
    void jenkinsErrorAfterSendingIsFailedWithoutRetry() {
        jenkins.on("POST", CLEAN + "/buildWithParameters", ex -> FakeJenkins.respond(ex, 500, "text/plain", "boom"));
        TriggerOutcome o = trigger("demo/clean", Map.of());
        assertThat(o).isInstanceOf(TriggerOutcome.Failed.class);
        assertThat(((TriggerOutcome.Failed) o).error().getMessage()).doesNotContain(jenkins.baseUrl());
        assertThat(jenkins.requests("POST")).hasSize(1);
    }

    @Test
    void aCancelledCallSendsNothing() {
        JenkinsCall c = call(10);
        c.cancellation().cancel();
        assertThatThrownBy(() -> port.trigger(c, JobName.parse("demo/clean", "job"), Map.of(), null,
                TriggerParameters.Mode.ALL_SUPPORTED, "")).isInstanceOf(GatewayException.class)
                .extracting(e -> ((GatewayException) e).code()).isEqualTo(ErrorCode.VAULT_LOCKED);
        assertThat(jenkins.requests()).isEmpty();
    }
}
