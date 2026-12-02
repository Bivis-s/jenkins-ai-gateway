package io.jgw.vault;

import static io.jgw.vault.VaultTestSupport.JENKINS_TOKEN;
import static io.jgw.vault.VaultTestSupport.OTHER_PASSWORD;
import static io.jgw.vault.VaultTestSupport.PASSWORD;
import static io.jgw.vault.VaultTestSupport.containsText;
import static io.jgw.vault.VaultTestSupport.newManager;
import static io.jgw.vault.VaultTestSupport.setUp;
import static io.jgw.vault.VaultTestSupport.vaultBytes;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.core.AgentPrincipal;
import io.jgw.core.AllowRule;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.JobName;
import io.jgw.core.Limits;
import io.jgw.core.OperationCatalog;
import io.jgw.core.Permission;
import io.jgw.core.PolicySnapshot;
import io.jgw.core.RiskClass;
import io.jgw.vault.VaultTestSupport.MutableClock;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class VaultAdminServiceTest {

    @TempDir
    Path dir;

    final MutableClock clock = new MutableClock();
    VaultManager vault;
    VaultAdminService admin;

    @BeforeEach
    void setUpVault() throws IOException {
        vault = setUp(dir, clock);
        admin = new VaultAdminService(vault);
        clock.advance(Duration.ofMinutes(2)); // the setup attempt leaves the limiter window
    }

    @AfterEach
    void closeVault() {
        if (vault != null) {
            vault.close();
        }
    }

    private static char[] pw() {
        return PASSWORD.toCharArray();
    }

    private long rev() {
        return admin.view().revision();
    }

    private void restart() {
        vault.close();
        vault = newManager(dir, clock);
        admin = new VaultAdminService(vault);
    }

    private long configureJenkins() {
        return admin.updateJenkinsConnection(pw(), rev(),
                new JenkinsConnectionUpdate("https://ci.example.com/jenkins/", "bot", JENKINS_TOKEN.toCharArray(), null, false));
    }

    private static Consumer<GatewayException> invalid(String field) {
        return e -> {
            assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
            assertThat(e.field()).isEqualTo(field);
        };
    }

    @Test
    void aShortJenkinsTokenIsRefusedAndChangesNothing() {
        configureJenkins();
        VaultView before = admin.view();
        assertThatThrownBy(() -> admin.updateJenkinsConnection(pw(), rev(),
                new JenkinsConnectionUpdate("https://ci.example.com/jenkins/", "bot", "also-short".toCharArray(), null, false)))
                .isInstanceOfSatisfying(GatewayException.class, invalid("token")).hasMessageNotContaining("also-short");
        assertThat(admin.view()).isEqualTo(before);
        assertThat(new VaultJenkinsEndpointProvider(vault).current().apiTokenCopy()).isEqualTo(JENKINS_TOKEN.toCharArray());
    }

    @Test
    void theLeakScannerAlsoDetectsTheBasicCredentialOfTheStoredToken() {
        configureJenkins();
        String basic = Base64.getEncoder().encodeToString(("bot:" + JENKINS_TOKEN).getBytes(StandardCharsets.UTF_8));
        var scanner = vault.newScanner();
        assertThat(scanner.feed("harmless log line\n")).isFalse();
        assertThat(scanner.feed("Authorization: Basic " + basic)).isTrue();
        assertThat(vault.newScanner().feed("token " + JENKINS_TOKEN)).isTrue();
        // also after a restart (the scanner is rebuilt from the stored vault)
        restart();
        vault.unlock(pw());
        assertThat(vault.newScanner().feed(basic)).isTrue();
    }

    // ------------------------------------------------------------------------------- password re-verification

    @Test
    void everyMutationWithWrongPasswordChangesNothingAndCountsTowardTheLimiter() throws IOException {
        configureJenkins();
        long revision = rev();
        byte[] before = vaultBytes(dir);
        char[] wrong = "definitely wrong pw".toCharArray();
        List<Runnable> mutations = List.of(
                () -> admin.updateJenkinsConnection(wrong, revision,
                        new JenkinsConnectionUpdate("https://other.example.com", "x", "t".toCharArray(), null, false)),
                () -> admin.setOperationEnabled(wrong, revision, "jobs.list", true),
                () -> admin.setOperationsEnabled(wrong, revision, RiskClass.READ, List.of("jobs.list"), true),
                () -> admin.addRule(wrong, revision, AllowRule.of("a/**", true, true, true)),
                () -> admin.replaceRules(wrong, revision, List.of(AllowRule.of("a/b", true, false, false))),
                () -> admin.updateLimits(wrong, revision, Limits.defaults()),
                () -> admin.createAgentToken(wrong, revision, "agent", null, true),
                () -> admin.changeMasterPassword(wrong, revision, OTHER_PASSWORD.toCharArray()),
                () -> admin.updateRule(wrong, revision, "x", AllowRule.of("y", true, false, false)),
                () -> admin.deleteRule(wrong, revision, "x"));
        for (Runnable m : mutations) {
            assertThatThrownBy(m::run).isInstanceOf(VaultAuthenticationException.class);
        }
        assertThat(admin.reentryAttemptStatus().attemptsInWindow()).isEqualTo(10);
        assertThat(admin.reentryAttemptStatus().limited()).isTrue();
        // re-entry limiter full: even the right password is refused before any work, for every change
        assertThatThrownBy(() -> admin.revokeAgentToken(pw(), revision, "tok_x"))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.RATE_LIMITED));
        assertThatThrownBy(() -> admin.changeMasterPassword(pw(), revision, OTHER_PASSWORD.toCharArray()))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.RATE_LIMITED));
        assertThat(admin.reentryAttemptStatus().attemptsInWindow()).isEqualTo(10); // refused calls did no work
        // the sign-in limiter is a separate bucket: wrong re-entries do not consume it
        assertThat(admin.signInAttemptStatus().attemptsInWindow()).isZero();
        admin.unlock(pw()); // sign-in while unlocked still works
        assertThat(vaultBytes(dir)).isEqualTo(before);
        assertThat(rev()).isEqualTo(revision);
        assertThat(new VaultPolicyProvider(vault).current().enabledOperations()).isEmpty();
        assertThat(admin.view().agentTokens()).isEmpty();
        assertThat(admin.view().jenkins().url()).isEqualTo("https://ci.example.com/jenkins");

        clock.advance(Duration.ofSeconds(61));
        assertThat(admin.setOperationEnabled(pw(), revision, "jobs.list", true)).isEqualTo(revision + 1);
    }

    @Test
    void nullOrEmptyPasswordIsRejected() {
        assertThatThrownBy(() -> admin.disableAllOperations(null, 0)).isInstanceOf(VaultAuthenticationException.class);
        assertThatThrownBy(() -> admin.disableAllOperations(new char[0], 0)).isInstanceOf(VaultAuthenticationException.class);
        assertThat(rev()).isZero();
    }

    @Test
    void staleRevisionIsAConflictAndChangesNothing() throws IOException {
        long r1 = admin.setOperationEnabled(pw(), 0, "jobs.list", true);
        assertThat(r1).isEqualTo(1);
        byte[] before = vaultBytes(dir);
        assertThatThrownBy(() -> admin.setOperationEnabled(pw(), 0, "jobs.get", true))
                .isInstanceOfSatisfying(VaultConflictException.class, e -> {
                    assertThat(e.expectedRevision()).isZero();
                    assertThat(e.currentRevision()).isEqualTo(1);
                });
        assertThatThrownBy(() -> admin.setOperationEnabled(pw(), 2, "jobs.get", true)).isInstanceOf(VaultConflictException.class);
        assertThat(vaultBytes(dir)).isEqualTo(before);
        assertThat(new VaultPolicyProvider(vault).current().enabledOperations()).containsExactly("jobs.list");
        assertThat(admin.reentryAttemptStatus().attemptsInWindow()).isZero(); // correct password is not an attempt failure
    }

    @Test
    void unlockFloodDoesNotBlockPolicyChangesOfTheSignedInAdmin() throws IOException {
        CreatedAgentToken token = admin.createAgentToken(pw(), rev(), "agent", null, true);
        // Any local process can post wrong passwords to the public unlock page (sign-in while unlocked).
        for (int i = 0; i < 15; i++) {
            try {
                admin.unlock("attacker guess pw".toCharArray());
            } catch (VaultAuthenticationException | GatewayException expected) {
                // wrong password, then RATE_LIMITED
            }
        }
        assertThat(admin.signInAttemptStatus().limited()).isTrue();
        // the flood still rate-limits unlock/sign-in, even with the right password
        assertThatThrownBy(() -> admin.unlock(pw()))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.RATE_LIMITED));
        // ...but the re-entry bucket is untouched: the admin can still revoke the token and disable operations
        assertThat(admin.reentryAttemptStatus().attemptsInWindow()).isZero();
        long r = admin.revokeAgentToken(pw(), rev(), token.id());
        assertThat(admin.setOperationEnabled(pw(), r, "jobs.list", false)).isEqualTo(r + 1);
        assertThat(vault.verify(token.plaintext())).isEmpty();
        assertThat(admin.signInAttemptStatus().limited()).isTrue();
    }

    @Test
    void emergencyLockNeedsNoPasswordAndWorksWithBothLimitersFull() {
        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(() -> admin.unlock("attacker guess pw".toCharArray())).isInstanceOf(VaultAuthenticationException.class);
            assertThatThrownBy(() -> admin.disableAllOperations("attacker guess pw".toCharArray(), rev()))
                    .isInstanceOf(VaultAuthenticationException.class);
        }
        assertThat(admin.signInAttemptStatus().limited()).isTrue();
        assertThat(admin.reentryAttemptStatus().limited()).isTrue();
        admin.lock();
        assertThat(admin.status()).isEqualTo(VaultStatus.LOCKED);
    }

    @Test
    void signInAndReentryBucketsAreIndependent() throws IOException {
        // A wrong re-entry never shows up in the sign-in bucket and vice versa.
        assertThatThrownBy(() -> admin.disableAllOperations("definitely wrong pw".toCharArray(), rev()))
                .isInstanceOf(VaultAuthenticationException.class);
        assertThat(admin.reentryAttemptStatus().attemptsInWindow()).isEqualTo(1);
        assertThat(admin.signInAttemptStatus().attemptsInWindow()).isZero();
        assertThatThrownBy(() -> admin.unlock("definitely wrong pw".toCharArray()))
                .isInstanceOf(VaultAuthenticationException.class);
        assertThat(admin.reentryAttemptStatus().attemptsInWindow()).isEqualTo(1);
        assertThat(admin.signInAttemptStatus().attemptsInWindow()).isEqualTo(1);
    }

    // ------------------------------------------------------------------------------- Jenkins connection

    @Test
    void jenkinsConnectionRequiresTokenInitially() {
        assertThatThrownBy(() -> admin.updateJenkinsConnection(pw(), 0,
                new JenkinsConnectionUpdate("https://ci.example.com", "bot", null, null, false)))
                .isInstanceOfSatisfying(GatewayException.class, invalid("token"));
        assertThatThrownBy(() -> admin.updateJenkinsConnection(pw(), 0,
                new JenkinsConnectionUpdate("https://ci.example.com", "bot", new char[0], null, false)))
                .isInstanceOfSatisfying(GatewayException.class, invalid("token"));
        assertThat(admin.view().jenkins().configured()).isFalse();
    }

    @Test
    void jenkinsConnectionSavedAndExposedOnlyThroughEndpointPort() {
        long r = configureJenkins();
        VaultView.JenkinsView j = admin.view().jenkins();
        assertThat(j.configured()).isTrue();
        assertThat(j.url()).isEqualTo("https://ci.example.com/jenkins");
        assertThat(j.username()).isEqualTo("bot");
        assertThat(j.tokenSet()).isTrue();
        assertThat(j.tokenUpdatedAt()).isEqualTo(clock.instant());
        assertThat(j.lastCheck()).isNull();
        JenkinsEndpoint e = new VaultJenkinsEndpointProvider(vault).current();
        assertThat(new String(e.apiTokenCopy())).isEqualTo(JENKINS_TOKEN);
        assertThat(r).isEqualTo(1);
    }

    @Test
    void urlOriginChangeWithoutNewTokenIsRejected() {
        configureJenkins();
        for (String url : List.of("https://evil.example.com/jenkins", "https://ci.example.com:8443/jenkins")) {
            assertThatThrownBy(() -> admin.updateJenkinsConnection(pw(), rev(),
                    new JenkinsConnectionUpdate(url, "bot", null, null, false)))
                    .isInstanceOfSatisfying(GatewayException.class, invalid("token"));
        }
        // http on the same host: different origin too
        assertThatThrownBy(() -> admin.updateJenkinsConnection(pw(), rev(),
                new JenkinsConnectionUpdate("http://ci.example.com/jenkins", "bot", null, null, true)))
                .isInstanceOfSatisfying(GatewayException.class, invalid("token"));
        assertThat(admin.view().jenkins().url()).isEqualTo("https://ci.example.com/jenkins");
    }

    @Test
    void sameOriginChangeKeepsStoredToken() {
        configureJenkins();
        Instant tokenSetAt = admin.view().jenkins().tokenUpdatedAt();
        clock.advance(Duration.ofHours(1));
        admin.updateJenkinsConnection(pw(), rev(),
                new JenkinsConnectionUpdate("https://CI.example.com:443/other", "bot2", null, null, false));
        VaultView.JenkinsView j = admin.view().jenkins();
        assertThat(j.url()).isEqualTo("https://ci.example.com:443/other");
        assertThat(j.username()).isEqualTo("bot2");
        assertThat(j.tokenUpdatedAt()).isEqualTo(tokenSetAt);
        assertThat(new String(new VaultJenkinsEndpointProvider(vault).current().apiTokenCopy())).isEqualTo(JENKINS_TOKEN);
    }

    @Test
    void newOriginWithNewTokenIsAccepted() {
        configureJenkins();
        admin.updateJenkinsConnection(pw(), rev(),
                new JenkinsConnectionUpdate("https://jenkins2.example.com", "bot", "new-token-0123456789abcdef".toCharArray(), null, false));
        assertThat(new String(new VaultJenkinsEndpointProvider(vault).current().apiTokenCopy())).isEqualTo("new-token-0123456789abcdef");
    }

    @Test
    void plainHttpRequiresExplicitFlag() {
        assertThatThrownBy(() -> admin.updateJenkinsConnection(pw(), 0,
                new JenkinsConnectionUpdate("http://ci.example.com", "bot", JENKINS_TOKEN.toCharArray(), null, false)))
                .isInstanceOfSatisfying(GatewayException.class, invalid("url"));
        admin.updateJenkinsConnection(pw(), 0,
                new JenkinsConnectionUpdate("http://ci.example.com", "bot", JENKINS_TOKEN.toCharArray(), null, true));
        assertThat(admin.view().jenkins().allowPlainHttp()).isTrue();
    }

    @Test
    void invalidUrlsAreRejected() {
        for (String url : List.of("", "ci.example.com", "ftp://ci.example.com", "https://user:pw@ci.example.com",
                "https://ci.example.com/?a=b", "https://ci.example.com/#x", "https://ci.example.com/a/../b", "https:// bad")) {
            assertThatThrownBy(() -> admin.updateJenkinsConnection(pw(), 0,
                    new JenkinsConnectionUpdate(url, "bot", JENKINS_TOKEN.toCharArray(), null, false)))
                    .as(url).isInstanceOfSatisfying(GatewayException.class, invalid("url"));
        }
        assertThatThrownBy(() -> admin.updateJenkinsConnection(pw(), 0,
                new JenkinsConnectionUpdate("https://ci.example.com", " ", JENKINS_TOKEN.toCharArray(), null, false)))
                .isInstanceOfSatisfying(GatewayException.class, invalid("username"));
        assertThat(rev()).isZero();
    }

    @Test
    void caPemMustBeX509Certificates() throws Exception {
        for (String pem : List.of("not a pem", "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n",
                "-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----\n")) {
            assertThatThrownBy(() -> admin.updateJenkinsConnection(pw(), 0,
                    new JenkinsConnectionUpdate("https://ci.example.com", "bot", JENKINS_TOKEN.toCharArray(), pem, false)))
                    .isInstanceOfSatisfying(GatewayException.class, invalid("caPem"));
        }
        String pem = somePublicCaPem();
        admin.updateJenkinsConnection(pw(), 0,
                new JenkinsConnectionUpdate("https://ci.example.com", "bot", JENKINS_TOKEN.toCharArray(), pem, false));
        assertThat(admin.view().jenkins().caPem()).isEqualTo(pem.strip() + "\n");
        assertThat(new VaultJenkinsEndpointProvider(vault).current().caPem()).isPresent();
        // blank = none
        admin.updateJenkinsConnection(pw(), rev(), new JenkinsConnectionUpdate("https://ci.example.com", "bot", null, "  ", false));
        assertThat(admin.view().jenkins().caPem()).isNull();
    }

    /**
     * Decision H21: the listeners hear of a saved connection with another URL or user name (the waiting runs of delayed
     * batches then end); a new token, CA PEM or plain-HTTP mark alone is the same Jenkins and tells nobody, and neither
     * does a save that fails.
     */
    @Test
    void onlyAnotherUrlOrUserNameIsAChangeOfTheJenkinsConnection() throws Exception {
        java.util.concurrent.atomic.AtomicInteger heard = new java.util.concurrent.atomic.AtomicInteger();
        admin = new VaultAdminService(vault, () -> List.of(heard::incrementAndGet));
        admin.updateJenkinsConnection(pw(), rev(), new JenkinsConnectionUpdate("https://ci.example.com/jenkins/", "bot",
                JENKINS_TOKEN.toCharArray(), null, false));
        assertThat(heard).as("the first connection replaces nothing").hasValue(0);

        admin.updateJenkinsConnection(pw(), rev(), new JenkinsConnectionUpdate("https://ci.example.com/jenkins/", "bot",
                "new-token-0123456789abcdef".toCharArray(), null, false));
        admin.updateJenkinsConnection(pw(), rev(), new JenkinsConnectionUpdate("https://ci.example.com/jenkins/", "bot",
                null, somePublicCaPem(), false));
        admin.updateJenkinsConnection(pw(), rev(), new JenkinsConnectionUpdate("https://ci.example.com/jenkins/", "bot",
                null, null, true));
        assertThat(heard).as("token, CA PEM and plain-HTTP mark only").hasValue(0);
        assertThatThrownBy(() -> admin.updateJenkinsConnection(pw(), rev(), new JenkinsConnectionUpdate(
                "https://other.example.com", "bot", null, null, false)))
                .isInstanceOfSatisfying(GatewayException.class, invalid("token"));
        assertThat(heard).as("nothing saved").hasValue(0);

        admin.updateJenkinsConnection(pw(), rev(), new JenkinsConnectionUpdate("https://ci.example.com/other/", "bot",
                null, null, false));
        assertThat(heard).as("another URL (path)").hasValue(1);
        admin.updateJenkinsConnection(pw(), rev(), new JenkinsConnectionUpdate("https://ci.example.com/other/", "bot2",
                null, null, false));
        assertThat(heard).as("another user name").hasValue(2);
        admin.updateJenkinsConnection(pw(), rev(), new JenkinsConnectionUpdate("https://jenkins2.example.com", "bot2",
                "new-token-0123456789abcdef".toCharArray(), null, false));
        assertThat(heard).as("another origin").hasValue(3);

        admin = new VaultAdminService(vault, () -> List.of(() -> {
            throw new IllegalStateException("listener failed");
        }));
        long before = rev();
        admin.updateJenkinsConnection(pw(), rev(), new JenkinsConnectionUpdate("https://jenkins2.example.com", "bot3",
                null, null, false));
        assertThat(rev()).as("a failing listener does not undo the save").isGreaterThan(before);
    }

    private static String somePublicCaPem() throws Exception {
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        try (InputStream in = new FileInputStream(Path.of(System.getProperty("java.home"), "lib", "security", "cacerts").toFile())) {
            ks.load(in, "changeit".toCharArray());
        }
        String alias = Collections.list(ks.aliases()).stream().filter(a -> {
            try {
                return ks.isCertificateEntry(a);
            } catch (Exception e) {
                return false;
            }
        }).findFirst().orElseThrow();
        Certificate c = ks.getCertificate(alias);
        return "-----BEGIN CERTIFICATE-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(c.getEncoded())
                + "\n-----END CERTIFICATE-----\n";
    }

    // ------------------------------------------------------------------------------- secrets never leak

    @Test
    void secretsNeverAppearInViewToStringOrVaultFile() throws IOException {
        configureJenkins();
        CreatedAgentToken created = admin.createAgentToken(pw(), rev(), "claude", null, true);
        admin.setOperationEnabled(pw(), rev(), "jobs.list", true);
        admin.changeMasterPassword(pw(), rev(), OTHER_PASSWORD.toCharArray());

        VaultView view = admin.view();
        for (String secret : List.of(JENKINS_TOKEN, created.plaintext(), PASSWORD, OTHER_PASSWORD)) {
            assertThat(view.toString()).doesNotContain(secret);
            assertThat(vault.toString()).doesNotContain(secret);
            assertThat(created.toString()).doesNotContain(created.plaintext());
            assertThat(containsText(vaultBytes(dir), secret)).as("vault file contains a secret").isFalse();
            for (Path p : java.nio.file.Files.list(dir).toList()) {
                if (java.nio.file.Files.isRegularFile(p) && !p.getFileName().toString().equals(".lock")) {
                    assertThat(containsText(java.nio.file.Files.readAllBytes(p), secret)).as(p.toString()).isFalse();
                }
            }
        }
        assertThat(new JenkinsConnectionUpdate("https://x", "u", JENKINS_TOKEN.toCharArray(), null, false).toString())
                .doesNotContain(JENKINS_TOKEN);
        assertThat(new VaultJenkinsEndpointProvider(vault).current().toString()).doesNotContain(JENKINS_TOKEN);
        // the view record has no accessor that could carry the token
        assertThat(VaultView.JenkinsView.class.getRecordComponents()).extracting(c -> c.getName())
                .doesNotContain("token", "apiToken");
    }

    @Test
    void secretLeakDetectorFollowsTokenChangesAndFailsClosedWhenLocked() {
        assertThat(vault.containsSecret("nothing configured")).isFalse();
        configureJenkins();
        assertThat(vault.containsSecret("log ... " + JENKINS_TOKEN + " ...")).isTrue();
        CreatedAgentToken t = admin.createAgentToken(pw(), rev(), "claude", null, true);
        assertThat(vault.containsSecret("echo " + t.plaintext())).isTrue();
        byte[] bytes = ("x" + t.plaintext()).getBytes(StandardCharsets.UTF_8);
        assertThat(vault.containsSecret(bytes, 0, bytes.length)).isTrue();
        admin.revokeAgentToken(pw(), rev(), t.id());
        assertThat(vault.containsSecret("echo " + t.plaintext())).isFalse();
        admin.updateJenkinsConnection(pw(), rev(),
                new JenkinsConnectionUpdate("https://other.example.com", "bot", "replacement-token-0123456789".toCharArray(), null, false));
        assertThat(vault.containsSecret(JENKINS_TOKEN)).isFalse();
        assertThat(vault.containsSecret("replacement-token-0123456789")).isTrue();
        vault.lock();
        assertThatThrownBy(vault::newScanner)
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.VAULT_LOCKED));
    }

    // ------------------------------------------------------------------------------- connection check

    @Test
    void connectionCheckIsRecordedWithoutRevisionChange() {
        configureJenkins();
        long r = rev();
        JenkinsEndpoint e = new VaultJenkinsEndpointProvider(vault).current();
        assertThat(admin.recordConnectionCheck(e, new ConnectionCheck(clock.instant(), true, "OK: Jenkins 2.500\n"))).isTrue();
        assertThat(rev()).isEqualTo(r);
        assertThat(admin.view().jenkins().lastCheck()).isEqualTo(new ConnectionCheck(clock.instant(), true, "OK: Jenkins 2.500"));
        // a form opened before the check still works
        admin.setOperationEnabled(pw(), r, "jobs.list", true);

        // secrets are withheld
        admin.recordConnectionCheck(e, new ConnectionCheck(clock.instant(), false, "echo " + JENKINS_TOKEN));
        assertThat(admin.view().jenkins().lastCheck().message()).doesNotContain(JENKINS_TOKEN);

        // persisted
        restart();
        admin.unlock(pw());
        assertThat(admin.view().jenkins().lastCheck().ok()).isFalse();

        // stale endpoint (config changed meanwhile) is discarded
        JenkinsEndpoint old = new VaultJenkinsEndpointProvider(vault).current();
        admin.updateJenkinsConnection(pw(), rev(),
                new JenkinsConnectionUpdate("https://ci.example.com/jenkins", "bot", "t2-0123456789abcdefghij".toCharArray(), null, false));
        assertThat(admin.view().jenkins().lastCheck()).isNull();
        assertThat(admin.recordConnectionCheck(old, new ConnectionCheck(clock.instant(), true, "ok"))).isFalse();
        assertThat(admin.view().jenkins().lastCheck()).isNull();
    }

    // ------------------------------------------------------------------------------- operations

    @Test
    void operationsToggleAndPolicyReflectsLatestState() {
        PolicyProviderProbe p = new PolicyProviderProbe(new VaultPolicyProvider(vault));
        admin.setOperationEnabled(pw(), rev(), "builds.trigger", true);
        assertThat(p.current().isEnabled("builds.trigger")).isTrue();
        admin.setOperationEnabled(pw(), rev(), "builds.trigger", false);
        assertThat(p.current().isEnabled("builds.trigger")).isFalse(); // effective on the next request
        assertThatThrownBy(() -> admin.setOperationEnabled(pw(), rev(), "script.console", true))
                .isInstanceOfSatisfying(GatewayException.class, invalid("operationId"));
        assertThat(p.current().revision()).isEqualTo(rev());
    }

    record PolicyProviderProbe(VaultPolicyProvider provider) {
        PolicySnapshot current() {
            return provider.current();
        }
    }

    // ------------------------------------------------------------------------------- allowlist & limits

    @Test
    void allowlistRulesCrud() {
        admin.addRule(pw(), rev(), AllowRule.of("team/**", true, false, false));
        admin.addRule(pw(), rev(), AllowRule.of("team/app", true, true, false));
        assertThatThrownBy(() -> admin.addRule(pw(), rev(), AllowRule.of("team/app", true, false, false)))
                .isInstanceOfSatisfying(GatewayException.class, invalid("pattern"));
        admin.updateRule(pw(), rev(), "team/app", new AllowRule("team/app", true, true, true,
                Map.of("ENV", List.of("dev")), "note"));
        PolicySnapshot p = new VaultPolicyProvider(vault).current();
        assertThat(p.allowlist().allows(JobName.parse("team/app"), Permission.STOP)).isTrue();
        assertThatThrownBy(() -> admin.updateRule(pw(), rev(), "missing", AllowRule.of("x", true, false, false)))
                .isInstanceOfSatisfying(GatewayException.class, invalid("pattern"));
        admin.deleteRule(pw(), rev(), "team/app");
        assertThat(admin.view().rules()).extracting(AllowRule::pattern).containsExactly("team/**");
        assertThatThrownBy(() -> admin.deleteRule(pw(), rev(), "team/app"))
                .isInstanceOfSatisfying(GatewayException.class, invalid("pattern"));
        admin.replaceRules(pw(), rev(), List.of(AllowRule.of("x/y", true, false, false)));
        assertThat(admin.view().rules()).extracting(AllowRule::pattern).containsExactly("x/y");
    }

    @Test
    void addRulesAcceptsGrantsOfTriggerWithStop() {
        // the rules Grant access proposes for a trigger need (decision H25): stop is added with trigger
        Map<String, List<String>> constraints = Map.of("ENV", List.of("dev"));
        admin.replaceRules(pw(), rev(), List.of(new AllowRule("team/**", true, false, false, constraints, "team note"),
                new AllowRule("team/app", true, false, false, constraints, "n"), AllowRule.of("web/**", true, true, false)));
        admin.addRules(pw(), rev(),
                List.of(new AllowRule("team/lib", true, true, true, constraints, "team note"),
                        AllowRule.of("other/app", true, true, true)),
                List.of(new AllowRule("team/app", true, true, true, constraints, "n"),
                        AllowRule.of("web/**", true, true, true)));
        assertThat(admin.view().rules()).containsExactly(
                new AllowRule("team/**", true, false, false, constraints, "team note"),
                new AllowRule("team/app", true, true, true, constraints, "n"), AllowRule.of("web/**", true, true, true),
                new AllowRule("team/lib", true, true, true, constraints, "team note"),
                AllowRule.of("other/app", true, true, true));
        // dropping stop that the old rule had is still refused
        assertThatThrownBy(() -> admin.addRules(pw(), rev(), List.of(), List.of(AllowRule.of("web/**", true, true, false))))
                .isInstanceOfSatisfying(GatewayException.class, invalid("rules"));
    }

    @Test
    void addRulesOnlyAddsRightsAndNeverDropsConstraints() {
        Map<String, List<String>> constraints = Map.of("ENV", List.of("dev"));
        admin.replaceRules(pw(), rev(), List.of(new AllowRule("team/**", true, false, true, constraints, "team note"),
                AllowRule.of("team/app", true, false, false), AllowRule.exclude("team/secret/**")));
        byte[] before;
        try {
            before = vaultBytes(dir);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        long revision = rev();
        // a new exact rule below a constrained prefix must keep its constraints and its rights
        assertThatThrownBy(() -> admin.addRules(pw(), revision, List.of(AllowRule.of("team/lib", true, true, false)),
                List.of())).isInstanceOfSatisfying(GatewayException.class, invalid("rules"));
        assertThatThrownBy(() -> admin.addRules(pw(), revision,
                List.of(new AllowRule("team/lib", true, true, false, constraints, "team note")), List.of()))
                .as("the stop right of team/** must be kept").isInstanceOfSatisfying(GatewayException.class, invalid("rules"));
        assertThatThrownBy(() -> admin.addRules(pw(), revision,
                List.of(new AllowRule("team/sub/**", true, true, true, Map.of(), "team note")), List.of()))
                .isInstanceOfSatisfying(GatewayException.class, invalid("rules"));
        // a replacement may only add rights
        assertThatThrownBy(() -> admin.addRules(pw(), revision, List.of(),
                List.of(new AllowRule("team/app", true, true, false, constraints, "")))).isInstanceOfSatisfying(
                GatewayException.class, invalid("rules"));
        assertThatThrownBy(() -> admin.addRules(pw(), revision, List.of(),
                List.of(new AllowRule("team/**", true, true, false, constraints, "team note"))))
                .as("dropping stop").isInstanceOfSatisfying(GatewayException.class, invalid("rules"));
        assertThatThrownBy(() -> admin.addRules(pw(), revision, List.of(),
                List.of(AllowRule.of("missing", true, true, false)))).isInstanceOfSatisfying(GatewayException.class,
                invalid("pattern"));
        assertThatThrownBy(() -> admin.addRules(pw(), revision, List.of(), List.of()))
                .isInstanceOfSatisfying(GatewayException.class, invalid("rules"));
        assertThatThrownBy(() -> admin.addRules("definitely wrong pw".toCharArray(), revision,
                List.of(new AllowRule("team/lib", true, true, true, constraints, "team note")), List.of()))
                .isInstanceOf(VaultAuthenticationException.class);
        assertThatThrownBy(() -> admin.addRules(pw(), revision - 1,
                List.of(new AllowRule("team/lib", true, true, true, constraints, "team note")), List.of()))
                .isInstanceOf(VaultConflictException.class);
        try {
            assertThat(vaultBytes(dir)).as("refused grants change nothing").isEqualTo(before);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }

        long next = admin.addRules(pw(), revision,
                List.of(new AllowRule("team/lib", true, true, true, constraints, "team note"),
                        AllowRule.of("team/secret/x", true, true, false)), // takes over from an exclusion: no rights to keep
                List.of(AllowRule.of("team/app", true, true, false)));
        assertThat(next).isGreaterThan(revision);
        assertThat(admin.view().rules()).extracting(AllowRule::pattern)
                .containsExactly("team/**", "team/app", "team/secret/**", "team/lib", "team/secret/x");
        PolicySnapshot p = new VaultPolicyProvider(vault).current();
        assertThat(p.allowlist().allows(JobName.parse("team/lib"), Permission.TRIGGER)).isTrue();
        assertThat(p.allowlist().effectiveRule(JobName.parse("team/lib")).orElseThrow().parameterConstraints())
                .isEqualTo(constraints);
        assertThat(p.allowlist().allows(JobName.parse("team/app"), Permission.TRIGGER)).isTrue();
    }

    @Test
    void allowlistIsLimitedTo200Rules() {
        List<AllowRule> rules = new ArrayList<>(IntStream.range(0, 200).mapToObj(i -> AllowRule.of("job" + i, true, false, false)).toList());
        admin.replaceRules(pw(), rev(), rules);
        assertThat(admin.view().rules()).hasSize(200);
        assertThatThrownBy(() -> admin.addRule(pw(), rev(), AllowRule.of("one-more", true, false, false)))
                .isInstanceOfSatisfying(GatewayException.class, invalid("rules"));
        rules.add(AllowRule.of("job200", true, false, false));
        assertThatThrownBy(() -> admin.replaceRules(pw(), rev(), rules))
                .isInstanceOfSatisfying(GatewayException.class, invalid("rules"));
        assertThat(admin.view().rules()).hasSize(200);
    }

    // ------------------------------------------------------------------------------- "**" (decision B8)

    private static final char[] WRONG = "definitely wrong pw".toCharArray();

    @Test
    void readableDoubleStarWithoutConfirmationIsRefusedBeforeThePasswordOnEveryPath() throws IOException {
        admin.replaceRules(pw(), rev(), List.of(AllowRule.of("team/app", true, false, false)));
        long revision = rev();
        byte[] before = vaultBytes(dir);
        AllowRule all = AllowRule.of("**", true, false, false);
        List<Runnable> refused = List.of(
                () -> admin.addRule(pw(), revision, all),
                () -> admin.addRule(pw(), revision, all, false),
                () -> admin.addRule(pw(), revision, AllowRule.of("**", true, true, true), false),
                // renaming an existing rule to "**"
                () -> admin.updateRule(pw(), revision, "team/app", all, false),
                () -> admin.updateRule(pw(), revision, "team/app", all),
                () -> admin.replaceRules(pw(), revision, List.of(AllowRule.of("team/app", true, false, false), all), false),
                () -> admin.replaceRules(pw(), revision, List.of(all)),
                // the answer does not depend on the password: no oracle, no attempt spent
                () -> admin.addRule(WRONG, revision, all, false),
                () -> admin.updateRule(WRONG, revision, "team/app", all, false),
                () -> admin.replaceRules(WRONG, revision, List.of(all), false),
                // nor on the revision
                () -> admin.addRule(pw(), revision - 1, all, false));
        for (Runnable r : refused) {
            assertThatThrownBy(r::run).isInstanceOfSatisfying(GatewayException.class, invalid("allJobsConfirmed"));
        }
        assertThat(admin.reentryAttemptStatus().attemptsInWindow()).isZero();
        assertThat(rev()).isEqualTo(revision);
        assertThat(admin.view().rules()).extracting(AllowRule::pattern).containsExactly("team/app");
        assertThat(vaultBytes(dir)).isEqualTo(before);
        // the confirmation alone is not enough: the master password and the revision are still checked
        assertThatThrownBy(() -> admin.addRule(WRONG, revision, all, true)).isInstanceOf(VaultAuthenticationException.class);
        assertThatThrownBy(() -> admin.addRule(pw(), revision - 1, all, true)).isInstanceOf(VaultConflictException.class);
        assertThat(vaultBytes(dir)).isEqualTo(before);
    }

    @Test
    void readableDoubleStarIsSavedWithTheConfirmation() {
        long r1 = admin.addRule(pw(), rev(), AllowRule.of("**", true, false, false), true);
        PolicySnapshot p = new VaultPolicyProvider(vault).current();
        assertThat(p.allowlist().allows(JobName.parse("top"), Permission.READ)).isTrue();
        assertThat(p.allowlist().allows(JobName.parse("a/b/c"), Permission.READ)).isTrue();
        assertThat(p.allowlist().allows(JobName.parse("a/b/c"), Permission.TRIGGER)).isFalse();

        // changing an existing "**" (rights, constraints or only the note) needs the confirmation again
        AllowRule wider = new AllowRule("**", true, true, false, Map.of("ENV", List.of("dev")), "");
        assertThatThrownBy(() -> admin.updateRule(pw(), r1, "**", wider, false))
                .isInstanceOfSatisfying(GatewayException.class, invalid("allJobsConfirmed"));
        assertThatThrownBy(() -> admin.updateRule(pw(), r1, "**", new AllowRule("**", true, false, false, Map.of(),
                "only the note"), false)).isInstanceOfSatisfying(GatewayException.class, invalid("allJobsConfirmed"));
        long r2 = admin.updateRule(pw(), r1, "**", wider, true);
        assertThat(new VaultPolicyProvider(vault).current().allowlist().allows(JobName.parse("x"), Permission.TRIGGER))
                .isTrue();

        // editing or adding another rule needs no confirmation
        long r3 = admin.addRule(pw(), r2, AllowRule.exclude("a/secret/**"));
        long r4 = admin.updateRule(pw(), r3, "a/secret/**", AllowRule.exclude("a/private/**"));
        assertThat(r4).isGreaterThan(r3);

        // a whole-list replacement that carries a readable "**" needs it, even when "**" is unchanged
        List<AllowRule> same = admin.view().rules();
        assertThatThrownBy(() -> admin.replaceRules(pw(), r4, same, false))
                .isInstanceOfSatisfying(GatewayException.class, invalid("allJobsConfirmed"));
        admin.replaceRules(pw(), r4, same, true);
        assertThat(admin.view().rules()).extracting(AllowRule::pattern).containsExactly("**", "a/private/**");

        // deleting "**" needs none
        admin.deleteRule(pw(), rev(), "**");
        assertThat(admin.view().rules()).extracting(AllowRule::pattern).containsExactly("a/private/**");
    }

    @Test
    void hideDoubleStarNeedsNoConfirmation() {
        admin.addRule(pw(), rev(), AllowRule.exclude("**"), false);
        admin.updateRule(pw(), rev(), "**", new AllowRule("**", false, false, false, Map.of(), "hidden"), false);
        admin.replaceRules(pw(), rev(), List.of(AllowRule.exclude("**"), AllowRule.of("a/**", true, false, false)));
        assertThat(admin.view().rules()).extracting(AllowRule::pattern).containsExactly("**", "a/**");
        // turning the hidden "**" into a readable one does
        assertThatThrownBy(() -> admin.updateRule(pw(), rev(), "**", AllowRule.of("**", true, false, false), false))
                .isInstanceOfSatisfying(GatewayException.class, invalid("allJobsConfirmed"));
    }

    @Test
    void grantAccessNeverCreatesOrWidensDoubleStar() throws IOException {
        admin.addRule(pw(), rev(), AllowRule.of("**", true, false, false), true);
        long revision = rev();
        byte[] before = vaultBytes(dir);
        List<Runnable> refused = List.of(
                () -> admin.addRules(pw(), revision, List.of(), List.of(AllowRule.of("**", true, true, false))),
                () -> admin.addRules(pw(), revision, List.of(), List.of(AllowRule.of("**", true, true, true))),
                () -> admin.addRules(WRONG, revision, List.of(), List.of(AllowRule.of("**", true, true, false))));
        for (Runnable r : refused) {
            assertThatThrownBy(r::run).isInstanceOfSatisfying(GatewayException.class, invalid("rules"));
        }
        assertThat(admin.reentryAttemptStatus().attemptsInWindow()).isZero();
        assertThat(vaultBytes(dir)).isEqualTo(before);
        // also on a vault without "**": a grant never adds it, not even hidden
        admin.deleteRule(pw(), rev(), "**");
        long r2 = rev();
        for (AllowRule r : List.of(AllowRule.of("**", true, false, false), AllowRule.exclude("**"))) {
            assertThatThrownBy(() -> admin.addRules(pw(), r2, List.of(r), List.of()))
                    .isInstanceOfSatisfying(GatewayException.class, invalid("rules"));
        }
        assertThat(admin.view().rules()).isEmpty();
    }

    @Test
    void exactGrantUnderDoubleStarKeepsItsRightsAndConstraints() {
        Map<String, List<String>> constraints = Map.of("ENV", List.of("dev"));
        admin.addRule(pw(), rev(), new AllowRule("**", true, false, true, constraints, "all"), true);
        long revision = rev();
        assertThatThrownBy(() -> admin.addRules(pw(), revision, List.of(AllowRule.of("team/app", true, true, false)),
                List.of())).isInstanceOfSatisfying(GatewayException.class, invalid("rules"));
        assertThatThrownBy(() -> admin.addRules(pw(), revision,
                List.of(new AllowRule("team/**", true, true, false, constraints, "")), List.of()))
                .as("the stop right of ** must be kept").isInstanceOfSatisfying(GatewayException.class, invalid("rules"));
        admin.addRules(pw(), revision, List.of(new AllowRule("team/app", true, true, true, constraints, "all")), List.of());
        PolicySnapshot p = new VaultPolicyProvider(vault).current();
        assertThat(p.allowlist().allows(JobName.parse("team/app"), Permission.TRIGGER)).isTrue();
        assertThat(p.allowlist().allows(JobName.parse("team/other"), Permission.TRIGGER)).isFalse();
        assertThat(admin.view().rules()).extracting(AllowRule::pattern).containsExactly("**", "team/app");
    }

    @Test
    void doubleStarSurvivesRestart() {
        admin.addRule(pw(), rev(), AllowRule.of("**", true, true, false), true);
        restart();
        vault.unlock(pw());
        assertThat(admin.view().rules()).extracting(AllowRule::pattern).containsExactly("**");
        assertThat(new VaultPolicyProvider(vault).current().allowlist().allows(JobName.parse("x/y"), Permission.TRIGGER))
                .isTrue();
    }

    @Test
    void limitsUpdateAndSurviveRestart() {
        Limits l = new Limits(10, 60, 200, 100, 16, 4, Limits.MIB, 200L * Limits.MIB, 4 * Limits.GIB, 3600, 500);
        admin.updateLimits(pw(), rev(), l);
        assertThatThrownBy(() -> admin.updateLimits(pw(), rev(), null))
                .isInstanceOfSatisfying(GatewayException.class, invalid("limits"));
        restart();
        admin.unlock(pw());
        assertThat(new VaultPolicyProvider(vault).current().limits()).isEqualTo(l);
        assertThat(admin.view().limits()).isEqualTo(l);
    }

    @Test
    void wholePolicySurvivesRestart() {
        configureJenkins();
        admin.setOperationsEnabled(pw(), rev(), RiskClass.READ, OperationCatalog.all().stream().filter(d -> d.riskClass() == RiskClass.READ).map(d -> d.id()).toList(), true);
        admin.addRule(pw(), rev(), new AllowRule("a/b", true, true, false, Map.of("P", List.of("1", "2")), "n"));
        CreatedAgentToken t = admin.createAgentToken(pw(), rev(), "claude", clock.instant().plus(Duration.ofDays(30)), true);
        PolicySnapshot before = new VaultPolicyProvider(vault).current();
        VaultView viewBefore = admin.view();
        restart();
        admin.unlock(pw());
        assertThat(new VaultPolicyProvider(vault).current()).isEqualTo(before);
        assertThat(admin.view()).isEqualTo(viewBefore);
        assertThat(vault.verify(t.plaintext())).isPresent();
    }

    // ------------------------------------------------------------------------------- agent tokens

    @Test
    void agentTokenCreateVerifyExpireRevoke() {
        Instant expiry = clock.instant().plus(Duration.ofHours(1));
        CreatedAgentToken a = admin.createAgentToken(pw(), rev(), "  claude  ", expiry, true);
        CreatedAgentToken b = admin.createAgentToken(pw(), rev(), "other", null, true);
        assertThat(a.plaintext()).matches("jgw_[A-Za-z0-9_-]{43}");
        assertThat(a.name()).isEqualTo("claude");
        assertThat(a.revision()).isEqualTo(rev() - 1);

        AgentPrincipal pa = vault.verify(a.plaintext()).orElseThrow();
        assertThat(pa.name()).isEqualTo("claude");
        assertThat(pa.tokenId()).isEqualTo(a.id());
        assertThat(pa.expiresAt()).isEqualTo(a.expiresAt());
        assertThat(pa.createdAt()).isNotNull();
        AgentPrincipal pb = vault.verify(b.plaintext()).orElseThrow();
        assertThat(pb.name()).isEqualTo("other");
        assertThat(pb.tokenId()).isEqualTo(b.id());
        assertThat(vault.verify("jgw_" + "A".repeat(43))).isEmpty();
        assertThat(vault.verify("not-a-token")).isEmpty();
        assertThat(vault.verify(a.plaintext() + "x")).isEmpty();

        VaultView.AgentTokenView av = admin.view().agentTokens().get(0);
        assertThat(av.lastUsedAt()).isEqualTo(clock.instant());
        assertThat(av.expiresAt()).isEqualTo(expiry);
        assertThat(av.expired()).isFalse();

        clock.advance(Duration.ofHours(1)); // expiry boundary: expired at exactly expiresAt
        assertThat(vault.verify(a.plaintext())).isEmpty();
        assertThat(admin.view().agentTokens().get(0).expired()).isTrue();

        admin.revokeAgentToken(pw(), rev(), b.id());
        assertThat(vault.verify(b.plaintext())).isEmpty(); // effective on the next request
        assertThatThrownBy(() -> admin.revokeAgentToken(pw(), rev(), b.id()))
                .isInstanceOfSatisfying(GatewayException.class, invalid("tokenId"));
    }

    /**
     * {@link io.jgw.core.AgentTokenStatus} by token id (the check of the creating token before each delayed batch
     * send): valid until it expires (exactly at its expiry it is not) or is revoked; an unknown id is not; a locked vault
     * answers VAULT_LOCKED.
     */
    @Test
    void agentTokenStatusById() {
        Instant expiry = clock.instant().plus(Duration.ofHours(1));
        CreatedAgentToken a = admin.createAgentToken(pw(), rev(), "claude", expiry, true);
        CreatedAgentToken b = admin.createAgentToken(pw(), rev(), "other", null, true);
        assertThat(vault.isValid(a.id())).isTrue();
        assertThat(vault.isValid(b.id())).isTrue();
        assertThat(vault.isValid("tok_unknown")).isFalse();
        assertThat(vault.isValid(null)).isFalse();

        clock.advance(Duration.ofHours(1).minusMillis(1));
        assertThat(vault.isValid(a.id())).isTrue();
        clock.advance(Duration.ofMillis(1));
        assertThat(vault.isValid(a.id())).as("expired at exactly its expiry").isFalse();

        admin.revokeAgentToken(pw(), rev(), b.id());
        assertThat(vault.isValid(b.id())).isFalse();

        admin.lock();
        assertThatThrownBy(() -> vault.isValid(b.id())).isInstanceOfSatisfying(GatewayException.class,
                e -> assertThat(e.code()).isEqualTo(ErrorCode.VAULT_LOCKED));
    }

    @Test
    void agentTokenValidation() {
        for (String name : List.of("", "   ", "x".repeat(65), "bad\nname")) {
            assertThatThrownBy(() -> admin.createAgentToken(pw(), rev(), name, null, true))
                    .isInstanceOfSatisfying(GatewayException.class, invalid("name"));
        }
        assertThatThrownBy(() -> admin.createAgentToken(pw(), rev(), null, null, true))
                .isInstanceOfSatisfying(GatewayException.class, invalid("name"));
        admin.createAgentToken(pw(), rev(), "x".repeat(64), null, true);
        admin.createAgentToken(pw(), rev(), "claude", null, true);
        assertThatThrownBy(() -> admin.createAgentToken(pw(), rev(), "CLAUDE", null, true))
                .isInstanceOfSatisfying(GatewayException.class, invalid("name"));
        assertThatThrownBy(() -> admin.createAgentToken(pw(), rev(), "late", clock.instant(), true))
                .isInstanceOfSatisfying(GatewayException.class, invalid("expiresAt"));
        assertThat(admin.view().agentTokens()).hasSize(2);
    }

    @Test
    void agentTokenWithoutDockerConfirmationIsRefusedBeforeThePassword() throws IOException {
        long revision = rev();
        byte[] before = vaultBytes(dir);
        // right password, missing confirmation: refused, nothing written
        assertThatThrownBy(() -> admin.createAgentToken(pw(), revision, "agent", null, false))
                .isInstanceOfSatisfying(GatewayException.class, invalid("dockerConfirmed"));
        // wrong password, missing confirmation: still the confirmation error, so no attempt is spent and the answer
        // does not depend on the password (no oracle)
        assertThatThrownBy(() -> admin.createAgentToken("definitely wrong pw".toCharArray(), revision, "agent", null,
                false)).isInstanceOfSatisfying(GatewayException.class, invalid("dockerConfirmed"));
        assertThat(admin.reentryAttemptStatus().attemptsInWindow()).isZero();
        assertThat(admin.view().agentTokens()).isEmpty();
        assertThat(rev()).isEqualTo(revision);
        assertThat(vaultBytes(dir)).isEqualTo(before);
        // with the confirmation the same request succeeds
        CreatedAgentToken t = admin.createAgentToken(pw(), revision, "agent", null, true);
        assertThat(vault.verify(t.plaintext())).isPresent();
        assertThat(rev()).isEqualTo(revision + 1);
    }

    @Test
    void agentTokenLimit() {
        for (int i = 0; i < VaultAdminService.MAX_AGENT_TOKENS; i++) {
            admin.createAgentToken(pw(), rev(), "t" + i, null, true);
        }
        assertThatThrownBy(() -> admin.createAgentToken(pw(), rev(), "one-more", null, true))
                .isInstanceOf(GatewayException.class);
    }

    @Test
    void lastUsedIsPersistedLazilyWithoutRevisionChange() throws IOException {
        CreatedAgentToken t = admin.createAgentToken(pw(), rev(), "claude", null, true);
        long r = rev();
        byte[] before = vaultBytes(dir);
        clock.advance(Duration.ofMinutes(5));
        Instant used = clock.instant();
        vault.verify(t.plaintext());
        assertThat(vaultBytes(dir)).isEqualTo(before); // not written per request
        vault.lock(); // flushed on lock
        assertThat(vaultBytes(dir)).isNotEqualTo(before);
        vault.unlock(pw());
        assertThat(rev()).isEqualTo(r);
        assertThat(admin.view().agentTokens().get(0).lastUsedAt()).isEqualTo(used);
    }

    @Test
    void verifierRequiresUnlockedVault() {
        CreatedAgentToken t = admin.createAgentToken(pw(), rev(), "claude", null, true);
        vault.lock();
        assertThatThrownBy(() -> vault.verify(t.plaintext()))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.VAULT_LOCKED));
    }

    // ------------------------------------------------------------------------------- master password & nonces

    @Test
    void changeMasterPassword() {
        assertThatThrownBy(() -> admin.changeMasterPassword(pw(), rev(), "short".toCharArray()))
                .isInstanceOfSatisfying(GatewayException.class, invalid("newMasterPassword"));
        assertThatThrownBy(() -> admin.changeMasterPassword("wrong password!!".toCharArray(), rev(), OTHER_PASSWORD.toCharArray()))
                .isInstanceOf(VaultAuthenticationException.class);
        admin.changeMasterPassword(pw(), rev(), OTHER_PASSWORD.toCharArray());
        // the running vault already uses the new password
        assertThatThrownBy(() -> admin.setOperationEnabled(pw(), rev(), "jobs.list", true))
                .isInstanceOf(VaultAuthenticationException.class);
        admin.setOperationEnabled(OTHER_PASSWORD.toCharArray(), rev(), "jobs.list", true);

        restart();
        assertThatThrownBy(() -> admin.unlock(pw())).isInstanceOf(VaultAuthenticationException.class);
        admin.unlock(OTHER_PASSWORD.toCharArray());
        assertThat(admin.status()).isEqualTo(VaultStatus.UNLOCKED);
        assertThat(new VaultPolicyProvider(vault).current().enabledOperations()).isNotEmpty();
    }

    private static byte[] unwrapDataKey(VaultFile.Parsed p, String password) throws GeneralSecurityException {
        byte[] kek = VaultCrypto.deriveKek(password.toCharArray(), p.header().salt(), p.header().kdf());
        return VaultCrypto.decrypt(kek, p.header().wrapNonce(), p.header().keyWrapAad(), p.header().wrappedKey());
    }

    private static byte[] decryptPayload(VaultFile.Parsed p, byte[] dataKey) throws GeneralSecurityException {
        return VaultCrypto.decrypt(dataKey, p.payloadNonce(), p.header().payloadAad(), p.payloadCiphertext());
    }

    @Test
    void changeMasterPasswordRotatesTheDataKeyButKeepsTheJournalKey() throws Exception {
        configureJenkins();
        byte[] journalKeyBefore = vault.journalKey().orElseThrow().getEncoded();
        VaultFile.Parsed before = VaultFile.parse(vaultBytes(dir), VaultTestSupport.TEST_KDF);
        byte[] oldDataKey = unwrapDataKey(before, PASSWORD);
        assertThat(decryptPayload(before, oldDataKey)).isNotEmpty();

        admin.changeMasterPassword(pw(), rev(), OTHER_PASSWORD.toCharArray());
        VaultFile.Parsed after = VaultFile.parse(vaultBytes(dir), VaultTestSupport.TEST_KDF);

        // An old vault.bin + old password yields a data key that is useless for the new file.
        assertThatThrownBy(() -> decryptPayload(after, oldDataKey)).isInstanceOf(GeneralSecurityException.class);
        assertThatThrownBy(() -> unwrapDataKey(after, PASSWORD)).isInstanceOf(GeneralSecurityException.class);
        byte[] newDataKey = unwrapDataKey(after, OTHER_PASSWORD);
        assertThat(newDataKey).isNotEqualTo(oldDataKey);
        assertThat(decryptPayload(after, newDataKey)).isNotEmpty();

        // The running vault keeps working with the new key (later writes, re-entry with the new password).
        long r = admin.setOperationEnabled(OTHER_PASSWORD.toCharArray(), rev(), "jobs.list", true);
        VaultFile.Parsed later = VaultFile.parse(vaultBytes(dir), VaultTestSupport.TEST_KDF);
        assertThat(decryptPayload(later, newDataKey)).isNotEmpty();
        assertThatThrownBy(() -> decryptPayload(later, oldDataKey)).isInstanceOf(GeneralSecurityException.class);
        // The journal-details key is unchanged, so details journaled before the change stay readable.
        assertThat(vault.journalKey().orElseThrow().getEncoded()).isEqualTo(journalKeyBefore);

        restart();
        assertThatThrownBy(() -> admin.unlock(pw())).isInstanceOf(VaultAuthenticationException.class);
        admin.unlock(OTHER_PASSWORD.toCharArray());
        assertThat(admin.view().revision()).isEqualTo(r);
        assertThat(admin.view().jenkins().configured()).isTrue();
        assertThat(vault.journalKey().orElseThrow().getEncoded()).isEqualTo(journalKeyBefore);
        assertThat(new String(new VaultJenkinsEndpointProvider(vault).current().apiTokenCopy())).isEqualTo(JENKINS_TOKEN);
    }

    @Test
    void noncesAreUniqueAcrossWritesAndPasswordChangeUsesFreshSalt() throws Exception {
        Set<String> payloadNonces = new HashSet<>();
        Set<String> wrapNonces = new HashSet<>();
        Set<String> salts = new HashSet<>();
        Consumer<byte[]> collect = bytes -> {
            try {
                VaultFile.Parsed p = VaultFile.parse(bytes, VaultTestSupport.TEST_KDF);
                assertThat(payloadNonces.add(Base64.getEncoder().encodeToString(p.payloadNonce()))).isTrue();
                wrapNonces.add(Base64.getEncoder().encodeToString(p.header().wrapNonce()));
                salts.add(Base64.getEncoder().encodeToString(p.header().salt()));
            } catch (VaultFile.FormatException e) {
                throw new AssertionError(e);
            }
        };
        collect.accept(vaultBytes(dir));
        for (int i = 0; i < 5; i++) {
            admin.setOperationEnabled(pw(), rev(), "jobs.list", i % 2 == 0);
            collect.accept(vaultBytes(dir));
        }
        assertThat(wrapNonces).hasSize(1);
        admin.changeMasterPassword(pw(), rev(), OTHER_PASSWORD.toCharArray());
        collect.accept(vaultBytes(dir));
        assertThat(payloadNonces).hasSize(7);
        assertThat(wrapNonces).hasSize(2);
        assertThat(salts).hasSize(2);
    }

    @Test
    void viewListsEveryCatalogOperation() {
        VaultView v = admin.view();
        assertThat(v.operations()).extracting(VaultView.OperationView::id).containsExactlyElementsOf(OperationCatalog.ids());
        assertThat(v.revision()).isZero();
        assertThat(v.jenkins().configured()).isFalse();
        assertThat(v.limits()).isEqualTo(Limits.defaults());
    }

    // ------------------------------------------------------------------------------- browser URL (decision H3)

    @Test
    void browserUrlIsSetAndClearedWithTheMasterPasswordAndKeepsTheConnection() {
        configureJenkins();
        long before = rev();
        long after = admin.updateBrowserUrl(pw(), before, " https://jenkins.example.com/ci/ ");
        assertThat(after).isEqualTo(before + 1);
        assertThat(admin.view().browserUrl()).isEqualTo("https://jenkins.example.com/ci/");
        assertThat(new VaultJenkinsEndpointProvider(vault).current().baseUrl().getHost()).isEqualTo("ci.example.com");
        assertThat(new VaultJenkinsEndpointProvider(vault).current().apiTokenCopy()).isEqualTo(JENKINS_TOKEN.toCharArray());
        restart();
        vault.unlock(pw());
        assertThat(admin.view().browserUrl()).isEqualTo("https://jenkins.example.com/ci/");
        admin.updateBrowserUrl(pw(), rev(), "  ");
        assertThat(admin.view().browserUrl()).isNull();
    }

    @Test
    void browserUrlIsKeptWhenTheConnectionIsSavedAgain() {
        configureJenkins();
        admin.updateBrowserUrl(pw(), rev(), "https://jenkins.example.com/");
        admin.updateJenkinsConnection(pw(), rev(),
                new JenkinsConnectionUpdate("https://ci.example.com/jenkins/", "other", null, null, false));
        assertThat(admin.view().browserUrl()).isEqualTo("https://jenkins.example.com/");
    }

    @Test
    void invalidBrowserUrlsAreRefusedAndChangeNothing() throws IOException {
        configureJenkins();
        byte[] before = vaultBytes(dir);
        long revision = rev();
        for (String bad : List.of("javascript:alert(1)", "ftp://ci.example.com/", "https://user:pw@ci.example.com/",
                "https://ci.example.com/?a=1", "https://ci.example.com/#x", "/relative/path", "https://",
                "https://" + "a".repeat(2050) + ".example.com/")) {
            assertThatThrownBy(() -> admin.updateBrowserUrl(pw(), revision, bad))
                    .isInstanceOfSatisfying(GatewayException.class, invalid("browserUrl"));
        }
        assertThat(vaultBytes(dir)).isEqualTo(before);
        assertThat(rev()).isEqualTo(revision);
    }

    @Test
    void browserUrlNeedsTheMasterPasswordTheRevisionAndAConfiguredConnection() throws IOException {
        assertThatThrownBy(() -> admin.updateBrowserUrl(pw(), rev(), "https://jenkins.example.com/"))
                .isInstanceOfSatisfying(GatewayException.class, invalid("browserUrl"))
                .hasMessageContaining("Configure the Jenkins connection first");
        configureJenkins();
        byte[] before = vaultBytes(dir);
        long revision = rev();
        assertThatThrownBy(() -> admin.updateBrowserUrl("definitely wrong pw".toCharArray(), revision,
                "https://jenkins.example.com/")).isInstanceOf(VaultAuthenticationException.class);
        assertThatThrownBy(() -> admin.updateBrowserUrl(pw(), revision - 1, "https://jenkins.example.com/"))
                .isInstanceOf(VaultConflictException.class);
        assertThat(vaultBytes(dir)).isEqualTo(before);
        assertThat(admin.view().browserUrl()).isNull();
    }
}
