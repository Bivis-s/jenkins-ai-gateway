package io.jgw.core;

import java.util.Optional;

/**
 * Port: verifies a presented bearer token. Implemented by {@code vault} (which stores only SHA-256 digests);
 * consumed by the {@code web} API security filter.
 *
 * <p>Contract: the caller passes only the value after {@code "Bearer "} of the {@code Authorization} header
 * (never from query or cookie). Implementations check {@link AgentTokens#isWellFormed}, compute
 * {@link AgentTokens#digest}, compare in constant time with the stored digests, and reject expired or revoked
 * tokens. Revocation takes effect on the next request. Implementations may record the "last used" time.
 * Failed-attempt rate limiting (more than 20 per minute -> 429) is the caller's job.
 */
public interface AgentTokenVerifier {

    /**
     * @return the principal for a valid token; empty for an unknown, expired, revoked or malformed token
     * @throws GatewayException {@link ErrorCode#VAULT_LOCKED} when the vault is locked or not initialized
     */
    Optional<AgentPrincipal> verify(CharSequence presentedToken);
}
