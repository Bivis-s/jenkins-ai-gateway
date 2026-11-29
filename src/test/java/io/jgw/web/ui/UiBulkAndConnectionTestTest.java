package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.jenkins.FakeJenkins;
import io.jgw.vault.VaultView;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;

/**
 * Operations page: "Enable selected" / "Disable selected" / "Disable all" (decision E17), all policy changes with the
 * master password; Jenkins page: "Test connection" before saving and the test that runs on save (decision E16).
 */
class UiBulkAndConnectionTestTest extends UiTestBase {

    @BeforeEach
    void resetConnectionTestLimiter() throws Exception {
        ensureUnlocked();
        jenkinsController.testLimiter.reset();
    }

    private List<String> enabled() {
        return view().operations().stream().filter(VaultView.OperationView::enabled).map(VaultView.OperationView::id).toList();
    }

    private MvcResult bulk(MockHttpSession s, boolean enable, String password, String... ids) throws Exception {
        return mvc.perform(post("/agent/operations/bulk").session(s).with(csrf()).param("operationIds", ids)
                .param("enabled", Boolean.toString(enable)).param("revision", Long.toString(revision()))
                .param("masterPassword", password)).andReturn();
    }

    // ------------------------------------------------------------------------------- operations

    @Test
    void bulkEnableAndDisableSelected() throws Exception {
        MockHttpSession s = adminSession();
        vault.disableAllOperations(PASSWORD.toCharArray(), revision());
        MvcResult on = bulk(s, true, PASSWORD, "jobs.list", "jobs.get", "me.get");
        assertThat(on.getResponse().getStatus()).as(body(on)).isEqualTo(302);
        assertThat(on.getResponse().getRedirectedUrl()).isEqualTo("/agent/operations");
        assertThat(enabled()).containsExactlyInAnyOrder("jobs.list", "jobs.get", "me.get");
        MvcResult off = bulk(s, false, PASSWORD, "jobs.get", "me.get");
        assertThat(off.getResponse().getStatus()).isEqualTo(302);
        assertThat(enabled()).containsExactly("jobs.list");
    }

    @Test
    void bulkEnableOfAMutatingOperationIsRefusedAndKeepsTheSelection() throws Exception {
        MockHttpSession s = adminSession();
        vault.disableAllOperations(PASSWORD.toCharArray(), revision());
        VaultView before = view();
        MvcResult r = bulk(s, true, PASSWORD, "jobs.list", "builds.stop");
        assertThat(r.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(r)).contains("can only be enabled on its own");
        // the ticked boxes stay ticked on the re-rendered page
        assertThat(body(r)).containsPattern("value=\"builds.stop\"[^>]*checked|checked[^>]*value=\"builds.stop\"");
        assertThat(view()).isEqualTo(before);
    }

    @Test
    void bulkWithoutSelectionOrWithAWrongPasswordChangesNothing() throws Exception {
        MockHttpSession s = adminSession();
        VaultView before = view();
        MvcResult none = mvc.perform(post("/agent/operations/bulk").session(s).with(csrf()).param("enabled", "true")
                .param("revision", Long.toString(revision())).param("masterPassword", PASSWORD)).andReturn();
        assertThat(none.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(none)).contains("Select at least one operation.");
        MvcResult wrong = bulk(s, true, "not the password", "jobs.list");
        assertThat(wrong.getResponse().getStatus()).isEqualTo(403);
        MvcResult unknown = bulk(s, false, PASSWORD, "jobs.list", "jobs.delete");
        assertThat(unknown.getResponse().getStatus()).isEqualTo(400);
        assertThat(view()).isEqualTo(before);
    }

    @Test
    void disableAllNeedsTheMasterPassword() throws Exception {
        MockHttpSession s = adminSession();
        vault.setOperationsEnabled(PASSWORD.toCharArray(), revision(), List.of("jobs.list", "jobs.get"), true);
        VaultView before = view();
        MvcResult noPassword = mvc.perform(post("/agent/operations/disable-all").session(s).with(csrf())
                .param("revision", Long.toString(revision()))).andReturn();
        assertThat(noPassword.getResponse().getStatus()).isIn(400, 403);
        MvcResult stale = mvc.perform(post("/agent/operations/disable-all").session(s).with(csrf())
                .param("revision", Long.toString(revision() - 1)).param("masterPassword", PASSWORD)).andReturn();
        assertThat(stale.getResponse().getStatus()).isEqualTo(409);
        assertThat(view()).isEqualTo(before);
        MvcResult ok = mvc.perform(post("/agent/operations/disable-all").session(s).with(csrf())
                .param("revision", Long.toString(revision())).param("masterPassword", PASSWORD)).andReturn();
        assertThat(ok.getResponse().getStatus()).isEqualTo(302);
        assertThat(enabled()).isEmpty();
    }

