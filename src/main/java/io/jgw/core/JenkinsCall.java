package io.jgw.core;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Everything one {@link JenkinsPort} call needs: the Jenkins connection, the limits, the secret detector, an absolute
 * deadline, a cancellation token (cancelled when the vault locks) and the tracker that is marked before any POST.
 * Built per call and never cached: the endpoint is destroyed when the vault locks.
 *
 * @param endpoint     Jenkins connection
 * @param limits       limits of the current policy snapshot (per-request timeout, connect timeout)
 * @param leakDetector detector for gateway secrets in every Jenkins response
 * @param deadline     absolute deadline of the call
 * @param cancellation cancelled when the vault locks
 * @param mutations    marked right before a POST is sent
 */
public record JenkinsCall(JenkinsEndpoint endpoint, Limits limits, SecretLeakDetector leakDetector, Instant deadline,
                          CancellationToken cancellation, MutationTracker mutations) {

    public JenkinsCall {
        Objects.requireNonNull(endpoint, "endpoint");
        Objects.requireNonNull(limits, "limits");
        Objects.requireNonNull(leakDetector, "leakDetector");
        Objects.requireNonNull(deadline, "deadline");
        Objects.requireNonNull(cancellation, "cancellation");
        Objects.requireNonNull(mutations, "mutations");
    }

    /** Time left until the deadline (zero or positive). */
    public Duration remaining() {
        Duration d = Duration.between(Instant.now(), deadline);
        return d.isNegative() ? Duration.ZERO : d;
    }
}
