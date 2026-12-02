package io.jgw.core;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Reference {@link SecretLeakDetector} over a fixed set of secrets; {@code vault} builds one per vault state
 * (rebuild it whenever the Jenkins token or the agent token set changes) and exposes it as the detector.
 *
 * <p>Scanning works on UTF-8 bytes viewed as ISO-8859-1 characters, so both {@code CharSequence} and
 * {@code byte[]} input are handled identically and matches across chunk boundaries (including split
 * multi-byte characters) are found. Each scanner keeps only the last {@code maxSecretLength - 1} bytes
 * between chunks.
 *
 * <ul>
 *   <li><b>Literal secrets</b> (Jenkins API token): exact, case-sensitive match of the UTF-8 bytes.</li>
 *   <li><b>Agent tokens</b>: every occurrence of {@code jgw_} followed by 43 base64url characters is a
 *       candidate; it is a hit if its SHA-256 equals one of the given digests (constant-time compare).</li>
 * </ul>
 */
public final class SecretScanner implements SecretLeakDetector {

    private static final String TOKEN_PREFIX = AgentTokens.PREFIX;

    private final List<String> literals;      // UTF-8 bytes of each literal, as ISO-8859-1 strings
    private final List<byte[]> digests;
    private final int carryLength;
    private final boolean lineFeedInLiteral;

    /**
     * @param literalSecrets    secrets to match literally (e.g. the Jenkins API token); empty arrays ignored.
     *                          The arrays are not retained.
     * @param agentTokenDigests SHA-256 digests of valid agent tokens ({@link AgentTokens#digest})
     */
    public SecretScanner(Collection<char[]> literalSecrets, Collection<byte[]> agentTokenDigests) {
        List<String> lits = new ArrayList<>();
        int max = AgentTokens.TOKEN_LENGTH;
        for (char[] secret : literalSecrets) {
            if (secret == null || secret.length == 0) {
                continue;
            }
            byte[] utf8 = new String(secret).getBytes(StandardCharsets.UTF_8);
            String latin1 = new String(utf8, StandardCharsets.ISO_8859_1);
            lits.add(latin1);
            max = Math.max(max, latin1.length());
        }
        List<byte[]> ds = new ArrayList<>();
        for (byte[] d : agentTokenDigests) {
            ds.add(d.clone());
        }
        this.literals = List.copyOf(lits);
        this.digests = List.copyOf(ds);
        this.carryLength = max - 1;
        this.lineFeedInLiteral = lits.stream().anyMatch(l -> l.indexOf('\n') >= 0);
    }

    /**
     * A scanner over the endpoint's secret literals ({@link JenkinsEndpoint#secretLiterals()}: the API token and the
     * Basic credential {@code base64(user:token)}) plus the given agent token digests. The vault should build its
     * detector with this factory; the copies of the secrets are wiped before returning.
     *
     * @throws IllegalStateException if the endpoint was destroyed (vault locked)
     */
    public static SecretScanner forEndpoint(JenkinsEndpoint endpoint, Collection<byte[]> agentTokenDigests) {
        List<char[]> literals = endpoint == null ? List.of() : endpoint.secretLiterals();
        try {
            return new SecretScanner(literals, agentTokenDigests);
        } finally {
            for (char[] l : literals) {
                java.util.Arrays.fill(l, '\0');
            }
        }
    }

    /** A detector that never finds anything (nothing configured). */
    public static SecretScanner none() {
        return new SecretScanner(List.of(), List.of());
    }

    /**
     * The longest UTF-8 byte sequence this scanner matches: the longest literal secret or an agent token
     * ({@link AgentTokens#TOKEN_LENGTH} bytes), whichever is longer. It is also what a stream scanner carries between
     * chunks ({@code maxSecretBytes() - 1} bytes), so the hold-back at the live end of a log (decision D12) follows the
     * secrets that are actually configured.
     */
    @Override
    public int maxSecretBytes() {
        return carryLength + 1;
    }

    /** Agent tokens and the Basic credential never contain a line feed; a literal secret could in theory. */
    @Override
    public boolean secretMayContainLineFeed() {
        return lineFeedInLiteral;
    }

    @Override
    public SecretLeakDetector.Scanner newScanner() {
        return new StreamScanner();
    }

    private final class StreamScanner implements SecretLeakDetector.Scanner {
        private String carry = "";
        private boolean found;
        private char pendingHighSurrogate;

        @Override
        public boolean feed(CharSequence chunk) {
            if (found || chunk == null || chunk.isEmpty()) {
                return found;
            }
            StringBuilder sb = new StringBuilder(chunk.length() + 1);
            if (pendingHighSurrogate != 0) {
                sb.append(pendingHighSurrogate);
                pendingHighSurrogate = 0;
            }
            sb.append(chunk);
            char last = sb.charAt(sb.length() - 1);
            if (Character.isHighSurrogate(last)) {
                pendingHighSurrogate = last;
                sb.setLength(sb.length() - 1);
            }
            byte[] utf8 = sb.toString().getBytes(StandardCharsets.UTF_8);
            return feed(utf8, 0, utf8.length);
        }

        @Override
        public boolean feed(byte[] bytes, int offset, int length) {
            if (found || length == 0) {
                return found;
            }
            String window = carry + new String(bytes, offset, length, StandardCharsets.ISO_8859_1);
            for (String lit : literals) {
                if (window.contains(lit)) {
                    found = true;
                    return true;
                }
            }
            if (!digests.isEmpty()) {
                int from = Math.max(0, carry.length() - (AgentTokens.TOKEN_LENGTH - 1));
                int idx;
                while ((idx = window.indexOf(TOKEN_PREFIX, from)) >= 0) {
                    int end = idx + AgentTokens.TOKEN_LENGTH;
                    if (end > window.length()) {
                        break; // incomplete candidate: kept in carry, checked with the next chunk
                    }
                    if (isCandidate(window, idx + TOKEN_PREFIX.length(), end)
                            && matchesDigest(window.substring(idx, end))) {
                        found = true;
                        return true;
                    }
                    from = idx + 1;
                }
            }
            carry = window.length() <= carryLength ? window : window.substring(window.length() - carryLength);
            return false;
        }

        @Override
        public boolean found() {
            return found;
        }
    }

    private static boolean isCandidate(String s, int from, int to) {
        for (int i = from; i < to; i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private boolean matchesDigest(String candidate) {
        byte[] d = AgentTokens.digest(candidate);
        boolean hit = false;
        for (byte[] known : digests) {
            hit |= AgentTokens.digestEquals(d, known);
        }
        return hit;
    }
}
