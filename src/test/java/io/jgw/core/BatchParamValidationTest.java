package io.jgw.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

/** Parameter validation of the batch operations: run lists, repeatable query parameters and the operation checks. */
class BatchParamValidationTest {

    private static final OperationDescriptor CREATE = OperationCatalog.get("batches.create");
    private static final OperationDescriptor RERUN = OperationCatalog.get("batches.rerun");
    private static final OperationDescriptor PARAMS = OperationCatalog.get("batches.params");
    private static final OperationDescriptor DOWNLOAD = OperationCatalog.get("batches.download");

    private static Map<String, List<String>> q(String... kv) {
        Map<String, List<String>> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.computeIfAbsent(kv[i], k -> new ArrayList<>()).add(kv[i + 1]);
        }
        return m;
    }

    private static void invalid(String field, ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(GatewayException.class, e -> {
            assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
            assertThat(e.field()).isEqualTo(field);
        });
    }

    private static Map<String, Object> run(Object job, Map<String, ?> parameters) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (job != null) {
            m.put("job", job);
        }
        if (parameters != null) {
            m.put("parameters", parameters);
        }
        return m;
    }

    @Test
    void runListsAreParsedInOrder() {
        ValidatedParams p = ParamValidator.validateJson(CREATE, Map.of("runs", List.of(
                run("team/app", Map.of("ENV", "dev")), run("team/lib", null))));
        List<RunSpec> runs = p.runs("runs");
        assertThat(runs).hasSize(2);
        assertThat(runs.get(0).job()).contains(JobName.parse("team/app"));
        assertThat(runs.get(0).parameters()).containsEntry("ENV", "dev");
        assertThat(runs.get(1).parameters()).isEmpty();
        assertThat(runs.get(0).toString()).doesNotContain("dev");
        assertThat(ParamValidator.validateJson(CREATE, Map.of("template", 3)).runs("runs")).isEmpty();
    }

    @Test
    void malformedRunListsAreRejectedWithTheExactField() {
        invalid("runs", () -> ParamValidator.validateJson(CREATE, Map.of("runs", "team/app")));
        invalid("runs[0]", () -> ParamValidator.validateJson(CREATE, Map.of("runs", List.of("team/app"))));
        invalid("runs[0]", () -> ParamValidator.validateJson(CREATE, Map.of("runs", List.of(
                Map.of("job", "team/app", "url", "http://evil.example/")))));
        invalid("runs[0].job", () -> ParamValidator.validateJson(CREATE, Map.of("runs", List.of(Map.of("job", 5)))));
        invalid("runs[1].job", () -> ParamValidator.validateJson(CREATE, Map.of("runs", List.of(
                run("team/app", null), run("../etc", null)))));
        invalid("runs[0].parameters", () -> ParamValidator.validateJson(CREATE, Map.of("runs", List.of(
                Map.of("job", "team/app", "parameters", List.of("x"))))));
        invalid("runs[0].parameters.ENV", () -> ParamValidator.validateJson(CREATE, Map.of("runs", List.of(
                run("team/app", Map.of("ENV", Map.of("nested", "x")))))));
        List<Object> tooMany = new ArrayList<>();
        for (int i = 0; i <= ParamValidator.DEFAULT_RUN_LIST_MAX_ENTRIES; i++) {
            tooMany.add(run("team/app", null));
        }
        invalid("runs", () -> ParamValidator.validateJson(CREATE, Map.of("runs", tooMany)));
    }

    @Test
    void createNeedsExactlyOneSourceOfJobs() {
        invalid("runs", () -> ParamValidator.validateJson(CREATE, Map.of()));
        invalid("runs", () -> ParamValidator.validateJson(CREATE, Map.of("runs", List.of())));
        invalid("runs[0].job", () -> ParamValidator.validateJson(CREATE, Map.of("runs", List.of(
                run(null, Map.of("A", "b"))))));
        invalid("runs[0].job", () -> ParamValidator.validateJson(CREATE, Map.of("template", 2, "runs", List.of(
                run("team/app", null)))));
        invalid("runs[0].run", () -> ParamValidator.validateJson(CREATE, Map.of("runs", List.of(
                Map.of("job", "team/app", "run", 1)))));
        invalid("name", () -> ParamValidator.validateJson(CREATE, Map.of("template", 2,
                "name", "x".repeat(OperationCatalog.BATCH_NAME_MAX_LENGTH + 1))));
        invalid("waitForStartSeconds", () -> ParamValidator.validateJson(CREATE, Map.of("template", 2,
                "waitForStartSeconds", 61)));
    }

    @Test
    void rerunChecksScopeRunAndOverrides() {
        assertThat(ParamValidator.validateJson(RERUN, Map.of("batch", 4, "scope", "failed")).bool("acceptChanges"))
                .isFalse();
        invalid("run", () -> ParamValidator.validateJson(RERUN, Map.of("batch", 4, "scope", "run")));
        invalid("run", () -> ParamValidator.validateJson(RERUN, Map.of("batch", 4, "scope", "all", "run", 1)));
        invalid("scope", () -> ParamValidator.validateJson(RERUN, Map.of("batch", 4, "scope", "some")));
        invalid("parameters", () -> ParamValidator.validateJson(RERUN, Map.of("batch", 4, "scope", "all",
                "parameters", List.of(Map.of("run", 1, "parameters", Map.of("A", "b"))))));
        invalid("parameters[0].run", () -> ParamValidator.validateJson(RERUN, Map.of("batch", 4, "scope", "all",
                "acceptChanges", true, "parameters", List.of(Map.of("parameters", Map.of("A", "b"))))));
        invalid("parameters[0].job", () -> ParamValidator.validateJson(RERUN, Map.of("batch", 4, "scope", "all",
                "acceptChanges", true, "parameters", List.of(Map.of("run", 1, "job", "team/app")))));
        invalid("parameters[0].run", () -> ParamValidator.validateJson(RERUN, Map.of("batch", 4, "scope", "all",
                "acceptChanges", true, "parameters", List.of(Map.of("run", Limits.MAX_MAX_BATCH_RUNS + 1)))));
        ValidatedParams ok = ParamValidator.validateJson(RERUN, Map.of("batch", 4, "scope", "run", "run", 2,
                "acceptChanges", true, "parameters", List.of(Map.of("run", 2, "parameters", Map.of("A", "b")))));
        assertThat(ok.runs("parameters").getFirst().run()).hasValue(2);
    }

    @Test
    void repeatableQueryParametersCollectValuesUpToTheirMaximum() {
        ValidatedParams p = ParamValidator.validateQuery(PARAMS, q("job", "team/app", "job", "", "job", "team/app"));
        assertThat(p.<JobName>list("job")).containsExactly(JobName.parse("team/app"), JobName.parse("team/app"));
        invalid("job", () -> ParamValidator.validateQuery(PARAMS, q()));
        invalid("job", () -> ParamValidator.validateQuery(PARAMS, q("job", "")));
        invalid("job", () -> ParamValidator.validateQuery(PARAMS, q("job", "team/../x")));
        String[] many = new String[(Limits.MAX_MAX_BATCH_RUNS + 1) * 2];
        for (int i = 0; i < many.length; i += 2) {
            many[i] = "job";
            many[i + 1] = "team/app";
        }
        assertThatThrownBy(() -> ParamValidator.validateQuery(PARAMS, q(many)))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.getMessage())
                        .contains("more than " + Limits.MAX_MAX_BATCH_RUNS + " times"));
        // a parameter that is not repeatable is still given at most once
        invalid("batch", () -> ParamValidator.validateQuery(DOWNLOAD, q("batch", "1", "batch", "2")));
    }

    @Test
    void downloadNeedsSomethingToDownloadAndValidRunPositions() {
        ValidatedParams p = ParamValidator.validateQuery(DOWNLOAD, q("batch", "3", "run", "2", "run", "1",
                "artifact", "out/app.jar"));
        assertThat(p.<Long>list("run")).containsExactly(2L, 1L);
        assertThat(p.<String>list("artifact")).containsExactly("out/app.jar");
        assertThat(p.bool("logs")).isTrue();
        invalid("artifact", () -> ParamValidator.validateQuery(DOWNLOAD, q("batch", "3", "logs", "false")));
        invalid("run", () -> ParamValidator.validateQuery(DOWNLOAD, q("batch", "3", "run", "0")));
        invalid("run", () -> ParamValidator.validateQuery(DOWNLOAD, q("batch", "3", "run", "51")));
        invalid("artifact", () -> ParamValidator.validateQuery(DOWNLOAD, q("batch", "3", "artifact",
                "a".repeat(OperationCatalog.BATCH_ARTIFACT_PATH_MAX_LENGTH + 1))));
    }

    @Test
    void specsRejectRepeatableOrRunListsWhereTheyCannotWork() {
        assertThatThrownBy(() -> ParamSpec.builder("x", ParamType.BOOL).repeatable(3).description("d").build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ParamSpec.builder("x", ParamType.STRING).repeatable(3).defaultValue("a").description("d").build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ParamSpec.builder("x", ParamType.STRING).repeatable(-1).description("d").build())
                .isInstanceOf(IllegalArgumentException.class);
    }
}
