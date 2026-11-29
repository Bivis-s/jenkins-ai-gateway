package io.jgw.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class JenkinsEndpointTest {

    private static final char[] TOKEN = "11aa22bb33cc44dd55ee66ff77001122".toCharArray();

    private static JenkinsEndpoint endpoint(String url) {
        return new JenkinsEndpoint(URI.create(url), "bot", TOKEN, null, false);
    }

    @Test
    void normalizesAndComparesOrigins() {
        JenkinsEndpoint e = endpoint("https://CI.Example.com/jenkins/");
        assertThat(e.baseUrl()).hasToString("https://ci.example.com/jenkins");
        assertThat(e.basePath()).isEqualTo("/jenkins");
        assertThat(e.origin()).isEqualTo("https://ci.example.com:443");
        assertThat(e.isSameOrigin(URI.create("https://ci.example.com:443/x"))).isTrue();
        assertThat(e.isSameOrigin(URI.create("HTTPS://CI.EXAMPLE.COM/x"))).isTrue();
        assertThat(e.isSameOrigin(URI.create("http://ci.example.com/x"))).isFalse();
        assertThat(e.isSameOrigin(URI.create("https://ci.example.com:8443/x"))).isFalse();
        assertThat(e.isSameOrigin(URI.create("https://ci.example.com.evil.com/x"))).isFalse();
        assertThat(e.isSameOrigin(URI.create("https://user@ci.example.com/x"))).isFalse();
        assertThat(e.isSameOrigin(URI.create("/relative"))).isFalse();
    }

    @Test
    void buildsUrisOnlyUnderTheOrigin() {
        JenkinsEndpoint e = endpoint("https://ci.example.com/jenkins");
        String path = JobName.parse("a/feature%2Fx").toJenkinsPath() + "/api/json?tree=name";
        assertThat(e.uri(path)).hasToString("https://ci.example.com/jenkins/job/a/job/feature%252Fx/api/json?tree=name");
        assertThatThrownBy(() -> e.uri("//evil.com/x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> e.uri("@evil.com/x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> e.uri("/job/../script")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> e.uri("/x#frag")).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://ci.example.com", "https:///path", "ci.example.com", "https://u:p@ci.example.com",
            "https://ci.example.com/?a=b", "https://ci.example.com/#x", "http://ci.example.com", "https://ci.example.com/a/../b"})
    void rejectsBadBaseUrls(String url) {
        assertThatThrownBy(() -> endpoint(url))
                .isInstanceOfSatisfying(GatewayException.class, ex -> assertThat(ex.field()).isEqualTo("url"));
    }

    @Test
    void plainHttpNeedsExplicitFlag() {
        JenkinsEndpoint e = new JenkinsEndpoint(URI.create("http://jenkins:8080"), "bot", TOKEN, null, true);
        assertThat(e.origin()).isEqualTo("http://jenkins:8080");
        assertThat(e.isSameOrigin(URI.create("http://jenkins:8080/job/x"))).isTrue();
    }

    @Test
    void neverPrintsTokenAndCanBeDestroyed() {
        JenkinsEndpoint e = endpoint("https://ci.example.com");
        assertThat(e.toString()).doesNotContain(new String(TOKEN)).contains("redacted");
        String header = e.basicAuthorizationHeader();
        assertThat(new String(Base64.getDecoder().decode(header.substring("Basic ".length())), StandardCharsets.UTF_8))
                .isEqualTo("bot:" + new String(TOKEN));
        assertThat(e.apiTokenCopy()).containsExactly(TOKEN);
        e.destroy();
        assertThat(e.isDestroyed()).isTrue();
        assertThatThrownBy(e::basicAuthorizationHeader).isInstanceOf(IllegalStateException.class);
        assertThat(TOKEN[0]).isEqualTo('1'); // the caller's array is untouched
    }

    @Test
    void resolvesJenkinsUrls() {
        JenkinsEndpoint e = endpoint("https://ci.example.com/jenkins");
        JenkinsUrls.Resolved r = JenkinsUrls.resolve(e,
                "https://ci.example.com/jenkins/view/All/job/platform/job/payments/job/feature%252Flogin/42/console", "url");
        assertThat(r.job()).isEqualTo(JobName.parse("platform/payments/feature%2Flogin"));
        assertThat(r.build()).contains(BuildRef.ofNumber(42));

        JenkinsUrls.Resolved alias = JenkinsUrls.resolve(e, "https://ci.example.com:443/jenkins/job/a/lastFailedBuild/", "url");
        assertThat(alias.build()).contains(BuildRef.parse("lastFailedBuild"));

        JenkinsUrls.Resolved jobOnly = JenkinsUrls.resolve(e, "https://ci.example.com/jenkins/job/a/job/b/configure", "url");
        assertThat(jobOnly.job()).isEqualTo(JobName.parse("a/b"));
        assertThat(jobOnly.build()).isEmpty();
    }

    @Test
    void viewPairsBetweenJobPairsAreSkipped() {
        JenkinsEndpoint e = endpoint("https://ci.example.com/jenkins");
        JenkinsUrls.Resolved r = JenkinsUrls.resolve(e,
                "https://ci.example.com/jenkins/job/folder/view/All/job/x/7/console", "url");
        assertThat(r.job()).isEqualTo(JobName.parse("folder/x"));
        assertThat(r.build()).contains(BuildRef.ofNumber(7));
        JenkinsUrls.Resolved several = JenkinsUrls.resolvePath("/view/top/job/a/view/v1/view/v2/job/b/job/c/lastBuild", "id");
        assertThat(several.job()).isEqualTo(JobName.parse("a/b/c"));
        assertThat(several.build()).contains(BuildRef.parse("lastBuild"));
        // a trailing view stays a sub-page of the job: no job named "view", no build
        JenkinsUrls.Resolved trailing = JenkinsUrls.resolvePath("/job/folder/view/All/", "id");
        assertThat(trailing.job()).isEqualTo(JobName.parse("folder"));
        assertThat(trailing.build()).isEmpty();
        // "view" as a job name is still a job
        assertThat(JenkinsUrls.resolvePath("/job/view/job/x/", "id").job()).isEqualTo(JobName.parse("view/x"));
        // an empty view name is not skipped
        assertThat(JenkinsUrls.resolvePath("/job/a/view//job/x/", "id").job()).isEqualTo(JobName.parse("a"));
    }

    @Test
    void jenkinsTokenHasAMinimumLength() {
        char[] shortToken = "a-password-1234567".toCharArray(); // 18 characters: looks like an account password
        assertThatThrownBy(() -> new JenkinsEndpoint(URI.create("https://ci.example.com"), "bot", shortToken, null, false))
                .isInstanceOfSatisfying(GatewayException.class, ex -> {
                    assertThat(ex.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
                    assertThat(ex.field()).isEqualTo("token");
                    assertThat(ex.getMessage()).contains("never the account password").doesNotContain(new String(shortToken));
                });
        char[] exactly = "x".repeat(JenkinsEndpoint.MIN_API_TOKEN_LENGTH).toCharArray();
        assertThat(new JenkinsEndpoint(URI.create("https://ci.example.com"), "bot", exactly, null, false).isDestroyed()).isFalse();
    }

    @Test
    void secretLiteralsIncludeTheBasicCredential() {
        JenkinsEndpoint e = endpoint("https://ci.example.com");
        java.util.List<char[]> literals = e.secretLiterals();
        String basic = Base64.getEncoder().encodeToString(("bot:" + new String(TOKEN)).getBytes(StandardCharsets.UTF_8));
        assertThat(literals).extracting(String::new).containsExactlyInAnyOrder(new String(TOKEN), basic);
        SecretLeakDetector detector = SecretScanner.forEndpoint(e, java.util.List.of());
        assertThat(detector.containsSecret("echo: Authorization: Basic " + basic)).isTrue();
        assertThat(detector.containsSecret("token " + new String(TOKEN))).isTrue();
        assertThat(detector.containsSecret("nothing here " + basic.substring(1))).isFalse();
        SecretLeakDetector none = () -> new SecretLeakDetector.Scanner() {
            @Override
            public boolean feed(CharSequence chunk) {
                return false;
            }

            @Override
            public boolean feed(byte[] bytes, int offset, int length) {
                return false;
            }

            @Override
            public boolean found() {
                return false;
            }
        };
        assertThat(SecretLeakDetector.anyOf(none, detector).containsSecret("x " + basic)).isTrue();
        assertThat(SecretLeakDetector.anyOf(detector, none).containsSecret("x " + basic)).isTrue();
        assertThat(SecretLeakDetector.anyOf(none, none).containsSecret("x " + basic)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://evil.example.com/jenkins/job/a/",
            "http://ci.example.com/jenkins/job/a/",
            "https://ci.example.com:8443/jenkins/job/a/",
            "https://ci.example.com/other/job/a/",
            "https://ci.example.com/jenkinsX/job/a/",
            "https://ci.example.com/jenkins/",
            "https://ci.example.com/jenkins/job/%2e%2e/",
            "https://ci.example.com/jenkins/job/a%2F..%2Fb/",
            "https://ci.example.com/jenkins/job/%/",
            "https://ci.example.com/jenkins/job/%C0%AE/",
            "https://ci.example.com/jenkins/job//",
            "/jenkins/job/a/",
            "not a url",
            "javascript:alert(1)"
    })
    void rejectsForeignOrMalformedUrls(String url) {
        JenkinsEndpoint e = endpoint("https://ci.example.com/jenkins");
        assertThatThrownBy(() -> JenkinsUrls.resolve(e, url, "url"))
                .isInstanceOfSatisfying(GatewayException.class, ex -> {
                    assertThat(ex.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
                    assertThat(ex.field()).isEqualTo("url");
                    assertThat(ex.getMessage()).doesNotContain("ci.example.com");
                });
    }
}
