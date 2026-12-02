package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.core.RiskClass;
import io.jgw.vault.CreatedAgentToken;
import io.jgw.vault.VaultStatus;
import io.jgw.vault.VaultView;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Negative security tests of the admin UI (acceptance criteria 2, 4, 9). */
class UiSecurityTest extends UiTestBase {

    // ------------------------------------------------------------------ CSRF

    @ParameterizedTest
    @MethodSource("allPostRoutes")
    void everyStateChangingRouteWithoutCsrfTokenIsRefused(String route) throws Exception {
        ensureFixtures();
        MockHttpSession admin = adminSession();
        VaultView before = view();
        MvcResult missing = mvc.perform(post(route).session(admin).param("masterPassword", PASSWORD)
                .param("revision", Long.toString(before.revision()))).andReturn();
        assertThat(missing.getResponse().getStatus()).isEqualTo(403);
        MvcResult invalid = mvc.perform(post(route).session(admin).with(csrf().useInvalidToken())
                .param("masterPassword", PASSWORD).param("revision", Long.toString(before.revision()))).andReturn();
        assertThat(invalid.getResponse().getStatus()).isEqualTo(403);
        MvcResult anonymous = mvc.perform(post(route).param("masterPassword", PASSWORD)).andReturn();
        assertThat(anonymous.getResponse().getStatus()).isEqualTo(403);
        assertThat(vault.status()).isEqualTo(VaultStatus.UNLOCKED);
        assertThat(view()).isEqualTo(before);
        // the session survived (lock/logout were refused)
        assertThat(mvc.perform(get("/agent/operations").session(admin)).andReturn().getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    void stateChangingRoutesWithCsrfButWithoutSessionRedirectToUnlock() throws Exception {
        ensureFixtures();
        VaultView before = view();
        for (String route : policyForms().keySet()) {
            MvcResult r = mvc.perform(policyForms().get(route).apply(post(route).with(csrf()))
                    .param("masterPassword", PASSWORD).param("revision", Long.toString(before.revision()))).andReturn();
            assertThat(r.getResponse().getStatus()).as(route).isEqualTo(302);
            assertThat(r.getResponse().getRedirectedUrl()).as(route).contains("/unlock");
        }
        assertThat(view()).isEqualTo(before);
    }

    // ------------------------------------------------------------------ master password re-entry (criterion 4)

    @Test
    void everyPolicyChangeWithWrongOrMissingMasterPasswordChangesNothing() throws Exception {
        ensureFixtures();
        MockHttpSession admin = adminSession();
        VaultView before = view();
        for (Map.Entry<String, Function<MockHttpServletRequestBuilder, MockHttpServletRequestBuilder>> form : policyForms().entrySet()) {
            resetAttemptLimiter();
            MvcResult wrong = mvc.perform(form.getValue().apply(post(form.getKey()).session(admin).with(csrf()))
                    .param("masterPassword", "wrong password 123").param("revision", Long.toString(before.revision())))
                    .andReturn();
            assertThat(wrong.getResponse().getStatus()).as(form.getKey()).isEqualTo(403);
            assertThat(body(wrong)).as(form.getKey()).contains("Wrong master password.")
                    .contains("Password attempts in the last minute: 1 of 10.");
            MvcResult missing = mvc.perform(form.getValue().apply(post(form.getKey()).session(admin).with(csrf()))
                    .param("revision", Long.toString(before.revision()))).andReturn();
            assertThat(missing.getResponse().getStatus()).as(form.getKey()).isEqualTo(400);
            assertThat(body(missing)).contains("Enter the master password");
            assertThat(view()).as(form.getKey()).isEqualTo(before);
        }
        // master password change: wrong current password
        MvcResult pw = mvc.perform(post("/settings/password").session(admin).with(csrf())
                .param("currentPassword", "wrong password 123").param("newPassword", "another long password")
                .param("confirmPassword", "another long password").param("revision", Long.toString(before.revision())))
                .andReturn();
        assertThat(pw.getResponse().getStatus()).isEqualTo(403);
        assertThat(view()).isEqualTo(before);
        vault.unlock(PASSWORD.toCharArray()); // the old password still works
    }

    @Test
    void staleRevisionIsAConflictAndChangesNothing() throws Exception {
        ensureFixtures();
        MockHttpSession admin = adminSession();
        VaultView before = view();
        MvcResult r = mvc.perform(post("/agent/operations/toggle").session(admin).with(csrf())
                .param("operationId", "jobs.list").param("enabled", Boolean.toString(!isEnabled("jobs.list")))
                .param("revision", Long.toString(before.revision() - 1)).param("masterPassword", PASSWORD)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(409);
        assertThat(body(r)).contains("The configuration changed").contains("Reload the page");
        assertThat(view()).isEqualTo(before);
    }

    @Test
    void invalidInputIsAFieldErrorAndChangesNothing() throws Exception {
        ensureFixtures();
        MockHttpSession admin = adminSession();
        VaultView before = view();
        MvcResult r = mvc.perform(post("/agent/access/add").session(admin).with(csrf()).param("pattern", "a/*/b")
                .param("read", "true").param("note", "kept note").param("revision", Long.toString(before.revision()))
                .param("masterPassword", PASSWORD)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(r)).contains("Wildcards are only allowed").contains("value=\"kept note\"").contains("is-invalid");
        assertThat(body(r)).doesNotContain(PASSWORD);
        MvcResult c = mvc.perform(post("/agent/access/add").session(admin).with(csrf()).param("pattern", "x/**")
                .param("read", "true").param("constraints", "NOVALUE").param("revision", Long.toString(before.revision()))
                .param("masterPassword", PASSWORD)).andReturn();
        assertThat(c.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(c)).contains("Parameter constraints, line 1");
        assertThat(view()).isEqualTo(before);
    }

    /**
     * Decision E26: there is no "Enable all read operations" endpoint; a POST to its former path changes nothing. The
     * read section's bulk form with every read operation ticked does the same and leaves mutating operations off.
     */
    @Test
    void enableAllReadIsGoneAndTheReadBulkFormLeavesMutatingOperationsOff() throws Exception {
        ensureFixtures();
        MockHttpSession admin = adminSession();
        vault.disableAllOperations(PASSWORD.toCharArray(), revision());
        VaultView before = view();
        MvcResult gone = mvc.perform(post("/agent/operations/enable-read").session(admin).with(csrf())
                .param("revision", Long.toString(before.revision())).param("masterPassword", PASSWORD)).andReturn();
        assertThat(gone.getResponse().getStatus()).isIn(404, 405);
        assertThat(view()).isEqualTo(before);

        List<String> reads = before.operations().stream().filter(op -> op.riskClass() == RiskClass.READ)
                .map(VaultView.OperationView::id).toList();
        MvcResult r = mvc.perform(post("/agent/operations/bulk").session(admin).with(csrf())
                .param("operationIds", reads.toArray(String[]::new)).param("group", "READ").param("enabled", "true")
                .param("revision", Long.toString(revision())).param("masterPassword", PASSWORD)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(302);
        assertThat(r.getResponse().getRedirectedUrl()).isEqualTo("/agent/operations");
        assertThat(revision()).as("one change").isEqualTo(before.revision() + 1);
        for (VaultView.OperationView op : view().operations()) {
            assertThat(op.enabled()).as(op.id()).isEqualTo(op.riskClass() == RiskClass.READ);
        }
        // a mutating operation is enabled individually
        MvcResult one = mvc.perform(post("/agent/operations/toggle").session(admin).with(csrf()).param("operationId", "builds.stop")
                .param("enabled", "true").param("revision", Long.toString(revision())).param("masterPassword", PASSWORD))
                .andReturn();
        assertThat(one.getResponse().getStatus()).isEqualTo(302);
        assertThat(isEnabled("builds.stop")).isTrue();
        assertThat(isEnabled("builds.trigger")).isFalse();
        vault.setOperationEnabled(PASSWORD.toCharArray(), revision(), "builds.stop", false);
    }

    // ------------------------------------------------------------------ separation of agent token and admin session

    @Test
    void agentBearerTokenGivesNoAccessToTheUiAndCreatesNoSession() throws Exception {
        ensureUnlocked();
        CreatedAgentToken token = vault.createAgentToken(PASSWORD.toCharArray(), revision(),
                "bearer-" + System.nanoTime(), null, true);
        for (String path : ADMIN_PAGES) {
            MvcResult r = mvc.perform(get(path).header("Authorization", "Bearer " + token.plaintext())).andReturn();
            assertThat(r.getResponse().getStatus()).as(path).isEqualTo(302);
            assertThat(r.getResponse().getRedirectedUrl()).contains("/unlock");
            assertThat(r.getRequest().getSession(false)).as(path).isNull();
        }
        VaultView before = view();
        MvcResult post = mvc.perform(post("/agent/operations/disable-all").header("Authorization", "Bearer " + token.plaintext())
                .with(csrf()).param("revision", Long.toString(before.revision())).param("masterPassword", PASSWORD)).andReturn();
        assertThat(post.getResponse().getStatus()).isEqualTo(302);
        assertThat(view()).isEqualTo(before);
        // ... while the same token works on the agent API
        MvcResult api = mvc.perform(get("/api/v1/help").header("Authorization", "Bearer " + token.plaintext())).andReturn();
        assertThat(api.getResponse().getStatus()).isEqualTo(200);
        assertThat(api.getRequest().getSession(false)).isNull();
    }

    @Test
    void adminSessionDoesNotAuthorizeTheAgentApi() throws Exception {
        MockHttpSession admin = adminSession();
        MvcResult r = mvc.perform(get("/api/v1/help").session(admin)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(401);
        assertThat(body(r)).contains("UNAUTHORIZED");
        MvcResult s = mvc.perform(get("/api/v1/status").session(admin).with(csrf())).andReturn();
        assertThat(s.getResponse().getStatus()).isEqualTo(401);
    }

    // ------------------------------------------------------------------ sign-in, lock, sign-out

    @Test
    void unlockWithWrongPasswordFailsAndKeepsTheVaultLocked() throws Exception {
        ensureUnlocked();
        vault.lock();
        MvcResult wrong = mvc.perform(post("/unlock").with(csrf()).param("masterPassword", "not the password")).andReturn();
        assertThat(wrong.getResponse().getStatus()).isEqualTo(403);
        assertThat(body(wrong)).contains("Wrong master password.").contains("Password attempts in the last minute: 1 of 10.")
                .doesNotContain("not the password");
        assertThat(vault.status()).isEqualTo(VaultStatus.LOCKED);
        assertThat(wrong.getRequest().getSession(false) == null
                || wrong.getRequest().getSession(false).getAttribute("SPRING_SECURITY_CONTEXT") == null).isTrue();
        MvcResult empty = mvc.perform(post("/unlock").with(csrf())).andReturn();
        assertThat(empty.getResponse().getStatus()).isEqualTo(400);
        // open redirects are ignored after a successful unlock
        MvcResult ok = mvc.perform(post("/unlock").with(csrf()).param("masterPassword", PASSWORD)
                .param("next", "//evil.example/")).andReturn();
        assertThat(ok.getResponse().getStatus()).isEqualTo(302);
        assertThat(ok.getResponse().getRedirectedUrl()).isEqualTo("/");
        assertThat(vault.status()).isEqualTo(VaultStatus.UNLOCKED);
        MvcResult next = mvc.perform(post("/unlock").with(csrf()).param("masterPassword", PASSWORD).param("next", "/agent/access"))
                .andReturn();
        assertThat(next.getResponse().getRedirectedUrl()).isEqualTo("/agent/access");
        MvcResult abs = mvc.perform(post("/unlock").with(csrf()).param("masterPassword", PASSWORD)
                .param("next", "https://evil.example/jobs")).andReturn();
        assertThat(abs.getResponse().getRedirectedUrl()).isEqualTo("/");
    }

    @Test
    void signInReplacesTheSession() throws Exception {
        ensureUnlocked();
        MockHttpSession pre = new MockHttpSession();
        MvcResult r = mvc.perform(post("/unlock").session(pre).with(csrf()).param("masterPassword", PASSWORD)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(302);
        assertThat(pre.isInvalid()).as("pre-login session is invalidated (fixation)").isTrue();
        MockHttpSession after = (MockHttpSession) r.getRequest().getSession(false);
        assertThat(after).isNotNull();
        assertThat(after.getId()).isNotEqualTo(pre.getId());
        assertThat(Collections.list(after.getAttributeNames())).noneMatch(n -> {
            Object v = after.getAttribute(n);
            return v != null && v.toString().contains(PASSWORD);
        });
    }

    @Test
    void lockInvalidatesEverySessionAndTheApiReturnsVaultLocked() throws Exception {
        ensureUnlocked();
        CreatedAgentToken token = vault.createAgentToken(PASSWORD.toCharArray(), revision(), "lock-" + System.nanoTime(), null, true);
        MockHttpSession first = adminSession();
        MockHttpSession second = adminSession();
        MvcResult lock = mvc.perform(post("/lock").session(first).with(csrf())).andReturn();
        assertThat(lock.getResponse().getStatus()).isEqualTo(302);
        assertThat(lock.getResponse().getRedirectedUrl()).isEqualTo("/unlock?locked");
        assertThat(vault.status()).isEqualTo(VaultStatus.LOCKED);
        assertThat(first.isInvalid()).isTrue();
        assertThat(second.isInvalid()).as("other admin sessions end too").isTrue();
        MvcResult next = mvc.perform(get("/agent/operations").session(second)).andReturn();
        assertThat(next.getResponse().getStatus()).isEqualTo(302);
        assertThat(next.getResponse().getRedirectedUrl()).contains("/unlock");
        MvcResult api = mvc.perform(get("/api/v1/help").header("Authorization", "Bearer " + token.plaintext())).andReturn();
        assertThat(api.getResponse().getStatus()).isEqualTo(423);
        assertThat(body(api)).contains("VAULT_LOCKED");
        MvcResult unlockPage = mvc.perform(get("/unlock?locked")).andReturn();
        assertPageIdentityNote(body(unlockPage));
        assertThat(body(unlockPage)).contains("The vault is locked.");
        ensureUnlocked();
    }

    @Test
    void sessionOfALockedVaultIsNotHonouredEvenIfStillPresent() throws Exception {
        MockHttpSession admin = adminSession();
        vault.lock(); // lock outside the UI: the lock listener still ends the session
        assertThat(admin.isInvalid()).isTrue();
        ensureUnlocked();
        // a session that was never registered by sign-in is not an admin session, whatever it contains
        MockHttpSession forged = new MockHttpSession();
        MockHttpSession real = adminSession();
        for (String name : Collections.list(real.getAttributeNames())) {
            forged.setAttribute(name, real.getAttribute(name));
        }
        MvcResult r = mvc.perform(get("/agent/operations").session(forged)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(302);
    }

    @Test
    void signOutEndsOnlyTheSessionAndKeepsTheVaultUnlocked() throws Exception {
        MockHttpSession admin = adminSession();
        MvcResult r = mvc.perform(post("/logout").session(admin).with(csrf())).andReturn();
        assertThat(r.getResponse().getRedirectedUrl()).isEqualTo("/unlock?signedOut");
        assertThat(admin.isInvalid()).isTrue();
        assertThat(vault.status()).isEqualTo(VaultStatus.UNLOCKED);
        assertThat(mvc.perform(get("/").session(admin)).andReturn().getResponse().getStatus()).isEqualTo(302);
    }

    // ------------------------------------------------------------------ agent token shown once

    @Test
    void agentTokenFormWithoutDockerConfirmationCreatesNothing() throws Exception {
        MockHttpSession admin = adminSession();
        String page = page(admin, "/agent/tokens");
        assertThat(page).containsPattern("<input[^>]*type=\"checkbox\"[^>]*name=\"dockerConfirmed\"[^>]*required")
                .contains("has no access to Docker").contains("docker ps");
        assertDockerCheckPrompt(page);
        assertCspClean(page, "/agent/tokens");
        long before = revision();
        int tokens = view().agentTokens().size();
        int attempts = vault.reentryAttemptStatus().attemptsInWindow();
        String name = "unconfirmed-" + System.nanoTime();
        for (String value : new String[] {null, "false"}) {
            var request = post("/agent/tokens/create").session(admin).with(csrf()).param("name", name)
                    .param("revision", Long.toString(before)).param("masterPassword", PASSWORD);
            if (value != null) {
                request.param("dockerConfirmed", value);
            }
            MvcResult r = mvc.perform(request).andReturn();
            assertThat(r.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(r)).contains("Confirm that the agent has no access to Docker").doesNotContain("jgw_");
        }
        assertThat(revision()).isEqualTo(before);
        assertThat(view().agentTokens()).hasSize(tokens).noneMatch(t -> t.name().equals(name));
        assertThat(vault.reentryAttemptStatus().attemptsInWindow()).isEqualTo(attempts);
    }

    @Test
    void createdAgentTokenIsShownExactlyOnce() throws Exception {
        MockHttpSession admin = adminSession();
        String name = "once-" + System.nanoTime();
        MvcResult r = mvc.perform(post("/agent/tokens/create").session(admin).with(csrf()).param("name", name)
                .param("expiresOn", "2099-12-31").param("revision", Long.toString(revision())).param("masterPassword", PASSWORD)
                .param("dockerConfirmed", "true"))
                .andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        String html = body(r);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("jgw_[A-Za-z0-9_-]{40,}").matcher(html);
        assertThat(m.find()).isTrue();
        String plaintext = m.group();
        assertThat(html).contains("JENKINS_GATEWAY_TOKEN").contains("only time");
        assertThat(r.getResponse().getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat((Map<String, Object>) r.getFlashMap()).isEmpty();
        for (String n : Collections.list(admin.getAttributeNames())) {
            assertThat(String.valueOf(admin.getAttribute(n))).doesNotContain(plaintext);
        }
        assertThat(view().agentTokens()).anyMatch(t -> t.name().equals(name) && t.expiresAt() != null);
        for (String path : List.of("/agent/tokens", "/", "/history")) {
            assertThat(page(admin, path)).as(path).doesNotContain(plaintext).contains(path.equals("/agent/tokens") ? name : "");
        }
    }

    // ------------------------------------------------------------------ Host header

    @Test
    void foreignHostIsRejectedOnUiPaths() throws Exception {
        for (String path : List.of("/", "/unlock", "/setup", "/css/app.css")) {
            MvcResult r = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path)
                    .header("Host", "evil.example:8090")).andReturn();
            assertThat(r.getResponse().getStatus()).as(path).isEqualTo(400);
        }
        MvcResult p = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/unlock")
                .header("Host", "evil.example").with(csrf()).param("masterPassword", PASSWORD)).andReturn();
        assertThat(p.getResponse().getStatus()).isEqualTo(400);
    }

    private boolean isEnabled(String id) {
        return view().operations().stream().anyMatch(o -> o.id().equals(id) && o.enabled());
    }

    // ------------------------------------------------------------------ moved screens: Agent menu, Settings

    /** GET screens of the Agent menu and the Jenkins connection, with their sub-pages. */
    static final List<String> MOVED_PAGES = List.of("/agent/operations", "/agent/access", "/agent/access/edit?pattern=x",
            "/agent/access/coverage", "/agent/access/grant?batch=1", "/agent/tokens", "/agent/guide",
            "/settings/jenkins");

    /** The former GET paths of those screens: removed without redirects. */
    static final List<String> OLD_GET_PATHS = List.of("/operations", "/jobs", "/jobs/edit?pattern=x", "/jobs/coverage",
            "/jobs/grant?batch=1", "/tokens", "/guide", "/jenkins");

    /** The former POST paths of those screens: removed without redirects. */
    static final List<String> OLD_POST_PATHS = List.of("/jenkins", "/jenkins/test", "/jenkins/browser-url",
            "/operations/toggle", "/operations/bulk", "/operations/disable-all", "/jobs/add",
            "/jobs/update", "/jobs/delete", "/jobs/grant", "/tokens/create", "/tokens/revoke");

    /** The current path of a former POST path. */
    static String movedTo(String old) {
        if (old.startsWith("/jenkins")) {
            return "/settings" + old;
        }
        if (old.startsWith("/jobs")) {
            return "/agent/access" + old.substring("/jobs".length());
        }
        return "/agent" + old;
    }

    @Test
    void movedScreensAreNotServedWithoutASession() throws Exception {
        ensureFixtures();
        for (String path : MOVED_PAGES) {
            MvcResult r = mvc.perform(get(path)).andReturn();
            assertThat(r.getResponse().getStatus()).as(path).isEqualTo(302);
            assertThat(r.getResponse().getRedirectedUrl()).as(path).startsWith("/unlock");
            assertThat(r.getResponse().getContentAsString()).as(path).isEmpty();
        }
    }

    @Test
    void oldPathsAreGoneForTheAdminAndNeverServedWithoutASession() throws Exception {
        ensureFixtures();
        MockHttpSession admin = adminSession();
        VaultView before = view();
        for (String path : OLD_GET_PATHS) {
            MvcResult signedIn = mvc.perform(get(path).session(admin)).andReturn();
            assertThat(signedIn.getResponse().getStatus()).as(path).isEqualTo(404);
            assertThat(signedIn.getResponse().getRedirectedUrl()).as(path).isNull();
            MvcResult anonymous = mvc.perform(get(path)).andReturn();
            assertThat(anonymous.getResponse().getStatus()).as(path).isEqualTo(302);
            assertThat(anonymous.getResponse().getRedirectedUrl()).as(path).isEqualTo("/unlock");
        }
        Map<String, Function<MockHttpServletRequestBuilder, MockHttpServletRequestBuilder>> forms = policyForms();
        for (String path : OLD_POST_PATHS) {
            assertThat(allPostRoutes().map(a -> a.get()[0])).as(path).contains(movedTo(path)).doesNotContain(path);
            Function<MockHttpServletRequestBuilder, MockHttpServletRequestBuilder> form =
                    forms.getOrDefault(movedTo(path), b -> b);
            MvcResult signedIn = mvc.perform(form.apply(post(path).session(admin).with(csrf()))
                    .param("masterPassword", PASSWORD).param("revision", Long.toString(before.revision()))).andReturn();
            assertThat(signedIn.getResponse().getStatus()).as(path).isEqualTo(404);
            MvcResult noCsrf = mvc.perform(form.apply(post(path).session(admin))
                    .param("masterPassword", PASSWORD).param("revision", Long.toString(before.revision()))).andReturn();
            assertThat(noCsrf.getResponse().getStatus()).as(path).isEqualTo(403);
            MvcResult anonymous = mvc.perform(form.apply(post(path).with(csrf()))
                    .param("masterPassword", PASSWORD).param("revision", Long.toString(before.revision()))).andReturn();
            assertThat(anonymous.getResponse().getStatus()).as(path).isEqualTo(302);
            assertThat(anonymous.getResponse().getRedirectedUrl()).as(path).isEqualTo("/unlock");
        }
        assertThat(view()).isEqualTo(before);
        assertThat(mvc.perform(get("/agent/operations").session(admin)).andReturn().getResponse().getStatus())
                .isEqualTo(200);
    }

    @Test
    void theNavigationGroupsTheAgentScreensAndTheSettings() throws Exception {
        ensureFixtures();
        MockHttpSession admin = adminSession();
        String tokens = page(admin, "/agent/tokens");
        assertThat(tokens).contains("<details class=\"menu nav-menu\" id=\"nav-agent\">")
                .contains("<summary class=\"nav-link active\">Agent ▾</summary>")
                .contains("<summary class=\"nav-link\">Settings ▾</summary>")
                .contains("<a aria-current=\"page\" href=\"/agent/tokens\" class=\"active\">Tokens</a>")
                .contains("href=\"/agent/operations\">Operations</a>").contains("href=\"/agent/access\">Job access</a>")
                .contains("href=\"/agent/guide\">Guide</a>").contains("href=\"/settings/jenkins\">Jenkins connection</a>")
                .doesNotContain("href=\"/jobs\"").doesNotContain("href=\"/tokens\"")
                .doesNotContain("href=\"/operations\"").doesNotContain("href=\"/guide\"")
                .doesNotContain("href=\"/jenkins\"");
        String jenkins = page(admin, "/settings/jenkins");
        assertThat(jenkins).contains("<summary class=\"nav-link active\">Settings ▾</summary>")
                .contains("<summary class=\"nav-link\">Agent ▾</summary>")
                .contains("<a class=\"nav-link active\" aria-current=\"page\" href=\"/settings/jenkins\">Jenkins connection</a>")
                .contains("action=\"/settings/jenkins\"").contains("action=\"/settings/jenkins/browser-url\"");
        assertCspClean(jenkins, "/settings/jenkins");
        assertThat(page(admin, "/agent/access")).contains("<h1 class=\"h3 mb-3\">Agent</h1>")
                .contains("<a aria-current=\"page\" href=\"/agent/access\" class=\"active\">Job access</a>")
                .contains("action=\"/agent/access/add\"");
        assertThat(page(admin, "/settings")).contains("<summary class=\"nav-link active\">Settings ▾</summary>")
                .contains("<a class=\"nav-link\" href=\"/settings/jenkins\">Jenkins connection</a>");
    }
}
