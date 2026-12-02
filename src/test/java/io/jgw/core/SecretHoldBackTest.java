package io.jgw.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Decision D12: the hold-back at the live end of a running build's log follows the detector's own secrets (their
 * longest UTF-8 form minus one byte), and whatever prefix of a secret a log ends with is never outside the hold-back.
 */
class SecretHoldBackTest {

    static final String TOKEN = "11aabbccddeeff00112233445566778899";
    static final String AGENT = AgentTokens.generate().plaintext();

    private static JenkinsEndpoint endpoint(String user, String token) {
        return new JenkinsEndpoint(URI.create("https://ci.example.com"), user, token.toCharArray(), null, false);
    }

    private static String basic(String user, String token) {
        return Base64.getEncoder().encodeToString((user + ":" + token).getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void theLengthIsTheLongestSecretTheScannerMatches() {
        // only agent tokens: their fixed length
        assertThat(SecretScanner.none().maxSecretBytes()).isEqualTo(AgentTokens.TOKEN_LENGTH);
        assertThat(SecretScanner.none().holdBackBytes()).isEqualTo(AgentTokens.TOKEN_LENGTH - 1);
        // a literal shorter than an agent token does not lower it
        assertThat(new SecretScanner(List.of(TOKEN.toCharArray()), List.of()).maxSecretBytes())
                .isEqualTo(AgentTokens.TOKEN_LENGTH);
        // a longer literal raises it, counted in UTF-8 bytes, not characters
        String longToken = "\u00e4".repeat(30) + "x".repeat(10); // 40 characters, 70 bytes
        assertThat(new SecretScanner(List.of(longToken.toCharArray()), List.of()).maxSecretBytes()).isEqualTo(70);
        assertThat(new SecretScanner(List.of(longToken.toCharArray()), List.of()).holdBackBytes()).isEqualTo(69);
    }

    @Test
    void theBasicCredentialOfTheEndpointCountsWithItsRealLength() {
        for (String user : List.of("gateway-test", "u", "a-very-long-service-account-name-for-the-gateway")) {
            SecretScanner s = SecretScanner.forEndpoint(endpoint(user, TOKEN), List.of());
            int expected = Math.max(AgentTokens.TOKEN_LENGTH, basic(user, TOKEN).length());
            assertThat(s.maxSecretBytes()).as(user).isEqualTo(expected);
            assertThat(s.holdBackBytes()).as(user).isEqualTo(expected - 1);
        }
    }

    @Test
    void anyOfTakesTheLongerAndTheStricter() {
        SecretScanner shortOne = SecretScanner.none();
        SecretScanner longOne = SecretScanner.forEndpoint(endpoint("gateway-test", TOKEN), List.of());
        SecretLeakDetector both = SecretLeakDetector.anyOf(shortOne, longOne);
        assertThat(both.maxSecretBytes()).isEqualTo(longOne.maxSecretBytes());
        assertThat(SecretLeakDetector.anyOf(longOne, shortOne).maxSecretBytes()).isEqualTo(longOne.maxSecretBytes());
        assertThat(both.secretMayContainLineFeed()).isFalse();
        SecretScanner withLf = new SecretScanner(List.of("abc\ndefghijklmnopqrstuvwxyz".toCharArray()), List.of());
        assertThat(withLf.secretMayContainLineFeed()).isTrue();
        assertThat(SecretLeakDetector.anyOf(longOne, withLf).secretMayContainLineFeed()).isTrue();
    }

    @Test
    void aDetectorThatDoesNotSayAssumesLineFeeds() {
        SecretLeakDetector minimal = new SecretLeakDetector() {
            @Override
            public int maxSecretBytes() {
                return 10;
            }

            @Override
            public Scanner newScanner() {
                return SecretScanner.none().newScanner();
            }
        };
        byte[] text = "abc\ndefghijk".getBytes(StandardCharsets.US_ASCII);
        assertThat(minimal.holdBack(text, 0, text.length)).as("no line feed shortcut").isEqualTo(9);
    }

    @Test
    void holdBackStopsAtTheLastLineFeedOnlyWhenNoSecretContainsOne() {
        SecretScanner s = new SecretScanner(List.of(TOKEN.toCharArray()), List.of());
        int h = s.holdBackBytes();
        byte[] noLf = "x".repeat(200).getBytes(StandardCharsets.US_ASCII);
        assertThat(s.holdBack(noLf, 0, noLf.length)).isEqualTo(h);
        assertThat(s.holdBack(noLf, 0, 10)).as("never more than the text").isEqualTo(10);
        assertThat(s.holdBack(noLf, 0, 0)).isZero();
        byte[] lines = ("x".repeat(100) + "\ntick 1\ntail").getBytes(StandardCharsets.US_ASCII);
        assertThat(s.holdBack(lines, 0, lines.length)).isEqualTo("tail".length());
        byte[] endsWithLf = "abc\n".getBytes(StandardCharsets.US_ASCII);
        assertThat(s.holdBack(endsWithLf, 0, endsWithLf.length)).isZero();
        // with an offset, only the given range counts
        byte[] padded = ("\n\n" + "y".repeat(100)).getBytes(StandardCharsets.US_ASCII);
        assertThat(s.holdBack(padded, 2, 100)).isEqualTo(h);
        SecretScanner lf = new SecretScanner(List.of("abc\ndefghijklmnopqrstuvwxyz".toCharArray()), List.of());
        assertThat(lf.holdBack(lines, 0, lines.length)).isEqualTo(lf.holdBackBytes());
    }

    /** Every proper prefix of every secret form the scanner matches lies inside the hold-back of a text ending with it. */
    @Test
    void everyCutSecretAtTheEndIsInsideTheHoldBack() {
        SecretScanner s = SecretScanner.forEndpoint(endpoint("gateway-test", TOKEN), List.of(AgentTokens.digest(AGENT)));
        for (String secret : List.of(TOKEN, basic("gateway-test", TOKEN), AGENT)) {
            for (int k = 1; k < secret.length(); k++) {
                for (String before : List.of("", "line 1\nTOKEN=", "x".repeat(500))) {
                    byte[] text = (before + secret.substring(0, k)).getBytes(StandardCharsets.UTF_8);
                    assertThat(s.containsSecret(text, 0, text.length)).isFalse();
                    assertThat(s.holdBack(text, 0, text.length)).as("%s cut after %d", secret, k)
                            .isGreaterThanOrEqualTo(k);
                }
            }
            byte[] whole = ("ok " + secret).getBytes(StandardCharsets.UTF_8);
            assertThat(s.containsSecret(whole, 0, whole.length)).as("the complete secret is found").isTrue();
        }
    }
}
