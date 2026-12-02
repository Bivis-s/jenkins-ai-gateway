package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.batch.BatchStore;
import io.jgw.batch.RunAbility;
import io.jgw.core.AllowRule;
import io.jgw.core.JobName;
import io.jgw.jenkins.FakeJenkins;
import io.jgw.vault.JenkinsConnectionUpdate;
import io.jgw.vault.VaultView;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;

/**
 * The home screen job browser, Job display settings, rule coverage and the browser URL (decisions H1-H3): escaping
 * of Jenkins-derived text, safe links, messages instead of error pages, no master password for display settings.
 */
class UiJobBrowserTest extends UiTestBase {

    @Autowired
    BatchStore store;

    MockHttpSession admin;

    @BeforeEach
    void signIn() throws Exception {
        admin = adminSession();
        useFakeJenkins();
        store.saveDisplay(Map.of(), null);
        for (String name : store.displaySettings().hidden().keySet()) {
            store.forgetDisplay(name);
        }
    }

    @AfterEach
    void resetBrowserUrl() {
        if (view().browserUrl() != null) {
            vault.updateBrowserUrl(PASSWORD.toCharArray(), revision(), null);
        }
    }

    private void useFakeJenkins() {
        VaultView.JenkinsView j = view().jenkins();
        if (!j.configured() || !j.url().startsWith(FAKE_JENKINS.baseUrl())) {
            connect(fakeJenkinsUrl());
        }
    }

    private void connect(String url) {
        vault.updateJenkinsConnection(PASSWORD.toCharArray(), revision(),
                new JenkinsConnectionUpdate(url, "gateway-test", JENKINS_TOKEN.toCharArray(), null, true));
    }

    private static String flat(String html) {
        return html.replaceAll("\\s+", " ");
    }

    // ------------------------------------------------------------------ home screen

    @Test
    void homeListsTheRootWithEscapedNamesAndSafeJenkinsLinks() throws Exception {
        String html = page(admin, "/");
        assertThat(html).contains("id=\"status-strip\"").contains("Vault unlocked").contains("id=\"job-table\"");
        assertThat(html).contains(">demo</a>").contains("top-job").contains("disabled");
        // the hostile name is text, never markup
        assertThat(html).doesNotContain(HOSTILE_JOB).contains("&lt;svg_onload=alert(1)&gt;");
        // links to Jenkins: encoded path, new tab, no opener, no referrer
        String base = FAKE_JENKINS.baseUrl();
        assertThat(html).contains("href=\"" + base + "/job/%3Csvg_onload%3Dalert%281%29%3E/\"")
                .contains("href=\"" + base + "/job/demo/\"");
        assertThat(html).containsPattern("href=\"" + base.replace(".", "\\.") + "/job/demo/\"[^>]*target=\"_blank\""
                + "[^>]*rel=\"noopener noreferrer\"");
        assertCspClean(html, "/");
        // reading Jenkins never posts anything
        assertThat(FAKE_JENKINS.requests("POST")).isEmpty();
    }

    @Test
    void folderNavigationShowsBreadcrumbsBadgesAndLaunchBlockers() throws Exception {
        vault.addRule(PASSWORD.toCharArray(), revision(), AllowRule.of("demo/**", true, true, false));
        try {
            String html = flat(page(admin, "/?folder=demo"));
            assertThat(html).contains("breadcrumb").contains(">Jenkins</a>").contains(">app<").contains(">deploy<");
            assertThat(html).contains("title=\"Rule: demo/**\"").contains(">RT<");
            assertThat(html).contains("Can&#39;t run from the gateway: DEPLOY_CREDENTIALS (credentials) is not supported.");
            assertThat(html).contains("#12").contains("FAILURE");
            assertCspClean(html, "/?folder=demo");

            // HTMX: the list alone, and the address bar gets the home screen URL
            MvcResult fragment = mvc.perform(get("/browse").param("folder", "demo").session(admin)).andReturn();
            assertThat(fragment.getResponse().getStatus()).isEqualTo(200);
            assertThat(body(fragment)).contains("id=\"browse\"").doesNotContain("<html").doesNotContain("status-strip");
            assertThat(fragment.getResponse().getHeader("HX-Push-Url")).isEqualTo("/?folder=demo");
        } finally {
            vault.deleteRule(PASSWORD.toCharArray(), revision(), "demo/**");
        }
    }

