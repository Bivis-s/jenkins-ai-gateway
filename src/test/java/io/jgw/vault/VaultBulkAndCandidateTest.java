package io.jgw.vault;

import static io.jgw.vault.VaultTestSupport.JENKINS_TOKEN;
import static io.jgw.vault.VaultTestSupport.OTHER_PASSWORD;
import static io.jgw.vault.VaultTestSupport.PASSWORD;
import static io.jgw.core.RiskClass.MUTATE;
import static io.jgw.core.RiskClass.READ;
import static io.jgw.vault.VaultTestSupport.setUp;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.OperationCatalog;
import io.jgw.core.OperationDescriptor;
import io.jgw.core.RiskClass;
import io.jgw.vault.VaultTestSupport.MutableClock;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Bulk enable/disable per risk class (decisions E17, E25), "Disable all" (decision E17) and the candidate endpoint used by "Test connection" and by the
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

    private static final List<String> MUTATING = OperationCatalog.all().stream()
            .filter(d -> d.riskClass() == RiskClass.MUTATE).map(OperationDescriptor::id).toList();

    @Test
    void bulkEnableAndDisableIsOneRevision() {
        long r0 = rev();
        admin.setOperationsEnabled(pw(), r0, READ, List.of("jobs.list", "me.get", "builds.get"), true);
        assertThat(rev()).isEqualTo(r0 + 1);
        assertThat(enabled()).containsExactlyInAnyOrder("jobs.list", "me.get", "builds.get");
        admin.setOperationsEnabled(pw(), rev(), READ, List.of("me.get", "builds.get"), false);
        assertThat(rev()).isEqualTo(r0 + 2);
        assertThat(enabled()).containsExactly("jobs.list");
    }

    @Test
    void everyMutatingOperationCanBeEnabledAndDisabledInOneChange() {
        assertThat(MUTATING).contains("builds.trigger", "builds.stop", "batches.create", "batches.rerun",
                "batches.stop");
        long r0 = rev();
        admin.setOperationsEnabled(pw(), r0, MUTATE, MUTATING, true);
        assertThat(rev()).isEqualTo(r0 + 1);
        assertThat(enabled()).containsExactlyInAnyOrderElementsOf(MUTATING);
        assertThat(vault.policy().enabledOperations()).containsExactlyInAnyOrderElementsOf(MUTATING);
        admin.setOperationsEnabled(pw(), rev(), MUTATE, List.of("builds.stop", "batches.stop"), false);
        assertThat(rev()).isEqualTo(r0 + 2);
        assertThat(enabled()).containsExactlyInAnyOrder("builds.trigger", "batches.create", "batches.rerun");
    }

    @Test
    void bulkRefusesAnIdOfTheOtherRiskClassForEnablingAndDisablingWithoutChangingAnything() {
        admin.setOperationEnabled(pw(), rev(), "jobs.list", true);
        admin.setOperationEnabled(pw(), rev(), "builds.trigger", true);
        VaultView before = admin.view();
        for (boolean enable : List.of(true, false)) {
            // a mixed list, under either group
            assertThatThrownBy(() -> admin.setOperationsEnabled(pw(), rev(), READ,
                    List.of("jobs.list", "builds.trigger"), enable))
                    .isInstanceOfSatisfying(GatewayException.class, invalid("operationIds", "builds.trigger is not a read"));
            assertThatThrownBy(() -> admin.setOperationsEnabled(pw(), rev(), MUTATE,
                    List.of("builds.trigger", "jobs.list"), enable))
                    .isInstanceOfSatisfying(GatewayException.class, invalid("operationIds", "jobs.list is not a mutating"));
            // a mutating id alone under the read group, a read id alone under the mutating group
            assertThatThrownBy(() -> admin.setOperationsEnabled(pw(), rev(), READ, List.of("builds.stop"), enable))
                    .isInstanceOfSatisfying(GatewayException.class, invalid("operationIds", "builds.stop is not a read"));
            assertThatThrownBy(() -> admin.setOperationsEnabled(pw(), rev(), MUTATE, List.of("me.get"), enable))
                    .isInstanceOfSatisfying(GatewayException.class, invalid("operationIds", "me.get is not a mutating"));
            // the mismatch is found wherever it is in the list
            assertThatThrownBy(() -> admin.setOperationsEnabled(pw(), rev(), MUTATE,
                    Stream.concat(MUTATING.stream(), Stream.of("jobs.get")).toList(), enable))
                    .isInstanceOfSatisfying(GatewayException.class, invalid("operationIds", "jobs.get is not a mutating"));
            // no group
            assertThatThrownBy(() -> admin.setOperationsEnabled(pw(), rev(), null, List.of("jobs.list"), enable))
                    .isInstanceOfSatisfying(GatewayException.class, invalid("operationIds", "Choose read or mutating"));
        }
        assertThat(admin.view()).isEqualTo(before);
        assertThat(vault.policy().enabledOperations()).containsExactlyInAnyOrder("jobs.list", "builds.trigger");
    }

    @Test
    void bulkRefusesUnknownIdsAndEmptyListsWithoutChangingAnything() {
        admin.setOperationEnabled(pw(), rev(), "jobs.list", true);
        VaultView before = admin.view();
        assertThatThrownBy(() -> admin.setOperationsEnabled(pw(), rev(), READ, List.of("jobs.get", "jobs.delete"), true))
                .isInstanceOfSatisfying(GatewayException.class, invalid("operationIds", "Unknown operation"));
        assertThatThrownBy(() -> admin.setOperationsEnabled(pw(), rev(), READ, List.of("jobs.list", "../x"), false))
                .isInstanceOfSatisfying(GatewayException.class, invalid("operationIds", "Unknown operation"));
        assertThatThrownBy(() -> admin.setOperationsEnabled(pw(), rev(), MUTATE, List.of("builds.trigger", "builds.kill"),
                true)).isInstanceOfSatisfying(GatewayException.class, invalid("operationIds", "Unknown operation"));
        for (var group : RiskClass.values()) {
            assertThatThrownBy(() -> admin.setOperationsEnabled(pw(), rev(), group, List.of(), true))
                    .isInstanceOfSatisfying(GatewayException.class, invalid("operationIds", "Select at least one"));
            assertThatThrownBy(() -> admin.setOperationsEnabled(pw(), rev(), group, null, false))
                    .isInstanceOfSatisfying(GatewayException.class, invalid("operationIds", "Select at least one"));
        }
        assertThat(admin.view()).isEqualTo(before);
    }

    @Test
    void bulkAndDisableAllNeedTheMasterPasswordAndTheCurrentRevision() {
        admin.setOperationsEnabled(pw(), rev(), READ, List.of("jobs.list", "jobs.get"), true);
        VaultView before = admin.view();
        assertThatThrownBy(() -> admin.setOperationsEnabled(OTHER_PASSWORD.toCharArray(), rev(), READ,
                List.of("jobs.list"), false)).isInstanceOf(VaultAuthenticationException.class);
        assertThatThrownBy(() -> admin.setOperationsEnabled(OTHER_PASSWORD.toCharArray(), rev(), MUTATE, MUTATING, true))
                .isInstanceOf(VaultAuthenticationException.class);
        assertThatThrownBy(() -> admin.disableAllOperations(OTHER_PASSWORD.toCharArray(), rev()))
                .isInstanceOf(VaultAuthenticationException.class);
        assertThatThrownBy(() -> admin.disableAllOperations(pw(), rev() - 1)).isInstanceOf(VaultConflictException.class);
        assertThatThrownBy(() -> admin.setOperationsEnabled(pw(), rev() - 1, READ, List.of("jobs.get"), false))
                .isInstanceOf(VaultConflictException.class);
        assertThatThrownBy(() -> admin.setOperationsEnabled(pw(), rev() - 1, MUTATE, MUTATING, true))
                .isInstanceOf(VaultConflictException.class);
        assertThat(admin.view()).isEqualTo(before);
    }

    @Test
    void disableAllDisablesEverythingAndKeepsRulesAndLimits() {
        admin.setOperationsEnabled(pw(), rev(), READ, List.of("jobs.list", "jobs.get", "batches.draft"), true);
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
