package io.jgw.jenkins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.jgw.core.CancellationToken;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.IndexedJob;
import io.jgw.core.JenkinsCall;
import io.jgw.core.JobDefinition;
import io.jgw.core.JobIndex;
import io.jgw.core.JobItem;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.Limits;
import io.jgw.core.MutationTracker;
import io.jgw.core.ParamKind;
import io.jgw.core.SecretScanner;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The read methods of {@link JenkinsPortImpl} used by the admin UI job browser (decisions B3, H1). */
class JenkinsPortImplTest {

    private static final String ROOT = """
            {"_class":"hudson.model.Hudson","jobs":[
             {"_class":"com.cloudbees.hudson.plugins.folder.Folder","name":"team","fullName":"team","jobs":[{"name":"x"}]},
             {"_class":"org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject","name":"repo","fullName":"repo","jobs":[]},
             {"_class":"hudson.model.FreeStyleProject","name":"top","fullName":"top","color":"blue","buildable":true,
              "lastBuild":{"number":7,"result":"SUCCESS","building":false,"timestamp":1700000000000}},
             {"_class":"hudson.model.FreeStyleProject","name":"off","fullName":"off","color":"disabled","buildable":false},
             {"_class":"hudson.model.FreeStyleProject","name":"liar","fullName":"other/liar","color":"blue"},
             {"_class":"hudson.model.FreeStyleProject","name":"bad;name","fullName":"bad;name"},
             {"_class":"hudson.model.FreeStyleProject","name":"nofull"}]}""";
    private static final String TEAM = """
            {"_class":"com.cloudbees.hudson.plugins.folder.Folder","fullName":"team","jobs":[
             {"_class":"org.jenkinsci.plugins.workflow.job.WorkflowJob","name":"app","fullName":"team/app","color":"blue_anime",
              "buildable":true,"lastBuild":{"number":3,"result":null,"building":true},
              "property":[{"_class":"hudson.model.ParametersDefinitionProperty","parameterDefinitions":[
               {"_class":"hudson.model.StringParameterDefinition","defaultParameterValue":{"value":"main"},"name":"BRANCH","type":"StringParameterDefinition"},
               {"_class":"hudson.model.FileParameterDefinition","name":"UPLOAD","type":"FileParameterDefinition"}]}]},
             {"_class":"hudson.model.FreeStyleProject","name":"moved","fullName":"elsewhere/moved"}]}""";

    private FakeJenkins jenkins;
    private JenkinsClientFactory factory;
    private JenkinsPortImpl port;
    private CancellationToken cancellation;

    @BeforeEach
    void setUp() throws Exception {
        jenkins = FakeJenkins.http();
        jenkins.json("/api/json", ROOT);
        jenkins.json("/job/team/api/json", TEAM);
        jenkins.json("/job/top/api/json", """
                {"_class":"hudson.model.FreeStyleProject","fullName":"top","buildable":true}""");
        factory = new JenkinsClientFactory();
        port = new JenkinsPortImpl(factory);
        cancellation = new CancellationToken();
    }

    @AfterEach
    void tearDown() {
        factory.close();
        jenkins.close();
    }

    private JenkinsCall call() {
        return new JenkinsCall(Harness.endpoint(jenkins.baseUrl(), null), Limits.defaults(), Harness.detector(),
                Instant.now().plus(Duration.ofSeconds(20)), cancellation, new MutationTracker());
    }

    @Test
    void rootChildrenKeepOnlyItemsWhoseFullNameFitsAndClassifyThem() {
        List<JobItem> items = port.children(call(), Optional.empty());
        assertThat(items).extracting(i -> i.fullName().fullName()).containsExactly("team", "repo", "top", "off");
        assertThat(items).extracting(JobItem::kind)
                .containsExactly(JobKind.FOLDER, JobKind.MULTIBRANCH, JobKind.FREESTYLE, JobKind.FREESTYLE);
        JobItem top = items.get(2);
        assertThat(top.disabled()).isFalse();
        assertThat(top.lastBuild().number()).isEqualTo(7);
        assertThat(top.lastBuild().result()).isEqualTo("SUCCESS");
        assertThat(top.lastBuild().startedAt()).isEqualTo(Instant.ofEpochMilli(1700000000000L));
        assertThat(items.get(3).disabled()).isTrue();
        assertThat(items.get(0).lastBuild()).isNull();
        assertThat(jenkins.requests("POST")).isEmpty();
        assertThat(jenkins.requests()).hasSize(1).allMatch(r -> r.path().equals("/api/json"));
    }

