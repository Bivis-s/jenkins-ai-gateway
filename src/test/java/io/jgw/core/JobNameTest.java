package io.jgw.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

class JobNameTest {

    @Test
    void parsesSegmentsAndBuildsJenkinsPath() {
        JobName job = JobName.parse("platform/payments/main");
        assertThat(job.segments()).containsExactly("platform", "payments", "main");
        assertThat(job.fullName()).isEqualTo("platform/payments/main");
        assertThat(job.name()).isEqualTo("main");
        assertThat(job.depth()).isEqualTo(3);
        assertThat(job.toJenkinsPath()).isEqualTo("/job/platform/job/payments/job/main");
    }

    @Test
    void percentEscapesAreLiteralAndEncodedAgain() {
        JobName job = JobName.parse("platform/payments/feature%2Flogin");
        assertThat(job.depth()).isEqualTo(3);
        assertThat(job.name()).isEqualTo("feature%2Flogin");
        assertThat(job.toJenkinsPath()).isEqualTo("/job/platform/job/payments/job/feature%252Flogin");
    }

    @Test
    void doubleEncodedDotsStayLiteral() {
        JobName job = JobName.parse("a/%2e%2e/b");
        assertThat(job.segments()).containsExactly("a", "%2e%2e", "b");
        assertThat(job.toJenkinsPath()).isEqualTo("/job/a/job/%252e%252e/job/b");
        JobName twice = JobName.parse("a/%252e%252e");
        assertThat(twice.toJenkinsPath()).isEqualTo("/job/a/job/%25252e%25252e");
    }

    @Test
    void encodesEverySpecialCharacterPerSegment() {
        JobName job = JobName.parse("my folder/a+b:c@d!é");
        assertThat(job.toJenkinsPath()).isEqualTo("/job/my%20folder/job/a%2Bb%3Ac%40d%21%C3%A9");
        assertThat(job.toJenkinsPath()).doesNotContain("..", "?", "#");
    }

    @Test
    void isCaseSensitive() {
        assertThat(JobName.parse("App/main")).isNotEqualTo(JobName.parse("app/main"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "/", "a/", "/a", "a//b", "./a", "a/.", "a/../b", "..", ".",
            "a\\b", "a?b", "a#b", "a;b", "a\u0000b", "a\nb", "a\tb", "a\u007fb", "a‮b", "a b",
            "http://evil/job/x", "https://jenkins/job/a", "a/b/", "//a", "\ud800", "a\udc00"
    })
    void rejectsBypassAttempts(String raw) {
        assertThatThrownBy(() -> JobName.parse(raw))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> {
                    GatewayException ge = (GatewayException) e;
                    assertThat(ge.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
                    assertThat(ge.field()).isEqualTo("job");
                });
    }

    @Test
    void rejectsNull() {
        assertThatThrownBy(() -> JobName.parse(null)).isInstanceOf(GatewayException.class);
    }

    @Test
    void enforcesSegmentAndDepthBounds() {
        assertThat(JobName.parse("x".repeat(255)).name()).hasSize(255);
        assertThatThrownBy(() -> JobName.parse("x".repeat(256))).isInstanceOf(GatewayException.class);
        String twenty = String.join("/", java.util.Collections.nCopies(20, "a"));
        assertThat(JobName.parse(twenty).depth()).isEqualTo(20);
        assertThatThrownBy(() -> JobName.parse(twenty + "/a")).isInstanceOf(GatewayException.class);
    }

    @Test
    void allowsSupplementaryCharacters() {
        assertThat(JobName.parse("team-🚀").toJenkinsPath()).isEqualTo("/job/team-%F0%9F%9A%80");
    }

    @Test
    void parentAndDescendantRelations() {
        JobName job = JobName.parse("a/b/c");
        assertThat(job.parent()).contains(JobName.parse("a/b"));
        assertThat(JobName.parse("a").parent()).isEmpty();
        assertThat(job.isDescendantOf(JobName.parse("a"))).isTrue();
        assertThat(job.isDescendantOf(JobName.parse("a/b"))).isTrue();
        assertThat(job.isDescendantOf(job)).isFalse();
        assertThat(JobName.parse("a/bc").isDescendantOf(JobName.parse("a/b"))).isFalse();
        assertThat(JobName.parse("A/b/c").isDescendantOf(JobName.parse("a"))).isFalse();
        assertThat(JobName.parse("a").isAncestorOf(job)).isTrue();
        assertThat(JobName.parse("a/b").child("c")).isEqualTo(job);
        assertThatThrownBy(() -> job.child("..")).isInstanceOf(GatewayException.class);
    }

    @Test
    void customErrorField() {
        assertThatThrownBy(() -> JobName.parse("a//b", "folder"))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.field()).isEqualTo("folder"));
    }
}
