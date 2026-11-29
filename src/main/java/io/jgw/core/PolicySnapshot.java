package io.jgw.core;

import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * An immutable, consistent view of the whole access policy at one vault revision. Obtain it once per request
 * from {@link PolicyProvider#current()} and use the same snapshot for every check of that request.
 *
 * @param revision          vault revision this snapshot was read from (monotonic; used for optimistic
 *                          locking of admin forms, AGENTS.md §2 invariant 2)
 * @param enabledOperations ids of operations enabled by the administrator; all ids must exist in
 *                          {@link OperationCatalog}. Help/status routes are not operations and are always available.
 * @param allowlist         job allowlist
 * @param limits            protective limits
 */
public record PolicySnapshot(long revision, Set<String> enabledOperations, Allowlist allowlist, Limits limits) {

    /**
     * @throws GatewayException {@link ErrorCode#INVALID_ARGUMENT} (field {@code enabledOperations}) for unknown ids
     */
    public PolicySnapshot {
        if (revision < 0) {
            throw new IllegalArgumentException("revision must be >= 0");
        }
        Objects.requireNonNull(enabledOperations, "enabledOperations");
        Objects.requireNonNull(allowlist, "allowlist");
        Objects.requireNonNull(limits, "limits");
        for (String id : enabledOperations) {
            if (OperationCatalog.find(id).isEmpty()) {
                throw GatewayException.invalidArgument("enabledOperations", "Unknown operation id: " + id);
            }
        }
        enabledOperations = Set.copyOf(new TreeSet<>(enabledOperations));
    }

    /**
     * The policy right after initial setup: every operation disabled, empty allowlist, default limits
     * (AGENTS.md §1).
     */
    public static PolicySnapshot initial() {
        return new PolicySnapshot(0, Set.of(), Allowlist.empty(), Limits.defaults());
    }

    /** {@code true} if the operation is enabled by the administrator. */
    public boolean isEnabled(String operationId) {
        return enabledOperations.contains(operationId);
    }

    /** Throws {@link GatewayException#operationDisabled FORBIDDEN} if the operation is disabled. */
    public void requireEnabled(String operationId) {
        if (!isEnabled(operationId)) {
            throw GatewayException.operationDisabled(operationId);
        }
    }
}
