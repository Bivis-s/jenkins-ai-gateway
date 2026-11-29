package io.jgw.vault;

import io.jgw.core.GatewayException;
import io.jgw.core.GatewaySettings;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.PolicySnapshot;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Decrypted vault payload held in memory while unlocked. Immutable apart from the secret buffers, which are
 * shared between successive versions (the journal and batch key arrays, the endpoint's token copy) and wiped on
 * lock.
 *
 * @param policy     the access policy; {@code policy.revision()} is the vault revision
 * @param jenkins    Jenkins connection, or {@code null} if not configured yet
 * @param tokens     agent token records (digests only)
 * @param journalKey AES-256 key for journal details (32 bytes)
 * @param batchKey   AES-256 key for batch run data (32 bytes)
 * @param settings   administrator settings stored in the vault
 */
record VaultContents(PolicySnapshot policy, JenkinsConfig jenkins, List<AgentTokenRecord> tokens, byte[] journalKey,
                     byte[] batchKey, GatewaySettings settings) {

    VaultContents {
        Objects.requireNonNull(policy, "policy");
        tokens = List.copyOf(tokens);
        Objects.requireNonNull(journalKey, "journalKey");
        Objects.requireNonNull(settings, "settings");
        if (batchKey == null || batchKey.length != VaultCrypto.KEY_BYTES) {
            throw new IllegalArgumentException("bad batch key");
        }
    }

    long revision() {
        return policy.revision();
    }

    VaultContents withPolicy(PolicySnapshot p) {
        return new VaultContents(p, jenkins, tokens, journalKey, batchKey, settings);
    }

    VaultContents withJenkins(JenkinsConfig j) {
        return new VaultContents(policy, j, tokens, journalKey, batchKey, settings);
    }

    VaultContents withTokens(List<AgentTokenRecord> t) {
        return new VaultContents(policy, jenkins, t, journalKey, batchKey, settings);
    }

    VaultContents withSettings(GatewaySettings s) {
        return new VaultContents(policy, jenkins, tokens, journalKey, batchKey, s);
    }

    VaultContents withRevision(long revision) {
        return withPolicy(new PolicySnapshot(revision, policy.enabledOperations(), policy.allowlist(), policy.limits()));
    }

    @Override
    public String toString() {
        return "VaultContents[revision=" + revision() + ", jenkins=" + jenkins + ", tokens=" + tokens.size() + "]";
    }

    /**
     * @param endpoint       validated endpoint holding the API token copy
     * @param tokenUpdatedAt when the token was last set
     * @param lastCheck      last connection check, or {@code null}
     * @param browserUrl     address of Jenkins as the administrator's browser reaches it, used only to build links
     *                       in the admin UI and never requested by the gateway; {@code null} = the connection URL
     */
    record JenkinsConfig(JenkinsEndpoint endpoint, Instant tokenUpdatedAt, ConnectionCheck lastCheck, URI browserUrl) {

        static final int MAX_BROWSER_URL_LENGTH = 2048;

        JenkinsConfig {
            Objects.requireNonNull(endpoint, "endpoint");
            Objects.requireNonNull(tokenUpdatedAt, "tokenUpdatedAt");
            if (browserUrl != null) {
                browserUrl = parseBrowserUrl(browserUrl.toString());
            }
        }

        JenkinsConfig(JenkinsEndpoint endpoint, Instant tokenUpdatedAt, ConnectionCheck lastCheck) {
            this(endpoint, tokenUpdatedAt, lastCheck, null);
        }

        JenkinsConfig withLastCheck(ConnectionCheck check) {
            return new JenkinsConfig(endpoint, tokenUpdatedAt, check, browserUrl);
        }

        /**
         * Validates a browser URL: absolute {@code http} or {@code https} with a host, no user info, query or
         * fragment, at most {@code MAX_BROWSER_URL_LENGTH} characters.
         *
         * @throws GatewayException INVALID_ARGUMENT, field {@code browserUrl}
         */
        static URI parseBrowserUrl(String raw) {
            if (raw == null || raw.isBlank()) {
                throw GatewayException.invalidArgument("browserUrl", "The browser URL is empty.");
            }
            String s = raw.strip();
            if (s.length() > MAX_BROWSER_URL_LENGTH) {
                throw GatewayException.invalidArgument("browserUrl",
                        "The browser URL must be at most " + MAX_BROWSER_URL_LENGTH + " characters long.");
            }
            URI uri;
            try {
                uri = new URI(s);
            } catch (URISyntaxException e) {
                throw GatewayException.invalidArgument("browserUrl", "The browser URL is malformed.");
            }
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!uri.isAbsolute() || uri.isOpaque() || !(scheme.equals("http") || scheme.equals("https"))
                    || uri.getHost() == null || uri.getHost().isEmpty()) {
                throw GatewayException.invalidArgument("browserUrl",
                        "The browser URL must be an absolute http:// or https:// address.");
            }
            if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                throw GatewayException.invalidArgument("browserUrl",
                        "The browser URL must not contain user information, a query or a fragment.");
            }
            return uri;
        }

        @Override
        public String toString() {
            return "JenkinsConfig[" + endpoint + ", tokenUpdatedAt=" + tokenUpdatedAt + "]";
        }
    }

    /**
     * Stored agent token: only the SHA-256 digest of the token. {@code lastUsedAt} is the last persisted value
     * (the in-memory value may be newer, see {@code VaultManager}).
     */
    record AgentTokenRecord(String id, String name, byte[] digest, Instant createdAt, Instant expiresAt, Instant lastUsedAt) {
        AgentTokenRecord {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(createdAt, "createdAt");
            if (digest == null || digest.length != 32) {
                throw new IllegalArgumentException("digest must be 32 bytes");
            }
            digest = digest.clone();
        }

        boolean expiredAt(Instant now) {
            return expiresAt != null && !now.isBefore(expiresAt);
        }

        AgentTokenRecord withLastUsedAt(Instant t) {
            return new AgentTokenRecord(id, name, digest, createdAt, expiresAt, t);
        }

        @Override
        public String toString() {
            return "AgentTokenRecord[id=" + id + ", name=" + name + ", digestPrefix="
                    + HexFormat.of().formatHex(digest, 0, 4) + "..]";
        }
    }
}
