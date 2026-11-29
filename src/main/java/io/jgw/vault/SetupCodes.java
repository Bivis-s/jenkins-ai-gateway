package io.jgw.vault;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;

/**
 * One-time setup codes: 20 symbols of Crockford base32 (100 bits), shown as {@code XXXXX-XXXXX-XXXXX-XXXXX}.
 * Input is normalized (case, separators, whitespace, O→0, I/L→1) and compared via SHA-256 digests in
 * constant time.
 */
final class SetupCodes {

    static final String ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    static final int SYMBOLS = 20;
    private static final int MAX_INPUT = 200;
    private static final SecureRandom RANDOM = new SecureRandom();

    private SetupCodes() {
    }

    /** A new formatted code. */
    static char[] generate() {
        char[] out = new char[SYMBOLS + SYMBOLS / 5 - 1];
        int pos = 0;
        for (int i = 0; i < SYMBOLS; i++) {
            if (i > 0 && i % 5 == 0) {
                out[pos++] = '-';
            }
            out[pos++] = ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length()));
        }
        return out;
    }

    /** SHA-256 of the normalized code. */
    static byte[] digest(char[] code) {
        StringBuilder sb = new StringBuilder(SYMBOLS);
        int n = Math.min(code.length, MAX_INPUT);
        for (int i = 0; i < n; i++) {
            char c = Character.toUpperCase(code[i]);
            if (c == '-' || Character.isWhitespace(c)) {
                continue;
            }
            if (c == 'O') {
                c = '0';
            } else if (c == 'I' || c == 'L') {
                c = '1';
            }
            sb.append(c);
        }
        try {
            byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
            sb.setLength(0);
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Constant-time comparison of a presented code with the expected digest. */
    static boolean matches(byte[] expectedDigest, char[] presented) {
        if (presented == null) {
            return false;
        }
        return MessageDigest.isEqual(expectedDigest, digest(presented));
    }
}
