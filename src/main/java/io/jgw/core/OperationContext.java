package io.jgw.core;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Everything a handler needs besides the request, captured once per request by {@code web} from a single
 * {@link PolicySnapshot} and the vault ports. Handlers must not call the vault themselves.
 *
 * @param endpoint     Jenkins connection (origin, credentials, CA); see {@link JenkinsEndpoint}
 * @param limits       limits of the policy snapshot
 * @param allowlist    allowlist of the policy snapshot (for {@code jobs.list} filtering, {@code queue.get}
 *                     {@code task.url} checks, {@code jobs.resolve} visibility)
 * @param matchedRule  the rule that granted {@link OperationDescriptor#requiredPermission()} for the job
 *                     parameter, or {@code null} for operations without {@link OperationDescriptor#jobParam()};
 *                     {@code builds.trigger} uses its {@link AllowRule#parameterConstraints()}
 * @param leakDetector secret detector for upstream text/JSON
 * @param principal    the calling agent
 * @param requestId    request id (also in the response and journal)
 * @param deadline     absolute deadline: start + {@link OperationDescriptor#timeBudget}; past it, fail with
 *                     {@link ErrorCode#TIMEOUT} (or, for a sent trigger, outcome "unknown")
 * @param cancellation cancelled when the vault locks or the client goes away
 * @param mutations    marked by the Jenkins client right before it sends a POST; read by {@code web} to decide
 *                     whether the call consumed the hourly trigger/stop budget
 * @param hourly       hourly trigger/stop budget of the caller, for operations that send several POSTs (batches)
 * @param notes        journal facts the handler adds to the one journal record of this call (batch number,
 *                     event details)
 * @param enabledOperations ids of the operations enabled in the request's policy snapshot, for an operation whose
 *                     result would also contain what another operation returns ({@code batches.download} leaves
 *                     out logs while {@code logs.get} is disabled, and artifacts while {@code artifacts.download} is)
 */
public record OperationContext(
        JenkinsEndpoint endpoint,
        Limits limits,
        Allowlist allowlist,
        AllowRule matchedRule,
        SecretLeakDetector leakDetector,
        AgentPrincipal principal,
        String requestId,
        Instant deadline,
        CancellationToken cancellation,
        MutationTracker mutations,
        HourlyBudget hourly,
        JournalNotes notes,
        Set<String> enabledOperations) {

    /**
     * Context without the enabled operations of the snapshot: {@link #operationEnabled} is {@code false} for every
     * id (fail closed).
     */
    public OperationContext(JenkinsEndpoint endpoint, Limits limits, Allowlist allowlist, AllowRule matchedRule,
                            SecretLeakDetector leakDetector, AgentPrincipal principal, String requestId,
                            Instant deadline, CancellationToken cancellation, MutationTracker mutations,
                            HourlyBudget hourly, JournalNotes notes) {
        this(endpoint, limits, allowlist, matchedRule, leakDetector, principal, requestId, deadline, cancellation,
                mutations, hourly, notes, Set.of());
    }

    /** Context without an hourly budget (multi-POST operations are refused) and with fresh journal notes. */
    public OperationContext(JenkinsEndpoint endpoint, Limits limits, Allowlist allowlist, AllowRule matchedRule,
                            SecretLeakDetector leakDetector, AgentPrincipal principal, String requestId,
                            Instant deadline, CancellationToken cancellation, MutationTracker mutations) {
        this(endpoint, limits, allowlist, matchedRule, leakDetector, principal, requestId, deadline, cancellation,
                mutations, HourlyBudget.UNAVAILABLE, new JournalNotes());
    }

    public OperationContext {
        Objects.requireNonNull(hourly, "hourly");
        Objects.requireNonNull(notes, "notes");
        Objects.requireNonNull(endpoint, "endpoint");
        Objects.requireNonNull(limits, "limits");
        Objects.requireNonNull(allowlist, "allowlist");
        Objects.requireNonNull(leakDetector, "leakDetector");
        Objects.requireNonNull(principal, "principal");
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(deadline, "deadline");
        Objects.requireNonNull(cancellation, "cancellation");
        Objects.requireNonNull(mutations, "mutations");
        enabledOperations = Set.copyOf(Objects.requireNonNull(enabledOperations, "enabledOperations"));
    }

    /** {@code true} if the operation is enabled in the request's policy snapshot. */
    public boolean operationEnabled(String operationId) {
        return enabledOperations.contains(operationId);
    }

    /** Context with a fresh {@link MutationTracker} (callers that do not need to read it back). */
    public OperationContext(JenkinsEndpoint endpoint, Limits limits, Allowlist allowlist, AllowRule matchedRule,
                            SecretLeakDetector leakDetector, AgentPrincipal principal, String requestId,
                            Instant deadline, CancellationToken cancellation) {
        this(endpoint, limits, allowlist, matchedRule, leakDetector, principal, requestId, deadline, cancellation,
                new MutationTracker());
    }

    /** The matched rule, if the operation has a job parameter. */
    public Optional<AllowRule> rule() {
        return Optional.ofNullable(matchedRule);
    }

    /** Time left until the deadline (zero or positive). */
    public Duration remaining() {
        Duration d = Duration.between(Instant.now(), deadline);
        return d.isNegative() ? Duration.ZERO : d;
    }

    /**
     * Throws if cancelled, or {@link ErrorCode#TIMEOUT} if the deadline has passed. Call between upstream steps.
     */
    public void checkActive() {
        cancellation.throwIfCancelled();
        if (!Instant.now().isBefore(deadline)) {
            throw new GatewayException(ErrorCode.TIMEOUT, "The operation timed out.", null,
                    "Retry later or narrow the request (smaller limit, shorter wait).");
        }
    }
}
