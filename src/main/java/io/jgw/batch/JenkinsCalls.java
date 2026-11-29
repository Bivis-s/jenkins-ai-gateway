package io.jgw.batch;

import io.jgw.core.GatewayException;
import io.jgw.core.JenkinsCall;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.JenkinsEndpointProvider;
import io.jgw.core.MutationTracker;
import io.jgw.core.PolicyProvider;
import io.jgw.core.PolicySnapshot;
import io.jgw.core.SecretLeakDetector;
import io.jgw.core.SecretScanner;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Builds the {@link JenkinsCall} of one piece of admin UI or batch work, from the vault's current state, exactly like
 * the agent pipeline builds an operation context: the current endpoint (never cached; destroyed on lock), the limits
 * of the policy snapshot, the vault's secret detector plus the literals of this endpoint (API token and Basic
 * credential), a deadline and a cancellation token that a vault lock cancels.
 */
@Component
public class JenkinsCalls {

    private final ObjectProvider<PolicyProvider> policy;
    private final ObjectProvider<JenkinsEndpointProvider> endpoints;
    private final ObjectProvider<SecretLeakDetector> detector;
    private final BatchCancellations cancellations;

    public JenkinsCalls(ObjectProvider<PolicyProvider> policy, ObjectProvider<JenkinsEndpointProvider> endpoints,
                        ObjectProvider<SecretLeakDetector> detector, BatchCancellations cancellations) {
        this.policy = policy;
        this.endpoints = endpoints;
        this.detector = detector;
        this.cancellations = cancellations;
    }

    /**
     * The current policy snapshot.
     *
     * @throws GatewayException {@code VAULT_LOCKED} when the vault is not unlocked
     */
    public PolicySnapshot snapshot() {
        PolicyProvider p = policy.getIfAvailable();
        if (p == null) {
            throw GatewayException.vaultLocked();
        }
        return p.current();
    }

    /**
     * A call for work done for the admin UI, with the limits of {@code snapshot} and a deadline {@code budget} from
     * now.
     *
     * @throws GatewayException {@code VAULT_LOCKED}; {@code UPSTREAM_ERROR} when Jenkins is not configured
     */
    public JenkinsCall forUi(PolicySnapshot snapshot, Duration budget) {
        JenkinsEndpointProvider provider = endpoints.getIfAvailable();
        SecretLeakDetector vaultDetector = detector.getIfAvailable();
        if (provider == null || vaultDetector == null) {
            throw GatewayException.vaultLocked();
        }
        JenkinsEndpoint endpoint = provider.current();
        SecretLeakDetector leaks;
        try {
            leaks = SecretLeakDetector.anyOf(vaultDetector, SecretScanner.forEndpoint(endpoint, List.of()));
        } catch (IllegalStateException destroyed) {
            throw GatewayException.vaultLocked(); // the vault locked meanwhile and wiped the endpoint
        }
        return new JenkinsCall(endpoint, snapshot.limits(), leaks, Instant.now().plus(budget), cancellations.register(),
                new MutationTracker());
    }

    /** {@link #forUi(PolicySnapshot, Duration)} with the snapshot's per-request timeout as the budget. */
    public JenkinsCall forUi(PolicySnapshot snapshot) {
        return forUi(snapshot, snapshot.limits().operationTimeout());
    }

    /**
     * A call for background work (batch tracking): the same rules as {@link #forUi(PolicySnapshot)} (the per-request
     * timeout as the budget, cancelled by a vault lock).
     */
    public JenkinsCall forBackground(PolicySnapshot snapshot) {
        return forUi(snapshot);
    }
}
