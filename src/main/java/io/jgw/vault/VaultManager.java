package io.jgw.vault;

import io.jgw.core.AgentPrincipal;
import io.jgw.core.AgentTokenStatus;
import io.jgw.core.AgentTokenVerifier;
import io.jgw.core.AgentTokens;
import io.jgw.core.BatchKeyProvider;
import io.jgw.core.GatewayException;
import io.jgw.core.GatewaySettings;
import io.jgw.core.GatewaySettingsProvider;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.JournalKeyProvider;
import io.jgw.core.OperationCatalog;
import io.jgw.core.OperationDescriptor;
import io.jgw.core.PolicySnapshot;
import io.jgw.core.SecretLeakDetector;
import io.jgw.core.SecretScanner;
import io.jgw.core.VaultLockListener;
import io.jgw.core.VaultState;
import io.jgw.core.VaultStateProvider;
import io.jgw.vault.VaultContents.AgentTokenRecord;
import io.jgw.vault.VaultContents.JenkinsConfig;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The vault engine: encrypted file, lock lifecycle and the core ports
 * {@link VaultStateProvider}, {@link AgentTokenVerifier}, {@link JournalKeyProvider}, {@link BatchKeyProvider},
 * {@link GatewaySettingsProvider}, {@link SecretLeakDetector} ({@code PolicyProvider} and {@code JenkinsEndpointProvider} are thin adapters, see
 * {@link VaultPolicyProvider}, {@link VaultJenkinsEndpointProvider}). The admin UI uses {@link VaultAdminService}.
 *
 * <h2>Concurrency</h2>
 * The state is one volatile reference to an immutable state object; readers (the per-request ports) never
 * block and always see the latest committed state, so disabling an operation or revoking a token acts on the
 * next request. All writers (setup, unlock, lock, every mutation) are serialized by one lock.
 *
 * <h2>Revision</h2>
 * Every master-password-protected change increments the revision by one. Non-policy writes (connection
 * check status, flushing agent token "last used" times) rewrite the file with a fresh nonce but keep the
 * revision, so they never invalidate open admin forms.
 *
 * <h2>Format</h2>
 * Only the current file format and payload schema are read; a payload of another schema blocks the vault with
 * {@link BlockReason#UNSUPPORTED_FORMAT_VERSION} and the file is left as it is (decisions E3, E21).
 *
 * <h2>Agent token "last used"</h2>
 * Kept in memory on every successful verification and persisted lazily: with the next vault write of any kind,
 * and on lock/shutdown. A crash may lose the most recent values; nothing else depends on them.
 */
@Component
public class VaultManager implements VaultStateProvider, AgentTokenVerifier, AgentTokenStatus, JournalKeyProvider,
        BatchKeyProvider, GatewaySettingsProvider, SecretLeakDetector, DisposableBean {

    public static final int MIN_MASTER_PASSWORD_LENGTH = 12;
    public static final int MAX_MASTER_PASSWORD_LENGTH = 1024;

    private static final Logger log = LoggerFactory.getLogger(VaultManager.class);

    private sealed interface State permits Uninitialized, Locked, Blocked, Unlocked {
    }

    private record Uninitialized(byte[] setupCodeDigest) implements State {
    }

    private record Locked() implements State {
    }

    private record Blocked(BlockReason reason) implements State {
    }

    /** Secrets of one unlock session, shared by successive {@link Unlocked} states and wiped on lock. */
    private static final class Session {
        final byte[] dataKey;
        final List<JenkinsEndpoint> endpoints = new CopyOnWriteArrayList<>();

        Session(byte[] dataKey) {
            this.dataKey = dataKey;
        }
    }

    private record Unlocked(Session session, VaultFile.Header header, VaultContents contents, SecretScanner scanner)
            implements State {
        @Override
        public String toString() {
            return "Unlocked[revision=" + contents.revision() + "]";
        }
    }

    private final DataDirectory dir;
    private final KdfPolicy kdfPolicy;
    private final Clock clock;
    private final Supplier<List<VaultLockListener>> listeners;
    /** Unauthenticated entry points: setup, unlock, sign-in while unlocked (every attempt counts). */
    private final AttemptLimiter signInLimiter;
    /** Master-password re-entry on policy changes, reachable only with an admin session (failures count). */
    private final AttemptLimiter reentryLimiter;
    private final ReentrantLock writeLock = new ReentrantLock();
    private final Map<String, Instant> lastUsed = new ConcurrentHashMap<>();
    private volatile boolean lastUsedDirty;
    private volatile State state;
    private boolean closed;

    /** Spring constructor: production KDF cost, system clock, lazily resolved lock listeners. */
    @Autowired
    public VaultManager(@Value("${gateway.data-dir:./data}") String dataDir, ObjectProvider<VaultLockListener> listeners) {
        this(Path.of(dataDir), KdfPolicy.PRODUCTION, Clock.systemUTC(), () -> listeners.orderedStream().toList());
        DataDirectoryLocation.workspaceWarning(Path.of(dataDir), Path.of("")).ifPresent(log::warn);
    }

    /** Test constructor: lets tests use a cheap KDF policy and a controllable clock. */
    VaultManager(Path dataDir, KdfPolicy kdfPolicy, Clock clock, Supplier<List<VaultLockListener>> listeners) {
        this.kdfPolicy = kdfPolicy;
        this.clock = clock;
        this.listeners = listeners;
        this.signInLimiter = new AttemptLimiter(AttemptLimiter.DEFAULT_MAX, AttemptLimiter.DEFAULT_WINDOW, clock,
                "Too many setup, unlock or sign-in attempts. Wait a minute and try again.");
        this.reentryLimiter = new AttemptLimiter(AttemptLimiter.DEFAULT_MAX, AttemptLimiter.DEFAULT_WINDOW, clock,
                "Too many wrong master password entries for changes. Wait a minute and try again.");
        this.dir = new DataDirectory(dataDir);
        try {
            this.state = initialState();
        } catch (RuntimeException e) {
            dir.close();
            throw e;
        }
    }

    private State initialState() {
        boolean vaultExists = dir.exists(DataDirectory.VAULT_FILE);
        boolean marker = dir.exists(DataDirectory.MARKER_FILE);
        if (vaultExists || marker) {
            dir.deleteQuietly(DataDirectory.SETUP_CODE_FILE);
        }
        if (vaultExists) {
            try {
                VaultFile.parse(readVaultFile(), kdfPolicy);
            } catch (VaultFile.FormatException e) {
                log.error("Vault file is unusable ({}); the gateway refuses to work. Restore the data volume from a backup.",
                        e.reason());
                return new Blocked(e.reason());
            } catch (DataDirectory.FileTooLargeException e) {
                log.error("Vault file is larger than the format allows; the gateway refuses to work. "
                        + "Restore the data volume from a backup.");
                return new Blocked(BlockReason.MALFORMED_FILE);
            } catch (IOException e) {
                log.error("Vault file cannot be read; the gateway refuses to work.");
                return new Blocked(BlockReason.UNREADABLE);
            }
            if (!marker) {
                try {
                    dir.writeAtomically(DataDirectory.MARKER_FILE, markerBytes());
                } catch (IOException e) {
                    log.warn("Could not restore the vault initialization marker");
                }
            }
            log.info("Vault is locked; unlock it in the admin UI.");
            return new Locked();
        }
        if (marker) {
            log.error("Vault file is missing although the vault was initialized; the gateway refuses to work. "
                    + "Restore the data volume from a backup.");
            return new Blocked(BlockReason.VAULT_FILE_MISSING);
        }
        char[] code = SetupCodes.generate();
        byte[] bytes = (new String(code) + "\n").getBytes(StandardCharsets.US_ASCII);
        try {
            dir.writeAtomically(DataDirectory.SETUP_CODE_FILE, bytes);
            log.info("Vault not initialized. One-time setup code written to {}", dir.resolve(DataDirectory.SETUP_CODE_FILE));
            return new Uninitialized(SetupCodes.digest(code));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot write the setup code file", e);
        } finally {
            VaultCrypto.wipe(code);
            VaultCrypto.wipe(bytes);
        }
    }

    // ===================================================================================== status

    /** Detailed status (never throws). */
    public VaultStatus status() {
        return switch (state) {
            case Uninitialized u -> VaultStatus.UNINITIALIZED;
            case Locked l -> VaultStatus.LOCKED;
            case Blocked b -> VaultStatus.BLOCKED;
            case Unlocked u -> VaultStatus.UNLOCKED;
        };
    }

    /** Present only in {@link VaultStatus#BLOCKED}. */
    public Optional<BlockReason> blockReason() {
        return state instanceof Blocked b ? Optional.of(b.reason()) : Optional.empty();
    }

    @Override
    public VaultState state() {
        return status().toVaultState();
    }

    /** State of the limiter of the unauthenticated entry points: setup, unlock, sign-in while unlocked. */
    public AttemptStatus signInAttemptStatus() {
        return signInLimiter.status();
    }

    /**
     * State of the limiter of master-password re-entries on policy changes (independent of
     * {@link #signInAttemptStatus()}: a flood of the public unlock page does not consume it).
     */
    public AttemptStatus reentryAttemptStatus() {
        return reentryLimiter.status();
    }

    /** Where the one-time setup code is written (for the setup screen hint). */
    public Path setupCodeFile() {
        return dir.resolve(DataDirectory.SETUP_CODE_FILE);
    }

    Instant now() {
        return clock.instant();
    }

    // ===================================================================================== lifecycle

    /**
     * First-start setup. Leaves the vault UNLOCKED with everything disabled.
     *
     * @throws VaultStateException           if not {@link VaultStatus#UNINITIALIZED}
     * @throws GatewayException              RATE_LIMITED; INVALID_ARGUMENT (fields {@code dockerConfirmed},
     *                                       {@code masterPassword})
     * @throws VaultAuthenticationException  WRONG_SETUP_CODE
     */
    public void setup(char[] setupCode, char[] masterPassword, boolean dockerConfirmed) {
        writeLock.lock();
        try {
            if (!(state instanceof Uninitialized u)) {
                throw new VaultStateException(status(), blockReason().orElse(null),
                        "Setup is not possible: the vault is already initialized or blocked.");
            }
            signInLimiter.checkAndRecord();
            if (!dockerConfirmed) {
                throw GatewayException.invalidArgument("dockerConfirmed",
                        "Confirm that the agent has no access to Docker; setup cannot complete without it.");
            }
            validateNewPassword(masterPassword, "masterPassword");
            if (!SetupCodes.matches(u.setupCodeDigest(), setupCode)) {
                throw new VaultAuthenticationException(VaultAuthenticationException.Reason.WRONG_SETUP_CODE);
            }
            if (dir.exists(DataDirectory.VAULT_FILE) || dir.exists(DataDirectory.MARKER_FILE)) {
                throw new VaultStateException(VaultStatus.UNINITIALIZED, null,
                        "Setup is not possible: vault files appeared in the data directory.");
            }
            byte[] dataKey = VaultCrypto.random(VaultCrypto.KEY_BYTES);
            byte[] journalKey = VaultCrypto.random(VaultCrypto.KEY_BYTES);
            byte[] batchKey = VaultCrypto.random(VaultCrypto.KEY_BYTES);
            Session session = new Session(dataKey);
            VaultFile.Header header = wrapDataKey(masterPassword, dataKey);
            VaultContents contents = new VaultContents(PolicySnapshot.initial(), null, List.of(), journalKey, batchKey,
                    GatewaySettings.defaults());
            try {
                writeVault(session, header, contents);
                dir.writeAtomically(DataDirectory.MARKER_FILE, markerBytes());
            } catch (IOException | RuntimeException e) {
                VaultCrypto.wipe(dataKey);
                VaultCrypto.wipe(journalKey);
                VaultCrypto.wipe(batchKey);
                throw e instanceof IOException io ? new UncheckedIOException("Could not write the vault.", io)
                        : (RuntimeException) e;
            }
            dir.deleteQuietly(DataDirectory.SETUP_CODE_FILE);
            VaultCrypto.wipe(u.setupCodeDigest());
            state = new Unlocked(session, header, contents, buildScanner(contents));
            log.info("Vault initialized and unlocked.");
        } finally {
            writeLock.unlock();
        }
        notifyListeners(false);
    }

    /**
     * Unlocks the vault. If it is already unlocked, only verifies the password (admin re-login after the admin
     * session expired) without changing anything. Every call counts toward the sign-in attempt limiter (not the
     * re-entry limiter of policy changes).
     *
     * @throws VaultStateException          if uninitialized or blocked, or if the vault turns out damaged
     *                                      (then the status becomes {@link VaultStatus#BLOCKED})
     * @throws VaultAuthenticationException WRONG_MASTER_PASSWORD
     * @throws GatewayException             RATE_LIMITED
     */
    public void unlock(char[] masterPassword) {
        writeLock.lock();
        try {
            State s = state;
            if (s instanceof Uninitialized) {
                throw new VaultStateException(VaultStatus.UNINITIALIZED, null, "The vault is not set up yet.");
            }
            if (s instanceof Blocked b) {
                throw new VaultStateException(VaultStatus.BLOCKED, b.reason(), blockedMessage());
            }
            signInLimiter.checkAndRecord();
            if (s instanceof Unlocked u) {
                if (!passwordMatches(u, masterPassword)) {
                    throw new VaultAuthenticationException(VaultAuthenticationException.Reason.WRONG_MASTER_PASSWORD);
                }
                return;
            }
            doUnlock(masterPassword);
        } finally {
            writeLock.unlock();
        }
        log.info("Vault unlocked.");
        notifyListeners(false);
    }

    private void doUnlock(char[] password) {
        if (!dir.exists(DataDirectory.VAULT_FILE)) {
            throw block(BlockReason.VAULT_FILE_MISSING);
        }
        VaultFile.Parsed parsed;
        try {
            parsed = VaultFile.parse(readVaultFile(), kdfPolicy);
        } catch (DataDirectory.FileTooLargeException e) {
            throw block(BlockReason.MALFORMED_FILE);
        } catch (IOException e) {
            throw block(BlockReason.UNREADABLE);
        } catch (VaultFile.FormatException e) {
            throw block(e.reason());
        }
        if (password == null || password.length == 0 || password.length > MAX_MASTER_PASSWORD_LENGTH) {
            throw new VaultAuthenticationException(VaultAuthenticationException.Reason.WRONG_MASTER_PASSWORD);
        }
        VaultFile.Header h = parsed.header();
        byte[] dataKey = unwrap(h, password);
        if (dataKey == null) {
            throw new VaultAuthenticationException(VaultAuthenticationException.Reason.WRONG_MASTER_PASSWORD);
        }
        byte[] json = null;
        VaultContents contents;
        try {
            if (dataKey.length != VaultCrypto.KEY_BYTES) {
                throw new IllegalArgumentException("bad data key");
            }
            json = VaultCrypto.decrypt(dataKey, parsed.payloadNonce(), h.payloadAad(), parsed.payloadCiphertext());
            contents = PayloadCodec.decode(json);
        } catch (PayloadCodec.UnsupportedSchemaException e) {
            VaultCrypto.wipe(dataKey);
            throw block(BlockReason.UNSUPPORTED_FORMAT_VERSION);
        } catch (GeneralSecurityException | RuntimeException e) {
            VaultCrypto.wipe(dataKey);
            throw block(BlockReason.INTEGRITY_FAILURE);
        } finally {
            VaultCrypto.wipe(json);
        }
        Session session = new Session(dataKey);
        if (contents.jenkins() != null) {
            session.endpoints.add(contents.jenkins().endpoint());
        }
        lastUsed.clear();
        lastUsedDirty = false;
        state = new Unlocked(session, h, contents, buildScanner(contents));
    }

    /**
     * Manual lock: new calls are rejected immediately, then every {@link VaultLockListener}
     * is notified (cancels in-flight operations, invalidates admin sessions), then pending "last used" times
     * are persisted and the key and secret buffers are wiped. No-op unless unlocked.
     */
    public void lock() {
        writeLock.lock();
        try {
            if (!(state instanceof Unlocked u)) {
                return;
            }
            state = new Locked();
            notifyListeners(true);
            flushAndWipe(u);
        } finally {
            writeLock.unlock();
        }
        log.info("Vault locked.");
    }

    private void flushAndWipe(Unlocked u) {
        if (lastUsedDirty) {
            try {
                writeVault(u.session(), u.header(), mergeLastUsed(u.contents()));
            } catch (IOException | RuntimeException e) {
                log.warn("Could not persist agent token last-used times while locking");
            }
        }
        VaultCrypto.wipe(u.session().dataKey);
        VaultCrypto.wipe(u.contents().journalKey());
        VaultCrypto.wipe(u.contents().batchKey());
        for (JenkinsEndpoint e : u.session().endpoints) {
            e.destroy();
        }
        u.session().endpoints.clear();
        lastUsed.clear();
        lastUsedDirty = false;
    }

    /** Spring shutdown: wipes secrets (without notifying listeners) and releases the directory lock. */
    @Override
    public void destroy() {
        close();
    }

    /** Wipes secrets and releases the data directory lock. Idempotent. */
    public void close() {
        writeLock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            if (state instanceof Unlocked u) {
                state = new Locked();
                flushAndWipe(u);
            }
            dir.close();
        } finally {
            writeLock.unlock();
        }
    }

    private VaultStateException block(BlockReason reason) {
        state = new Blocked(reason);
        log.error("Vault refuses to work ({}). Restore the data volume from a backup.", reason);
        return new VaultStateException(VaultStatus.BLOCKED, reason, blockedMessage());
    }

    private static String blockedMessage() {
        return "The vault file is missing, damaged or of an unknown format. The gateway refuses to work; "
                + "restore the data volume from a backup.";
    }

    // ===================================================================================== mutations (package API)

    /**
     * Runs a master-password-protected change: verifies the password inside the vault (Argon2id + unwrap,
     * constant-time compare), then the revision, then applies {@code change}, increments the revision and
     * writes the file atomically.
     *
     * @return the new revision
     */
    long mutate(char[] masterPassword, long expectedRevision, UnaryOperator<VaultContents> change) {
        writeLock.lock();
        try {
            Unlocked u = requireUnlocked();
            verifyPassword(u, masterPassword);
            checkRevision(u, expectedRevision);
            VaultContents next = change.apply(u.contents()).withRevision(u.contents().revision() + 1);
            commit(u, u.header(), next, null);
            return next.revision();
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * Checks the master password (through the re-entry limiter) and the form revision without changing anything,
     * for a policy change that must do slow work (a network test) between the check and {@link #mutate}, which
     * checks both again.
     */
    void verifyPolicyChange(char[] masterPassword, long expectedRevision) {
        writeLock.lock();
        try {
            Unlocked u = requireUnlocked();
            verifyPassword(u, masterPassword);
            checkRevision(u, expectedRevision);
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * Checks the master password through the re-entry limiter without a revision and without writing anything:
     * the confirmation of actions that are not policy changes but still need the password.
     *
     * @throws VaultAuthenticationException wrong password; {@link GatewayException} VAULT_LOCKED, RATE_LIMITED
     */
    void verifyMasterPassword(char[] masterPassword) {
        writeLock.lock();
        try {
            verifyPassword(requireUnlocked(), masterPassword);
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * Changes the master password: a <b>fresh data key</b> is generated, wrapped under a key derived from the new
     * password (new salt, current default KDF cost), and the payload is re-encrypted with it in the same atomic
     * write. So an old {@code vault.bin} together with the old password does not yield a key that decrypts any
     * later file. The journal-details key and the batch key inside the payload are kept, so older journal details
     * and stored batch values stay readable (decision E9).
     */
    long changeMasterPassword(char[] currentPassword, long expectedRevision, char[] newPassword) {
        writeLock.lock();
        try {
            Unlocked u = requireUnlocked();
            verifyPassword(u, currentPassword);
            checkRevision(u, expectedRevision);
            validateNewPassword(newPassword, "newMasterPassword");
            byte[] newDataKey = VaultCrypto.random(VaultCrypto.KEY_BYTES);
            try {
                VaultFile.Header header = wrapDataKey(newPassword, newDataKey);
                VaultContents next = u.contents().withRevision(u.contents().revision() + 1);
                commit(u, header, next, newDataKey);
                log.info("Master password changed; the vault was re-encrypted with a new data key.");
                return next.revision();
            } finally {
                VaultCrypto.wipe(newDataKey);
            }
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * Records the connection check result if {@code tested} is still the current endpoint (otherwise the
     * result belongs to an older configuration and is discarded). No password, no revision change.
     */
    boolean recordConnectionCheck(JenkinsEndpoint tested, ConnectionCheck check) {
        writeLock.lock();
        try {
            Unlocked u = requireUnlocked();
            JenkinsConfig j = u.contents().jenkins();
            if (j == null || j.endpoint() != tested || check == null) {
                return false;
            }
            ConnectionCheck safe = u.scanner().containsSecret(check.message())
                    ? new ConnectionCheck(check.checkedAt(), check.ok(), "(message withheld)") : check;
            commit(u, u.header(), u.contents().withJenkins(j.withLastCheck(safe)), null);
            return true;
        } finally {
            writeLock.unlock();
        }
    }

    VaultView view() {
        Unlocked u = requireUnlocked();
        VaultContents c = u.contents();
        PolicySnapshot p = c.policy();
        VaultView.JenkinsView jv = VaultView.JenkinsView.NOT_CONFIGURED;
        if (c.jenkins() != null) {
            JenkinsConfig j = c.jenkins();
            JenkinsEndpoint e = j.endpoint();
            jv = new VaultView.JenkinsView(true, e.baseUrl().toString(), e.username(), true, j.tokenUpdatedAt(),
                    e.caPem().orElse(null), e.allowPlainHttp(), j.lastCheck());
        }
        String browserUrl = c.jenkins() == null || c.jenkins().browserUrl() == null ? null
                : c.jenkins().browserUrl().toString();
        List<VaultView.OperationView> ops = new ArrayList<>();
        for (OperationDescriptor d : OperationCatalog.all()) {
            ops.add(new VaultView.OperationView(d.id(), d.riskClass(), d.summary(), p.isEnabled(d.id())));
        }
        Instant now = clock.instant();
        List<VaultView.AgentTokenView> tokens = new ArrayList<>();
        for (AgentTokenRecord t : c.tokens()) {
            tokens.add(new VaultView.AgentTokenView(t.id(), t.name(), t.createdAt(), t.expiresAt(), effectiveLastUsed(t),
                    t.expiredAt(now)));
        }
        return new VaultView(p.revision(), jv, ops, p.allowlist().rules(), p.limits(), tokens, c.settings(),
                browserUrl);
    }

    PolicySnapshot policy() {
        return requireUnlocked().contents().policy();
    }

    /** The stored endpoint, or empty when Jenkins is not configured. @throws GatewayException VAULT_LOCKED */
    Optional<JenkinsEndpoint> configuredEndpoint() {
        JenkinsConfig j = requireUnlocked().contents().jenkins();
        return j == null ? Optional.empty() : Optional.of(j.endpoint());
    }

    JenkinsEndpoint endpoint() {
        JenkinsConfig j = requireUnlocked().contents().jenkins();
        if (j == null) {
            throw GatewayException.jenkinsNotConfigured();
        }
        return j.endpoint();
    }

    // ===================================================================================== ports

    @Override
    public Optional<AgentPrincipal> verify(CharSequence presentedToken) {
        Unlocked u = requireUnlocked();
        if (!AgentTokens.isWellFormed(presentedToken)) {
            return Optional.empty();
        }
        byte[] digest = AgentTokens.digest(presentedToken);
        AgentTokenRecord match = null;
        for (AgentTokenRecord t : u.contents().tokens()) {
            boolean eq = AgentTokens.digestEquals(digest, t.digest()); // constant time, no early exit
            if (eq && match == null) {
                match = t;
            }
        }
        if (match == null) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        if (match.expiredAt(now)) {
            return Optional.empty();
        }
        lastUsed.put(match.id(), now);
        lastUsedDirty = true;
        return Optional.of(new AgentPrincipal(match.name(), match.id(), match.createdAt(), match.expiresAt()));
    }

    @Override
    public boolean isValid(String tokenId) {
        Unlocked u = requireUnlocked();
        if (tokenId == null) {
            return false;
        }
        Instant now = clock.instant();
        for (AgentTokenRecord t : u.contents().tokens()) {
            if (t.id().equals(tokenId)) {
                return !t.expiredAt(now);
            }
        }
        return false; // revoked (removed) or never existed
    }

    @Override
    public Optional<SecretKey> journalKey() {
        State s = state;
        if (!(s instanceof Unlocked u)) {
            return Optional.empty();
        }
        SecretKey key = new SecretKeySpec(u.contents().journalKey(), "AES");
        return state == s ? Optional.of(key) : Optional.empty();
    }

    @Override
    public Optional<SecretKey> batchKey() {
        State s = state;
        if (!(s instanceof Unlocked u) || u.contents().batchKey() == null) {
            return Optional.empty();
        }
        SecretKey key = new SecretKeySpec(u.contents().batchKey(), "AES");
        return state == s ? Optional.of(key) : Optional.empty();
    }

    @Override
    public Optional<GatewaySettings> current() {
        return state instanceof Unlocked u ? Optional.of(u.contents().settings()) : Optional.empty();
    }

    /** @throws GatewayException VAULT_LOCKED when not unlocked (fail closed: nothing may be sent unscanned) */
    @Override
    public Scanner newScanner() {
        return requireUnlocked().scanner().newScanner();
    }

    /** @throws GatewayException VAULT_LOCKED when not unlocked */
    @Override
    public int maxSecretBytes() {
        return requireUnlocked().scanner().maxSecretBytes();
    }

    /** @throws GatewayException VAULT_LOCKED when not unlocked */
    @Override
    public boolean secretMayContainLineFeed() {
        return requireUnlocked().scanner().secretMayContainLineFeed();
    }

    // ===================================================================================== internals

    private Unlocked requireUnlocked() {
        State s = state;
        if (s instanceof Unlocked u) {
            return u;
        }
        if (s instanceof Uninitialized) {
            throw GatewayException.vaultUninitialized();
        }
        throw GatewayException.vaultLocked();
    }

    /** Master-password re-entry of a policy change: its own limiter, checked before any Argon2id work. */
    private void verifyPassword(Unlocked u, char[] password) {
        reentryLimiter.check();
        if (!passwordMatches(u, password)) {
            reentryLimiter.record();
            throw new VaultAuthenticationException(VaultAuthenticationException.Reason.WRONG_MASTER_PASSWORD);
        }
    }

    private boolean passwordMatches(Unlocked u, char[] password) {
        if (password == null || password.length == 0 || password.length > MAX_MASTER_PASSWORD_LENGTH) {
            return false;
        }
        byte[] key = unwrap(u.header(), password);
        if (key == null) {
            return false;
        }
        try {
            return MessageDigest.isEqual(key, u.session().dataKey);
        } finally {
            VaultCrypto.wipe(key);
        }
    }

    /** Derives the KEK and unwraps the data key; {@code null} if authentication fails. */
    private static byte[] unwrap(VaultFile.Header h, char[] password) {
        byte[] kek = VaultCrypto.deriveKek(password, h.salt(), h.kdf());
        try {
            return VaultCrypto.decrypt(kek, h.wrapNonce(), h.keyWrapAad(), h.wrappedKey());
        } catch (GeneralSecurityException e) {
            return null;
        } finally {
            VaultCrypto.wipe(kek);
        }
    }

    private VaultFile.Header wrapDataKey(char[] password, byte[] dataKey) {
        KdfParams kdf = kdfPolicy.defaults();
        byte[] salt = VaultCrypto.random(VaultCrypto.SALT_BYTES);
        byte[] nonce = VaultCrypto.random(VaultCrypto.NONCE_BYTES);
        byte[] kek = VaultCrypto.deriveKek(password, salt, kdf);
        try {
            byte[] wrapped = VaultCrypto.encrypt(kek, nonce, VaultFile.Header.keyWrapAad(kdf, salt), dataKey);
            return new VaultFile.Header(kdf, salt, nonce, wrapped);
        } finally {
            VaultCrypto.wipe(kek);
        }
    }

    private static void checkRevision(Unlocked u, long expectedRevision) {
        long current = u.contents().revision();
        if (current != expectedRevision) {
            throw new VaultConflictException(expectedRevision, current);
        }
    }

    static void validateNewPassword(char[] password, String field) {
        if (password == null || password.length < MIN_MASTER_PASSWORD_LENGTH) {
            throw GatewayException.invalidArgument(field,
                    "The master password must be at least " + MIN_MASTER_PASSWORD_LENGTH + " characters long.");
        }
        if (password.length > MAX_MASTER_PASSWORD_LENGTH) {
            throw GatewayException.invalidArgument(field,
                    "The master password must be at most " + MAX_MASTER_PASSWORD_LENGTH + " characters long.");
        }
    }

    /**
     * Writes, then publishes the new state (only after the file is durable).
     *
     * @param newDataKey {@code null} to keep the session's data key; otherwise the payload is encrypted with this
     *                   key and, only after the write succeeded, it replaces the session's key (copied in place)
     */
    private void commit(Unlocked u, VaultFile.Header header, VaultContents next, byte[] newDataKey) {
        VaultContents merged = mergeLastUsed(next);
        if (merged.jenkins() != null) {
            JenkinsEndpoint e = merged.jenkins().endpoint();
            if (u.session().endpoints.stream().noneMatch(x -> x == e)) {
                u.session().endpoints.add(e); // destroyed on lock
            }
        }
        byte[] key = newDataKey == null ? u.session().dataKey : newDataKey;
        try {
            writeVault(key, header, merged);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not write the vault file.", e);
        }
        if (newDataKey != null) {
            if (newDataKey.length != u.session().dataKey.length) {
                throw new IllegalStateException("data key length mismatch");
            }
            System.arraycopy(newDataKey, 0, u.session().dataKey, 0, newDataKey.length);
        }
        state = new Unlocked(u.session(), header, merged, buildScanner(merged));
    }

    private void writeVault(Session session, VaultFile.Header header, VaultContents contents) throws IOException {
        writeVault(session.dataKey, header, contents);
    }

    private void writeVault(byte[] dataKey, VaultFile.Header header, VaultContents contents) throws IOException {
        byte[] json = PayloadCodec.encode(contents);
        try {
            byte[] nonce = VaultCrypto.random(VaultCrypto.NONCE_BYTES);
            byte[] ciphertext = VaultCrypto.encrypt(dataKey, nonce, header.payloadAad(), json);
            dir.writeAtomically(DataDirectory.VAULT_FILE, VaultFile.encode(header, nonce, ciphertext));
        } finally {
            VaultCrypto.wipe(json);
        }
    }

    private VaultContents mergeLastUsed(VaultContents c) {
        lastUsedDirty = false;
        if (lastUsed.isEmpty()) {
            return c;
        }
        List<AgentTokenRecord> tokens = new ArrayList<>(c.tokens().size());
        for (AgentTokenRecord t : c.tokens()) {
            Instant eff = effectiveLastUsed(t);
            tokens.add(eff != null && !eff.equals(t.lastUsedAt()) ? t.withLastUsedAt(eff) : t);
        }
        lastUsed.keySet().retainAll(tokens.stream().map(AgentTokenRecord::id).toList());
        return c.withTokens(tokens);
    }

    private Instant effectiveLastUsed(AgentTokenRecord t) {
        Instant mem = lastUsed.get(t.id());
        Instant stored = t.lastUsedAt();
        if (mem == null) {
            return stored;
        }
        return stored == null || mem.isAfter(stored) ? mem : stored;
    }

    /** Jenkins token, {@code base64(user:token)} and the agent token digests ({@link SecretScanner#forEndpoint}). */
    private static SecretScanner buildScanner(VaultContents c) {
        return SecretScanner.forEndpoint(c.jenkins() == null ? null : c.jenkins().endpoint(),
                c.tokens().stream().map(AgentTokenRecord::digest).toList());
    }

    /** Reads {@code vault.bin}, never allocating more than the format's maximum size. */
    private byte[] readVaultFile() throws IOException {
        return dir.read(DataDirectory.VAULT_FILE, VaultFile.MAX_FILE_BYTES);
    }

    private static byte[] markerBytes() {
        return ("jenkins-ai-gateway vault initialized; format " + VaultFile.FORMAT_VERSION + "\n")
                .getBytes(StandardCharsets.US_ASCII);
    }

    private void notifyListeners(boolean lock) {
        List<VaultLockListener> ls;
        try {
            ls = listeners.get();
        } catch (RuntimeException e) {
            log.warn("Could not resolve vault lock listeners: {}", e.getClass().getSimpleName());
            return;
        }
        for (VaultLockListener l : ls) {
            try {
                if (lock) {
                    l.onLock();
                } else {
                    l.onUnlock();
                }
            } catch (RuntimeException e) {
                log.warn("Vault lock listener {} failed: {}", l.getClass().getName(), e.getClass().getSimpleName());
            }
        }
    }

    @Override
    public String toString() {
        return "VaultManager[" + status() + "]";
    }
}