    @Test
    void viewAsAgentListsOnlyWhatTheAgentSees() throws Exception {
        vault.addRule(PASSWORD.toCharArray(), revision(), AllowRule.of("demo/app", true, false, false));
        try {
            String html = page(admin, "/?asAgent=true");
            assertThat(html).contains("id=\"as-agent-note\"").contains(">demo</a>").doesNotContain("top-job")
                    .doesNotContain("&lt;svg_onload").contains("not visible to the agent");
            String demo = page(admin, "/?folder=demo&asAgent=true");
            assertThat(demo).contains(">app<").doesNotContain(">deploy<");
            assertThat(page(admin, "/?folder=demo")).contains(">deploy<");
        } finally {
            vault.deleteRule(PASSWORD.toCharArray(), revision(), "demo/app");
        }
    }

    @Test
    void searchFindsJobsAcrossFoldersAndEscapesTheQuery() throws Exception {
        String html = page(admin, "/?q=APP");
        assertThat(html).contains("demo/app").doesNotContain("top-job</a>");
        String hostile = body(mvc.perform(get("/").param("q", "<b>x").session(admin)).andReturn());
        assertThat(hostile).doesNotContain("<b>x").contains("&lt;b&gt;x").contains("No item matches.");
        assertCspClean(hostile, "/?q");
    }

    @Test
    void searchResultsDisableRunAndAddForJobsThatCannotBeLaunched() throws Exception {
        String html = flat(page(admin, "/?q=de"));
        // demo/deploy: credentials parameter -> both buttons disabled with the reason, no launch link or cart form
        assertThat(html).contains("demo/deploy")
                .contains("Can&#39;t run from the gateway: DEPLOY_CREDENTIALS (credentials) is not supported.")
                .doesNotContain("launch-run").doesNotContain("cart-add");
        assertThat(html).containsPattern("class=\"launch-blocked\"[^>]*> <button type=\"button\" "
                + "class=\"btn btn-outline-primary btn-sm py-0\" disabled>Run</button> <button type=\"button\" "
                + "class=\"btn btn-outline-secondary btn-sm py-0\" disabled>Add to batch</button>");
        // demo/app: Jenkins has no definition for it -> disabled with a neutral reason, never enabled
        String app = flat(page(admin, "/?q=demo/app"));
        assertThat(app).contains(RunAbility.NOT_FOUND_TEXT).doesNotContain("launch-run").doesNotContain("cart-add")
                .contains("disabled>Run</button>");
        // top-job: disabled in Jenkins -> the warning, and adding stays allowed (it will be skipped)
        String top = flat(page(admin, "/?q=top-job"));
        assertThat(top).contains(">disabled</span>").contains("launch-run").contains("cart-add")
                .contains("value=\"top-job\"");
        assertCspClean(html, "/?q=de");
        assertThat(FAKE_JENKINS.requests("POST")).isEmpty();
    }

    @Test
    void unreadableJenkinsOrAMissingFolderShowsAMessageNotAnErrorPage() throws Exception {
        String missing = page(admin, "/?folder=no/such/folder");
        assertThat(missing).contains("id=\"browse-error\"").contains("does not exist in Jenkins")
                .contains("id=\"status-strip\"");
        MvcResult invalid = mvc.perform(get("/").param("folder", "../x").session(admin)).andReturn();
        assertThat(invalid.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(invalid)).contains("id=\"browse-error\"").contains("must not contain");
        String downUrl;
        try (FakeJenkins gone = FakeJenkins.http()) {
            downUrl = gone.baseUrl() + "/";
        }
        try {
            connect(downUrl); // nothing listens there any more
            String html = page(admin, "/");
            assertThat(html).contains("id=\"browse-error\"").contains("Could not read the job list from Jenkins")
                    .doesNotContain(JENKINS_TOKEN).doesNotContain("Exception");
            assertThat(page(admin, "/agent/access?coverage=true")).contains("Coverage unknown");
        } finally {
            connect(fakeJenkinsUrl());
        }
    }

    // ------------------------------------------------------------------ browser URL (decision H3)

    @Test
    void browserUrlOnlyChangesLinksAndIsNeverRequested() throws Exception {
        try (FakeJenkins browserSide = FakeJenkins.http()) {
            String url = browserSide.baseUrl() + "/ci/";
            MvcResult r = mvc.perform(post("/settings/jenkins/browser-url").session(admin).with(csrf()).param("browserUrl", url)
                    .param("revision", Long.toString(revision())).param("masterPassword", PASSWORD)).andReturn();
            assertThat(r.getResponse().getStatus()).isEqualTo(302);
            assertThat(r.getResponse().getRedirectedUrl()).isEqualTo("/settings/jenkins");
            assertThat(view().browserUrl()).isEqualTo(url);
            String home = page(admin, "/");
            assertThat(home).contains("href=\"" + browserSide.baseUrl() + "/ci/job/demo/\"")
                    .doesNotContain("href=\"" + FAKE_JENKINS.baseUrl() + "/job/");
            page(admin, "/?folder=demo");
            page(admin, "/?q=app");
            page(admin, "/agent/access?coverage=true");
            assertThat(browserSide.requests()).as("the browser URL is never requested").isEmpty();
            assertThat(page(admin, "/settings/jenkins")).contains("value=\"" + url + "\"");
        }
    }

