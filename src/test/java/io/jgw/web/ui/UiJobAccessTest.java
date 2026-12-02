package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.core.AllowRule;
import io.jgw.core.RiskClass;
import io.jgw.vault.VaultView;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Job access screens: the explicit "Allow" / "Hide these jobs from the agent" choice is decided on the server (a "Hide"
 * rule is stored without rights whatever is ticked; "Allow" without a right is refused and stores nothing), the
 * master password and revision flow is unchanged, the wording is the same on the list, edit and Grant access pages,
 * explanations sit behind a "?" while the trigger and stop warnings stay visible, and the notes next to a right link to
 * the disabled operation (AGENTS.md section 8).
 */
class UiJobAccessTest extends UiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger();

    private MockHttpSession admin;
    private String folder;
    private Set<String> enabledBefore;

    @BeforeEach
    void setUp() throws Exception {
        admin = adminSession();
        folder = "access" + SEQ.incrementAndGet() + "x" + System.nanoTime() % 100_000;
        enabledBefore = enabledOperations();
    }

    /** Other test classes share this context: remove this test's rules and put the operation switches back. */
    @AfterEach
    void restore() {
        for (AllowRule r : view().rules()) {
            if (r.pattern().startsWith(folder + "/")) {
                vault.deleteRule(PASSWORD.toCharArray(), revision(), r.pattern());
            }
        }
        for (VaultView.OperationView op : view().operations()) {
            boolean wanted = enabledBefore.contains(op.id());
            if (op.enabled() != wanted) {
                vault.setOperationEnabled(PASSWORD.toCharArray(), revision(), op.id(), wanted);
            }
        }
    }

    private Set<String> enabledOperations() {
        return view().operations().stream().filter(VaultView.OperationView::enabled).map(VaultView.OperationView::id)
                .collect(Collectors.toSet());
    }

    private MockHttpServletRequestBuilder add(String pattern) {
        return post("/agent/access/add").session(admin).with(csrf()).param("pattern", pattern);
    }

    private Optional<AllowRule> rule(String pattern) {
        return view().rules().stream().filter(r -> r.pattern().equals(pattern)).findFirst();
    }

    private static String flat(String html) {
        return html.replaceAll("\\s+", " ");
    }

    /** The page without the text behind every "?" (closed {@code <details>}). */
    private static String withoutDetails(String html) {
        return html.replaceAll("(?s)<details.*?</details>", "");
    }

    // ------------------------------------------------------------------ Allow / Hide, decided on the server

    @Test
    void hideStoresTheRuleWithoutRightsWhateverBoxesAreTicked() throws Exception {
        String pattern = folder + "/secret/**";
        MvcResult r = mvc.perform(add(pattern).param("access", "hide").param("read", "true").param("trigger", "true")
                .param("stop", "true").param("note", "kept").param("revision", Long.toString(revision()))
                .param("masterPassword", PASSWORD)).andReturn();
        assertThat(r.getResponse().getStatus()).as(body(r)).isEqualTo(302);
        AllowRule stored = rule(pattern).orElseThrow();
        assertThat(stored).isEqualTo(new AllowRule(pattern, false, false, false, java.util.Map.of(), "kept"));

        // the same on edit: an Allow rule changed to Hide loses every right, ticked or not
        String other = folder + "/app";
        vault.addRule(PASSWORD.toCharArray(), revision(), AllowRule.of(other, true, true, true));
        MvcResult u = mvc.perform(post("/agent/access/update").session(admin).with(csrf()).param("existingPattern", other)
                .param("pattern", other).param("access", "hide").param("read", "true").param("trigger", "true")
                .param("revision", Long.toString(revision())).param("masterPassword", PASSWORD)).andReturn();
        assertThat(u.getResponse().getStatus()).as(body(u)).isEqualTo(302);
        assertThat(rule(other).orElseThrow()).isEqualTo(AllowRule.exclude(other));
    }

    @Test
    void allowWithoutAnyRightIsRefusedAndStoresNothing() throws Exception {
        String pattern = folder + "/**";
        VaultView before = view();
        MvcResult r = mvc.perform(add(pattern).param("access", "allow").param("note", "kept note")
                .param("revision", Long.toString(before.revision())).param("masterPassword", PASSWORD)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(400);
        String html = body(r);
        assertThat(flat(html)).contains("Tick at least one right for &quot;Allow&quot;, or choose &quot;Hide these jobs from the agent&quot;.")
                .contains("value=\"kept note\"").contains("is-invalid");
        assertThat(html).doesNotContain(PASSWORD);
        assertCspClean(html, "/agent/access/add");

        // a form without the choice (an older page) counts as "Allow": no silent exclusion either
        MvcResult legacy = mvc.perform(add(pattern).param("revision", Long.toString(before.revision()))
                .param("masterPassword", PASSWORD)).andReturn();
        assertThat(legacy.getResponse().getStatus()).isEqualTo(400);
        assertThat(flat(body(legacy))).contains("Tick at least one right");

        // an unknown choice is refused too
        MvcResult unknown = mvc.perform(add(pattern).param("access", "everything").param("read", "true")
                .param("revision", Long.toString(before.revision())).param("masterPassword", PASSWORD)).andReturn();
        assertThat(unknown.getResponse().getStatus()).isEqualTo(400);

        // and on edit: an existing rule is not turned into an exclusion by unticking every right
        String existing = folder + "/app";
        vault.addRule(PASSWORD.toCharArray(), revision(), AllowRule.of(existing, true, false, false));
        VaultView withRule = view();
        MvcResult u = mvc.perform(post("/agent/access/update").session(admin).with(csrf()).param("existingPattern", existing)
                .param("pattern", existing).param("access", "allow").param("revision", Long.toString(withRule.revision()))
                .param("masterPassword", PASSWORD)).andReturn();
        assertThat(u.getResponse().getStatus()).isEqualTo(400);
        assertThat(view()).isEqualTo(withRule);
        assertThat(rule(pattern)).isEmpty();
    }

    @Test
    void theMasterPasswordAndRevisionAreStillRequiredForHide() throws Exception {
        String pattern = folder + "/hidden/**";
        VaultView before = view();
        MvcResult missing = mvc.perform(add(pattern).param("access", "hide")
                .param("revision", Long.toString(before.revision()))).andReturn();
        assertThat(missing.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(missing)).contains("Enter the master password to confirm this change.");
        MvcResult wrong = mvc.perform(add(pattern).param("access", "hide").param("revision", Long.toString(before.revision()))
                .param("masterPassword", "wrong password 42")).andReturn();
        assertThat(wrong.getResponse().getStatus()).isEqualTo(403);
        MvcResult stale = mvc.perform(add(pattern).param("access", "hide").param("revision", Long.toString(before.revision() - 1))
                .param("masterPassword", PASSWORD)).andReturn();
        assertThat(stale.getResponse().getStatus()).isEqualTo(409);
        assertThat(view()).isEqualTo(before);
    }

    @Test
    void anAllowRuleWithRightsIsStoredAsTicked() throws Exception {
        String pattern = folder + "/svc/**";
        MvcResult r = mvc.perform(add(pattern).param("access", "allow").param("read", "true").param("trigger", "true")
                .param("constraints", "ENV=dev").param("revision", Long.toString(revision()))
                .param("masterPassword", PASSWORD)).andReturn();
        assertThat(r.getResponse().getStatus()).as(body(r)).isEqualTo(302);
        assertThat(rule(pattern).orElseThrow()).as("trigger without stop is still stored as ticked (H25: browser default only)")
                .isEqualTo(new AllowRule(pattern, true, true, false, java.util.Map.of("ENV", List.of("dev")), ""));
        // trigger without read is still refused by the rule itself
        MvcResult noRead = mvc.perform(add(folder + "/x/**").param("access", "allow").param("trigger", "true")
                .param("revision", Long.toString(revision())).param("masterPassword", PASSWORD)).andReturn();
        assertThat(noRead.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(noRead)).contains("require &#39;read&#39;");
    }

    // ------------------------------------------------------------------ wording, "?" help, warnings

    @Test
    void theListExplainsRulesAndShowsAnExclusionAsHidden() throws Exception {
        String hidden = folder + "/secret/**";
        vault.addRule(PASSWORD.toCharArray(), revision(), AllowRule.exclude(hidden));
        String html = page(admin, "/agent/access");
        assertCspClean(html, "/agent/access");
        String f = flat(html);
        assertThat(f).contains("The agent sees no job until a rule here allows it. A rule says <strong>which jobs</strong> "
                        + "and <strong>what the agent may do with them</strong>.")
                .contains("Give access to jobs").contains("Access rules").doesNotContain("Add a rule")
                .contains("<label for=\"pattern\" class=\"form-label\">Jobs</label>")
                .contains("A job's full name, or a folder followed by <code>/**</code> for everything in it")
                .contains("<code>team/service/main</code>").contains("<code>team/**</code>")
                .contains("value=\"allow\" checked").contains("Hide these jobs from the agent")
                .contains("See jobs and builds (read)").contains("Start builds (trigger)").contains("Stop builds (stop)")
                .contains("Allowed parameter values (optional)").doesNotContain("Parameter constraints");
        // the exclusion is one "hidden" cell instead of three empty ones
        assertThat(f).containsPattern("<td class=\"mono text-break-all\">" + java.util.regex.Pattern.quote(hidden)
                + "</td> <td colspan=\"3\" class=\"rule-hidden fw-semibold\"[^>]*>hidden</td>");

        // explanations behind "?": pattern syntax, which rule wins, hiding, the escaping of parameter values
        for (String help : List.of("help-pattern", "help-hide", "help-constraints")) {
            assertThat(f).containsPattern("<details class=\"help\" id=\"" + help + "\"> <summary aria-label=\"Help: [^\"]+\"[^>]*>\\?</summary>");
        }
        assertThat(f).contains("Most specific rule wins").contains("id=\"rule-exclusion-note\"")
                .contains("write <code>\\,</code> for a comma");
        String visible = flat(withoutDetails(html));
        assertThat(visible).doesNotContain("Most specific rule wins").doesNotContain("for a comma");
        // the security warnings are never behind a "?"
        assertThat(visible).contains("executes that code on the Jenkins agents")
                .contains("stops any running build of the job, including builds the agent did not start.");
    }

    @Test
    void editingAnExclusionShowsHideAndTheSameWording() throws Exception {
        String hidden = folder + "/secret/**";
        vault.addRule(PASSWORD.toCharArray(), revision(), AllowRule.exclude(hidden));
        String html = page(admin, "/agent/access/edit?pattern=" + hidden);
        assertCspClean(html, "/agent/access/edit");
        String f = flat(html);
        assertThat(f).contains("value=\"hide\" checked").doesNotContain("value=\"allow\" checked")
                .contains("A rule says <strong>which jobs</strong>").contains("Allowed parameter values (optional)")
                .contains("See jobs and builds (read)").contains("executes that code on the Jenkins agents");

        String allowed = folder + "/app";
        vault.addRule(PASSWORD.toCharArray(), revision(), AllowRule.of(allowed, true, false, false));
        assertThat(flat(page(admin, "/agent/access/edit?pattern=" + allowed))).contains("value=\"allow\" checked")
                .doesNotContain("value=\"hide\" checked");
    }

    @Test
    void grantAccessUsesTheSameWords() throws Exception {
        vault.addRule(PASSWORD.toCharArray(), revision(), AllowRule.of(folder + "/**", true, false, false));
        String html = page(admin, "/agent/access/grant?job=" + folder + "/app&need=trigger");
        assertCspClean(html, "/agent/access/grant");
        String f = flat(html);
        assertThat(f).contains("A rule says <strong>which jobs</strong> and <strong>what the agent may do with them</strong>.")
                .contains("<th>Jobs</th>").contains("<th>Allowed parameter values</th>")
                .contains("See jobs and builds (read), Start builds (trigger)")
                .contains("Every grant needs the master password; the launch confirmation does not apply.")
                .containsPattern("<details class=\"help mb-2\" id=\"help-grant\"> <summary aria-label=\"Help: [^\"]+\"");
        assertThat(GrantController.rights(AllowRule.exclude("a/**"))).isEqualTo("hidden");
        assertThat(GrantController.rights(AllowRule.of("a/**", true, false, true)))
                .isEqualTo("See jobs and builds (read), Stop builds (stop)");
    }

    // ------------------------------------------------------------------ notes that link to the operation

    @Test
    void aRightWhoseOperationIsDisabledLinksToThatOperation() throws Exception {
        vault.disableAllOperations(PASSWORD.toCharArray(), revision());
        String off = page(admin, "/agent/access");
        assertThat(flat(off)).contains("<a href=\"/agent/operations#op-builds.trigger\">builds.trigger is disabled</a>")
                .contains("<a href=\"/agent/operations#op-builds.stop\">builds.stop is disabled</a>")
                .contains("id=\"read-note\"");
        assertLinksToSetting(admin, off, "/agent/operations", "op-builds.trigger");
        assertLinksToSetting(admin, off, "/agent/operations", "op-builds.stop");
        assertAnchorLinksResolve(admin, off);
        // the read note links to the Operations page itself (no single operation resolves it)
        assertThat(flat(off)).contains("id=\"read-note\"><a href=\"/agent/operations\">no operation that reads jobs is enabled</a>");

        vault.setOperationEnabled(PASSWORD.toCharArray(), revision(), "builds.trigger", true);
        vault.setOperationsEnabled(PASSWORD.toCharArray(), revision(), RiskClass.READ, List.of("jobs.list"), true);
        String on = page(admin, "/agent/access");
        assertThat(on).doesNotContain("builds.trigger is disabled").doesNotContain("id=\"read-note\"")
                .contains("builds.stop is disabled");
        // the same notes on the edit page
        String pattern = folder + "/**";
        vault.addRule(PASSWORD.toCharArray(), revision(), AllowRule.of(pattern, true, false, false));
        String edit = page(admin, "/agent/access/edit?pattern=" + pattern);
        assertThat(edit).contains("href=\"/agent/operations#op-builds.stop\"").doesNotContain("builds.trigger is disabled");
    }

    @Test
    void theRightsAreHiddenOnlyByTheScriptForHide() throws Exception {
        // without JavaScript both the choice and the rights are visible; app.js only hides [data-rule-rights]
        String html = page(admin, "/agent/access");
        assertThat(html).contains("id=\"rule-rights\" data-rule-rights").doesNotContain("data-rule-rights hidden");
        MvcResult js = mvc.perform(get("/js/app.js")).andReturn();
        assertThat(body(js)).contains("[data-rule-rights]").contains("input[name=\"access\"][value=\"hide\"]:checked");
    }

    @Test
    void tickingStartAlsoTicksStopInTheBrowserOnly() throws Exception {
        String html = flat(page(admin, "/agent/access"));
        assertThat(html).containsPattern("id=\"trigger\" name=\"trigger\" value=\"true\"[^>]*data-also-check=\"stop\"")
                .contains("id=\"stop-with-trigger-hint\"")
                .contains("Stop is ticked together with Start; untick it if the agent must not stop builds.");
        // the hint is visible, not behind a "?"
        assertThat(flat(withoutDetails(page(admin, "/agent/access")))).contains("id=\"stop-with-trigger-hint\"");
        MvcResult js = mvc.perform(get("/js/app.js")).andReturn();
        assertThat(body(js)).contains("data-also-check");
        // an existing trigger-without-stop rule opens unchanged (the script acts only on a change by the user)
        String pattern = folder + "/app";
        vault.addRule(PASSWORD.toCharArray(), revision(), AllowRule.of(pattern, true, true, false));
        String edit = flat(page(admin, "/agent/access/edit?pattern=" + pattern));
        assertThat(edit).containsPattern("id=\"trigger\" name=\"trigger\" value=\"true\"[^>]* checked=\"checked\">")
                .contains("id=\"stop\" name=\"stop\" value=\"true\">");
    }
}
