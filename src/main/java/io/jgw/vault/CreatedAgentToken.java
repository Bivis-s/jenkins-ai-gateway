package io.jgw.vault;

import java.time.Instant;

/**
 * Result of creating an agent token. {@link #plaintext()} must be shown to the administrator exactly once and
 * never logged or stored; only its SHA-256 digest is kept in the vault.
 *
 * @param id        token record id
 * @param name      token name
 * @param plaintext the token ({@code jgw_...}); shown once
 * @param expiresAt expiry, or {@code null}
 * @param revision  new vault revision
 */
public record CreatedAgentToken(String id, String name, String plaintext, Instant expiresAt, long revision) {

    /** Never prints the plaintext. */
    @Override
    public String toString() {
        return "CreatedAgentToken[id=" + id + ", name=" + name + ", plaintext=<redacted>, expiresAt=" + expiresAt
                + ", revision=" + revision + "]";
    }
}
