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
    private static final List<String> BATCH_IDS = List.of("batches.params", "batches.create", "batches.list",
            "batches.get", "batches.rerun", "batches.stop", "batches.download", "templates.list");

    @Test
    void containsTheFourteenSpecOperationsTheLocalOnesAndTheBatchOnes() {
        List<String> all = new java.util.ArrayList<>(SPEC_IDS);
        all.addAll(LOCAL_IDS);
        all.addAll(BATCH_IDS);
        assertThat(OperationCatalog.ids()).containsExactlyElementsOf(all);
        assertThat(OperationCatalog.LOCAL_OPERATION_IDS).containsExactlyInAnyOrderElementsOf(LOCAL_IDS);
        List<String> handled = new java.util.ArrayList<>(SPEC_IDS);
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
        assertRoute("artifacts.list", HttpMethod.GET, "/builds/artifacts");
        assertRoute("artifacts.download", HttpMethod.GET, "/builds/artifact");
        assertRoute("tests.get", HttpMethod.GET, "/builds/tests");
        assertRoute("stages.list", HttpMethod.GET, "/builds/stages");
        assertRoute("stages.log", HttpMethod.GET, "/builds/stage-log");
        assertRoute("me.get", HttpMethod.GET, "/me");
        assertRoute("me.journal", HttpMethod.GET, "/me/journal");
        assertRoute("batches.params", HttpMethod.GET, "/batches/params");
        assertRoute("batches.create", HttpMethod.POST, "/batches/create");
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
        assertThat(OperationCatalog.readOperationIds()).hasSize(19)
                .doesNotContain("batches.create", "batches.rerun", "batches.stop");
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
}