    @Test
    void invalidBrowserUrlIsAFieldErrorAndChangesNothing() throws Exception {
        VaultView before = view();
        for (String bad : new String[] {"javascript:alert(1)", "https://user:pw@ci.example.com/", "ftp://ci.example.com/",
                "https://ci.example.com/?x=1"}) {
            MvcResult r = mvc.perform(post("/settings/jenkins/browser-url").session(admin).with(csrf()).param("browserUrl", bad)
                    .param("revision", Long.toString(before.revision())).param("masterPassword", PASSWORD)).andReturn();
            assertThat(r.getResponse().getStatus()).as(bad).isEqualTo(400);
            assertThat(body(r)).contains("is-invalid").contains("id=\"browser-url-form\"");
            assertCspClean(body(r), "/settings/jenkins/browser-url");
        }
        assertThat(view()).isEqualTo(before);
    }

    // ------------------------------------------------------------------ Job display

    @Test
    void jobDisplayExplainsItselfAndSavesWithoutTheMasterPassword() throws Exception {
        String page = flat(page(admin, "/settings/display"));
        assertThat(page).contains("These settings only change what you see on the home screen. They do not give or take "
                + "away agent access — see <a href=\"/agent/access\">Job access</a>.");
        assertThat(page).contains("Limits and password").contains("Job display").contains("name=\"shown\"");
        assertCspClean(page, "/settings/display");

        VaultView before = view();
        MvcResult save = mvc.perform(post("/settings/display/save").session(admin).with(csrf())
                .param("item", "demo", "top-job", HOSTILE_JOB).param("shown", "demo", HOSTILE_JOB)
                .param("home", "")).andReturn();
        assertThat(save.getResponse().getStatus()).isEqualTo(302);
        assertThat(save.getResponse().getRedirectedUrl()).isEqualTo("/settings/display");
        assertThat(view()).as("display settings never touch the vault").isEqualTo(before);
        assertThat(store.displaySettings().hidden()).containsOnly(Map.entry("top-job", true));

        String home = page(admin, "/");
        assertThat(home).doesNotContain("top-job").contains("item(s) hidden by the");
        // search respects the display settings too
        assertThat(page(admin, "/?q=top")).contains("No item matches.");

        // forget the entry again
        MvcResult forget = mvc.perform(post("/settings/display/forget").session(admin).with(csrf())
                .param("name", "top-job")).andReturn();
        assertThat(forget.getResponse().getStatus()).isEqualTo(302);
        assertThat(store.displaySettings().hidden()).isEmpty();
        assertThat(page(admin, "/")).contains("top-job");
    }

    @Test
    void homeFolderFromDisplaySettingsOpensFirst() throws Exception {
        mvc.perform(post("/settings/display/save").session(admin).with(csrf()).param("home", "demo")).andReturn();
        assertThat(store.displaySettings().homeFolder()).contains(JobName.parse("demo"));
        assertThat(page(admin, "/")).contains(">deploy<");
        assertThat(page(admin, "/?folder=")).as("explicit root").contains(">demo</a>");
        store.saveDisplay(Map.of(), "gone");
        assertThat(flat(page(admin, "/"))).contains("is no longer a folder in Jenkins").contains(">demo</a>");
    }

