package io.jgw.vault;

import io.jgw.core.AllowRule;
import io.jgw.core.GatewaySettings;
import io.jgw.core.Limits;
import io.jgw.core.RiskClass;
import java.time.Instant;
import java.util.List;

/**
 * Read-only view of the unlocked vault for the admin UI. Never contains the Jenkins API token, agent token
 * plaintexts or digests, the journal key or the master password.
 *
 * @param revision    current vault revision; put it into every policy form as {@code expectedRevision}
 * @param jenkins     Jenkins connection (with {@code configured=false} before the first save)
 * @param operations  every catalog operation, in catalog order, with its enabled state
 * @param rules       allowlist rules in administrator order
 * @param limits      protective limits
 * @param agentTokens agent token metadata
 * @param settings    administrator settings stored in the vault (journal retention, launch confirmation window)
 * @param browserUrl  Jenkins address for links in the admin UI, or {@code null} when not set (links then use the
 *                    connection URL)
 */
public record VaultView(long revision, JenkinsView jenkins, List<OperationView> operations, List<AllowRule> rules,
                        Limits limits, List<AgentTokenView> agentTokens, GatewaySettings settings, String browserUrl) {

    public VaultView {
        operations = List.copyOf(operations);
        rules = List.copyOf(rules);
        agentTokens = List.copyOf(agentTokens);
    }

    /**
     * @param configured     {@code false} until the first successful save; then the other fields are set
     * @param url            normalized base URL
     * @param username       Jenkins user name
     * @param tokenSet       whether an API token is stored (the token itself is write-only)
     * @param tokenUpdatedAt when the token was last set, or {@code null}
     * @param caPem          custom CA PEM (public data), or {@code null}
     * @param allowPlainHttp whether {@code http://} was explicitly allowed
     * @param lastCheck      last connection check, or {@code null}
     */
    public record JenkinsView(boolean configured, String url, String username, boolean tokenSet,
                              Instant tokenUpdatedAt, String caPem, boolean allowPlainHttp, ConnectionCheck lastCheck) {

        static final JenkinsView NOT_CONFIGURED = new JenkinsView(false, null, null, false, null, null, false, null);
    }

    /**
     * @param id        catalog id, e.g. {@code builds.trigger}
     * @param riskClass READ or MUTATE (MUTATE is shown with a warning in the UI and changed in bulk only
     *                  together with other MUTATE operations, decision E25)
     * @param summary   one-line catalog summary
     * @param enabled   current state
     */
    public record OperationView(String id, RiskClass riskClass, String summary, boolean enabled) {
    }

    /**
     * @param id         stable non-secret id (used for revocation)
     * @param name       administrator-given name (journal source)
     * @param createdAt  creation time
     * @param expiresAt  expiry, or {@code null} for no expiry
     * @param lastUsedAt last successful verification, or {@code null}
     * @param expired    whether it is expired now
     */
    public record AgentTokenView(String id, String name, Instant createdAt, Instant expiresAt, Instant lastUsedAt,
                                 boolean expired) {
    }
}
