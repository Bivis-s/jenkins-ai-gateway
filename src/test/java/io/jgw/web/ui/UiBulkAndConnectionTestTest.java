package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.core.OperationCatalog;
import io.jgw.core.OperationDescriptor;
import io.jgw.core.RiskClass;
import io.jgw.history.JournalFilter;
import io.jgw.history.JournalQueryService;
import io.jgw.jenkins.FakeJenkins;
import io.jgw.vault.VaultView;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;

/**
 * Operations page: "Enable selected" / "Disable selected" per section, read or mutating (decisions E17, E25), and
 * "Disable all" at the top, without an "enable all" action (decision E26), all policy changes with the master password; Jenkins page: "Test connection" before saving and the test that runs on save (decision E16).
 */
class UiBulkAndConnectionTestTest extends UiTestBase {

    @Autowired
    JournalQueryService journal;

    @BeforeEach
    void resetConnectionTestLimiter() throws Exception {
        ensureUnlocked();
        jenkinsController.testLimiter.reset();
    }

    private List<String> enabled() {
        return view().operations().stream().filter(VaultView.OperationView::enabled).map(VaultView.OperationView::id).toList();
    }

    private static final List<String> MUTATING = OperationCatalog.all().stream()
            .filter(d -> d.riskClass() == RiskClass.MUTATE).map(OperationDescriptor::id).toList();

    private MvcResult bulk(MockHttpSession s, String group, boolean enable, String password, String... ids)
            throws Exception {
        return mvc.perform(post("/agent/operations/bulk").session(s).with(csrf()).param("operationIds", ids)
                .param("group", group).param("enabled", Boolean.toString(enable))
                .param("revision", Long.toString(revision())).param("masterPassword", password)).andReturn();
    }

    private long journalCount(String operation) {
        return journal.search(JournalFilter.all().withSource("ui").withOperation(operation).withStatus("OK"), 1000, 0).rows().size();
    }

