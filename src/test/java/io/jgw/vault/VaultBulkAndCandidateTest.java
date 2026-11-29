package io.jgw.vault;

import static io.jgw.vault.VaultTestSupport.JENKINS_TOKEN;
import static io.jgw.vault.VaultTestSupport.OTHER_PASSWORD;
import static io.jgw.vault.VaultTestSupport.PASSWORD;
import static io.jgw.vault.VaultTestSupport.setUp;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.vault.VaultTestSupport.MutableClock;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Bulk enable/disable, "Disable all" (decision E17) and the candidate endpoint used by "Test connection" and by the
 * test that runs on save (decision E16). Every policy change needs the master password and the current revision;
 * a refused change leaves the vault exactly as it was.
 */
class VaultBulkAndCandidateTest {

    private static final String URL = "https://ci.example.com/jenkins/";

    @TempDir
    Path dir;

    final MutableClock clock = new MutableClock();
    VaultManager vault;
    VaultAdminService admin;

    @BeforeEach
    void setUpVault() throws IOException {
        vault = setUp(dir, clock);
        admin = new VaultAdminService(vault);
        clock.advance(Duration.ofMinutes(2));
    }

    @AfterEach
    void closeVault() {
        vault.close();
    }

    private static char[] pw() {
        return PASSWORD.toCharArray();
    }

    private long rev() {
        return admin.view().revision();
    }

    private List<String> enabled() {
        return admin.view().operations().stream().filter(VaultView.OperationView::enabled)
                .map(VaultView.OperationView::id).toList();
    }

    private static Consumer<GatewayException> invalid(String field, String message) {
        return e -> {
            assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
            assertThat(e.field()).isEqualTo(field);
            assertThat(e.getMessage()).contains(message);
        };
    }

    // ------------------------------------------------------------------------------- bulk enable / disable

    @Test
    void bulkEnableAndDisableIsOneRevision() {
        long r0 = rev();
        admin.setOperationsEnabled(pw(), r0, List.of("jobs.list", "me.get", "builds.get"), true);
        assertThat(rev()).isEqualTo(r0 + 1);
        assertThat(enabled()).containsExactlyInAnyOrder("jobs.list", "me.get", "builds.get");
        admin.setOperationsEnabled(pw(), rev(), List.of("me.get", "builds.get"), false);
        assertThat(rev()).isEqualTo(r0 + 2);
        assertThat(enabled()).containsExactly("jobs.list");
    }

    @Test
    void bulkEnableRefusesMutatingOperationsButBulkDisableAcceptsThem() {
        VaultView before = admin.view();
        assertThatThrownBy(() -> admin.setOperationsEnabled(pw(), rev(), List.of("jobs.list", "builds.trigger"), true))
                .isInstanceOfSatisfying(GatewayException.class, invalid("operationIds", "can only be enabled on its own"));
        assertThat(admin.view()).isEqualTo(before);
        assertThat(enabled()).isEmpty();
        // one by one, mutating operations can be enabled; bulk disable takes them away again
        admin.setOperationEnabled(pw(), rev(), "builds.trigger", true);
        admin.setOperationEnabled(pw(), rev(), "builds.stop", true);
        admin.setOperationsEnabled(pw(), rev(), List.of("builds.trigger", "builds.stop"), false);
        assertThat(enabled()).isEmpty();
    }

    @Test
    void bulkRefusesUnknownIdsAndEmptyListsWithoutChangingAnything() {
        admin.setOperationEnabled(pw(), rev(), "jobs.list", true);
        VaultView before = admin.view();
        assertThatThrownBy(() -> admin.setOperationsEnabled(pw(), rev(), List.of("jobs.get", "jobs.delete"), true))
                .isInstanceOfSatisfying(GatewayException.class, invalid("operationIds", "Unknown operation"));
        assertThatThrownBy(() -> admin.setOperationsEnabled(pw(), rev(), List.of("jobs.list", "../x"), false))
                .isInstanceOfSatisfying(GatewayException.class, invalid("operationIds", "Unknown operation"));
        assertThatThrownBy(() -> admin.setOperationsEnabled(pw(), rev(), List.of(), true))
                .isInstanceOfSatisfying(GatewayException.class, invalid("operationIds", "Select at least one"));
        assertThatThrownBy(() -> admin.setOperationsEnabled(pw(), rev(), null, false))
                .isInstanceOfSatisfying(GatewayException.class, invalid("operationIds", "Select at least one"));
        assertThat(admin.view()).isEqualTo(before);
    }

    @Test
    void bulkAndDisableAllNeedTheMasterPasswordAndTheCurrentRevision() {
        admin.setOperationsEnabled(pw(), rev(), List.of("jobs.list", "jobs.get"), true);
        VaultView before = admin.view();
        assertThatThrownBy(() -> admin.setOperationsEnabled(OTHER_PASSWORD.toCharArray(), rev(), List.of("jobs.list"), false))
                .isInstanceOf(VaultAuthenticationException.class);
        assertThatThrownBy(() -> admin.disableAllOperations(OTHER_PASSWORD.toCharArray(), rev()))
                .isInstanceOf(VaultAuthenticationException.class);
        assertThatThrownBy(() -> admin.disableAllOperations(pw(), rev() - 1)).isInstanceOf(VaultConflictException.class);
        assertThatThrownBy(() -> admin.setOperationsEnabled(pw(), rev() - 1, List.of("jobs.get"), false))
                .isInstanceOf(VaultConflictException.class);
        assertThat(admin.view()).isEqualTo(before);
    }

