package io.jgw.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * Agent token format (AGENTS.md §2 invariant 4): {@code jgw_} followed by 256 random bits encoded as base64url without
 * padding (exactly {@value #RANDOM_CHARS} characters of {@code [A-Za-z0-9_-]}), {@value #TOKEN_LENGTH} chars in total.
 *
 * <p>Only the SHA-256 digest of the full token string (UTF-8) is ever stored; comparison is constant-time.
 * The plaintext is shown to the administrator exactly once.
 */
public final class AgentTokens {

    public static final String PREFIX = "jgw_";
    public static final int RANDOM_BYTES = 32;
    public static final int RANDOM_CHARS = 43;
    public static final int TOKEN_LENGTH = PREFIX.length() + RANDOM_CHARS;
    /** Exact token syntax. */
    public static final Pattern FORMAT = Pattern.compile("jgw_[A-Za-z0-9_-]{43}");

    private static final SecureRandom RANDOM = new SecureRandom();

    /** A freshly generated token: show {@code plaintext} once, store only {@code digest}. */
    public record NewToken(String plaintext, byte[] digest) {
        /** Never prints the plaintext. */
        @Override
        public String toString() {
            return "NewToken[digest=" + HexFormat.of().formatHex(digest) + "]";
        }
    }

    private AgentTokens() {
    }

    /** Generates a new token with {@link SecureRandom}. */
    public static NewToken generate() {
        byte[] random = new byte[RANDOM_BYTES];
        RANDOM.nextBytes(random);
        String token = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        java.util.Arrays.fill(random, (byte) 0);
        return new NewToken(token, digest(token));
    }

    /** {@code true} if the text has the exact token syntax (does not say whether the token is valid). */
    public static boolean isWellFormed(CharSequence token) {
        return token != null && token.length() == TOKEN_LENGTH && FORMAT.matcher(token).matches();
    }

    /** SHA-256 of the token string encoded as UTF-8 (32 bytes). */
    public static byte[] digest(CharSequence token) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return md.digest(token.toString().getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /** Constant-time comparison of two digests ({@link MessageDigest#isEqual}). */
    public static boolean digestEquals(byte[] a, byte[] b) {
        return a != null && b != null && MessageDigest.isEqual(a, b);
    }
}