    @Test
    void folderChildrenCarryParametersAndDropItemsFromElsewhere() {
        List<JobItem> items = port.children(call(), Optional.of(JobName.parse("team")));
        assertThat(items).hasSize(1);
        JobItem app = items.getFirst();
        assertThat(app.fullName().fullName()).isEqualTo("team/app");
        assertThat(app.kind()).isEqualTo(JobKind.PIPELINE);
        assertThat(app.lastBuild().building()).isTrue();
        assertThat(app.params()).extracting(p -> p.type()).containsExactly(ParamKind.STRING, ParamKind.FILE);
        assertThat(jenkins.requests()).allMatch(r -> r.path().equals("/job/team/api/json"));
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void aJobIsNotAFolderAndAMissingFolderIsNotFound() {
        GatewayException notFolder = catchThrowableOfType(GatewayException.class,
                () -> port.children(call(), Optional.of(JobName.parse("top"))));
        assertThat(notFolder.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
        assertThat(notFolder.field()).isEqualTo("folder");
        GatewayException missing = catchThrowableOfType(GatewayException.class,
                () -> port.children(call(), Optional.of(JobName.parse("nothing/here"))));
        assertThat(missing.code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(missing.getMessage()).doesNotContain("127.0.0.1").doesNotContain(Harness.JENKINS_TOKEN);
    }

    @Test
    void aFolderWhoseFullNameDiffersIsRefused() {
        jenkins.json("/job/team/api/json", TEAM.replace("\"fullName\":\"team\",\"jobs\"", "\"fullName\":\"spoof\",\"jobs\""));
        GatewayException e = catchThrowableOfType(GatewayException.class,
                () -> port.children(call(), Optional.of(JobName.parse("team"))));
        assertThat(e).isNotNull();
        assertThat(e.code()).isIn(ErrorCode.NOT_FOUND, ErrorCode.UPSTREAM_ERROR);
    }

    @Test
    void aBodyWithTheJenkinsTokenIsNeverReturned() {
        jenkins.json("/api/json", ROOT.replace("\"name\":\"top\"", "\"name\":\"top\",\"description\":\""
                + Harness.JENKINS_TOKEN + "\""));
        GatewayException e = catchThrowableOfType(GatewayException.class, () -> port.children(call(), Optional.empty()));
        assertThat(e.code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
        assertThat(e.getMessage()).doesNotContain(Harness.JENKINS_TOKEN);
        GatewayException i = catchThrowableOfType(GatewayException.class, () -> port.index(call()));
        assertThat(i.code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
    }

    @Test
    void indexWalksTheTreeAndChecksParents() {
        jenkins.json("/api/json", """
                {"jobs":[
                 {"_class":"com.cloudbees.hudson.plugins.folder.Folder","fullName":"team","jobs":[
                   {"_class":"hudson.model.FreeStyleProject","fullName":"team/app"},
                   {"_class":"hudson.model.FreeStyleProject","fullName":"other/injected"},
                   {"_class":"com.cloudbees.hudson.plugins.folder.Folder","fullName":"team/sub","jobs":[
                     {"_class":"org.jenkinsci.plugins.workflow.job.WorkflowJob","fullName":"team/sub/deep"}]}]},
                 {"_class":"hudson.model.FreeStyleProject","fullName":"bad;name"},
                 {"_class":"hudson.model.FreeStyleProject","fullName":"top"}]}""");
        JobIndex index = port.index(call());
        assertThat(index.items()).extracting(i -> i.fullName().fullName())
                .containsExactly("team", "team/app", "team/sub", "team/sub/deep", "top");
        assertThat(index.items()).extracting(IndexedJob::kind).containsExactly(JobKind.FOLDER, JobKind.FREESTYLE,
                JobKind.FOLDER, JobKind.PIPELINE, JobKind.FREESTYLE);
        assertThat(index.truncated()).isFalse();
        assertThat(jenkins.requests()).hasSize(1);
        assertThat(jenkins.requests().getFirst().query()).contains("tree=");
    }

    @Test
    void indexMarksTruncationAtTheDepthAndTheLevelLimit() {
        // a folder at the deepest requested level: its children were not requested
        jenkins.json("/api/json", nested(JenkinsPortImpl.INDEX_DEPTH));
        JobIndex deep = port.index(call());
        assertThat(deep.items()).hasSize(JenkinsPortImpl.INDEX_DEPTH);
        assertThat(deep.truncated()).isTrue();

        String many = IntStream.range(0, JenkinsPortImpl.INDEX_PER_LEVEL)
                .mapToObj(i -> "{\"_class\":\"hudson.model.FreeStyleProject\",\"fullName\":\"job-" + i + "\"}")
                .collect(Collectors.joining(",", "{\"jobs\":[", "]}"));
        jenkins.json("/api/json", many);
        JobIndex wide = port.index(call());
        assertThat(wide.items()).hasSize(JenkinsPortImpl.INDEX_PER_LEVEL);
        assertThat(wide.truncated()).isTrue();

        jenkins.json("/api/json", nested(2));
        assertThat(port.index(call()).truncated()).isFalse();
    }

    /** {@code depth} nested folders f1/f2/..., the deepest one empty. */
    private static String nested(int depth) {
        String inner = "[]";
        for (int level = depth; level >= 1; level--) {
            StringBuilder name = new StringBuilder();
            for (int i = 1; i <= level; i++) {
                name.append(i == 1 ? "" : "/").append("f").append(i);
            }
            inner = "[{\"_class\":\"com.cloudbees.hudson.plugins.folder.Folder\",\"fullName\":\"" + name
                    + "\",\"jobs\":" + inner + "}]";
        }
        return "{\"jobs\":" + inner + "}";
    }

    @Test
    void definitionIsEmptyForAMissingJobAndNotBuildableForAContainer() {
        assertThat(port.definition(call(), JobName.parse("missing/job"))).isEmpty();
        Optional<JobDefinition> top = port.definition(call(), JobName.parse("top"));
        assertThat(top).isPresent();
        assertThat(top.get().buildable()).isTrue();
        assertThat(top.get().kind()).isEqualTo(JobKind.FREESTYLE);
        Optional<JobDefinition> team = port.definition(call(), JobName.parse("team"));
        assertThat(team.get().buildable()).isFalse();
        assertThat(team.get().kind().isContainer()).isTrue();
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void aCancelledCallSendsNothing() {
        cancellation.cancel();
        assertThatThrownBy(() -> port.children(call(), Optional.empty())).isInstanceOf(GatewayException.class);
        assertThat(jenkins.requests()).isEmpty();
    }

    @Test
    void downloadMethodsOfAnUnknownBuildAreNotFoundAndSendNoPost() {
        // implemented for batch archives (decisions D8, D9); covered in detail by JenkinsPortDownloadTest
        assertThat(port.artifacts(call(), JobName.parse("top"), 1)).isEmpty();
        assertThatThrownBy(() -> port.openArtifact(call(), JobName.parse("top"), 1, "a.txt"))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND));
        assertThatThrownBy(() -> port.openConsole(call(), JobName.parse("top"), 1))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND));
        assertThat(jenkins.requests("POST")).isEmpty();
        assertThat(jenkins.requests()).noneMatch(r -> r.path().contains("/artifact/"));
    }

    @Test
    void aSecretScannerWithoutLiteralsStillReadsNormally() {
        JenkinsCall c = new JenkinsCall(Harness.endpoint(jenkins.baseUrl(), null), Limits.defaults(), SecretScanner.none(),
                Instant.now().plusSeconds(20), cancellation, new MutationTracker());
        assertThat(port.children(c, Optional.empty())).isNotEmpty();
    }
}