    @Test
    void disableAllDisablesEverythingAndKeepsRulesAndLimits() {
        admin.enableAllReadOperations(pw(), rev());
        admin.setOperationEnabled(pw(), rev(), "builds.trigger", true);
        admin.addRule(pw(), rev(), new io.jgw.core.AllowRule("team/**", true, false, false, java.util.Map.of(), ""));
        VaultView before = admin.view();
        admin.disableAllOperations(pw(), rev());
        assertThat(enabled()).isEmpty();
        assertThat(admin.view().rules()).isEqualTo(before.rules());
        assertThat(admin.view().limits()).isEqualTo(before.limits());
        assertThat(vault.policy().enabledOperations()).isEmpty();
    }

    @Test
    void verifyPolicyChangeChecksButWritesNothing() {
        long r = rev();
        admin.verifyPolicyChange(pw(), r);
        assertThat(rev()).isEqualTo(r);
        assertThatThrownBy(() -> admin.verifyPolicyChange(OTHER_PASSWORD.toCharArray(), r))
                .isInstanceOf(VaultAuthenticationException.class);
        assertThatThrownBy(() -> admin.verifyPolicyChange(pw(), r + 1)).isInstanceOf(VaultConflictException.class);
        assertThat(rev()).isEqualTo(r);
    }

    // ------------------------------------------------------------------------------- candidate endpoint

    private void configureJenkins() {
        admin.updateJenkinsConnection(pw(), rev(),
                new JenkinsConnectionUpdate(URL, "bot", JENKINS_TOKEN.toCharArray(), null, false));
    }

    @Test
    void candidateWithANewTokenUsesTheFormValues() {
        String other = "0123456789abcdef0123456789";
        JenkinsEndpoint c = admin.candidateEndpoint(
                new JenkinsConnectionUpdate("https://other.example.com/", "u2", other.toCharArray(), null, false));
        try {
            assertThat(c.origin()).isEqualTo("https://other.example.com:443");
            assertThat(c.username()).isEqualTo("u2");
            assertThat(c.apiTokenCopy()).isEqualTo(other.toCharArray());
        } finally {
            c.destroy();
        }
        assertThat(admin.view().jenkins().configured()).as("nothing configured, nothing written").isFalse();
    }

    @Test
    void candidateReusesTheStoredTokenOnlyForTheSameOriginAndCa() {
        configureJenkins();
        long r = rev();
        // same origin, other path and user: stored token reused
        JenkinsEndpoint same = admin.candidateEndpoint(
                new JenkinsConnectionUpdate("https://ci.example.com/other/", "bot2", null, null, false));
        try {
            assertThat(same.apiTokenCopy()).isEqualTo(JENKINS_TOKEN.toCharArray());
            assertThat(same.username()).isEqualTo("bot2");
        } finally {
            same.destroy();
        }
        // a new origin (host, port or scheme) never receives the stored token
        for (String url : List.of("https://evil.example.com/jenkins/", "https://ci.example.com:8443/jenkins/",
                "http://ci.example.com/jenkins/")) {
            assertThatThrownBy(() -> admin.candidateEndpoint(new JenkinsConnectionUpdate(url, "bot", null, null, true)))
                    .as(url).isInstanceOfSatisfying(GatewayException.class, invalid("token", "requires entering the API token"))
                    .hasMessageNotContaining(JENKINS_TOKEN);
        }
        // an attacker-chosen trust anchor never receives the stored token either
        assertThatThrownBy(() -> admin.candidateEndpoint(new JenkinsConnectionUpdate(URL, "bot", null,
                caPem(), false))).isInstanceOfSatisfying(GatewayException.class, invalid("token", "CA certificate"));
        assertThat(rev()).as("a candidate is never a policy change").isEqualTo(r);
        // the stored endpoint is untouched after the candidate is destroyed
        assertThat(new VaultJenkinsEndpointProvider(vault).current().apiTokenCopy()).isEqualTo(JENKINS_TOKEN.toCharArray());
    }

    @Test
    void candidateWithoutTokenAndWithoutConfigurationOrWhenLockedIsRefused() {
        assertThatThrownBy(() -> admin.candidateEndpoint(new JenkinsConnectionUpdate(URL, "bot", null, null, false)))
                .isInstanceOfSatisfying(GatewayException.class, invalid("token", "required"));
        assertThatThrownBy(() -> admin.candidateEndpoint(null)).isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> admin.candidateEndpoint(
                new JenkinsConnectionUpdate("ftp://ci.example.com/", "bot", JENKINS_TOKEN.toCharArray(), null, false)))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.field()).isEqualTo("url"));
        assertThatThrownBy(() -> admin.candidateEndpoint(
                new JenkinsConnectionUpdate("http://ci.example.com/", "bot", JENKINS_TOKEN.toCharArray(), null, false)))
                .as("plain http needs the checkbox")
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.field()).isEqualTo("url"));
        JenkinsEndpoint plain = admin.candidateEndpoint(
                new JenkinsConnectionUpdate("http://ci.example.com/", "bot", JENKINS_TOKEN.toCharArray(), null, true));
        plain.destroy();

        configureJenkins();
        admin.lock();
        assertThatThrownBy(() -> admin.candidateEndpoint(new JenkinsConnectionUpdate(URL, "bot", null, null, false)))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.code()).isIn(ErrorCode.VAULT_LOCKED,
                        ErrorCode.INVALID_ARGUMENT));
    }

    private static String caPem() {
        try {
            var m = VaultAdminServiceTest.class.getDeclaredMethod("somePublicCaPem");
            m.setAccessible(true);
            return (String) m.invoke(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
