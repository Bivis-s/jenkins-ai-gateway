package io.jgw.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** {@link TriggerParameters#check}: the single parameter check of builds.trigger and batch launches. */
class TriggerParametersCheckTest {

    private static final List<ParamDefinition> DEFS = List.of(
            new ParamDefinition("BRANCH", ParamKind.STRING, "main", List.of(), null),
            new ParamDefinition("NOTES", ParamKind.TEXT, null, List.of(), null),
            new ParamDefinition("DRY", ParamKind.BOOLEAN, null, List.of(), null),
            new ParamDefinition("ENV", ParamKind.CHOICE, null, List.of("dev", "prod"), null),
            new ParamDefinition("PW", ParamKind.PASSWORD, "secret", List.of(), null));

    private static GatewayException fail(List<ParamDefinition> defs, Map<String, String> passed,
                                         Map<String, List<String>> constraints, TriggerParameters.Mode mode) {
        return catchThrowableOfType(GatewayException.class,
                () -> TriggerParameters.check(defs, passed, constraints, mode, "runs[1].parameters."));
    }

    @Test
    void passedModeSendsOnlyThePassedValues() {
        assertThat(TriggerParameters.check(DEFS, Map.of("ENV", "prod"), null,
                TriggerParameters.Mode.PASSED_AND_CONSTRAINED, "parameters.")).containsExactly(Map.entry("ENV", "prod"));
    }

    @Test
    void allSupportedModeFillsEveryDefaultButNeverAnUnsupportedOne() {
        Map<String, String> form = TriggerParameters.check(DEFS, Map.of("ENV", "prod"), null,
                TriggerParameters.Mode.ALL_SUPPORTED, "");
        assertThat(form).containsExactly(Map.entry("ENV", "prod"), Map.entry("BRANCH", "main"), Map.entry("NOTES", ""),
                Map.entry("DRY", "false"));
        assertThat(TriggerParameters.check(DEFS, Map.of(), null, TriggerParameters.Mode.ALL_SUPPORTED, ""))
                .containsEntry("ENV", "dev").doesNotContainKey("PW");
    }

    @Test
    void everyFailureNamesTheFieldWithThePrefixAndNeverAValue() {
        GatewayException e = fail(DEFS, Map.of("NOPE", "x"), null, TriggerParameters.Mode.ALL_SUPPORTED);
        assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
        assertThat(e.field()).isEqualTo("runs[1].parameters.NOPE");
        e = fail(DEFS, Map.of("PW", "x"), null, TriggerParameters.Mode.ALL_SUPPORTED);
        assertThat(e.code()).isEqualTo(ErrorCode.UNSUPPORTED_OBJECT);
        e = fail(DEFS, Map.of("ENV", "staging-secret"), null, TriggerParameters.Mode.ALL_SUPPORTED);
        assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
        assertThat(e.getMessage()).doesNotContain("staging-secret").doesNotContain("prod");
        e = fail(DEFS, Map.of("DRY", "yes"), null, TriggerParameters.Mode.ALL_SUPPORTED);
        assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
        e = fail(DEFS, Map.of("BRANCH", "x".repeat(Limits.TRIGGER_PARAMETER_MAX_LENGTH + 1)), null,
                TriggerParameters.Mode.ALL_SUPPORTED);
        assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
        assertThat(TriggerParameters.check(DEFS, Map.of("BRANCH", "x".repeat(Limits.TRIGGER_PARAMETER_MAX_LENGTH)), null,
                TriggerParameters.Mode.ALL_SUPPORTED, "")).containsKey("BRANCH");
    }

    @Test
    void constraintsFailClosedAndPinTheCheckedDefault() {
        Map<String, List<String>> c = Map.of("BRANCH", List.of("main"));
        assertThat(TriggerParameters.check(DEFS, Map.of(), c, TriggerParameters.Mode.PASSED_AND_CONSTRAINED, ""))
                .containsExactly(Map.entry("BRANCH", "main"));
        assertThat(fail(DEFS, Map.of("BRANCH", "dev"), c, TriggerParameters.Mode.PASSED_AND_CONSTRAINED).code())
                .isEqualTo(ErrorCode.FORBIDDEN);
        assertThat(fail(DEFS, Map.of(), Map.of("MISSING", List.of("x")), TriggerParameters.Mode.PASSED_AND_CONSTRAINED)
                .code()).isEqualTo(ErrorCode.FORBIDDEN);
        assertThat(fail(DEFS, Map.of(), Map.of("NOTES", List.of("x")), TriggerParameters.Mode.PASSED_AND_CONSTRAINED)
                .code()).as("no readable default").isEqualTo(ErrorCode.FORBIDDEN);
    }

    @Test
    void parametersNamedLikeRequestControlsAreNeverSent() {
        List<ParamDefinition> defs = List.of(new ParamDefinition("delay", ParamKind.STRING, "0", List.of(), null));
        GatewayException e = fail(defs, Map.of(), null, TriggerParameters.Mode.ALL_SUPPORTED);
        assertThat(e.code()).isEqualTo(ErrorCode.UNSUPPORTED_OBJECT);
        assertThat(e.field()).isEqualTo("runs[1].parameters.delay");
        assertThat(TriggerParameters.check(defs, Map.of(), null, TriggerParameters.Mode.PASSED_AND_CONSTRAINED, ""))
                .isEmpty();
    }
}
