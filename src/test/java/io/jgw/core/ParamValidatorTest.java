package io.jgw.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

class ParamValidatorTest {

    private static final OperationDescriptor LOGS = OperationCatalog.get("logs.get");
    private static final OperationDescriptor BUILDS_GET = OperationCatalog.get("builds.get");
    private static final OperationDescriptor TRIGGER = OperationCatalog.get("builds.trigger");
    private static final OperationDescriptor STOP = OperationCatalog.get("builds.stop");
    private static final OperationDescriptor JOBS_LIST = OperationCatalog.get("jobs.list");
    private static final OperationDescriptor TESTS = OperationCatalog.get("tests.get");

    private static Map<String, List<String>> q(String... kv) {
        Map<String, List<String>> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.computeIfAbsent(kv[i], k -> new java.util.ArrayList<>()).add(kv[i + 1]);
        }
        return m;
    }

    private static void invalid(String field, ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(GatewayException.class, e -> {
            assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
            assertThat(e.field()).isEqualTo(field);
        });
    }

    @Test
    void appliesTypesAndDefaults() {
        ValidatedParams p = ParamValidator.validateQuery(BUILDS_GET, q("job", "a/b", "waitSeconds", "15"));
        assertThat(p.job("job")).contains(JobName.parse("a/b"));
        assertThat(p.build("build")).contains(BuildRef.parse("lastBuild"));
        assertThat(p.isProvided("build")).isFalse();
        assertThat(p.integer("waitSeconds")).contains(15L);
        OperationRequest r = new OperationRequest(BUILDS_GET, p);
        assertThat(r.job()).contains(JobName.parse("a/b"));
        assertThat(r.build()).contains(BuildRef.parse("lastBuild"));
    }

    @Test
    void rejectsUnknownMissingDuplicateAndWrongTypes() {
        invalid("jobb", () -> ParamValidator.validateQuery(BUILDS_GET, q("jobb", "a")));
        invalid("job", () -> ParamValidator.validateQuery(BUILDS_GET, q()));
        invalid("job", () -> ParamValidator.validateQuery(BUILDS_GET, q("job", "")));
        invalid("job", () -> ParamValidator.validateQuery(BUILDS_GET, q("job", "a", "job", "b")));
        invalid("waitSeconds", () -> ParamValidator.validateQuery(BUILDS_GET, q("job", "a", "waitSeconds", "91")));
        invalid("waitSeconds", () -> ParamValidator.validateQuery(BUILDS_GET, q("job", "a", "waitSeconds", "-1")));
        invalid("waitSeconds", () -> ParamValidator.validateQuery(BUILDS_GET, q("job", "a", "waitSeconds", "1.5")));
        invalid("waitSeconds", () -> ParamValidator.validateQuery(BUILDS_GET, q("job", "a", "waitSeconds", "99999999999999999999")));
        invalid("build", () -> ParamValidator.validateQuery(BUILDS_GET, q("job", "a", "build", "lastbuild")));
        invalid("job", () -> ParamValidator.validateQuery(BUILDS_GET, q("job", "a/../b")));
        invalid("details", () -> ParamValidator.validateQuery(TESTS, q("job", "a", "details", "yes")));
        invalid("status", () -> ParamValidator.validateQuery(TESTS, q("job", "a", "status", "FAILED")));
    }

    @Test
    void emptyOptionalQueryValueMeansAbsent() {
        ValidatedParams p = ParamValidator.validateQuery(JOBS_LIST, q("folder", ""));
        assertThat(p.job("folder")).isEmpty();
        assertThat(p.integer("limit")).contains(50L);
    }

    @Test
    void logModesAreMutuallyExclusive() {
        assertThat(LogQuery.from(ParamValidator.validateQuery(LOGS, q("job", "a")), Limits.defaults()))
                .isEqualTo(new LogQuery.Tail(200));
        assertThat(LogQuery.from(ParamValidator.validateQuery(LOGS, q("job", "a", "tailLines", "5000")), Limits.defaults()))
                .isEqualTo(new LogQuery.Tail(5000));
        assertThat(LogQuery.from(ParamValidator.validateQuery(LOGS, q("job", "a", "start", "100", "maxBytes", "1048576")),
                Limits.defaults())).isEqualTo(new LogQuery.Range(100, 65536));
        assertThat(LogQuery.from(ParamValidator.validateQuery(LOGS, q("job", "a", "start", "0")), Limits.defaults()))
                .isEqualTo(new LogQuery.Range(0, 65536));
        assertThat(LogQuery.from(ParamValidator.validateQuery(LOGS,
                q("job", "a", "grep", "ERROR", "ignoreCase", "true", "context", "3")), Limits.defaults()))
                .isEqualTo(new LogQuery.Grep("ERROR", true, 3, 100));

        invalid("start", () -> ParamValidator.validateQuery(LOGS, q("job", "a", "tailLines", "5", "start", "0")));
        invalid("grep", () -> ParamValidator.validateQuery(LOGS, q("job", "a", "start", "0", "grep", "x")));
        invalid("maxBytes", () -> ParamValidator.validateQuery(LOGS, q("job", "a", "maxBytes", "10")));
        invalid("context", () -> ParamValidator.validateQuery(LOGS, q("job", "a", "context", "2")));
        invalid("ignoreCase", () -> ParamValidator.validateQuery(LOGS, q("job", "a", "tailLines", "5", "ignoreCase", "true")));
        invalid("tailLines", () -> ParamValidator.validateQuery(LOGS, q("job", "a", "tailLines", "5001")));
        invalid("grep", () -> ParamValidator.validateQuery(LOGS, q("job", "a", "grep", "x".repeat(201))));
        invalid("grep", () -> ParamValidator.validateQuery(LOGS, q("job", "a", "grep", "a\nb")));
        invalid("context", () -> ParamValidator.validateQuery(LOGS, q("job", "a", "grep", "x", "context", "11")));
    }

    @Test
    void validatesJsonBodies() {
        Map<String, Object> body = new HashMap<>();
        body.put("job", "team/app");
        body.put("parameters", Map.of("ENV", "staging", "DRY_RUN", true, "NOTES", "line1\nline2"));
        body.put("waitForStartSeconds", 30);
        ValidatedParams p = ParamValidator.validateJson(TRIGGER, body);
        assertThat(p.object("parameters")).containsEntry("DRY_RUN", "true").containsEntry("ENV", "staging")
                .containsEntry("NOTES", "line1\nline2");
        assertThat(p.integer("waitForStartSeconds")).contains(30L);

        ValidatedParams minimal = ParamValidator.validateJson(TRIGGER, Map.of("job", "team/app"));
        assertThat(minimal.object("parameters")).isEmpty();
        assertThat(minimal.integer("waitForStartSeconds")).contains(0L);
    }

    @Test
    void rejectsBadJsonBodies() {
        invalid(null, () -> ParamValidator.validateJson(TRIGGER, null));
        invalid("extra", () -> ParamValidator.validateJson(TRIGGER, Map.of("job", "a", "extra", 1)));
        invalid("job", () -> ParamValidator.validateJson(TRIGGER, Map.of("job", 5)));
        invalid("waitForStartSeconds", () -> ParamValidator.validateJson(TRIGGER, Map.of("job", "a", "waitForStartSeconds", "5")));
        invalid("waitForStartSeconds", () -> ParamValidator.validateJson(TRIGGER, Map.of("job", "a", "waitForStartSeconds", 1.0)));
        invalid("waitForStartSeconds", () -> ParamValidator.validateJson(TRIGGER, Map.of("job", "a", "waitForStartSeconds", 61)));
        invalid("waitForStartSeconds", () -> ParamValidator.validateJson(TRIGGER,
                Map.of("job", "a", "waitForStartSeconds", BigInteger.TWO.pow(80))));
        invalid("parameters", () -> ParamValidator.validateJson(TRIGGER, Map.of("job", "a", "parameters", List.of("x"))));
        invalid("parameters.N", () -> ParamValidator.validateJson(TRIGGER, Map.of("job", "a", "parameters", Map.of("N", 5))));
        invalid("parameters.N", () -> ParamValidator.validateJson(TRIGGER, Map.of("job", "a", "parameters", Map.of("N", Map.of()))));
        invalid("parameters.N", () -> ParamValidator.validateJson(TRIGGER,
                Map.of("job", "a", "parameters", Map.of("N", "v".repeat(4097)))));
        invalid("parameters", () -> ParamValidator.validateJson(TRIGGER, Map.of("job", "a", "parameters", Map.of("", "v"))));
        Map<String, Object> many = new HashMap<>();
        for (int i = 0; i < 101; i++) {
            many.put("P" + i, "v");
        }
        invalid("parameters", () -> ParamValidator.validateJson(TRIGGER, Map.of("job", "a", "parameters", many)));
    }

    @Test
    void jsonNullMeansAbsent() {
        Map<String, Object> body = new HashMap<>();
        body.put("job", "a");
        body.put("parameters", null);
        assertThat(ParamValidator.validateJson(TRIGGER, body).object("parameters")).isEmpty();
    }

    @Test
    void stopNeedsNumericBuild() {
        ValidatedParams p = ParamValidator.validateJson(STOP, Map.of("job", "a", "build", 42));
        assertThat(p.build("build")).contains(BuildRef.ofNumber(42));
        assertThat(ParamValidator.validateJson(STOP, Map.of("job", "a", "build", "42")).build("build"))
                .contains(BuildRef.ofNumber(42));
        invalid("build", () -> ParamValidator.validateJson(STOP, Map.of("job", "a", "build", "lastBuild")));
        invalid("build", () -> ParamValidator.validateJson(STOP, Map.of("job", "a", "build", 0)));
        invalid("build", () -> ParamValidator.validateJson(STOP, Map.of("job", "a")));
        invalid("build", () -> ParamValidator.validateJson(STOP, Map.of("job", "a", "build", true)));
    }

    @Test
    void objectParamsAreNotAcceptedInQuery() {
        // no GET operation declares an OBJECT, so the descriptor itself refuses it
        assertThatThrownBy(() -> new OperationDescriptor("x.y", HttpMethod.GET, "/x", RiskClass.READ, "s", "d",
                List.of(ParamSpec.builder("o", ParamType.OBJECT).description("o").build()), "r", List.of(), List.of(),
                List.of(), OperationDescriptor.ResponseKind.JSON, null, Permission.READ, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
