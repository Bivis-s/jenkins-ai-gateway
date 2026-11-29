package io.jgw.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class SecretScannerTest {

    private static final String JENKINS_TOKEN = "11aa22bb33cc44dd55ee66ff77001122";

    @Test
    void generatesWellFormedTokens() {
        AgentTokens.NewToken t = AgentTokens.generate();
        assertThat(t.plaintext()).hasSize(47).startsWith("jgw_").matches(AgentTokens.FORMAT);
        assertThat(AgentTokens.isWellFormed(t.plaintext())).isTrue();
        assertThat(AgentTokens.digestEquals(t.digest(), AgentTokens.digest(t.plaintext()))).isTrue();
        assertThat(t.toString()).doesNotContain(t.plaintext());
        assertThat(AgentTokens.generate().plaintext()).isNotEqualTo(t.plaintext());
        assertThat(AgentTokens.isWellFormed("jgw_short")).isFalse();
        assertThat(AgentTokens.isWellFormed(t.plaintext() + "x")).isFalse();
        assertThat(AgentTokens.digestEquals(t.digest(), AgentTokens.digest("other"))).isFalse();
    }

    @Test
    void detectsLiteralJenkinsToken() {
        SecretScanner scanner = new SecretScanner(List.of(JENKINS_TOKEN.toCharArray()), List.of());
        assertThat(scanner.containsSecret("log line " + JENKINS_TOKEN + " end")).isTrue();
        assertThat(scanner.containsSecret("log line 11aa22bb33cc44dd55ee66ff7700112 end")).isFalse();
        assertThat(scanner.containsSecret("nothing here")).isFalse();
    }

    @Test
    void detectsAcrossChunkBoundariesForEverySplit() {
        AgentTokens.NewToken agent = AgentTokens.generate();
        SecretScanner scanner = new SecretScanner(List.of(JENKINS_TOKEN.toCharArray()), List.of(agent.digest()));
        for (String secret : List.of(JENKINS_TOKEN, agent.plaintext())) {
            String text = "prefix-é-" + secret + "-suffix";
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            for (int split = 0; split <= bytes.length; split++) {
                SecretLeakDetector.Scanner s = scanner.newScanner();
                s.feed(bytes, 0, split);
                assertThat(s.feed(bytes, split, bytes.length - split)).as("byte split %d", split).isTrue();
            }
            for (int split = 0; split <= text.length(); split++) {
                SecretLeakDetector.Scanner s = scanner.newScanner();
                s.feed(text.substring(0, split));
                assertThat(s.feed(text.substring(split))).as("char split %d", split).isTrue();
                assertThat(s.found()).isTrue();
            }
        }
    }

    @Test
    void detectsTokenFedOneByteAtATime() {
        AgentTokens.NewToken agent = AgentTokens.generate();
        SecretScanner scanner = new SecretScanner(List.of(), List.of(agent.digest()));
        byte[] bytes = ("{\"description\":\"" + agent.plaintext() + "\"}").getBytes(StandardCharsets.UTF_8);
        SecretLeakDetector.Scanner s = scanner.newScanner();
        boolean found = false;
        for (int i = 0; i < bytes.length; i++) {
            found = s.feed(bytes, i, 1);
        }
        assertThat(found).isTrue();
    }

    @Test
    void ignoresUnknownAgentTokensAndRevokedOnes() {
        AgentTokens.NewToken valid = AgentTokens.generate();
        AgentTokens.NewToken other = AgentTokens.generate();
        SecretScanner scanner = new SecretScanner(List.of(), List.of(valid.digest()));
        assertThat(scanner.containsSecret("x " + other.plaintext() + " y")).isFalse();
        assertThat(scanner.containsSecret("xx" + valid.plaintext() + "yy")).isTrue();
        assertThat(SecretScanner.none().containsSecret(valid.plaintext() + JENKINS_TOKEN)).isFalse();
    }

    @Test
    void handlesNonAsciiLiteralSecrets() {
        SecretScanner scanner = new SecretScanner(List.of("pässwört-🔑".toCharArray()), List.of());
        byte[] bytes = "a pässwört-🔑 b".getBytes(StandardCharsets.UTF_8);
        assertThat(scanner.containsSecret(bytes, 0, bytes.length)).isTrue();
        SecretLeakDetector.Scanner s = scanner.newScanner();
        s.feed("a pässwört-\uD83D");
        assertThat(s.feed("\uDD11 b")).isTrue();
    }
}
