package io.jgw.vault;

import io.jgw.core.AgentTokens;
import io.jgw.core.AllowRule;
import io.jgw.core.Allowlist;
import io.jgw.core.GatewayException;
import io.jgw.core.GatewaySettings;
import io.jgw.core.JenkinsConnectionListener;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.JournalRetention;
import io.jgw.core.Limits;
import io.jgw.core.OperationCatalog;
import io.jgw.core.PolicySnapshot;
import io.jgw.core.RiskClass;
import io.jgw.vault.VaultContents.AgentTokenRecord;
import io.jgw.vault.VaultContents.JenkinsConfig;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Admin API of the vault for the UI layer.
 *
 * <p><b>Every policy-changing method takes the master password</b> and re-verifies it inside the vault
 * (Argon2id + data-key unwrap, constant-time compare) before anything is applied; the UI cannot skip this.
 * It also takes {@code expectedRevision} (from {@link VaultView#revision()} when the form was rendered).
 *
 * <p>Order of checks for every mutation: vault unlocked (else {@link GatewayException} VAULT_LOCKED) →
 * re-entry attempt limiter (RATE_LIMITED) → master password ({@link VaultAuthenticationException}, a failure is
 * counted by the re-entry limiter) → revision ({@link VaultConflictException}, HTTP 409) → input validation ({@link GatewayException}
 * INVALID_ARGUMENT with {@code field}) → atomic write. On any failure nothing changes. Confirmations that depend only
 * on the request ({@code dockerConfirmed}, decision A11; {@code allJobsConfirmed}, decision B8) are checked before all
 * of these.
 *
 * <p>Arrays passed in (passwords, tokens) are caller-owned; the vault copies what it needs and does not wipe
 * them. Every policy-changing method returns the new revision.
 *
 * <p><b>Two attempt limiters</b> (decision E1): {@link #setup} and {@link #unlock} are the unauthenticated entry
 * points (the public setup/unlock pages) and use the sign-in limiter; every master-password-protected change
 * uses the re-entry limiter. The UI calls the policy methods only from controllers that require an admin
 * session, so a local process flooding the public unlock page cannot block the administrator's changes (for
 * example revoking a token).
 */
@Service
public class VaultAdminService {

    public static final int MAX_AGENT_TOKENS = 50;
    public static final int MAX_TOKEN_NAME_LENGTH = 64;
    public static final int MAX_CA_PEM_LENGTH = 64 * 1024;

    private static final Pattern PEM_CERT = Pattern.compile("-----BEGIN CERTIFICATE-----");
    private static final Logger log = LoggerFactory.getLogger(VaultAdminService.class);

    private final VaultManager vault;
    private final Supplier<List<JenkinsConnectionListener>> connectionListeners;

    /** Without listeners for a change of the Jenkins connection (tests). */
    public VaultAdminService(VaultManager vault) {
        this(vault, List::of);
    }

    /** Spring constructor: the listeners for a change of the Jenkins connection are resolved when one happens. */
    @Autowired
    public VaultAdminService(VaultManager vault, ObjectProvider<JenkinsConnectionListener> connectionListeners) {
        this(vault, () -> connectionListeners.orderedStream().toList());
    }

    VaultAdminService(VaultManager vault, Supplier<List<JenkinsConnectionListener>> connectionListeners) {
        this.vault = vault;
        this.connectionListeners = connectionListeners;
    }

    // ===================================================================================== lifecycle

    public VaultStatus status() {
        return vault.status();
    }

    public Optional<BlockReason> blockReason() {
        return vault.blockReason();
    }

    /** Limiter of the unauthenticated entry points ({@link #setup}, {@link #unlock}). */
    public AttemptStatus signInAttemptStatus() {
        return vault.signInAttemptStatus();
    }

    /** Limiter of master-password re-entries on policy changes; independent of {@link #signInAttemptStatus()}. */
    public AttemptStatus reentryAttemptStatus() {
        return vault.reentryAttemptStatus();
    }

    public Path setupCodeFile() {
        return vault.setupCodeFile();
    }

    /** @see VaultManager#setup */
    public void setup(char[] setupCode, char[] masterPassword, boolean dockerConfirmed) {
        vault.setup(setupCode, masterPassword, dockerConfirmed);
    }

    /** @see VaultManager#unlock */
    public void unlock(char[] masterPassword) {
        vault.unlock(masterPassword);
    }

    /** @see VaultManager#lock */
    public void lock() {
        vault.lock();
    }

    /** Read-only view; never contains secrets. @throws GatewayException VAULT_LOCKED when not unlocked */
    public VaultView view() {
        return vault.view();
    }

    // ===================================================================================== Jenkins

    /**
     * Saves the Jenkins connection. A new token is required on first configuration and whenever the origin
     * (scheme, host, port) changes: the stored token is never reused for another origin. Resets the last
     * connection check.
     * <p>
     * When the saved connection gets another URL or another Jenkins user name, every {@link JenkinsConnectionListener}
     * is told after the write (the waiting runs of batches with a delay then end, decision H21). A new API token, CA PEM
     * or plain-HTTP mark alone keeps the same Jenkins and tells nobody.
     *
     * @throws GatewayException INVALID_ARGUMENT, fields {@code url}, {@code username}, {@code token}, {@code caPem}
     */
    public long updateJenkinsConnection(char[] masterPassword, long expectedRevision, JenkinsConnectionUpdate update) {
        boolean[] changed = new boolean[1];
        long revision = vault.mutate(masterPassword, expectedRevision, c -> {
            if (update == null) {
                throw GatewayException.invalidArgument("url", "Jenkins connection data is missing.");
            }
            URI url = JenkinsEndpoint.validateBaseUrl(parseUrl(update.url()), update.allowPlainHttp());
            String caPem = validateCaPem(update.caPem());
            JenkinsConfig existing = c.jenkins();
            boolean newToken = update.hasNewToken();
            if (!newToken) {
                if (existing == null) {
                    throw GatewayException.invalidArgument("token", "The Jenkins API token is required.");
                }
                if (!existing.endpoint().isSameOrigin(url)) {
                    throw GatewayException.invalidArgument("token",
                            "Changing the Jenkins address (scheme, host or port) requires entering the API token again.");
                }
            }
            char[] token = newToken ? update.newApiToken() : existing.endpoint().apiTokenCopy();
            try {
                JenkinsEndpoint endpoint = new JenkinsEndpoint(url, update.username(), token, caPem, update.allowPlainHttp());
                Instant tokenUpdatedAt = newToken ? vault.now() : existing.tokenUpdatedAt();
                changed[0] = existing != null && !(existing.endpoint().baseUrl().toString()
                        .equals(endpoint.baseUrl().toString()) && existing.endpoint().username().equals(endpoint.username()));
                return c.withJenkins(new JenkinsConfig(endpoint, tokenUpdatedAt, null,
                        existing == null ? null : existing.browserUrl()));
            } finally {
                if (!newToken) {
                    VaultCrypto.wipe(token);
                }
            }
        });
        if (changed[0]) {
            notifyConnectionChanged();
        }
        return revision;
    }

    private void notifyConnectionChanged() {
        List<JenkinsConnectionListener> listeners;
        try {
            listeners = connectionListeners.get();
        } catch (RuntimeException e) {
            log.warn("Could not resolve Jenkins connection listeners: {}", e.getClass().getSimpleName());
            return;
        }
        for (JenkinsConnectionListener l : listeners) {
            try {
                l.onJenkinsConnectionChanged();
            } catch (RuntimeException e) {
                log.warn("A Jenkins connection listener failed: {}", e.getClass().getSimpleName());
            }
        }
    }

    /**
     * Sets or clears the browser URL: the Jenkins address used only for links in the admin UI (decision H3). The
     * gateway never sends a request to it, and the token is never associated with it. A policy change like any other
     * (master password, revision).
     *
     * @param browserUrl absolute {@code http(s)} URL without user info, query or fragment; {@code null} or blank clears
     *                   it (links then use the connection URL)
     * @throws GatewayException INVALID_ARGUMENT, field {@code browserUrl}
     */
    public long updateBrowserUrl(char[] masterPassword, long expectedRevision, String browserUrl) {
        return vault.mutate(masterPassword, expectedRevision, c -> {
            JenkinsConfig existing = c.jenkins();
            if (existing == null) {
                throw GatewayException.invalidArgument("browserUrl", "Configure the Jenkins connection first.");
            }
            URI url = browserUrl == null || browserUrl.isBlank() ? null : JenkinsConfig.parseBrowserUrl(browserUrl);
            return c.withJenkins(new JenkinsConfig(existing.endpoint(), existing.tokenUpdatedAt(), existing.lastCheck(),
                    url));
        });
    }

    /**
     * Verifies the master password (re-entry limiter) and the revision of a policy form without changing anything:
     * used before slow preparatory work, e.g. the connection test that runs when the Jenkins connection is saved.
     * The change itself verifies both again.
     *
     * @throws VaultAuthenticationException wrong password; {@link VaultConflictException} stale revision
     */
    public void verifyPolicyChange(char[] masterPassword, long expectedRevision) {
        vault.verifyPolicyChange(masterPassword, expectedRevision);
    }

    /**
     * Builds a <b>candidate</b> endpoint from unsaved form values, for "Test connection" before saving and for the
     * check that runs on save. Not a policy change: nothing is written and no master password is needed, but the
     * same rules as saving apply (URL, user name, CA PEM, token length). The stored token is reused only when the
     * form leaves the token empty and keeps the saved origin (scheme, host, port) <b>and</b> the saved CA PEM, so
     * neither a new address nor an attacker-chosen trust anchor ever receives the stored token (decision E16).
     * The caller owns the result and must {@link JenkinsEndpoint#destroy()} it.
     *
     * @throws GatewayException INVALID_ARGUMENT (fields {@code url}, {@code username}, {@code token}, {@code caPem}),
     *                          VAULT_LOCKED
     */
    public JenkinsEndpoint candidateEndpoint(JenkinsConnectionUpdate update) {
        if (update == null) {
            throw GatewayException.invalidArgument("url", "Jenkins connection data is missing.");
        }
        URI url = JenkinsEndpoint.validateBaseUrl(parseUrl(update.url()), update.allowPlainHttp());
        String caPem = validateCaPem(update.caPem());
        if (update.hasNewToken()) {
            return new JenkinsEndpoint(url, update.username(), update.newApiToken(), caPem, update.allowPlainHttp());
        }
        JenkinsEndpoint existing = vault.configuredEndpoint().orElseThrow(() ->
                GatewayException.invalidArgument("token", "The Jenkins API token is required."));
        if (!existing.isSameOrigin(url)) {
            throw GatewayException.invalidArgument("token",
                    "Changing the Jenkins address (scheme, host or port) requires entering the API token again.");
        }
        if (!java.util.Objects.equals(existing.caPem().orElse(null), caPem)) {
            throw GatewayException.invalidArgument("token",
                    "Changing the CA certificate requires entering the API token again to test the connection.");
        }
        char[] token;
        try {
            token = existing.apiTokenCopy();
        } catch (IllegalStateException destroyed) {
            throw GatewayException.vaultLocked(); // locked meanwhile: the stored endpoint was wiped
        }
        try {
            return new JenkinsEndpoint(url, update.username(), token, caPem, update.allowPlainHttp());
        } finally {
            VaultCrypto.wipe(token);
        }
    }

    /**
     * Stores the result of "Test connection". Not a policy change: no master password, revision unchanged.
     * Pass the endpoint instance the check was run with (from {@code JenkinsEndpointProvider.current()}); if
     * the configuration changed meanwhile, the result is discarded.
     *
     * @return {@code true} if recorded
     */
    public boolean recordConnectionCheck(JenkinsEndpoint testedEndpoint, ConnectionCheck check) {
        return vault.recordConnectionCheck(testedEndpoint, check);
    }

    // ===================================================================================== operations

    /** Enables or disables one catalog operation. @throws GatewayException INVALID_ARGUMENT, field {@code operationId} */
    public long setOperationEnabled(char[] masterPassword, long expectedRevision, String operationId, boolean enabled) {
        return vault.mutate(masterPassword, expectedRevision, c -> {
            if (OperationCatalog.find(operationId).isEmpty()) {
                throw GatewayException.invalidArgument("operationId", "Unknown operation.");
            }
            Set<String> ops = new TreeSet<>(c.policy().enabledOperations());
            if (enabled) {
                ops.add(operationId);
            } else {
                ops.remove(operationId);
            }
            return withPolicy(c, ops, c.policy().allowlist(), c.policy().limits());
        });
    }

    /**
     * Enables or disables several operations of one risk class in one change (one revision). Every id must belong to
     * {@code group}: a list that mixes READ and MUTATE operations, or names an operation of the other class, is
     * refused, for enabling and disabling alike, so read and mutating operations are never changed in one bulk request
     * (decision E25, which replaces the "one at a time" rule of E17). Unknown ids and an empty list are refused.
     *
     * @throws GatewayException INVALID_ARGUMENT, field {@code operationIds}
     */
    public long setOperationsEnabled(char[] masterPassword, long expectedRevision, RiskClass group,
                                     Collection<String> operationIds, boolean enabled) {
        return vault.mutate(masterPassword, expectedRevision, c -> {
            if (group == null) {
                throw GatewayException.invalidArgument("operationIds", "Choose read or mutating operations.");
            }
            if (operationIds == null || operationIds.isEmpty()) {
                throw GatewayException.invalidArgument("operationIds", "Select at least one operation.");
            }
            for (String id : operationIds) {
                var d = OperationCatalog.find(id).orElseThrow(() ->
                        GatewayException.invalidArgument("operationIds", "Unknown operation."));
                if (d.riskClass() != group) {
                    throw GatewayException.invalidArgument("operationIds", "Operation " + id + " is not a "
                            + (group == RiskClass.MUTATE ? "mutating" : "read")
                            + " operation; read and mutating operations are changed in separate requests.");
                }
            }
            Set<String> ops = new TreeSet<>(c.policy().enabledOperations());
            if (enabled) {
                ops.addAll(operationIds);
            } else {
                ops.removeAll(operationIds);
            }
            return withPolicy(c, ops, c.policy().allowlist(), c.policy().limits());
        });
    }

    /** Disables every operation (a policy change like any other: master password and revision). */
    public long disableAllOperations(char[] masterPassword, long expectedRevision) {
        return vault.mutate(masterPassword, expectedRevision,
                c -> withPolicy(c, new TreeSet<>(), c.policy().allowlist(), c.policy().limits()));
    }

    // ===================================================================================== allowlist

    /** {@link #addRule(char[], long, AllowRule, boolean)} without the confirmation: a readable {@code **} is refused. */
    public long addRule(char[] masterPassword, long expectedRevision, AllowRule rule) {
        return addRule(masterPassword, expectedRevision, rule, false);
    }

    /**
     * Appends a rule. A readable {@code **} rule (all jobs) needs {@code allJobsConfirmed} (decision B8); this is
     * checked first, before the master password, like the Docker confirmation of agent tokens (decision A11).
     *
     * @throws GatewayException INVALID_ARGUMENT (field {@code allJobsConfirmed}; duplicate pattern, more than 200 rules)
     */
    public long addRule(char[] masterPassword, long expectedRevision, AllowRule rule, boolean allJobsConfirmed) {
        requireAllJobsConfirmed(rule == null ? List.of() : List.of(rule), allJobsConfirmed);
        return vault.mutate(masterPassword, expectedRevision, c -> {
            requireRule(rule);
            List<AllowRule> rules = new ArrayList<>(c.policy().allowlist().rules());
            rules.add(rule);
            return withRules(c, rules);
        });
    }

    /** {@link #updateRule(char[], long, String, AllowRule, boolean)} without the confirmation. */
    public long updateRule(char[] masterPassword, long expectedRevision, String existingPattern, AllowRule rule) {
        return updateRule(masterPassword, expectedRevision, existingPattern, rule, false);
    }

    /**
     * Replaces the rule with pattern {@code existingPattern} in place (the pattern itself may change). Saving a readable
     * {@code **} rule, also unchanged or renamed to {@code **}, needs {@code allJobsConfirmed} (decision B8; checked
     * first, see {@link #addRule(char[], long, AllowRule, boolean)}).
     *
     * @throws GatewayException INVALID_ARGUMENT (field {@code allJobsConfirmed}, {@code pattern}, ...)
     */
    public long updateRule(char[] masterPassword, long expectedRevision, String existingPattern, AllowRule rule,
                           boolean allJobsConfirmed) {
        requireAllJobsConfirmed(rule == null ? List.of() : List.of(rule), allJobsConfirmed);
        return vault.mutate(masterPassword, expectedRevision, c -> {
            requireRule(rule);
            List<AllowRule> rules = new ArrayList<>(c.policy().allowlist().rules());
            rules.set(indexOf(rules, existingPattern), rule);
            return withRules(c, rules);
        });
    }

    /** Deletes the rule with the given pattern. */
    public long deleteRule(char[] masterPassword, long expectedRevision, String pattern) {
        return vault.mutate(masterPassword, expectedRevision, c -> {
            List<AllowRule> rules = new ArrayList<>(c.policy().allowlist().rules());
            rules.remove(indexOf(rules, pattern));
            return withRules(c, rules);
        });
    }

    /**
     * Grants rights in one change (Grant access): replaces rules in place and appends new ones. A grant only ever adds
     * rights, which the vault checks itself, whatever the form sent:
     * <ul>
     *   <li>a replacement keeps the pattern, the parameter constraints and the note of the rule it replaces and has
     *       at least its rights;</li>
     *   <li>a new rule has at least the rights of the readable rule that decides about its items today
     *       ({@link Allowlist#ruleSupersededBy}) and exactly that rule's parameter constraints: rights are not
     *       merged, so a new rule without them would silently widen what the agent may send.</li>
     * </ul>
     *
     * A grant never creates or changes the rule {@code **} (decision B8): such a request is refused before the master
     * password is checked.
     *
     * @param add     rules to append (patterns not in the allowlist yet)
     * @param replace rules whose pattern is in the allowlist, replacing that rule
     * @throws GatewayException INVALID_ARGUMENT (nothing to grant, a {@code **} rule, unknown or duplicate pattern, a
     *                          rule that would remove rights or change constraints, more than 200 rules)
     */
    public long addRules(char[] masterPassword, long expectedRevision, List<AllowRule> add, List<AllowRule> replace) {
        for (List<AllowRule> list : Arrays.asList(add, replace)) {
            if (list != null && list.stream().anyMatch(r -> r != null && r.isAllJobs())) {
                throw GatewayException.invalidArgument("rules",
                        "Grant access never creates or changes the rule '**'; edit it on the Job access page.");
            }
        }
        return vault.mutate(masterPassword, expectedRevision, c -> {
            List<AllowRule> added = add == null ? List.of() : List.copyOf(add);
            List<AllowRule> replaced = replace == null ? List.of() : List.copyOf(replace);
            if (added.isEmpty() && replaced.isEmpty()) {
                throw GatewayException.invalidArgument("rules", "Nothing to grant.");
            }
            Allowlist before = c.policy().allowlist();
            List<AllowRule> rules = new ArrayList<>(before.rules());
            for (AllowRule r : replaced) {
                requireRule(r);
                int i = indexOf(rules, r.pattern());
                AllowRule old = rules.get(i);
                if (!r.parameterConstraints().equals(old.parameterConstraints()) || !r.note().equals(old.note())
                        || !hasRightsOf(r, old)) {
                    throw GatewayException.invalidArgument("rules", "A grant may only add rights to rule "
                            + r.pattern() + "; its constraints, note and rights must be kept.");
                }
                rules.set(i, r);
            }
            for (AllowRule r : added) {
                requireRule(r);
                Optional<AllowRule> superseded = before.ruleSupersededBy(r).filter(AllowRule::read);
                if (superseded.isPresent() && (!r.parameterConstraints().equals(superseded.get().parameterConstraints())
                        || !hasRightsOf(r, superseded.get()))) {
                    throw GatewayException.invalidArgument("rules", "New rule " + r.pattern() + " must keep the rights and "
                            + "parameter constraints of rule " + superseded.get().pattern() + ".");
                }
                rules.add(r);
            }
            return withRules(c, rules);
        });
    }

    private static boolean hasRightsOf(AllowRule r, AllowRule old) {
        return (r.read() || !old.read()) && (r.trigger() || !old.trigger()) && (r.stop() || !old.stop());
    }

    /** {@link #replaceRules(char[], long, List, boolean)} without the confirmation. */
    public long replaceRules(char[] masterPassword, long expectedRevision, List<AllowRule> rules) {
        return replaceRules(masterPassword, expectedRevision, rules, false);
    }

    /**
     * Replaces the whole allowlist (at most 200 rules, unique patterns). A list that contains a readable {@code **}
     * rule needs {@code allJobsConfirmed}, also when that rule is stored unchanged (decision B8; checked first).
     */
    public long replaceRules(char[] masterPassword, long expectedRevision, List<AllowRule> rules,
                             boolean allJobsConfirmed) {
        requireAllJobsConfirmed(rules == null ? List.of() : rules, allJobsConfirmed);
        return vault.mutate(masterPassword, expectedRevision, c -> {
            if (rules == null) {
                throw GatewayException.invalidArgument("rules", "Rules are missing.");
            }
            rules.forEach(VaultAdminService::requireRule);
            return withRules(c, rules);
        });
    }

    // ===================================================================================== limits

    /** Replaces the limits (bounds are enforced by {@link Limits} itself). */
    public long updateLimits(char[] masterPassword, long expectedRevision, Limits limits) {
        return vault.mutate(masterPassword, expectedRevision, c -> {
            if (limits == null) {
                throw GatewayException.invalidArgument("limits", "Limits are missing.");
            }
            return withPolicy(c, c.policy().enabledOperations(), c.policy().allowlist(), limits);
        });
    }

    /**
     * Replaces the limits and the launch confirmation window (both on the Settings limits form) in one change
     * (one revision). Bounds are enforced by {@link Limits} and {@link GatewaySettings}.
     *
     * @throws GatewayException INVALID_ARGUMENT, field {@code limits} or {@code launchConfirmWindowMinutes}
     */
    public long updateLimits(char[] masterPassword, long expectedRevision, Limits limits,
                             int launchConfirmWindowMinutes) {
        return vault.mutate(masterPassword, expectedRevision, c -> {
            if (limits == null) {
                throw GatewayException.invalidArgument("limits", "Limits are missing.");
            }
            GatewaySettings settings = c.settings().withLaunchConfirmWindowMinutes(launchConfirmWindowMinutes);
            return withPolicy(c, c.policy().enabledOperations(), c.policy().allowlist(), limits).withSettings(settings);
        });
    }

    // ===================================================================================== settings

    /**
     * Replaces the administrator settings stored in the vault. A policy-grade change: master password and revision,
     * because a stolen admin session must not be able to shorten the journal retention.
     *
     * @throws GatewayException INVALID_ARGUMENT, field {@code settings}
     */
    public long updateSettings(char[] masterPassword, long expectedRevision, GatewaySettings settings) {
        return vault.mutate(masterPassword, expectedRevision, c -> {
            if (settings == null) {
                throw GatewayException.invalidArgument("settings", "Settings are missing.");
            }
            return c.withSettings(settings);
        });
    }

    /**
     * Replaces the journal retention and size cap (Settings, Journal), keeping the other settings. A policy-grade
     * change for the same reason as {@link #updateSettings}: a shorter retention or a smaller cap deletes audit
     * records.
     *
     * @throws GatewayException INVALID_ARGUMENT, field {@code journalRetention} or {@code journalMaxBytes}
     */
    public long updateJournalSettings(char[] masterPassword, long expectedRevision, JournalRetention retention,
                                      long journalMaxBytes) {
        return vault.mutate(masterPassword, expectedRevision,
                c -> c.withSettings(c.settings().withJournal(retention, journalMaxBytes)));
    }

    /**
     * Verifies the master password through the re-entry limiter (like a policy change) without a revision and
     * without writing anything: the confirmation of UI actions that are not policy changes, such as launching a
     * batch. A wrong password counts toward the re-entry limiter.
     *
     * @throws VaultAuthenticationException wrong password; {@link GatewayException} VAULT_LOCKED, RATE_LIMITED
     */
    public void verifyMasterPassword(char[] masterPassword) {
        vault.verifyMasterPassword(masterPassword);
    }

    // ===================================================================================== agent tokens

    /**
     * Creates an agent token. The plaintext is returned once and never stored (only its SHA-256 digest).
     * Every creation needs the administrator's confirmation that the agent has no access to Docker (AGENTS.md
     * section 0, decision A11). It is checked first, before the master password: it depends only on this request,
     * so refusing it reveals nothing about the vault and spends no re-entry attempt.
     *
     * @param name            1..64 chars, no control characters, unique (case-insensitive)
     * @param expiresAt       optional expiry, must be in the future
     * @param dockerConfirmed the confirmation that the agent has no access to Docker; required
     * @throws GatewayException INVALID_ARGUMENT, fields {@code dockerConfirmed}, {@code name}, {@code expiresAt}
     */
    public CreatedAgentToken createAgentToken(char[] masterPassword, long expectedRevision, String name, Instant expiresAt,
                                              boolean dockerConfirmed) {
        if (!dockerConfirmed) {
            throw GatewayException.invalidArgument("dockerConfirmed",
                    "Confirm that the agent has no access to Docker; no token is created without it.");
        }
        AgentTokens.NewToken token = AgentTokens.generate();
        String id = "tok_" + HexFormat.of().formatHex(VaultCrypto.random(8));
        String cleanName = name == null ? "" : name.strip();
        long revision = vault.mutate(masterPassword, expectedRevision, c -> {
            if (cleanName.isEmpty() || cleanName.length() > MAX_TOKEN_NAME_LENGTH
                    || cleanName.codePoints().anyMatch(Character::isISOControl)) {
                throw GatewayException.invalidArgument("name",
                        "Token name must be 1.." + MAX_TOKEN_NAME_LENGTH + " characters without control characters.");
            }
            String lower = cleanName.toLowerCase(Locale.ROOT);
            if (c.tokens().stream().anyMatch(t -> t.name().toLowerCase(Locale.ROOT).equals(lower))) {
                throw GatewayException.invalidArgument("name", "A token with this name already exists.");
            }
            if (c.tokens().size() >= MAX_AGENT_TOKENS) {
                throw GatewayException.invalidArgument("name", "At most " + MAX_AGENT_TOKENS + " agent tokens are allowed.");
            }
            Instant now = vault.now();
            if (expiresAt != null && !expiresAt.isAfter(now)) {
                throw GatewayException.invalidArgument("expiresAt", "The expiry must be in the future.");
            }
            List<AgentTokenRecord> tokens = new ArrayList<>(c.tokens());
            tokens.add(new AgentTokenRecord(id, cleanName, token.digest(), now, expiresAt, null));
            return c.withTokens(tokens);
        });
        return new CreatedAgentToken(id, cleanName, token.plaintext(), expiresAt, revision);
    }

    /** Revokes (deletes) an agent token; effective on the next request. @throws GatewayException field {@code tokenId} */
    public long revokeAgentToken(char[] masterPassword, long expectedRevision, String tokenId) {
        return vault.mutate(masterPassword, expectedRevision, c -> {
            List<AgentTokenRecord> tokens = new ArrayList<>(c.tokens());
            if (!tokens.removeIf(t -> t.id().equals(tokenId))) {
                throw GatewayException.invalidArgument("tokenId", "Unknown agent token.");
            }
            return c.withTokens(tokens);
        });
    }

    // ===================================================================================== master password

    /**
     * Changes the master password: a fresh data key is generated and wrapped under a key derived from the new
     * password (fresh salt), and the payload is re-encrypted with it in one atomic write (decision E9).
     * @throws GatewayException INVALID_ARGUMENT, field {@code newMasterPassword}
     */
    public long changeMasterPassword(char[] currentMasterPassword, long expectedRevision, char[] newMasterPassword) {
        return vault.changeMasterPassword(currentMasterPassword, expectedRevision, newMasterPassword);
    }

    // ===================================================================================== helpers

    private static VaultContents withPolicy(VaultContents c, Set<String> ops, Allowlist allowlist, Limits limits) {
        return c.withPolicy(new PolicySnapshot(c.revision(), ops, allowlist, limits));
    }

    private static VaultContents withRules(VaultContents c, List<AllowRule> rules) {
        return withPolicy(c, c.policy().enabledOperations(), Allowlist.of(rules), c.policy().limits());
    }

    /**
     * The confirmation for a readable {@code **} rule (decision B8). It depends only on the request, so it runs before
     * the vault is asked anything (like {@code dockerConfirmed}, decision A11): refusing it reveals nothing and spends
     * no re-entry attempt. A "Hide" {@code **} (no rights) needs no confirmation.
     */
    private static void requireAllJobsConfirmed(List<AllowRule> rules, boolean allJobsConfirmed) {
        if (allJobsConfirmed) {
            return;
        }
        for (AllowRule r : rules) {
            if (r != null && r.isAllJobs() && r.read()) {
                throw GatewayException.invalidArgument("allJobsConfirmed", "The rule '**' gives the agent access to "
                        + "all Jenkins jobs, now and in the future. Confirm this explicitly to save it.");
            }
        }
    }

    private static void requireRule(AllowRule rule) {
        if (rule == null) {
            throw GatewayException.invalidArgument("pattern", "Rule is missing.");
        }
    }

    private static int indexOf(List<AllowRule> rules, String pattern) {
        for (int i = 0; i < rules.size(); i++) {
            if (rules.get(i).pattern().equals(pattern)) {
                return i;
            }
        }
        throw GatewayException.invalidArgument("pattern", "No allowlist rule with this pattern.");
    }

    private static URI parseUrl(String url) {
        if (url == null || url.isBlank()) {
            throw GatewayException.invalidArgument("url", "Jenkins URL is required.");
        }
        try {
            return new URI(url.strip());
        } catch (URISyntaxException e) {
            throw GatewayException.invalidArgument("url", "Jenkins URL is malformed.");
        }
    }

    /** {@code null} for none; otherwise only X.509 certificates in PEM. */
    static String validateCaPem(String pem) {
        if (pem == null || pem.isBlank()) {
            return null;
        }
        if (pem.length() > MAX_CA_PEM_LENGTH) {
            throw GatewayException.invalidArgument("caPem", "The CA PEM is larger than 64 KiB.");
        }
        if (pem.contains("PRIVATE KEY")) {
            throw GatewayException.invalidArgument("caPem", "The CA PEM must contain certificates only, never a private key.");
        }
        int blocks = 0;
        Matcher m = PEM_CERT.matcher(pem);
        while (m.find()) {
            blocks++;
        }
        if (blocks == 0) {
            throw GatewayException.invalidArgument("caPem", "The CA PEM contains no '-----BEGIN CERTIFICATE-----' block.");
        }
        try {
            Collection<? extends Certificate> certs = CertificateFactory.getInstance("X.509")
                    .generateCertificates(new ByteArrayInputStream(pem.strip().getBytes(StandardCharsets.US_ASCII)));
            if (certs.size() != blocks) {
                throw new CertificateException("certificate count mismatch");
            }
        } catch (CertificateException | RuntimeException e) {
            throw GatewayException.invalidArgument("caPem", "The CA PEM could not be parsed as X.509 certificates.");
        }
        return pem.strip() + "\n";
    }
}
