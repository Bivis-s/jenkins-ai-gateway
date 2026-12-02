package io.jgw.core;

/**
 * Detects gateway secrets in upstream (Jenkins) text and JSON before it is returned to the agent (AGENTS.md §2 invariant 9):
 * the Jenkins API token (literal match) and any currently valid agent token (candidates matching
 * {@link AgentTokens#FORMAT} whose SHA-256 digest equals a stored digest). On a hit the response must not be
 * sent; the caller fails with {@link ErrorCode#UPSTREAM_ERROR}. Binary artifacts are not scanned.
 *
 * <p>Implemented by {@code vault} (which knows the secrets), typically by delegating to {@link SecretScanner};
 * used by {@code jenkins}. Implementations must be thread-safe; scanners they create are not.
 * When the vault is locked, implementations throw {@link GatewayException#vaultLocked()}.
 */
public interface SecretLeakDetector {

    /**
     * Creates a scanner for one response. Feed every chunk in order; matches spanning chunk boundaries are
     * detected.
     */
    Scanner newScanner();

    /**
     * Length in bytes of the longest byte sequence this detector reports, in the representation it scans (UTF-8):
     * for the reference scanner the longest literal secret (the Jenkins API token, the Basic credential
     * {@code base64(user:token)}) or an agent token ({@link AgentTokens#TOKEN_LENGTH}), whichever is longer. Known at
     * runtime because the secrets are; at least 1.
     */
    int maxSecretBytes();

    /**
     * {@code true} if a secret this detector reports may contain a line feed byte ({@code 0x0A}). The default answers
     * {@code true} (no shortcut in {@link #holdBack}); the reference scanner answers {@code false} unless a literal
     * secret contains one.
     */
    default boolean secretMayContainLineFeed() {
        return true;
    }

    /**
     * Bytes to hold back at the live end of a text that is still being written (the log of a running build, decision
     * D12): {@code maxSecretBytes() - 1}. A secret whose writing is cut by the current end has at most this many bytes
     * in the text so far and is therefore not detected yet; text that is held back is scanned again with the rest of the
     * secret in a later read.
     */
    default int holdBackBytes() {
        return Math.max(0, maxSecretBytes() - 1);
    }

    /**
     * How many bytes at the end of {@code bytes[offset..offset+length)} must be held back while the text may still
     * grow: the last {@link #holdBackBytes()} bytes, or only the bytes after the last line feed among them when no
     * secret can contain a line feed (a secret cut by the end then lies entirely after that line feed).
     *
     * @return a number between 0 and {@code length}
     */
    default int holdBack(byte[] bytes, int offset, int length) {
        int h = Math.min(length, holdBackBytes());
        if (!secretMayContainLineFeed()) {
            for (int i = offset + length - 1; i >= offset + length - h; i--) {
                if (bytes[i] == '\n') {
                    return offset + length - 1 - i;
                }
            }
        }
        return h;
    }

    /** One-shot convenience for complete text. */
    default boolean containsSecret(CharSequence text) {
        Scanner s = newScanner();
        return s.feed(text);
    }

    /** One-shot convenience for complete bytes (UTF-8 or any ASCII-compatible encoding). */
    default boolean containsSecret(byte[] bytes, int offset, int length) {
        Scanner s = newScanner();
        return s.feed(bytes, offset, length);
    }

    /**
     * A detector that reports a hit when any of {@code detectors} does (each one sees every chunk). Used to add
     * per-request literals, e.g. {@link JenkinsEndpoint#secretLiterals()}, to the vault's detector.
     */
    static SecretLeakDetector anyOf(SecretLeakDetector first, SecretLeakDetector second) {
        java.util.Objects.requireNonNull(first, "first");
        java.util.Objects.requireNonNull(second, "second");
        return new SecretLeakDetector() {
            @Override
            public int maxSecretBytes() {
                return Math.max(first.maxSecretBytes(), second.maxSecretBytes());
            }

            @Override
            public boolean secretMayContainLineFeed() {
                return first.secretMayContainLineFeed() || second.secretMayContainLineFeed();
            }

            @Override
            public Scanner newScanner() {
                return both(first.newScanner(), second.newScanner());
            }
        };
    }

    private static Scanner both(Scanner a, Scanner b) {
        return new Scanner() {
            @Override
            public boolean feed(CharSequence chunk) {
                boolean x = a.feed(chunk);
                boolean y = b.feed(chunk);
                return x || y;
            }

            @Override
            public boolean feed(byte[] bytes, int offset, int length) {
                boolean x = a.feed(bytes, offset, length);
                boolean y = b.feed(bytes, offset, length);
                return x || y;
            }

            @Override
            public boolean found() {
                return a.found() || b.found();
            }
        };
    }

    /** Stateful, single-threaded scanner over a stream of chunks. */
    interface Scanner {

        /**
         * Scans the next text chunk.
         *
         * @return {@code true} if a secret has been found in the data fed so far (sticky)
         */
        boolean feed(CharSequence chunk);

        /**
         * Scans the next raw byte chunk of UTF-8 (or ASCII-compatible) text. Equivalent to feeding the decoded
         * text, also when a multi-byte character or a secret is split across chunks.
         *
         * @return {@code true} if a secret has been found in the data fed so far (sticky)
         */
        boolean feed(byte[] bytes, int offset, int length);

        /** {@code true} if a secret has been found so far. */
        boolean found();
    }
}
