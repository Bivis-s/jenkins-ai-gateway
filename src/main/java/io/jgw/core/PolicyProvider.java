package io.jgw.core;

/**
 * Port: the current access policy. Implemented by {@code vault} (the vault is the only source of policy,
 * AGENTS.md §2 invariant 3); consumed by {@code web} once per request.
 */
public interface PolicyProvider {

    /**
     * The current immutable policy snapshot.
     *
     * @throws GatewayException {@link ErrorCode#VAULT_LOCKED} when the vault is locked or not initialized
     */
    PolicySnapshot current();
}