    @Test
    void operationsPageOffersCheckboxesAndThePasswordDialogMarkup() throws Exception {
        String html = page(adminSession(), "/agent/operations");
        assertThat(html).contains("id=\"bulk-form\"").contains("data-select-all=\"operationIds\"")
                .contains("name=\"operationIds\"").contains("form=\"bulk-form\"")
                .contains("action=\"/agent/operations/disable-all\"").contains("mp-field").contains("mp-inline");
        // the master password field is still in each form (works without JavaScript), but no visible duplicate per row
        assertThat(html).contains("/js/app.js");
    }

    // ------------------------------------------------------------------------------- Jenkins connection

    private MvcResult save(MockHttpSession s, String url, String token) throws Exception {
        return mvc.perform(post("/settings/jenkins").session(s).with(csrf()).param("url", url).param("username", "gateway-test")
                .param("apiToken", token).param("allowPlainHttp", "true").param("revision", Long.toString(revision()))
                .param("masterPassword", PASSWORD)).andReturn();
    }

    private MvcResult test(MockHttpSession s, String url, String token) throws Exception {
        return mvc.perform(post("/settings/jenkins/test").session(s).with(csrf()).param("url", url).param("username", "gateway-test")
                .param("apiToken", token).param("allowPlainHttp", "true")).andReturn();
    }

    @Test
    void saveRefusesWhenItsConnectionTestFails() throws Exception {
        MockHttpSession s = adminSession();
        assertThat(save(s, fakeJenkinsUrl(), JENKINS_TOKEN).getResponse().getStatus()).isEqualTo(302);
        VaultView before = view();
        // nothing listens on port 1
        MvcResult r = save(s, "http://127.0.0.1:1/", JENKINS_TOKEN);
        assertThat(r.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(r)).contains("Connection test failed, nothing was saved").doesNotContain(JENKINS_TOKEN);
        assertThat(view()).isEqualTo(before);
        // a Jenkins that answers 404 for whoAmI is a failed test as well
        MvcResult notJenkins = save(s, fakeJenkinsUrl() + "not-jenkins/", JENKINS_TOKEN);
        assertThat(notJenkins.getResponse().getStatus()).isEqualTo(400);
        assertThat(view()).isEqualTo(before);
    }

