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
        return () -> {
            Scanner a = first.newScanner();
            Scanner b = second.newScanner();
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
