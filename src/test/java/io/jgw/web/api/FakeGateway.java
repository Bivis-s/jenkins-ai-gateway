package io.jgw.web.api;

import io.jgw.core.AgentPrincipal;
import io.jgw.core.AgentTokenVerifier;
import io.jgw.core.AgentTokens;
import io.jgw.core.AllowRule;
import io.jgw.core.Allowlist;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.JournalEntry;
import io.jgw.core.JournalRecorder;
import io.jgw.core.Limits;
import io.jgw.core.OperationCatalog;
import io.jgw.core.PolicyProvider;
import io.jgw.core.PolicySnapshot;
import io.jgw.core.SecretLeakDetector;
import io.jgw.core.VaultState;
import io.jgw.core.VaultStateProvider;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Mutable in-memory stand-in for the vault and history ports (one bean implementing all of them). Changes apply
 * to the next request, like the real vault.
 */
public final class FakeGateway implements VaultStateProvider, PolicyProvider,
        AgentTokenVerifier, SecretLeakDetector, JournalRecorder {

    public static final String JENKINS_URL = "https://jenkins.secret-host.example";
    public static final String JENKINS_USER = "jenkins-robot-user";
    public static final String JENKINS_TOKEN = "jenkins-api-token-SECRET-1234567890";

    /** Valid token "ci-agent"; used in most tests. */
    public static final String TOKEN = AgentTokens.generate().plaintext();
    /** A second valid token "second-agent". */
    public static final String TOKEN2 = AgentTokens.generate().plaintext();
    /** Well-formed but unknown. */
    public static final String UNKNOWN_TOKEN = AgentTokens.generate().plaintext();

    public static final List<AllowRule> DEFAULT_RULES = List.of(
            AllowRule.of("team/**", true, false, false),
            AllowRule.of("team/app", true, true, true),
            AllowRule.of("team/readonly", true, false, false),
            AllowRule.exclude("team/secret"),
            AllowRule.of("platform/payments/main", true, true, false),
            AllowRule.of("platform/payments/feature%2Flogin", true, false, false));

    private volatile VaultState state;
    private volatile PolicySnapshot snapshot;
    private final Map<String, AgentPrincipal> tokens = new ConcurrentHashMap<>();
    public final List<JournalEntry> journal = new CopyOnWriteArrayList<>();
    public final AtomicInteger verifications = new AtomicInteger();
    public volatile boolean journalFails;

    public FakeGateway() {
        reset();
    }

    public void reset() {
        state = VaultState.UNLOCKED;
        snapshot = new PolicySnapshot(1, Set.copyOf(OperationCatalog.ids()), Allowlist.of(DEFAULT_RULES), Limits.defaults());
        tokens.clear();
        tokens.put(TOKEN, new AgentPrincipal("ci-agent", "t1"));
        tokens.put(TOKEN2, new AgentPrincipal("second-agent", "t2"));
        journal.clear();
        verifications.set(0);
        journalFails = false;
    }

    public void state(VaultState s) {
        state = s;
    }

    public void revoke(String token) {
        tokens.remove(token);
    }

    public void enabled(String... ids) {
        snapshot = new PolicySnapshot(snapshot.revision() + 1, Set.of(ids), snapshot.allowlist(), snapshot.limits());
    }

    public void disable(String id) {
        Set<String> s = new HashSet<>(snapshot.enabledOperations());
        s.remove(id);
        snapshot = new PolicySnapshot(snapshot.revision() + 1, s, snapshot.allowlist(), snapshot.limits());
    }

    public void rules(AllowRule... rules) {
        snapshot = new PolicySnapshot(snapshot.revision() + 1, snapshot.enabledOperations(), Allowlist.of(List.of(rules)),
                snapshot.limits());
    }

    public void limits(Limits limits) {
        snapshot = new PolicySnapshot(snapshot.revision() + 1, snapshot.enabledOperations(), snapshot.allowlist(), limits);
    }

    public List<JournalEntry> journal() {
        return new ArrayList<>(journal);
    }

    // ------------------------------------------------------------------ ports

    @Override
    public VaultState state() {
        return state;
    }

    @Override
    public PolicySnapshot current() {
        if (state != VaultState.UNLOCKED) {
            throw io.jgw.core.GatewayException.vaultLocked();
        }
        return snapshot;
    }

    public JenkinsEndpoint endpoint() {
        return new JenkinsEndpoint(URI.create(JENKINS_URL), JENKINS_USER, JENKINS_TOKEN.toCharArray(), null, false);
    }

    @Override
    public Optional<AgentPrincipal> verify(CharSequence presentedToken) {
        verifications.incrementAndGet();
        if (state != VaultState.UNLOCKED) {
            throw io.jgw.core.GatewayException.vaultLocked();
        }
        return Optional.ofNullable(tokens.get(presentedToken.toString()));
    }

    @Override
    public int maxSecretBytes() {
        return JENKINS_TOKEN.length();
    }

    @Override
    public Scanner newScanner() {
        return new Scanner() {
            private final StringBuilder seen = new StringBuilder();

            @Override
            public boolean feed(CharSequence chunk) {
                seen.append(chunk);
                return found();
            }

            @Override
            public boolean feed(byte[] bytes, int offset, int length) {
                return feed(new String(bytes, offset, length, java.nio.charset.StandardCharsets.UTF_8));
            }

            @Override
            public boolean found() {
                return seen.indexOf(JENKINS_TOKEN) >= 0;
            }
        };
    }

    @Override
    public void record(JournalEntry entry) {
        if (journalFails) {
            throw new IllegalStateException("journal down");
        }
        journal.add(entry);
    }
}