    @Test
    void saveWithoutHttpCheckboxIsRefusedBeforeAnyRequest() throws Exception {
        MockHttpSession s = adminSession();
        int calls = FAKE_JENKINS.requests().size();
        VaultView before = view();
        MvcResult r = mvc.perform(post("/settings/jenkins").session(s).with(csrf()).param("url", fakeJenkinsUrl())
                .param("username", "gateway-test").param("apiToken", JENKINS_TOKEN)
                .param("revision", Long.toString(revision())).param("masterPassword", PASSWORD)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(400);
        assertThat(view()).isEqualTo(before);
        MvcResult t = mvc.perform(post("/settings/jenkins/test").session(s).with(csrf()).param("url", fakeJenkinsUrl())
                .param("username", "gateway-test").param("apiToken", JENKINS_TOKEN)).andReturn();
        assertThat(body(t)).doesNotContain("Connection test succeeded");
        assertThat(FAKE_JENKINS.requests()).hasSize(calls);
    }

    @Test
    void saveWithAWrongPasswordNeverContactsJenkins() throws Exception {
        MockHttpSession s = adminSession();
        int calls = FAKE_JENKINS.requests().size();
        MvcResult r = mvc.perform(post("/settings/jenkins").session(s).with(csrf()).param("url", fakeJenkinsUrl())
                .param("username", "gateway-test").param("apiToken", JENKINS_TOKEN).param("allowPlainHttp", "true")
                .param("revision", Long.toString(revision())).param("masterPassword", "wrong")).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(403);
        assertThat(FAKE_JENKINS.requests()).hasSize(calls);
    }

    @Test
    void testBeforeSaveUsesTheStoredTokenOnlyForTheSavedOrigin() throws Exception {
        MockHttpSession s = adminSession();
        assertThat(save(s, fakeJenkinsUrl(), JENKINS_TOKEN).getResponse().getRedirectedUrl()).isEqualTo("/");
        long rev = revision();

        // same origin, token left empty: the stored token is used
        int calls = FAKE_JENKINS.requests().size();
        MvcResult same = test(s, fakeJenkinsUrl(), "");
        assertThat(body(same)).contains("Connection test succeeded.").doesNotContain(JENKINS_TOKEN);
        String expected = "Basic " + Base64.getEncoder().encodeToString(("gateway-test:" + JENKINS_TOKEN).getBytes());
        assertThat(FAKE_JENKINS.requests().subList(calls, FAKE_JENKINS.requests().size()))
                .anyMatch(rq -> authorization(rq.headers()).equals(expected));

        // a new origin without a token is refused and receives nothing
        try (FakeJenkins other = FakeJenkins.http()) {
            other.json("/whoAmI/api/json", "{\"name\":\"x\",\"authenticated\":true,\"anonymous\":false}");
            MvcResult refused = test(s, other.baseUrl() + "/", "");
            assertThat(body(refused)).contains("requires entering the API token").doesNotContain("Connection test succeeded");
            MvcResult refusedSave = save(s, other.baseUrl() + "/", "");
            assertThat(refusedSave.getResponse().getStatus()).isEqualTo(400);
            assertThat(other.requests()).as("the stored token never goes to a new origin").isEmpty();
        }
        assertThat(revision()).as("tests never change the vault").isEqualTo(rev);
    }

    private static String authorization(Map<String, List<String>> headers) {
        return headers.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase("Authorization"))
                .flatMap(e -> e.getValue().stream()).findFirst().orElse("");
    }

    @Test
    void jenkinsPageHasTestButtonAndPlainHttpHint() throws Exception {
        String html = page(adminSession(), "/settings/jenkins");
        assertThat(html).contains("formaction=\"/settings/jenkins/test#connection-test\"").contains("data-mp-skip")
                .contains("id=\"plain-http-hint\"").contains("name=\"allowPlainHttp\"").contains("id=\"connection-status\"")
                .contains("hx-swap=\"outerHTML show:#connection-test:bottom\"");
        assertCspClean(html, "/settings/jenkins");
    }

    @Test
    void theConnectionTestCardFollowsTheSettingsCardAndShowsTheResultThere() throws Exception {
        MockHttpSession s = adminSession();
        String html = page(s, "/settings/jenkins");
        int settings = html.indexOf(">Settings</div>");
        int button = html.indexOf(">Test connection</button>");
        int card = html.indexOf("<section class=\"card mb-4\" id=\"connection-test\">");
        int status = html.indexOf("id=\"connection-status\"");
        assertThat(settings).isPositive();
        assertThat(button).as("the button is in the Settings card").isGreaterThan(settings);
        assertThat(card).as("the Connection test card comes after the Settings card").isGreaterThan(button);
        assertThat(status).as("the result box is inside that card").isGreaterThan(card);
        assertThat(html.indexOf("id=\"browser-url-form\"")).as("and before the browser URL card").isGreaterThan(status);

        // without JavaScript the form posts to /settings/jenkins/test#connection-test: the page that comes back is
        // rendered directly (no redirect), the browser keeps the fragment and scrolls to the result
        MvcResult r = test(s, fakeJenkinsUrl(), JENKINS_TOKEN);
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        assertThat(r.getResponse().getRedirectedUrl()).isNull();
        String result = body(r);
        int resultCard = result.indexOf("id=\"connection-test\"");
        assertThat(resultCard).isGreaterThan(result.indexOf(">Test connection</button>"));
        assertThat(result.indexOf("Connection test succeeded.")).isGreaterThan(resultCard);
        assertThat(result).doesNotContain(JENKINS_TOKEN);
        assertCspClean(result, "/settings/jenkins/test");
    }
}