    /** Waits for the asynchronous journal to hold {@code expected} records of {@code operation}, then checks no more come. */
    private void assertJournalCount(String operation, long expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (journalCount(operation) < expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
        Thread.sleep(150); // a second record would arrive now
        assertThat(journalCount(operation)).as(operation).isEqualTo(expected);
    }

    // ------------------------------------------------------------------------------- operations

    @Test
    void bulkEnableAndDisableSelected() throws Exception {
        MockHttpSession s = adminSession();
        vault.disableAllOperations(PASSWORD.toCharArray(), revision());
        MvcResult on = bulk(s, "READ", true, PASSWORD, "jobs.list", "jobs.get", "me.get");
        assertThat(on.getResponse().getStatus()).as(body(on)).isEqualTo(302);
        assertThat(on.getResponse().getRedirectedUrl()).isEqualTo("/agent/operations");
        assertThat(enabled()).containsExactlyInAnyOrder("jobs.list", "jobs.get", "me.get");
        MvcResult off = bulk(s, "READ", false, PASSWORD, "jobs.get", "me.get");
        assertThat(off.getResponse().getStatus()).isEqualTo(302);
        assertThat(enabled()).containsExactly("jobs.list");
    }

    /**
     * logs.download (decision D11) is a read operation like any other: listed in the read section with its anchor,
     * disabled until the administrator enables it with its own switch or the read section's bulk form.
     */
    @Test
    void logsDownloadIsAReadOperationThatStartsDisabled() throws Exception {
        MockHttpSession s = adminSession();
        vault.disableAllOperations(PASSWORD.toCharArray(), revision());
        String html = page(s, "/agent/operations");
        String readSection = html.substring(html.indexOf("id=\"read-operations\""), html.indexOf("id=\"mutating-operations\""));
        String row = readSection.substring(readSection.indexOf("id=\"op-logs.download\""));
        row = row.substring(0, row.indexOf("</form>"));
        assertThat(row).contains(">read</span>").contains(">disabled</span>").doesNotContain(">enabled</span>")
                .contains("GET /api/v1/builds/log-file").contains(">Enable</button>");
        assertThat(enabled()).doesNotContain("logs.download");

        MvcResult on = bulk(s, "READ", true, PASSWORD, "logs.download");
        assertThat(on.getResponse().getStatus()).as(body(on)).isEqualTo(302);
        assertThat(enabled()).containsExactly("logs.download");
        vault.disableAllOperations(PASSWORD.toCharArray(), revision());
    }

    /**
     * batches.draft (decision C26) is a read operation by the maintainer's decision although it is POST: listed in the
     * read section with its anchor and its route, with the always visible note that it stores drafts, disabled until
     * the administrator enables it in the read section.
     */
    @Test
    void batchesDraftIsAReadOperationThatStartsDisabledAndIsEnabledInTheReadSection() throws Exception {
        MockHttpSession s = adminSession();
        vault.disableAllOperations(PASSWORD.toCharArray(), revision());
        String html = page(s, "/agent/operations");
        String readSection = html.substring(html.indexOf("id=\"read-operations\""), html.indexOf("id=\"mutating-operations\""));
        assertThat(html.substring(html.indexOf("id=\"mutating-operations\""))).doesNotContain("id=\"op-batches.draft\"");
        String row = readSection.substring(readSection.indexOf("id=\"op-batches.draft\""));
        row = row.substring(0, row.indexOf("<details"));
        assertThat(row).contains(">read</span>").doesNotContain(">mutating</span>").contains(">disabled</span>")
                .contains("POST /api/v1/batches/draft").contains(">Enable</button>")
                .contains("form=\"bulk-read\"").contains("Sends nothing to Jenkins")
                .contains("your authority").doesNotContain("Enable all read operations");
        assertThat(enabled()).doesNotContain("batches.draft");

        // a bulk change of the mutating section may not contain it (E25: the group is the risk class)
        MvcResult mixed = bulk(s, "MUTATE", true, PASSWORD, "batches.create", "batches.draft");
        assertThat(mixed.getResponse().getStatus()).isNotEqualTo(302);
        assertThat(enabled()).isEmpty();
        MvcResult read = bulk(s, "READ", true, PASSWORD, "batches.draft");
        assertThat(read.getResponse().getStatus()).as(body(read)).isEqualTo(302);
        assertThat(enabled()).containsExactly("batches.draft");
        vault.disableAllOperations(PASSWORD.toCharArray(), revision());
    }

    @Test
    void allMutatingOperationsAreEnabledInOneChangeWithOneJournalRecord() throws Exception {
        MockHttpSession s = adminSession();
        vault.disableAllOperations(PASSWORD.toCharArray(), revision());
        long r0 = revision();
        long enableRecords = journalCount("admin.operation.enable-selected");
        MvcResult on = bulk(s, "MUTATE", true, PASSWORD, MUTATING.toArray(String[]::new));
        assertThat(on.getResponse().getStatus()).as(body(on)).isEqualTo(302);
        assertThat(revision()).isEqualTo(r0 + 1);
        assertThat(enabled()).containsExactlyInAnyOrderElementsOf(MUTATING);
        assertJournalCount("admin.operation.enable-selected", enableRecords + 1);

        long disableRecords = journalCount("admin.operation.disable-selected");
        MvcResult off = bulk(s, "MUTATE", false, PASSWORD, "builds.trigger", "batches.create");
        assertThat(off.getResponse().getStatus()).isEqualTo(302);
        assertThat(revision()).isEqualTo(r0 + 2);
        assertThat(enabled()).containsExactlyInAnyOrder("builds.stop", "batches.rerun", "batches.stop");
        assertJournalCount("admin.operation.disable-selected", disableRecords + 1);
        vault.disableAllOperations(PASSWORD.toCharArray(), revision());
    }

    @Test
    void bulkWithAnIdOfTheOtherGroupIsRefusedAndKeepsTheSelection() throws Exception {
        MockHttpSession s = adminSession();
        vault.disableAllOperations(PASSWORD.toCharArray(), revision());
        VaultView before = view();
        for (boolean enable : List.of(true, false)) {
            // a hand-made mixed request, under either group
            MvcResult asRead = bulk(s, "READ", enable, PASSWORD, "jobs.list", "builds.stop");
            assertThat(asRead.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(asRead)).contains("builds.stop is not a read operation");
            // the ticked boxes stay ticked on the re-rendered page
            assertThat(body(asRead)).containsPattern("value=\"builds.stop\"[^>]*checked|checked[^>]*value=\"builds.stop\"");
            MvcResult asMutate = bulk(s, "MUTATE", enable, PASSWORD, "builds.stop", "jobs.list");
            assertThat(asMutate.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(asMutate)).contains("jobs.list is not a mutating operation");
            // one id of the other group alone
            assertThat(bulk(s, "READ", enable, PASSWORD, "builds.trigger").getResponse().getStatus()).isEqualTo(400);
            assertThat(bulk(s, "MUTATE", enable, PASSWORD, "me.get").getResponse().getStatus()).isEqualTo(400);
            // no group or an unknown one
            for (String group : List.of("", "read", "ALL", "MUTATE,READ")) {
                MvcResult r = bulk(s, group, enable, PASSWORD, "jobs.list");
                assertThat(r.getResponse().getStatus()).as(group).isEqualTo(400);
                assertThat(body(r)).contains("Choose read or mutating operations.");
            }
        }
        assertThat(view()).isEqualTo(before);
    }

    @Test
    void bulkWithoutSelectionOrWithAWrongPasswordChangesNothing() throws Exception {
        MockHttpSession s = adminSession();
        VaultView before = view();
        for (String group : List.of("READ", "MUTATE")) {
            MvcResult none = mvc.perform(post("/agent/operations/bulk").session(s).with(csrf()).param("group", group)
                    .param("enabled", "true").param("revision", Long.toString(revision()))
                    .param("masterPassword", PASSWORD)).andReturn();
            assertThat(none.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(none)).contains("Select at least one operation.");
        }
        assertThat(bulk(s, "READ", true, "not the password", "jobs.list").getResponse().getStatus()).isEqualTo(403);
        MvcResult wrong = bulk(s, "MUTATE", true, "not the password", MUTATING.toArray(String[]::new));
        assertThat(wrong.getResponse().getStatus()).isEqualTo(403);
        // the password error belongs to the mutating section's form
        assertThat(body(wrong)).containsPattern("id=\"mp-bulk-mutate\"[^>]*data-mp-error|data-mp-error[^>]*id=\"mp-bulk-mutate\"");
        // and the pressed button is marked, so that the password dialog asks again for the same action
        assertThat(body(wrong)).containsOnlyOnce("data-mp-retry=\"true\"")
                .containsPattern("<button(?=[^>]*value=\"true\")(?=[^>]*btn-outline-danger)[^>]*data-mp-retry=\"true\"");
        MvcResult stale = mvc.perform(post("/agent/operations/bulk").session(s).with(csrf())
                .param("operationIds", MUTATING.toArray(String[]::new)).param("group", "MUTATE").param("enabled", "true")
                .param("revision", Long.toString(revision() - 1)).param("masterPassword", PASSWORD)).andReturn();
        assertThat(stale.getResponse().getStatus()).isEqualTo(409);
        assertThat(bulk(s, "READ", false, PASSWORD, "jobs.list", "jobs.delete").getResponse().getStatus()).isEqualTo(400);
        assertThat(bulk(s, "MUTATE", true, PASSWORD, "builds.trigger", "builds.kill").getResponse().getStatus())
                .isEqualTo(400);
        assertThat(view()).isEqualTo(before);
    }

    @Test
    void disableAllNeedsTheMasterPassword() throws Exception {
        MockHttpSession s = adminSession();
        vault.setOperationsEnabled(PASSWORD.toCharArray(), revision(), RiskClass.READ, List.of("jobs.list", "jobs.get"),
                true);
        VaultView before = view();
        MvcResult noPassword = mvc.perform(post("/agent/operations/disable-all").session(s).with(csrf())
                .param("revision", Long.toString(revision()))).andReturn();
        assertThat(noPassword.getResponse().getStatus()).isIn(400, 403);
        MvcResult stale = mvc.perform(post("/agent/operations/disable-all").session(s).with(csrf())
                .param("revision", Long.toString(revision() - 1)).param("masterPassword", PASSWORD)).andReturn();
        assertThat(stale.getResponse().getStatus()).isEqualTo(409);
        MvcResult wrong = mvc.perform(post("/agent/operations/disable-all").session(s).with(csrf())
                .param("revision", Long.toString(revision())).param("masterPassword", "not the password")).andReturn();
        assertThat(wrong.getResponse().getStatus()).isEqualTo(403);
        // the error is shown at the top and belongs to the quick action's own password field (the dialog asks again)
        assertThat(body(wrong)).contains("alert-danger")
                .containsPattern("id=\"mp-disable-all\"[^>]*data-mp-error|data-mp-error[^>]*id=\"mp-disable-all\"");
        assertThat(view()).isEqualTo(before);
        MvcResult ok = mvc.perform(post("/agent/operations/disable-all").session(s).with(csrf())
                .param("revision", Long.toString(revision())).param("masterPassword", PASSWORD)).andReturn();
        assertThat(ok.getResponse().getStatus()).isEqualTo(302);
        assertThat(enabled()).isEmpty();
    }

    /** The opening tag of the element with {@code id}. */
    private static String tag(String html, String id) {
        Matcher m = Pattern.compile("<[a-z]+[^>]*\\sid=\"" + Pattern.quote(id) + "\"[^>]*>").matcher(html);
        assertThat(m.find()).as(id).isTrue();
        return m.group();
    }

    @Test
    void operationsPageHasAReadAndAMutatingSectionEachWithItsOwnBulkForm() throws Exception {
        String html = page(adminSession(), "/agent/operations");
        int read = html.indexOf("id=\"read-operations\"");
        int mutating = html.indexOf("id=\"mutating-operations\"");
        assertThat(read).isPositive();
        assertThat(mutating).isGreaterThan(read);
        String readSection = html.substring(read, mutating);
        String mutatingSection = html.substring(mutating);
        assertThat(html).doesNotContain("id=\"bulk-form\"");

        // each section: its own form with its group, Select all, Enable selected, Disable selected, master password
        for (String[] sec : List.of(new String[]{readSection, "bulk-read", "READ"},
                new String[]{mutatingSection, "bulk-mutate", "MUTATE"})) {
            assertThat(sec[0]).contains("id=\"" + sec[1] + "\"").contains("action=\"/agent/operations/bulk\"")
                    .contains("name=\"group\" value=\"" + sec[2] + "\"").contains("data-select-all=\"operationIds\"")
                    .contains(">Enable selected</button>").contains(">Disable selected</button>")
                    .contains("id=\"mp-" + sec[1] + "\"");
        }
        assertThat(html.split("data-select-all=", -1)).hasSize(3);

        // every row: its anchor (a link target, AGENTS.md section 8) and its checkbox bound to its own section's form
        for (VaultView.OperationView op : view().operations()) {
            boolean mut = op.riskClass() == RiskClass.MUTATE;
            String own = mut ? mutatingSection : readSection;
            String other = mut ? readSection : mutatingSection;
            assertThat(own).contains("id=\"op-" + op.id() + "\"");
            assertThat(other).doesNotContain("id=\"op-" + op.id() + "\"");
            assertThat(tag(html, "sel-" + op.id())).contains("name=\"operationIds\"")
                    .contains("form=\"" + (mut ? "bulk-mutate" : "bulk-read") + "\"")
                    .contains("value=\"" + op.id() + "\"");
        }
        assertThat(view().operations()).anyMatch(o -> o.riskClass() == RiskClass.READ)
                .anyMatch(o -> o.riskClass() == RiskClass.MUTATE);

        // the mutating section: an always visible warning (not behind a "?"), and a confirmation for enabling only
        String warning = mutatingSection.substring(mutatingSection.indexOf("id=\"mutating-warning\""));
        warning = warning.substring(0, warning.indexOf("</div>")).replaceAll("\\s+", " ");
        assertThat(warning).contains("runs whatever the job does").contains("code from the job's repository")
                .contains("any running build").contains("builds the agent did not start").contains("trigger or stop right");
        assertThat(mutatingSection.substring(0, mutatingSection.indexOf("id=\"mutating-warning\"")))
                .doesNotContain("<details");
        Matcher enable = Pattern.compile("<button[^>]*value=\"true\"[^>]*>Enable selected</button>").matcher(mutatingSection);
        assertThat(enable.find()).isTrue();
        assertThat(enable.group()).contains("data-confirm=\"").contains("data-confirm-list=\"operationIds\"");
        Matcher disable = Pattern.compile("<button[^>]*value=\"false\"[^>]*>Disable selected</button>").matcher(mutatingSection);
        assertThat(disable.find()).isTrue();
        assertThat(disable.group()).doesNotContain("data-confirm");
        assertThat(tag(html, "bulk-mutate")).doesNotContain("data-confirm");
        assertThat(tag(html, "sel-builds.trigger")).contains("data-confirm-line=\"builds.trigger: ");
        assertThat(readSection).doesNotContain("data-confirm=");

        // no notes that only restate that a change needs the master password; the per-row warnings stay
        assertThat(html).doesNotContain("needs the master password").doesNotContain("asks for the master password")
                .contains(OperationsController.TRIGGER_WARNING.substring(0, 40))
                .contains(OperationsController.STOP_WARNING.substring(0, 40));
        assertThat(html).contains("action=\"/agent/operations/disable-all\"").contains("mp-field").contains("mp-inline")
                .contains("/js/app.js");
    }

    /**
     * Decision E26: the two sections are two columns on wide screens; "Disable all operations" is a quick action at the
     * top, outside both sections, with its confirmation and master password; there is no "enable all" action.
     */
    @Test
    void operationsPageShowsTwoColumnsAndDisableAllAtTheTopWithoutEnableAllRead() throws Exception {
        String html = page(adminSession(), "/agent/operations");
        int read = html.indexOf("id=\"read-operations\"");
        int mutating = html.indexOf("id=\"mutating-operations\"");
        // each section in its own half-width column
        for (int section : List.of(read, mutating)) {
            String before = html.substring(0, section);
            assertThat(before.substring(before.lastIndexOf("<div"))).contains("col-lg-6");
        }
        // "Disable all operations": before and outside both sections, confirmed, with the master password
        String form = tag(html, "disable-all");
        int disableAll = html.indexOf(form);
        assertThat(disableAll).isPositive().isLessThan(read);
        assertThat(form).contains("action=\"/agent/operations/disable-all\"").contains("data-confirm=\"Disable every operation?");
        String quick = html.substring(disableAll, html.indexOf("</form>", disableAll));
        assertThat(quick).contains(">Disable all operations</button>").contains("btn-outline-danger")
                .contains("id=\"mp-disable-all\"").contains("name=\"revision\"");
        assertThat(html).containsOnlyOnce("Disable all operations</button>").doesNotContain("All operations</div>");
        // no "Enable all read operations" action
        assertThat(html).doesNotContainIgnoringCase("enable all read").doesNotContain("enable-read")
                .doesNotContain("mp-enable-read");
        // every operation anchor (a link target, AGENTS.md section 8) is on the page exactly once
        for (VaultView.OperationView op : view().operations()) {
            assertThat(html).containsOnlyOnce("id=\"op-" + op.id() + "\"");
        }
        assertThat(html).contains("id=\"bulk-read\"").contains("id=\"bulk-mutate\"").contains("id=\"mutating-warning\"");
    }

    @Test
    void enableAllReadEndpointIsGoneAndChangesNothing() throws Exception {
        MockHttpSession s = adminSession();
        vault.disableAllOperations(PASSWORD.toCharArray(), revision());
        VaultView before = view();
        MvcResult r = mvc.perform(post("/agent/operations/enable-read").session(s).with(csrf())
                .param("revision", Long.toString(revision())).param("masterPassword", PASSWORD)).andReturn();
        assertThat(r.getResponse().getStatus()).isIn(404, 405);
        assertThat(view()).isEqualTo(before);
        assertThat(enabled()).isEmpty();
    }

    @Test
    void appJsConfirmsPerButtonAndScopesSelectAllToItsForm() throws Exception {
        MvcResult js = mvc.perform(get("/js/app.js")).andReturn();
        assertThat(js.getResponse().getContentAsString()).contains("submitter.dataset.confirmList")
                .contains("data-confirm-line").contains("c.form === box.form");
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
