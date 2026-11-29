package io.jgw.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BuildRefTest {

    @Test
    void parsesNumbers() {
        BuildRef ref = BuildRef.parse("42");
        assertThat(ref.isNumber()).isTrue();
        assertThat(ref.number()).contains(42);
        assertThat(ref.pathSegment()).isEqualTo("42");
        assertThat(BuildRef.parse("2147483647").number()).contains(Integer.MAX_VALUE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"lastBuild", "lastCompletedBuild", "lastSuccessfulBuild", "lastFailedBuild",
            "lastStableBuild", "lastUnsuccessfulBuild"})
    void parsesAliases(String alias) {
        BuildRef ref = BuildRef.parse(alias);
        assertThat(ref.isAlias()).isTrue();
        assertThat(ref.pathSegment()).isEqualTo(alias);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "0", "-1", "+1", "01", "1.0", "1e3", " 1", "1 ", "2147483648", "99999999999",
            "lastbuild", "LASTBUILD", "lastBuild/..", "../1", "%31", "permalink", "1/2"})
    void rejectsInvalid(String raw) {
        assertThatThrownBy(() -> BuildRef.parse(raw))
                .isInstanceOfSatisfying(GatewayException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
                    assertThat(e.field()).isEqualTo("build");
                });
    }

    @Test
    void numericFactoryBounds() {
        assertThat(BuildRef.ofNumber(1)).isEqualTo(BuildRef.parse("1"));
        assertThatThrownBy(() -> BuildRef.ofNumber(0)).isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> BuildRef.ofNumber(1L + Integer.MAX_VALUE)).isInstanceOf(GatewayException.class);
    }
}
