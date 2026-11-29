package io.jgw.vault;

import static io.jgw.vault.VaultTestSupport.PASSWORD;
import static io.jgw.vault.VaultTestSupport.newManager;
import static io.jgw.vault.VaultTestSupport.readSetupCode;
import static io.jgw.vault.VaultTestSupport.setUp;
import static io.jgw.vault.VaultTestSupport.vaultBytes;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.PolicySnapshot;
import io.jgw.core.VaultState;
import io.jgw.vault.VaultTestSupport.MutableClock;
import io.jgw.vault.VaultTestSupport.RecordingListener;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.EnumSet;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class VaultLifecycleTest {

    @TempDir
    Path dir;

    final MutableClock clock = new MutableClock();
    VaultManager vault;

    @AfterEach
    void close() {
        if (vault != null) {
            vault.close();
        }
    }

    private static void assertLocked(Runnable call) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(GatewayException.class,
                e -> assertThat(e.code()).isEqualTo(ErrorCode.VAULT_LOCKED));
    }

    private void assertAllPortsLocked(VaultManager m) {
        assertLocked(() -> new VaultPolicyProvider(m).current());
        assertLocked(() -> new VaultJenkinsEndpointProvider(m).current());
        assertLocked(() -> m.verify("jgw_" + "A".repeat(43)));
        assertLocked(m::newScanner);
        assertLocked(() -> m.containsSecret("text"));
        assertThat(m.journalKey()).isEmpty();
    }

    @Test
    void firstStartCreatesOwnerOnlyHumanTypableSetupCodeAndIsUninitialized() throws IOException {
        vault = newManager(dir, clock);
        assertThat(vault.status()).isEqualTo(VaultStatus.UNINITIALIZED);
        assertThat(vault.state()).isEqualTo(VaultState.UNINITIALIZED);
        String code = new String(readSetupCode(dir));
        assertThat(code).matches("[0-9A-HJKMNP-TV-Z]{5}(-[0-9A-HJKMNP-TV-Z]{5}){3}");
        assertThat(vault.setupCodeFile()).isEqualTo(dir.resolve("setup-code").toAbsolutePath().normalize());
        if (Files.getFileStore(dir).supportsFileAttributeView("posix")) {
            assertThat(Files.getPosixFilePermissions(dir.resolve("setup-code")))
                    .isEqualTo(EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        }
        assertThat(dir.resolve("vault.bin")).doesNotExist();
        assertAllPortsLocked(vault);
        assertThatThrownBy(() -> vault.unlock(PASSWORD.toCharArray())).isInstanceOf(VaultStateException.class);
    }

    @Test
    void setupCreatesEmptyPolicyDeletesCodeFileAndLeavesVaultUnlocked() throws IOException {
        RecordingListener listener = new RecordingListener();
        vault = setUp(dir, clock, listener);
        assertThat(vault.status()).isEqualTo(VaultStatus.UNLOCKED);
        assertThat(dir.resolve("setup-code")).doesNotExist();
        assertThat(dir.resolve("vault.bin")).exists();
        assertThat(dir.resolve("vault.initialized")).exists();
        PolicySnapshot p = new VaultPolicyProvider(vault).current();
        assertThat(p).isEqualTo(PolicySnapshot.initial());
        assertThatThrownBy(() -> new VaultJenkinsEndpointProvider(vault).current())
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.UPSTREAM_ERROR));
        assertThat(vault.journalKey()).hasValueSatisfying(k -> {
            assertThat(k.getAlgorithm()).isEqualTo("AES");
            assertThat(k.getEncoded()).hasSize(32);
        });
        assertThat(listener.events).containsExactly("unlock");
        assertThatThrownBy(() -> vault.setup("X".toCharArray(), PASSWORD.toCharArray(), true))
                .isInstanceOf(VaultStateException.class);
    }

    @Test
    void setupRequiresDockerConfirmation() throws IOException {
        vault = newManager(dir, clock);
        assertThatThrownBy(() -> vault.setup(readSetupCode(dir), PASSWORD.toCharArray(), false))
                .isInstanceOfSatisfying(GatewayException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
                    assertThat(e.field()).isEqualTo("dockerConfirmed");
                });
        assertThat(vault.status()).isEqualTo(VaultStatus.UNINITIALIZED);
        assertThat(dir.resolve("vault.bin")).doesNotExist();
        assertThat(dir.resolve("setup-code")).exists();
    }

    @Test
    void setupRejectsWrongCode() throws IOException {
        vault = newManager(dir, clock);
        assertThatThrownBy(() -> vault.setup("00000-00000-00000-00000".toCharArray(), PASSWORD.toCharArray(), true))
                .isInstanceOfSatisfying(VaultAuthenticationException.class,
                        e -> assertThat(e.reason()).isEqualTo(VaultAuthenticationException.Reason.WRONG_SETUP_CODE));
        assertThatThrownBy(() -> vault.setup(null, PASSWORD.toCharArray(), true)).isInstanceOf(VaultAuthenticationException.class);
        assertThat(vault.status()).isEqualTo(VaultStatus.UNINITIALIZED);
        assertThat(dir.resolve("vault.bin")).doesNotExist();
        assertThat(vault.signInAttemptStatus().attemptsInWindow()).isEqualTo(2);
    }

    @Test
    void setupPasswordLengthBoundary() throws IOException {
        vault = newManager(dir, clock);
        assertThatThrownBy(() -> vault.setup(readSetupCode(dir), "12345678901".toCharArray(), true))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.field()).isEqualTo("masterPassword"));
        assertThat(vault.status()).isEqualTo(VaultStatus.UNINITIALIZED);
        vault.setup(readSetupCode(dir), "123456789012".toCharArray(), true);
        assertThat(vault.status()).isEqualTo(VaultStatus.UNLOCKED);
    }

    @Test
    void setupCodeInputIsNormalized() throws IOException {
        vault = newManager(dir, clock);
        String code = new String(readSetupCode(dir)).replace("-", " ").toLowerCase();
        vault.setup(code.toCharArray(), PASSWORD.toCharArray(), true);
        assertThat(vault.status()).isEqualTo(VaultStatus.UNLOCKED);
    }

    @Test
    void restartIsLockedUnlockRestoresStateAndSetupIsImpossible() throws IOException {
        vault = setUp(dir, clock);
        byte[] journalKey = vault.journalKey().orElseThrow().getEncoded();
        vault.close();

        RecordingListener listener = new RecordingListener();
        vault = newManager(dir, clock, listener);
        assertThat(vault.status()).isEqualTo(VaultStatus.LOCKED);
        assertThat(vault.state()).isEqualTo(VaultState.LOCKED);
        assertThat(dir.resolve("setup-code")).doesNotExist();
        assertAllPortsLocked(vault);
        assertThatThrownBy(() -> vault.setup("x".toCharArray(), PASSWORD.toCharArray(), true))
                .isInstanceOf(VaultStateException.class);

        vault.unlock(PASSWORD.toCharArray());
        assertThat(vault.status()).isEqualTo(VaultStatus.UNLOCKED);
        assertThat(new VaultPolicyProvider(vault).current()).isEqualTo(PolicySnapshot.initial());
        assertThat(vault.journalKey().orElseThrow().getEncoded()).isEqualTo(journalKey);
        assertThat(listener.events).containsExactly("unlock");
    }

    @Test
    void wrongPasswordDoesNotUnlock() throws IOException {
        vault = setUp(dir, clock);
        vault.close();
        vault = newManager(dir, clock);
        byte[] before = vaultBytes(dir);
        assertThatThrownBy(() -> vault.unlock("wrong password!!".toCharArray()))
                .isInstanceOfSatisfying(VaultAuthenticationException.class,
                        e -> assertThat(e.reason()).isEqualTo(VaultAuthenticationException.Reason.WRONG_MASTER_PASSWORD));
        assertThatThrownBy(() -> vault.unlock(new char[0])).isInstanceOf(VaultAuthenticationException.class);
        assertThatThrownBy(() -> vault.unlock(null)).isInstanceOf(VaultAuthenticationException.class);
        assertThat(vault.status()).isEqualTo(VaultStatus.LOCKED);
        assertThat(vaultBytes(dir)).isEqualTo(before);
        assertAllPortsLocked(vault);
    }

    @Test
    void unlockAttemptsAreLimitedToTenPerMinute() throws IOException {
        vault = setUp(dir, clock);
        vault.close();
        clock.advance(Duration.ofMinutes(2));
        vault = newManager(dir, clock);
        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(() -> vault.unlock("wrong password!!".toCharArray())).isInstanceOf(VaultAuthenticationException.class);
        }
        assertThat(vault.signInAttemptStatus().limited()).isTrue();
        assertThatThrownBy(() -> vault.unlock(PASSWORD.toCharArray()))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.RATE_LIMITED));
        assertThat(vault.status()).isEqualTo(VaultStatus.LOCKED);
        clock.advance(Duration.ofSeconds(61));
        assertThat(vault.signInAttemptStatus().limited()).isFalse();
        vault.unlock(PASSWORD.toCharArray());
        assertThat(vault.status()).isEqualTo(VaultStatus.UNLOCKED);
    }

    @Test
    void setupAttemptsAreLimited() throws IOException {
        vault = newManager(dir, clock);
        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(() -> vault.setup("bad".toCharArray(), PASSWORD.toCharArray(), true))
                    .isInstanceOf(VaultAuthenticationException.class);
        }
        assertThatThrownBy(() -> vault.setup(readSetupCode(dir), PASSWORD.toCharArray(), true))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.RATE_LIMITED));
        assertThat(vault.status()).isEqualTo(VaultStatus.UNINITIALIZED);
    }

    @Test
    void unlockWhileUnlockedOnlyVerifiesThePassword() throws IOException {
        vault = setUp(dir, clock);
        vault.unlock(PASSWORD.toCharArray());
        assertThatThrownBy(() -> vault.unlock("wrong password!!".toCharArray())).isInstanceOf(VaultAuthenticationException.class);
        assertThat(vault.status()).isEqualTo(VaultStatus.UNLOCKED);
    }

    @Test
    void secondInstanceOnSameDirectoryFailsFast() throws IOException {
        vault = setUp(dir, clock);
        assertThatThrownBy(() -> newManager(dir, clock))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("locked by another");
        vault.close();
        vault = newManager(dir, clock); // lock released on close
        assertThat(vault.status()).isEqualTo(VaultStatus.LOCKED);
    }

    @Test
    void missingVaultFileWithMarkerBlocksAndSetupIsImpossible() throws IOException {
        vault = setUp(dir, clock);
        vault.close();
        Files.delete(dir.resolve("vault.bin"));

        vault = newManager(dir, clock);
        assertThat(vault.status()).isEqualTo(VaultStatus.BLOCKED);
        assertThat(vault.blockReason()).contains(BlockReason.VAULT_FILE_MISSING);
        assertThat(vault.state()).isEqualTo(VaultState.LOCKED);
        assertThat(dir.resolve("setup-code")).doesNotExist();
        assertThatThrownBy(() -> vault.setup("anything".toCharArray(), PASSWORD.toCharArray(), true))
                .isInstanceOf(VaultStateException.class);
        assertThatThrownBy(() -> vault.unlock(PASSWORD.toCharArray()))
                .isInstanceOfSatisfying(VaultStateException.class,
                        e -> assertThat(e.blockReason()).contains(BlockReason.VAULT_FILE_MISSING));
        assertAllPortsLocked(vault);
        assertThat(dir.resolve("vault.bin")).doesNotExist();
    }

    @Test
    void vaultFileDeletedWhileLockedBlocksOnUnlock() throws IOException {
        vault = setUp(dir, clock);
        vault.close();
        vault = newManager(dir, clock);
        Files.delete(dir.resolve("vault.bin"));
        assertThatThrownBy(() -> vault.unlock(PASSWORD.toCharArray())).isInstanceOf(VaultStateException.class);
        assertThat(vault.status()).isEqualTo(VaultStatus.BLOCKED);
        assertThat(dir.resolve("vault.bin")).doesNotExist();
    }

    @Test
    void lockNotifiesListenersAfterStoppingServiceAndBeforeWipingSecrets() throws IOException {
        RecordingListener listener = new RecordingListener();
        vault = setUp(dir, clock, listener);
        VaultAdminService admin = new VaultAdminService(vault);
        admin.updateJenkinsConnection(PASSWORD.toCharArray(), 0,
                new JenkinsConnectionUpdate("https://ci.example.com", "bot", VaultTestSupport.JENKINS_TOKEN.toCharArray(), null, false));
        JenkinsEndpoint endpoint = new VaultJenkinsEndpointProvider(vault).current();

        AtomicReference<VaultStatus> statusDuringLock = new AtomicReference<>();
        AtomicReference<Boolean> endpointAliveDuringLock = new AtomicReference<>();
        listener.onLockProbe = () -> {
            statusDuringLock.set(vault.status());
            endpointAliveDuringLock.set(!endpoint.isDestroyed());
        };
        vault.lock();

        assertThat(listener.events).containsExactly("unlock", "lock");
        assertThat(statusDuringLock.get()).isEqualTo(VaultStatus.LOCKED);
        assertThat(endpointAliveDuringLock.get()).isTrue();
        assertThat(endpoint.isDestroyed()).isTrue();
        assertThatThrownBy(endpoint::basicAuthorizationHeader).isInstanceOf(IllegalStateException.class);
        assertThat(vault.status()).isEqualTo(VaultStatus.LOCKED);
        assertAllPortsLocked(vault);
        assertLocked(admin::view);
        assertLocked(() -> admin.enableAllReadOperations(PASSWORD.toCharArray(), 1));

        vault.lock(); // idempotent
        assertThat(listener.events).containsExactly("unlock", "lock");

        vault.unlock(PASSWORD.toCharArray());
        assertThat(new VaultJenkinsEndpointProvider(vault).current().basicAuthorizationHeader()).startsWith("Basic ");
        assertThat(listener.events).containsExactly("unlock", "lock", "unlock");
    }

    @Test
    void failingListenerDoesNotPreventLock() throws IOException {
        io.jgw.core.VaultLockListener bad = () -> {
            throw new IllegalStateException("boom");
        };
        vault = setUp(dir, clock, bad);
        vault.lock();
        assertThat(vault.status()).isEqualTo(VaultStatus.LOCKED);
    }
}
