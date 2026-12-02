package io.jgw.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class OperationCatalogTest {

    private static final List<String> SPEC_IDS = List.of("jobs.list", "jobs.get", "jobs.resolve", "builds.list",
            "builds.get", "builds.trigger", "builds.stop", "queue.get", "logs.get", "artifacts.list",
            "artifacts.download", "tests.get", "stages.list", "stages.log");
    /** Added by decision C18 (user request): answered by the gateway itself, without Jenkins. */
    private static final List<String> LOCAL_IDS = List.of("me.get", "me.journal");
    /** Added by decision C20 (user request): batch operations, executed by handlers of the batch package. */
    private static final List<String> BATCH_IDS = List.of("batches.params", "batches.create", "batches.draft",
            "batches.list", "batches.get", "batches.rerun", "batches.stop", "batches.download", "templates.list");
    /** Added by decision C26 (maintainer decision): a draft for the user, nothing sent; listed after batches.create. */
    private static final String BATCHES_DRAFT = "batches.draft";
    /** Added by decision D11 (maintainer decision): the complete log of one build; listed right after logs.get. */
    private static final String LOGS_DOWNLOAD = "logs.download";

    /** {@link #SPEC_IDS} with {@link #LOGS_DOWNLOAD} after logs.get, as the catalog orders them. */
    private static List<String> jenkinsIds() {
        List<String> ids = new java.util.ArrayList<>(SPEC_IDS);
        ids.add(ids.indexOf("logs.get") + 1, LOGS_DOWNLOAD);
        return ids;
    }

    @Test
    void containsTheFourteenSpecOperationsTheLocalOnesAndTheBatchOnes() {
        List<String> all = jenkinsIds();
        all.addAll(LOCAL_IDS);
        all.addAll(BATCH_IDS);
        assertThat(OperationCatalog.ids()).containsExactlyElementsOf(all);
        assertThat(OperationCatalog.LOCAL_OPERATION_IDS).containsExactlyInAnyOrderElementsOf(LOCAL_IDS);
        List<String> handled = jenkinsIds();
        handled.addAll(BATCH_IDS);
        assertThat(OperationCatalog.handlerOperationIds()).containsExactlyElementsOf(handled);
        for (String id : BATCH_IDS) {
            assertThat(OperationCatalog.get(id).jobParam()).as(id).isNull();
        }
        for (String id : LOCAL_IDS) {
            OperationDescriptor d = OperationCatalog.get(id);
            assertThat(d.riskClass()).as(id).isEqualTo(RiskClass.READ);
            assertThat(d.jobParam()).as(id).isNull();
            assertThat(d.isMutating()).as(id).isFalse();
        }
    }

    @Test
    void routesMatchSpec() {
        assertRoute("jobs.list", HttpMethod.GET, "/jobs");
        assertRoute("jobs.get", HttpMethod.GET, "/jobs/describe");
        assertRoute("jobs.resolve", HttpMethod.GET, "/jobs/resolve");
        assertRoute("builds.list", HttpMethod.GET, "/builds");
        assertRoute("builds.get", HttpMethod.GET, "/builds/describe");
        assertRoute("builds.trigger", HttpMethod.POST, "/builds/trigger");
        assertRoute("builds.stop", HttpMethod.POST, "/builds/stop");
        assertRoute("queue.get", HttpMethod.GET, "/queue");
        assertRoute("logs.get", HttpMethod.GET, "/builds/log");
        assertRoute("logs.download", HttpMethod.GET, "/builds/log-file");
        assertRoute("artifacts.list", HttpMethod.GET, "/builds/artifacts");
        assertRoute("artifacts.download", HttpMethod.GET, "/builds/artifact");
        assertRoute("tests.get", HttpMethod.GET, "/builds/tests");
        assertRoute("stages.list", HttpMethod.GET, "/builds/stages");
        assertRoute("stages.log", HttpMethod.GET, "/builds/stage-log");
        assertRoute("me.get", HttpMethod.GET, "/me");
        assertRoute("me.journal", HttpMethod.GET, "/me/journal");
        assertRoute("batches.params", HttpMethod.GET, "/batches/params");
        assertRoute("batches.create", HttpMethod.POST, "/batches/create");
        assertRoute("batches.draft", HttpMethod.POST, "/batches/draft");
        assertRoute("batches.list", HttpMethod.GET, "/batches");
        assertRoute("batches.get", HttpMethod.GET, "/batches/describe");
        assertRoute("batches.rerun", HttpMethod.POST, "/batches/rerun");
        assertRoute("batches.stop", HttpMethod.POST, "/batches/stop");
        assertRoute("batches.download", HttpMethod.GET, "/batches/archive");
        assertRoute("templates.list", HttpMethod.GET, "/templates");
    }

    private static void assertRoute(String id, HttpMethod method, String path) {
        OperationDescriptor d = OperationCatalog.get(id);
        assertThat(d.method()).isEqualTo(method);
        assertThat(d.path()).isEqualTo(path);
        assertThat(OperationCatalog.find(method, path)).contains(d);
        assertThat(OperationCatalog.find(method, "/api/v1" + path)).contains(d);
    }

    @Test
    void routesAreUniqueAndLookupIsExact() {
        Set<String> routes = new HashSet<>();
        for (OperationDescriptor d : OperationCatalog.all()) {
            assertThat(routes.add(d.method() + " " + d.path())).isTrue();
        }
        assertThat(OperationCatalog.find(HttpMethod.POST, "/jobs")).isEmpty();
        assertThat(OperationCatalog.find(HttpMethod.GET, "/jobs/")).isEmpty();
        assertThat(OperationCatalog.find(HttpMethod.GET, "/JOBS")).isEmpty();
        assertThat(OperationCatalog.find(HttpMethod.GET, "/api/v1/help")).isEmpty();
        assertThat(OperationCatalog.find("nope")).isEmpty();
    }

    @Test
    void onlyTriggerStopAndTheBatchLaunchesAndStopsMutate() {
        assertThat(OperationCatalog.all().stream().filter(OperationDescriptor::isMutating).map(OperationDescriptor::id))
                .containsExactly("builds.trigger", "builds.stop", "batches.create", "batches.rerun", "batches.stop");
        assertThat(OperationCatalog.get("builds.trigger").requiredPermission()).isEqualTo(Permission.TRIGGER);
        assertThat(OperationCatalog.get("builds.stop").requiredPermission()).isEqualTo(Permission.STOP);
        assertThat(OperationCatalog.get("batches.create").requiredPermission()).isEqualTo(Permission.TRIGGER);
        assertThat(OperationCatalog.get("batches.rerun").requiredPermission()).isEqualTo(Permission.TRIGGER);
        assertThat(OperationCatalog.get("batches.stop").requiredPermission()).isEqualTo(Permission.STOP);
        assertThat(OperationCatalog.all().stream().filter(d -> d.riskClass() == RiskClass.READ).map(OperationDescriptor::id))
                .hasSize(21).contains(LOGS_DOWNLOAD, BATCHES_DRAFT)
                .doesNotContain("batches.create", "batches.rerun", "batches.stop");
        // every mutating operation is POST; GET is never mutating (the reverse does not hold since C26)
        for (OperationDescriptor d : OperationCatalog.all()) {
            if (d.isMutating()) {
                assertThat(d.method()).as(d.id()).isEqualTo(HttpMethod.POST);
            }
            assertThat(d.takesJsonBody()).as(d.id()).isEqualTo(d.method() == HttpMethod.POST);
        }
        assertThat(OperationCatalog.all().stream().filter(d -> !d.isMutating() && d.takesJsonBody())
                .map(OperationDescriptor::id)).as("the only READ operation with a JSON body").containsExactly(BATCHES_DRAFT);
    }

    @Test
    void everyOperationIsFullyDocumented() {
        for (OperationDescriptor d : OperationCatalog.all()) {
            assertThat(d.summary()).as(d.id()).isNotBlank().hasSizeLessThanOrEqualTo(60).doesNotEndWith(".");
            assertThat(d.description()).as(d.id()).hasSizeGreaterThan(80);
            assertThat(d.response()).as(d.id()).isNotBlank();
            assertThat(d.examples()).as(d.id()).isNotEmpty().hasSizeLessThanOrEqualTo(3);
            assertThat(d.tips()).as(d.id()).isNotEmpty();
            for (String ex : d.examples()) {
                assertThat(ex).as(d.id()).startsWith("curl ")
                        .contains("Authorization: Bearer $JENKINS_GATEWAY_TOKEN")
                        .contains(OperationCatalog.BASE_URL + d.path());
                if (d.method() == HttpMethod.POST) {
                    assertThat(ex).contains("Content-Type: application/json");
                }
            }
            for (ParamSpec p : d.params()) {
                assertThat(p.description()).as(d.id() + "." + p.name()).isNotBlank();
            }
        }
    }

    @Test
    void helpConventionsFitTheIndexBudget() {
        assertThat(OperationCatalog.HELP_CONVENTIONS).hasSizeBetween(5, 8);
        int indexLines = OperationCatalog.HELP_CONVENTIONS.size() + 1 + OperationCatalog.all().size() + 4;
        assertThat(indexLines).isLessThanOrEqualTo(60);
    }

    @Test
    void jobScopedOperationsDeclareTheirJobParam() {
        for (OperationDescriptor d : OperationCatalog.all()) {
            boolean selfChecked = Set.of("jobs.list", "jobs.resolve", "queue.get", "me.get", "me.journal")
                    .contains(d.id()) || BATCH_IDS.contains(d.id());
            assertThat(d.jobParam() == null).as(d.id()).isEqualTo(selfChecked);
        }
    }

    @Test
    void timeBudgetIncludesWaits() {
        Limits limits = Limits.defaults();
        OperationDescriptor get = OperationCatalog.get("builds.get");
        ValidatedParams p = ParamValidator.validateQuery(get,
                java.util.Map.of("job", List.of("a"), "waitSeconds", List.of("90")));
        assertThat(get.timeBudget(p, limits)).hasSeconds(120);
        OperationDescriptor dl = OperationCatalog.get("artifacts.download");
        ValidatedParams q = ParamValidator.validateQuery(dl, java.util.Map.of("job", List.of("a"), "path", List.of("x")));
        assertThat(dl.timeBudget(q, limits)).hasMinutes(10);
        OperationDescriptor archive = OperationCatalog.get("batches.download");
        ValidatedParams a = ParamValidator.validateQuery(archive, java.util.Map.of("batch", List.of("1")));
        assertThat(archive.timeBudget(a, limits)).isEqualTo(limits.archiveDownloadTimeout());
        assertThat(archive.isDownload()).isTrue();
        assertThat(dl.isDownload()).isTrue();
        assertThat(get.isDownload()).isFalse();
        OperationDescriptor wait = OperationCatalog.get("batches.get");
        ValidatedParams w = ParamValidator.validateQuery(wait, java.util.Map.of("batch", List.of("1"),
                "waitSeconds", List.of("90")));
        assertThat(wait.timeBudget(w, limits)).hasSeconds(120);
    }

    /** Decision D11: a READ download with the parameters of logs.get, bounded like artifacts.download. */
    @Test
    void logsDownloadIsAReadDownloadOfOneBuild() {
        Limits limits = Limits.defaults();
        OperationDescriptor d = OperationCatalog.get(LOGS_DOWNLOAD);
        assertThat(d.riskClass()).isEqualTo(RiskClass.READ);
        assertThat(d.method()).isEqualTo(HttpMethod.GET);
        assertThat(d.requiredPermission()).isEqualTo(Permission.READ);
        assertThat(d.jobParam()).isEqualTo("job");
        assertThat(d.responseKind()).isEqualTo(OperationDescriptor.ResponseKind.BINARY);
        assertThat(d.isDownload()).isTrue();
        assertThat(d.params()).extracting(ParamSpec::name).containsExactly("job", "build");
        assertThat(d.params()).isEqualTo(OperationCatalog.get("logs.get").params().subList(0, 2));
        ValidatedParams p = ParamValidator.validateQuery(d, java.util.Map.of("job", List.of("a")));
        assertThat(d.timeBudget(p, limits)).isEqualTo(limits.artifactDownloadTimeout());
        assertThat(p.build("build")).contains(BuildRef.ofAlias(BuildRef.Alias.lastBuild));
        assertThat(d.errors()).contains(ErrorCode.LIMIT_EXCEEDED, ErrorCode.NOT_FOUND, ErrorCode.INVALID_ARGUMENT);
        // the agent hints point both ways (the catalog is the only place for operation text)
        assertThat(String.join(" ", d.tips())).contains("logs.get").contains("grep").contains("batches.download");
        assertThat(d.description()).contains("raw").contains("untrusted").contains("artifact size limit")
                .contains("artifact download time limit").contains("running build");
        assertThat(String.join(" ", OperationCatalog.get("logs.get").tips())).contains("logs.download")
                .contains("batches.download");
        // a new operation starts disabled
        assertThat(PolicySnapshot.initial().isEnabled(LOGS_DOWNLOAD)).isFalse();
    }

    /**
     * Decision C26: a READ operation (by the maintainer's decision: nothing that changes Jenkins is sent) that is POST
     * with a JSON body, with the parameters of batches.create except waitForStartSeconds, read right only.
     */
    @Test
    void batchesDraftIsAReadOperationWithAJsonBody() {
        OperationDescriptor d = OperationCatalog.get(BATCHES_DRAFT);
        OperationDescriptor create = OperationCatalog.get("batches.create");
        assertThat(d.riskClass()).isEqualTo(RiskClass.READ);
        assertThat(d.isMutating()).isFalse();
        assertThat(d.method()).isEqualTo(HttpMethod.POST);
        assertThat(d.takesJsonBody()).isTrue();
        assertThat(d.requiredPermission()).isEqualTo(Permission.READ);
        assertThat(d.jobParam()).isNull();
        assertThat(d.waitParam()).isNull();
        assertThat(d.isDownload()).isFalse();
        assertThat(d.params()).extracting(ParamSpec::name).containsExactly("name", "runs", "template", "delaySeconds");
        for (ParamSpec p : d.params()) {
            assertThat(p).as(p.name()).isEqualTo(create.param(p.name()).orElseThrow());
        }
        assertThat(d.param("waitForStartSeconds")).isEmpty();
        assertThat(d.errors()).contains(ErrorCode.LIMIT_EXCEEDED, ErrorCode.NOT_FOUND, ErrorCode.INVALID_ARGUMENT,
                ErrorCode.UNSUPPORTED_OBJECT);
        assertThat(d.timeBudget(ParamValidator.validateJson(d, java.util.Map.of("template", 1)), Limits.defaults()))
                .isEqualTo(Limits.defaults().operationTimeout());
        // when to use it, that nothing is sent, that the user launches it, the per-token limit
        assertThat(d.description()).contains("Nothing is sent to").contains("batches.create is disabled")
                .contains("gateway UI").contains("draftsPerToken").contains("'read' right on every job")
                .contains("The hourly trigger limit is not used");
        assertThat(String.join(" ", d.tips())).contains("draftsPerToken").contains("gateway UI");
        assertThat(String.join(" ", create.tips())).contains("batches.draft");
        // the cross-field check of batches.create applies, naming this operation
        assertThat(org.assertj.core.api.Assertions.catchThrowableOfType(GatewayException.class,
                () -> ParamValidator.validateJson(d, java.util.Map.of())).field()).isEqualTo("runs");
        GatewayException runKey = org.assertj.core.api.Assertions.catchThrowableOfType(GatewayException.class,
                () -> ParamValidator.validateJson(d, java.util.Map.of("runs", List.of(java.util.Map.of("job", "a", "run", 1)))));
        assertThat(runKey.field()).isEqualTo("runs[0].run");
        assertThat(runKey.getMessage()).contains("batches.draft");
        // a new operation starts disabled
        assertThat(PolicySnapshot.initial().isEnabled(BATCHES_DRAFT)).isFalse();
    }

    /** Decision C26: the risk class and the HTTP method are independent, except that MUTATE is always POST. */
    @Test
    void aReadOperationMayBePostButAMutatingOneMayNotBeGet() {
        OperationDescriptor readPost = new OperationDescriptor("x.y", HttpMethod.POST, "/x", RiskClass.READ, "s", "d",
                List.of(ParamSpec.builder("o", ParamType.OBJECT).description("o").build()), "r", List.of(), List.of(),
                List.of(), OperationDescriptor.ResponseKind.JSON, null, Permission.READ, null, null);
        assertThat(readPost.isMutating()).isFalse();
        assertThat(readPost.takesJsonBody()).isTrue();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new OperationDescriptor("x.z", HttpMethod.GET, "/x",
                        RiskClass.MUTATE, "s", "d", List.of(), "r", List.of(), List.of(), List.of(),
                        OperationDescriptor.ResponseKind.JSON, null, Permission.TRIGGER, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("MUTATE operations use POST");
    }

    /** Decision H12: a saved template is never changed, only cloned and deleted. */
    @Test
    void templatesListSaysTemplatesAreCreatedAndDeletedInTheUi() {
        assertThat(OperationCatalog.get("templates.list").description())
                .contains("Templates are created and deleted only in the gateway UI.")
                .doesNotContain("changed");
    }
}
