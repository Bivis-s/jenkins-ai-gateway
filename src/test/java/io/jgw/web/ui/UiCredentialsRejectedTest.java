package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.batch.BatchStore;
import io.jgw.core.JobName;
import io.jgw.jenkins.FakeJenkins;
import io.jgw.vault.JenkinsConnectionUpdate;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;

/**
 * Jenkins rejects the gateway's credentials (401, {@code UPSTREAM_AUTH}): every screen that reads Jenkins says so, the
 * cause linked to the Jenkins connection settings that fix it (AGENTS.md section 8), as plain text plus one link,
 * never as built HTML, and nothing is sent to Jenkins but the refused reads.
 */
class UiCredentialsRejectedTest extends UiTestBase {

    static final String LINK = "<a href=\"/settings/jenkins#jenkins-settings\">Jenkins rejected the gateway&#39;s "
            + "credentials</a>.";

    @Autowired
    BatchStore store;

    private FakeJenkins jenkins;
    private MockHttpSession admin;

    @BeforeEach
    void setUp() throws Exception {
        jenkins = FakeJenkins.http()
                .json("/whoAmI/api/json", "{\"name\":\"gateway-test\",\"authenticated\":true}")
                .on("GET", "/api/json", UiCredentialsRejectedTest::denied)
                .on("GET", "/job/denied/api/json", UiCredentialsRejectedTest::denied);
        admin = adminSession();
        connect(jenkins.baseUrl() + "/");
        jenkins.clearRequests();
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            ensureUnlocked();
            connect(fakeJenkinsUrl());
        } finally {
            jenkins.close();
        }
    }

    private static void denied(com.sun.net.httpserver.HttpExchange ex) throws java.io.IOException {
        FakeJenkins.respond(ex, 401, "text/html", "<html>Unauthorized</html>");
    }

    private void connect(String url) {
        vault.updateJenkinsConnection(PASSWORD.toCharArray(), revision(),
                new JenkinsConnectionUpdate(url, "gateway-test", JENKINS_TOKEN.toCharArray(), null, true));
    }

    private static String flat(String html) {
        return html.replaceAll("\\s+", " ");
    }

    /** The message with its one link to the Jenkins connection settings, and no page named in words instead. */
    private void assertLinked(String html, String prefix, String what) throws Exception {
        String f = flat(html);
        assertThat(f).as(what).contains(prefix + LINK);
        assertThat(f).as(what).doesNotContain("Settings →").doesNotContain("Check the connection");
        assertLinksToSetting(admin, html, "/settings/jenkins", "jenkins-settings");
        assertCspClean(html, what);
        assertThat(jenkins.requests("POST")).as(what).isEmpty();
    }

    @Test
    void theJobListLinksTheRejectedCredentialsToTheJenkinsConnectionSettings() throws Exception {
        String home = page(admin, "/");
        assertThat(flat(home)).contains("id=\"browse-error\"");
        assertLinked(home, "Could not read the job list from Jenkins: ", "home");
        assertLinked(page(admin, "/?folder=denied"), "Could not read the job list from Jenkins: ", "folder");
        assertLinked(page(admin, "/?q=app"), "Could not read the job list from Jenkins: ", "search");
        // the htmx fragment alone carries the same link
        assertLinked(page(admin, "/browse?folder=denied"), "Could not read the job list from Jenkins: ", "fragment");
    }

    @Test
    void theTargetCardIsTheJenkinsConnectionSettingsForm() throws Exception {
        String settings = flat(page(admin, "/settings/jenkins"));
        assertThat(settings).containsPattern("<form method=\"post\" action=\"/settings/jenkins\" class=\"card mb-4\""
                + " autocomplete=\"off\" id=\"jenkins-settings\">");
        assertThat(settings.indexOf("id=\"jenkins-settings\"")).isLessThan(settings.indexOf("id=\"apiToken\""));
    }

    @Test
    void addingToTheBatchSaysWhyInTheDockAndInTheFlashMessage() throws Exception {
        List<JobName> before = store.cart();
        MvcResult hx = mvc.perform(post("/cart/add").session(admin).with(csrf()).header("HX-Request", "true")
                .param("job", "denied")).andReturn();
        String dock = body(hx);
        assertThat(flat(dock)).contains("id=\"cart-warning\"");
        assertLinked(dock, "Not added: Could not read the job list from Jenkins: ", "dock");

        // without JavaScript: a flash message with the link as a separate value, rendered by the page alert
        MvcResult plain = mvc.perform(post("/cart/add").session(admin).with(csrf()).param("job", "denied")).andReturn();
        assertThat(plain.getResponse().getStatus()).isEqualTo(303);
        Object warning = plain.getFlashMap().get("warning");
        assertThat(warning).isInstanceOf(UiMessage.class);
        assertThat(((UiMessage) warning).href()).isEqualTo("/settings/jenkins#jenkins-settings");
        String next = body(mvc.perform(get("/settings/batches").session(admin).flashAttr("warning", warning))
                .andReturn());
        assertLinked(next, "Not added: Could not read the job list from Jenkins: ", "flash");
        assertThat(store.cart()).isEqualTo(before);
    }

    @Test
    void theLaunchFormSaysWhyItCannotBePrepared() throws Exception {
        String html = page(admin, "/launch?job=denied");
        assertThat(flat(html)).contains("id=\"launch-error\"");
        assertLinked(html, "Could not read the job list from Jenkins: ", "launch");
    }

    @Test
    void theTemplateEditorSaysWhyAJobWasNotAddedOrFound() throws Exception {
        MvcResult add = mvc.perform(post("/templates/create").session(admin).with(csrf()).param("name", "x")
                .param("op", "add").param("add", "denied")).andReturn();
        assertThat(add.getResponse().getStatus()).isEqualTo(400);
        String html = body(add);
        assertThat(flat(html)).contains("class=\"alert alert-danger\" role=\"alert\">Not added: ");
        assertLinked(html, "Not added: Could not read the job list from Jenkins: ", "template add");

        MvcResult search = mvc.perform(post("/templates/create").session(admin).with(csrf()).param("name", "x")
                .param("op", "search").param("q", "app")).andReturn();
        assertLinked(body(search), "Could not read the job list from Jenkins: ", "template search");
    }

    @Test
    void theJobDisplayTreeAndTheRuleCoverageSayWhy() throws Exception {
        assertLinked(page(admin, "/settings/display"), "Could not read the job list from Jenkins: ", "display tree");
        String coverage = page(admin, "/agent/access/coverage");
        assertThat(flat(coverage)).contains("Coverage unknown: <span>Could not read");
        assertLinked(coverage, "Could not read the job list from Jenkins: ", "coverage");
    }
}
