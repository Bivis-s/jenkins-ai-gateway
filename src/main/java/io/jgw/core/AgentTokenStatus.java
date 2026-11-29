package io.jgw.core;

/**
 * Port: whether an agent token record is still valid, by its stable id ({@link AgentPrincipal#tokenId()}). Implemented
 * by {@code vault}; consumed by the batch launcher, which checks the token that created a batch with a delay between
 * its runs again before each later send. Never reveals or accepts the token itself.
 */
public interface AgentTokenStatus {

    /**
     * @return {@code true} if a token with this id exists (not revoked) and has not expired at the vault's current time
     * @throws GatewayException {@link ErrorCode#VAULT_LOCKED} when the vault is locked or not initialized
     */
    boolean isValid(String tokenId);
}