    @Test
    void setAsHomeAndShowAllOrHideAllApplyToTheListedFolder() throws Exception {
        String page = flat(page(admin, "/settings/display"));
        assertThat(page).contains("The home screen opens at the Jenkins root.")
                .contains("form=\"home-form\" name=\"home\" value=\"demo\"").contains(">Set as home</button>")
                .contains("name=\"all\" value=\"show\"").contains("name=\"all\" value=\"hide\"")
                .doesNotContain("type=\"radio\"");
        assertThat(page).as("jobs cannot be the home folder").doesNotContain("value=\"top-job\" class=\"btn");
        assertCspClean(page, "/settings/display");
        VaultView before = view();

        // Set as home sends the home folder only: the ticks stay as they are
        store.saveDisplay(Map.of("top-job", true), "");
        MvcResult home = mvc.perform(post("/settings/display/save").session(admin).with(csrf()).param("home", "demo")
                .param("folder", "").param("q", "")).andReturn();
        assertThat(home.getResponse().getStatus()).isEqualTo(302);
        assertThat((String) home.getFlashMap().get("notice")).isEqualTo("The home screen opens at demo.");
        assertThat(store.displaySettings().homeFolder()).contains(JobName.parse("demo"));
        assertThat(store.displaySettings().hidden()).containsOnly(Map.entry("top-job", true));
        String withHome = flat(page(admin, "/settings/display"));
        assertThat(withHome).contains("The home screen opens at <span class=\"mono text-break-all\">demo</span>")
                .contains("<span class=\"badge text-bg-primary\">Home</span>")
                .contains("form=\"home-form\" name=\"home\" value=\"\"");

        // Hide all and Show all apply to every listed item, whatever is ticked
        MvcResult hideAll = mvc.perform(post("/settings/display/save").session(admin).with(csrf())
                .param("item", "demo/app", "demo/deploy").param("shown", "demo/app").param("all", "hide")
                .param("folder", "demo")).andReturn();
        assertThat(hideAll.getResponse().getRedirectedUrl()).isEqualTo("/settings/display?folder=demo");
        assertThat(store.displaySettings().hidden()).containsEntry("demo/app", true).containsEntry("demo/deploy", true);
        assertThat(store.displaySettings().homeFolder()).as("the home folder is kept").contains(JobName.parse("demo"));
        mvc.perform(post("/settings/display/save").session(admin).with(csrf()).param("item", "demo/app", "demo/deploy")
                .param("all", "show").param("folder", "demo")).andReturn();
        assertThat(store.displaySettings().hidden()).doesNotContainEntry("demo/app", true)
                .doesNotContainEntry("demo/deploy", true);
        MvcResult unknown = mvc.perform(post("/settings/display/save").session(admin).with(csrf())
                .param("item", "demo/app").param("all", "everything")).andReturn();
        assertThat((String) unknown.getFlashMap().get("warning")).startsWith("Nothing was saved");

        // back to the root, without the master password and without touching the vault
        mvc.perform(post("/settings/display/save").session(admin).with(csrf()).param("home", "")).andReturn();
        assertThat(store.displaySettings().homeFolder()).isEmpty();
        assertThat(view()).as("display settings never touch the vault").isEqualTo(before);
        for (String name : store.displaySettings().hidden().keySet()) {
            store.forgetDisplay(name);
        }
    }

    @Test
    void invalidDisplayInputIsRefusedWithAWarning() throws Exception {
        MvcResult r = mvc.perform(post("/settings/display/save").session(admin).with(csrf())
                .param("item", "a/../b").param("home", "x;y")).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(302);
        assertThat((String) r.getFlashMap().get("warning")).startsWith("Nothing was saved");
        assertThat(store.displaySettings().hidden()).isEmpty();
        assertThat(store.displaySettings().homeFolder()).isEmpty();
        MvcResult anonymous = mvc.perform(post("/settings/display/save").with(csrf()).param("item", "demo")).andReturn();
        assertThat(anonymous.getResponse().getStatus()).isEqualTo(302);
        assertThat(anonymous.getResponse().getRedirectedUrl()).contains("/unlock");
        assertThat(store.displaySettings().hidden()).isEmpty();
    }

    // ------------------------------------------------------------------ Job access: coverage, labels

    @Test
    void agentAccessShowsRuleCoverageOnRequest() throws Exception {
        vault.addRule(PASSWORD.toCharArray(), revision(), AllowRule.of("demo/**", true, false, false));
        vault.addRule(PASSWORD.toCharArray(), revision(), AllowRule.of("typo/**", true, false, false));
        try {
            String jobs = flat(page(admin, "/agent/access"));
            assertThat(jobs).contains("<a class=\"nav-link active\" aria-current=\"page\" href=\"/agent/access\">Job access</a>")
                    .contains("This controls what the agent "
                    + "can do. What you see on the home screen is set in <a href=\"/settings/display\">Settings → Job "
                    + "display</a>.").contains("Count matching Jenkins items");
            String inline = flat(page(admin, "/agent/access?coverage=true"));
            assertThat(inline).contains("Matches no job in Jenkins");
            String fragment = flat(page(admin, "/agent/access/coverage"));
            assertThat(fragment).contains("id=\"rule-coverage\"").doesNotContain("<html")
                    .containsPattern("demo/\\*\\*</td> <td> <span>2</span>");
            assertCspClean(fragment, "/agent/access/coverage");
        } finally {
            vault.deleteRule(PASSWORD.toCharArray(), revision(), "demo/**");
            vault.deleteRule(PASSWORD.toCharArray(), revision(), "typo/**");
        }
    }

    @Test
    void navigationUsesTheNewLabels() throws Exception {
        String html = page(admin, "/history");
        assertThat(html).contains(">Jobs</a>").contains(">Job access</a>").contains(">Journal</a>")
                .contains("<h1 class=\"h3 mb-3\">Journal</h1>").doesNotContain(">History</a>");
    }
}
