package io.jgw.vault;

import static io.jgw.vault.VaultTestSupport.PASSWORD;
import static io.jgw.vault.VaultTestSupport.TEST_KDF;
import static io.jgw.vault.VaultTestSupport.newManager;
import static io.jgw.vault.VaultTestSupport.setUp;
import static io.jgw.vault.VaultTestSupport.vaultBytes;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.core.AllowRule;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.GatewaySettings;
import io.jgw.core.JournalRetention;
import io.jgw.core.Limits;
import io.jgw.vault.VaultTestSupport.MutableClock;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Payload schema 2, the only schema read (decision E21): a payload of any other schema blocks the vault with
 * {@link BlockReason#UNSUPPORTED_FORMAT_VERSION}, an invalid schema-2 payload with
 * {@link BlockReason#INTEGRITY_FAILURE}; in both cases the file is left byte for byte as it was.
 */
class VaultPayloadSchemaTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<String> SCHEMA_2_LIMITS = Set.of("maxBatchRuns", "draftsPerToken", "archiveMaxBytes",
            "archiveDownloadTimeoutSeconds");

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

    /** A configured vault with policy and an agent token. */
    @BeforeEach
    void createVault() throws IOException {
        VaultManager m = setUp(dir, clock);
        VaultAdminService admin = new VaultAdminService(m);
        long rev = admin.updateJenkinsConnection(PASSWORD.toCharArray(), 0, new JenkinsConnectionUpdate(
                "https://ci.example.com", "gateway-test", VaultTestSupport.JENKINS_TOKEN.toCharArray(), null, false));
        rev = admin.setOperationEnabled(PASSWORD.toCharArray(), rev, "jobs.list", true);
        rev = admin.addRule(PASSWORD.toCharArray(), rev, new AllowRule("team/app/**", true, true, false,
                Map.of("TARGET", java.util.List.of("dev")), "demo"));
        admin.createAgentToken(PASSWORD.toCharArray(), rev, "agent-one", null, true);
        m.close();
    }

    // ------------------------------------------------------------------ helpers

    /** The payload layout of pre-release builds (schema 1): without the fields schema 2 added. */
    private static void toSchema1(ObjectNode root) {
        root.put("schema", 1);
        root.remove("batchKey");
        root.remove("settings");
        ObjectNode limits = (ObjectNode) root.get("limits");
        SCHEMA_2_LIMITS.forEach(limits::remove);
        if (root.get("jenkins") instanceof ObjectNode j) {
            j.remove("browserUrl");
        }
    }

    private byte[] dataKey(VaultFile.Header h) throws Exception {
        byte[] kek = VaultCrypto.deriveKek(PASSWORD.toCharArray(), h.salt(), h.kdf());
        return VaultCrypto.decrypt(kek, h.wrapNonce(), h.keyWrapAad(), h.wrappedKey());
    }

    private ObjectNode readPayload() {
        try {
            VaultFile.Parsed p = VaultFile.parse(vaultBytes(dir), TEST_KDF);
            byte[] json = VaultCrypto.decrypt(dataKey(p.header()), p.payloadNonce(), p.header().payloadAad(),
                    p.payloadCiphertext());
            return (ObjectNode) JSON.readTree(json);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    /** Re-encrypts an edited payload with the vault's own data key and header (a valid file of that content). */
    private void rewritePayload(Consumer<ObjectNode> edit) {
        try {
            VaultFile.Parsed p = VaultFile.parse(vaultBytes(dir), TEST_KDF);
            ObjectNode root = readPayload();
            edit.accept(root);
            byte[] nonce = VaultCrypto.random(VaultCrypto.NONCE_BYTES);
            byte[] ct = VaultCrypto.encrypt(dataKey(p.header()), nonce, p.header().payloadAad(),
                    JSON.writeValueAsBytes(root));
            Files.write(dir.resolve(DataDirectory.VAULT_FILE), VaultFile.encode(p.header(), nonce, ct));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private void assertBlockedWithoutChange(BlockReason reason) throws IOException {
        byte[] before = vaultBytes(dir);
        vault = newManager(dir, clock);
        assertThat(vault.status()).isEqualTo(VaultStatus.LOCKED);
        assertThatThrownBy(() -> vault.unlock(PASSWORD.toCharArray()))
                .isInstanceOfSatisfying(VaultStateException.class,
                        e -> assertThat(e.blockReason()).contains(reason));
        assertThat(vault.status()).isEqualTo(VaultStatus.BLOCKED);
        assertThat(vault.batchKey()).isEmpty();
        assertThat(vault.journalKey()).isEmpty();
        assertThat(vault.current()).isEmpty();
        assertThatThrownBy(() -> vault.policy()).isInstanceOf(GatewayException.class);
        assertThat(vaultBytes(dir)).isEqualTo(before);
        // a restart reads the same file and blocks again: nothing was repaired or re-created
        vault.close();
        vault = newManager(dir, clock);
        assertThatThrownBy(() -> vault.unlock(PASSWORD.toCharArray())).isInstanceOf(VaultStateException.class);
        assertThat(vault.status()).isEqualTo(VaultStatus.BLOCKED);
        assertThat(vaultBytes(dir)).isEqualTo(before);
    }

    // ------------------------------------------------------------------ other schemas

    @Test
    void aPreReleaseSchema1VaultIsRefusedAndLeftUntouched() throws IOException {
        rewritePayload(VaultPayloadSchemaTest::toSchema1);
        assertThat(readPayload().get("schema").intValue()).isEqualTo(1);
        assertBlockedWithoutChange(BlockReason.UNSUPPORTED_FORMAT_VERSION);
    }

    @ParameterizedTest(name = "schema {0}")
    @ValueSource(ints = {1, 0, 3, -1, 99})
    void anotherSchemaBlocksTheVault(int schema) throws IOException {
        rewritePayload(root -> root.put("schema", schema));
        assertBlockedWithoutChange(BlockReason.UNSUPPORTED_FORMAT_VERSION);
    }

    @Test
    void aPayloadWithoutASchemaBlocksTheVault() throws IOException {
        rewritePayload(root -> root.remove("schema"));
        assertBlockedWithoutChange(BlockReason.UNSUPPORTED_FORMAT_VERSION);
    }

    @Test
    void aSchema2PayloadWithoutTheSchema2FieldsBlocksTheVault() throws IOException {
        rewritePayload(root -> {
            toSchema1(root);
            root.put("schema", 2);
        });
        assertBlockedWithoutChange(BlockReason.INTEGRITY_FAILURE);
    }

    @Test
    void aStoredJenkinsTokenBelowTheMinimumLengthBlocksTheVault() throws IOException {
        rewritePayload(root -> ((ObjectNode) root.get("jenkins")).put("apiToken", "short-token-1234"));
        assertBlockedWithoutChange(BlockReason.INTEGRITY_FAILURE);
    }

    // ------------------------------------------------------------------ schema 2 content

    @Test
    void schema2PayloadWithInvalidFieldsBlocksTheVault() throws IOException {
        byte[] valid = vaultBytes(dir);

        for (Consumer<ObjectNode> edit : java.util.List.<Consumer<ObjectNode>>of(
                root -> root.put("batchKey", new byte[16]),
                root -> root.remove("batchKey"),
                root -> root.remove("settings"),
                root -> ((ObjectNode) root.get("settings")).put("journalRetention", "WEEKLY"),
                root -> ((ObjectNode) root.get("settings")).put("launchConfirmWindowMinutes", 31),
                root -> ((ObjectNode) root.get("settings")).put("journalMaxBytes", 1),
                root -> ((ObjectNode) root.get("settings")).put("extra", 1),
                root -> ((ObjectNode) root.get("limits")).put("maxBatchRuns", 51),
                root -> ((ObjectNode) root.get("limits")).remove("draftsPerToken"),
                root -> ((ObjectNode) root.get("limits")).put("archiveMaxBytes", 17L << 30),
                root -> ((ObjectNode) root.get("jenkins")).put("browserUrl", "javascript:alert(1)"),
                root -> ((ObjectNode) root.get("jenkins")).put("browserUrl", "https://user@ci.example.com/"),
                root -> ((ObjectNode) root.get("jenkins")).put("browserUrl", "https://ci.example.com/?a=1"))) {
            Files.write(dir.resolve(DataDirectory.VAULT_FILE), valid);
            rewritePayload(edit);
            assertBlockedWithoutChange(BlockReason.INTEGRITY_FAILURE);
            vault.close();
            vault = null;
        }
    }

    @Test
    void settingsAndLaunchWindowArePersistedAsPolicyChanges() throws IOException {
        vault = newManager(dir, clock);
        vault.unlock(PASSWORD.toCharArray());
        VaultAdminService admin = new VaultAdminService(vault);
        long rev = admin.view().revision();

        GatewaySettings s = new GatewaySettings(JournalRetention.DAYS_90, 2 * Limits.GIB, 0);
        assertThatThrownBy(() -> admin.updateSettings("wrong password 1".toCharArray(), rev, s))
                .isInstanceOf(VaultAuthenticationException.class);
        assertThatThrownBy(() -> admin.updateSettings(PASSWORD.toCharArray(), rev - 1, s))
                .isInstanceOf(VaultConflictException.class);
        long rev2 = admin.updateSettings(PASSWORD.toCharArray(), rev, s);
        assertThat(rev2).isEqualTo(rev + 1);
        assertThat(admin.view().settings()).isEqualTo(s);

        Limits l = Limits.defaults();
        assertThatThrownBy(() -> admin.updateLimits(PASSWORD.toCharArray(), rev2, l, 31))
                .isInstanceOfSatisfying(GatewayException.class,
                        e -> assertThat(e.field()).isEqualTo("launchConfirmWindowMinutes"));
        assertThat(admin.view().revision()).isEqualTo(rev2);
        long rev3 = admin.updateLimits(PASSWORD.toCharArray(), rev2, l, 25);
        assertThat(admin.view().settings())
                .isEqualTo(new GatewaySettings(JournalRetention.DAYS_90, 2 * Limits.GIB, 25));
        assertThat(admin.view().limits()).isEqualTo(l);

        vault.close();
        vault = newManager(dir, clock);
        vault.unlock(PASSWORD.toCharArray());
        assertThat(vault.current()).contains(new GatewaySettings(JournalRetention.DAYS_90, 2 * Limits.GIB, 25));
        assertThat(vault.policy().revision()).isEqualTo(rev3);
        assertThat(vault.policy().limits().artifactMaxBytes()).isEqualTo(2 * Limits.GIB);
    }

    @Test
    void verifyMasterPasswordUsesTheReentryLimiterAndChangesNothing() throws IOException {
        vault = newManager(dir, clock);
        assertThatThrownBy(() -> new VaultAdminService(vault).verifyMasterPassword(PASSWORD.toCharArray()))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.VAULT_LOCKED));
        vault.unlock(PASSWORD.toCharArray());
        VaultAdminService admin = new VaultAdminService(vault);
        byte[] before = vaultBytes(dir);
        long rev = admin.view().revision();
        admin.verifyMasterPassword(PASSWORD.toCharArray());
        assertThat(vault.reentryAttemptStatus().attemptsInWindow()).isZero();
        assertThatThrownBy(() -> admin.verifyMasterPassword("wrong password 1".toCharArray()))
                .isInstanceOf(VaultAuthenticationException.class);
        assertThatThrownBy(() -> admin.verifyMasterPassword(null)).isInstanceOf(VaultAuthenticationException.class);
        assertThat(vault.reentryAttemptStatus().attemptsInWindow()).isEqualTo(2);
        assertThat(vault.signInAttemptStatus().attemptsInWindow()).isEqualTo(1); // only the unlock
        assertThat(admin.view().revision()).isEqualTo(rev);
        assertThat(vaultBytes(dir)).isEqualTo(before);
        for (int i = 0; i < 10; i++) {
            try {
                admin.verifyMasterPassword("wrong password 1".toCharArray());
            } catch (VaultAuthenticationException | GatewayException ignored) {
                // counting up to the limit
            }
        }
        assertThatThrownBy(() -> admin.verifyMasterPassword(PASSWORD.toCharArray()))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.RATE_LIMITED));
    }

    @Test
    void batchKeyIsStableAcrossPasswordChangeAndGoneWhileLocked() throws IOException {
        vault = newManager(dir, clock);
        assertThat(vault.batchKey()).isEmpty();
        vault.unlock(PASSWORD.toCharArray());
        byte[] key = vault.batchKey().orElseThrow().getEncoded();
        VaultAdminService admin = new VaultAdminService(vault);
        String newPassword = "a new long master password";
        admin.changeMasterPassword(PASSWORD.toCharArray(), admin.view().revision(), newPassword.toCharArray());
        assertThat(vault.batchKey().orElseThrow().getEncoded()).isEqualTo(key);
        vault.lock();
        assertThat(vault.batchKey()).isEmpty();
        assertThat(vault.current()).isEmpty();
        vault.unlock(newPassword.toCharArray());
        assertThat(vault.batchKey().orElseThrow().getEncoded()).isEqualTo(key);
    }

    @Test
    void freshSetupWritesSchema2WithDefaults() throws IOException {
        Path other = Files.createDirectory(dir.resolve("fresh"));
        VaultManager fresh = setUp(other, clock);
        try {
            assertThat(fresh.batchKey()).isPresent();
            assertThat(fresh.current()).contains(GatewaySettings.defaults());
            assertThat(fresh.policy().limits()).isEqualTo(Limits.defaults());
            assertThat(fresh.policy().limits().artifactMaxBytes()).isEqualTo(2 * Limits.GIB);
            assertThat(fresh.policy().enabledOperations()).isEmpty();
        } finally {
            fresh.close();
        }
    }
}
