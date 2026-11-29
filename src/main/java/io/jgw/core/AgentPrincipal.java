package io.jgw.core;

import java.time.Instant;
import java.util.Objects;

/**
 * An authenticated agent (a valid agent token). Carries no administrative rights (AGENTS.md §2 invariant 4).
 *
 * @param name      administrator-given token name, used as the journal source
 * @param tokenId   stable, non-secret id of the token record in the vault (never the token or its digest)
 * @param createdAt creation time of the token record, or {@code null} if unknown
 * @param expiresAt expiry of the token, or {@code null} for no expiry
 */
public record AgentPrincipal(String name, String tokenId, Instant createdAt, Instant expiresAt) {
    public AgentPrincipal {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(tokenId, "tokenId");
    }

    /** Principal without known creation and expiry times. */
    public AgentPrincipal(String name, String tokenId) {
        this(name, tokenId, null, null);
    }
}
