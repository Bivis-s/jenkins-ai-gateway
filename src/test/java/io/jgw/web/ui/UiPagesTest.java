package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.core.AllowRule;
import io.jgw.core.JenkinsEndpointProvider;
import io.jgw.core.JournalEntry;
import io.jgw.core.JournalRecorder;
import io.jgw.core.Limits;
import io.jgw.history.JournalFilter;
import io.jgw.history.JournalQueryService;
import io.jgw.vault.ConnectionCheck;
import io.jgw.vault.JenkinsConnectionUpdate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.FieldSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.util.HtmlUtils;

/** Rendering: every screen, escaping, write-only secrets, headers, CSP hygiene. */
class UiPagesTest extends UiTestBase {

    static final String XSS = "<script>alert(1)</script>";

    @Autowired
    JenkinsEndpointProvider endpoints;
    @Autowired
    JournalRecorder recorder;
    @Autowired
    JournalQueryService journal;

    @ParameterizedTest
    @FieldSource("ADMIN_PAGES")
    void everyAdminPageRedirectsToUnlockWithoutASession(String path) throws Exception {
        ensureUnlocked();
        MvcResult r = mvc.perform(get(path)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(302);
        assertThat(r.getResponse().getRedirectedUrl()).matches("(http://127\\.0\\.0\\.1:8090)?/unlock(\\?next=/[a-z]*(/[a-z]+)?)?");
        assertThat(r.getRequest().getSession(false)).as("no session for an anonymous redirect").isNull();
    }

    @Test
    void unknownPathsAlsoRequireASessionAndGetAGeneric404Afterwards() throws Exception {
        ensureUnlocked();
        assertThat(mvc.perform(get("/does-not-exist")).andReturn().getResponse().getStatus()).isEqualTo(302);
        MockHttpSession admin = adminSession();
        MvcResult r = mvc.perform(get("/does-not-exist").session(admin)).andReturn();
        // MockMvc does not run the container error dispatch; the real-server test checks the HTML 404 page.
        assertThat(r.getResponse().getStatus()).isEqualTo(404);
    }

    @Test
    void everyScreenRendersCspCleanWithSecurityHeadersAndNoSecrets() throws Exception {
        MockHttpSession admin = adminSession();
        // configure Jenkins through the UI with a recognizable token
        MvcResult save = mvc.perform(post("/settings/jenkins").session(admin).with(csrf())
                .param("url", fakeJenkinsUrl()).param("username", "gateway-test")
                .param("apiToken", JENKINS_TOKEN).param("allowPlainHttp", "true")
                .param("revision", Long.toString(revision())).param("masterPassword", PASSWORD)).andReturn();
        assertThat(save.getResponse().getStatus()).as(body(save)).isEqualTo(302);
        assertThat(save.getResponse().getRedirectedUrl()).isEqualTo("/");
        assertThat(view().jenkins().tokenSet()).isTrue();
        String jenkinsPage = page(admin, "/settings/jenkins");
        assertThat(jenkinsPage).contains("A token is set");
        assertThat(jenkinsPage).containsPattern("<input type=\"password\" id=\"apiToken\" name=\"apiToken\"[^>]*value=\"\"");

        if (view().rules().stream().noneMatch(r -> r.pattern().equals("pages/**"))) {
            vault.addRule(PASSWORD.toCharArray(), revision(), AllowRule.of("pages/**", true, false, false));
        }
        List<String> pages = new ArrayList<>(ADMIN_PAGES);
        pages.replaceAll(p -> p.equals("/agent/access/edit?pattern=x") ? "/agent/access/edit?pattern=pages/**" : p);
        for (String path : pages) {
            MvcResult r = mvc.perform(get(path).session(admin)).andReturn();
            String html = body(r);
            assertThat(r.getResponse().getStatus()).as(path).isEqualTo(200);
            assertThat(html).as(path).doesNotContain(JENKINS_TOKEN).doesNotContain(PASSWORD);
            assertThat(r.getResponse().getHeader("Content-Security-Policy")).isEqualTo("default-src 'self'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'");
            assertThat(r.getResponse().getHeader("Cache-Control")).isEqualTo("no-store");
            assertThat(r.getResponse().getHeader("Referrer-Policy")).isEqualTo("no-referrer");
            assertThat(r.getResponse().getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
            assertThat(r.getResponse().getContentType()).startsWith("text/html");
            assertThat(html).as(path).contains("action=\"/lock\"").contains("name=\"_csrf\"");
            assertCspClean(html, path);
        }
        MvcResult unlockPage = mvc.perform(get("/unlock")).andReturn();
        assertThat(unlockPage.getResponse().getStatus()).isEqualTo(200);
        assertCspClean(body(unlockPage), "/unlock");
        assertThat(body(unlockPage)).doesNotContain("action=\"/lock\"");
    }

    @Test
    void staticAssetsAreServedLocallyWithSecurityHeaders() throws Exception {
        for (String path : List.of("/webjars/bootstrap/dist/css/bootstrap.min.css", "/webjars/htmx.org/dist/htmx.min.js",
                "/css/app.css", "/js/app.js", "/img/check.svg")) {
            MvcResult r = mvc.perform(get(path)).andReturn();
            assertThat(r.getResponse().getStatus()).as(path).isEqualTo(200);
            assertThat(r.getResponse().getHeader("Content-Security-Policy")).as(path).isNotNull();
            assertThat(r.getResponse().getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
            assertThat(r.getRequest().getSession(false)).as(path).isNull();
        }
    }

    /** Layout rules the pages rely on (no inline styles under the CSP, so they live in app.css). */
    @Test
    void theStylesheetKeepsTheLayoutRules() throws Exception {
        String css = mvc.perform(get("/css/app.css")).andReturn().getResponse()
                .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        // names wrap without overflowing, prose only between words: no rule breaks ordinary words in the middle
        assertThat(rule(css, ".text-break-all")).contains("overflow-wrap: anywhere").contains("word-break: normal")
                .doesNotContain("break-all;");
        assertThat(rule(css, ".text-prose")).contains("overflow-wrap: break-word").contains("word-break: normal");
        // the limit values (up to 5 digits next to the spinner) are never clipped
        assertThat(rule(css, ".limits-table td.limit-value")).contains("min-width: 7.5rem");
        // the page keeps room under the cart dock while it is shown, more while it is open
        assertThat(rule(css, "body:has(#cart-dock:not([hidden]))")).contains("padding-bottom");
        assertThat(rule(css, "body:has(#cart-dock:not([hidden]) details[open])")).contains("padding-bottom");
        // the navbar stays on one line from Bootstrap's xl breakpoint on and wraps in whole groups below it
        assertThat(css).contains("@media (max-width: 1199.98px)");
        String home = page(adminSession(), "/settings");
        assertThat(home).contains("class=\"navbar navbar-expand-xl ").contains("navbar-actions")
                .contains("<td class=\"limit-value\">");
    }

    /** The declarations of the CSS rule with exactly this selector. */
    private static String rule(String css, String selector) {
        int at = css.indexOf("\n" + selector + " {");
        assertThat(at).as("rule " + selector).isNotNegative();
        return css.substring(at, css.indexOf('}', at));
    }

    @Test
    void userInputAndJenkinsDataAreRenderedEscaped() throws Exception {
        MockHttpSession admin = adminSession();
        String pattern = XSS + "/**";
        MvcResult add = mvc.perform(post("/agent/access/add").session(admin).with(csrf()).param("pattern", pattern)
                .param("read", "true").param("note", XSS).param("constraints", "P=" + XSS)
                .param("revision", Long.toString(revision())).param("masterPassword", PASSWORD)).andReturn();
        assertThat(add.getResponse().getStatus()).as(body(add)).isEqualTo(302);
        assertThat(view().rules()).anyMatch(r -> r.pattern().equals(pattern) && r.note().equals(XSS));

        String jobs = page(admin, "/agent/access");
        assertThat(jobs).doesNotContain(XSS).contains("&lt;script&gt;alert(1)&lt;/script&gt;");
        assertCspClean(jobs, "/agent/access");
        MvcResult editResult = mvc.perform(get("/agent/access/edit").param("pattern", pattern).session(admin)).andReturn();
        assertThat(editResult.getResponse().getStatus()).isEqualTo(200);
        String edit = body(editResult);
        assertThat(edit).doesNotContain(XSS).contains("&lt;script&gt;alert(1)&lt;/script&gt;");

        // connection-test message (stored in the vault, shown on the Jenkins screen)
        if (!view().jenkins().configured()) {
            vault.updateJenkinsConnection(PASSWORD.toCharArray(), revision(), new JenkinsConnectionUpdate(
                    "http://127.0.0.1:18090/", "gateway-test", JENKINS_TOKEN.toCharArray(), null, true));
        }
        assertThat(vault.recordConnectionCheck(endpoints.current(), new ConnectionCheck(Instant.now(), false, XSS))).isTrue();
        String jenkins = page(admin, "/settings/jenkins");
        assertThat(jenkins).doesNotContain(XSS).contains("&lt;script&gt;alert(1)&lt;/script&gt;");

        // journal row with hostile job, error and source
        recorder.record(new JournalEntry(Instant.now(), "req-xss", "agent:" + XSS, "jobs.get", XSS, "1",
                io.jgw.core.ErrorCode.FORBIDDEN, 3, XSS, null));
        long deadline = System.currentTimeMillis() + 10_000;
        while (journal.search(JournalFilter.all().withJob("alert(1)", JournalFilter.JobMatch.CONTAINS), 10, 0).rows().isEmpty()
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        String history = page(admin, "/history");
        assertThat(history).contains("jobs.get").doesNotContain(XSS)
                .contains("&lt;script&gt;alert(1)&lt;/script&gt;");
        assertCspClean(history, "/history");
        String filtered = page(admin, "/history?job=alert&status=FORBIDDEN");
        assertThat(filtered).contains("&lt;script&gt;alert(1)&lt;/script&gt;").doesNotContain(XSS);
    }

    @Test
    void guideShowsTheSameHelpTextAsTheApi() throws Exception {
        MockHttpSession admin = adminSession();
        String guide = page(admin, "/agent/guide");
        List<String> enabled = view().operations().stream().filter(o -> o.enabled()).map(o -> o.id()).toList();
        String index = io.jgw.web.help.AgentHelp.index(enabled);
        assertThat(guide).contains(org.springframework.web.util.HtmlUtils.htmlEscape(index).strip().lines().findFirst().orElseThrow());
        assertThat(guide).contains("JENKINS_GATEWAY_TOKEN").contains("Disabled by administrator");
        assertThat(guide).contains(org.springframework.web.util.HtmlUtils.htmlEscape(
                io.jgw.web.help.AgentHelp.claudeMdSnippet()).lines().findFirst().orElseThrow());
    }

    @Test
    void settingsShowTheLimitsWithBounds() throws Exception {
        String settings = page(adminSession(), "/settings");
        assertThat(settings).contains("name=\"artifactMaxBytes\"").contains("4096").contains("MiB")
                .contains("name=\"artifactDownloadTimeoutSeconds\"").contains("min=\"1\"").contains("max=\"60\"");
        assertThat(settings).contains("name=\"maxBatchRuns\"").contains("name=\"draftsPerToken\"")
                .contains("name=\"archiveMaxBytes\"").contains("name=\"archiveDownloadTimeoutSeconds\"")
                .contains("name=\"launchConfirmWindowMinutes\"");
    }

    @Test
    void everyLimitRowHasItsScopeBadgesAndAHelpControl() throws Exception {
        String settings = page(adminSession(), "/settings");
        List<LimitsForm.Row> rows = new ArrayList<>(LimitsForm.ROWS);
        rows.add(LimitsForm.LAUNCH_WINDOW);
        assertThat(settings.split("<tr data-limit=\"", -1)).hasSize(rows.size() + 1);
        for (LimitsForm.Row row : rows) {
            String tr = limitRow(settings, row.name());
            String label = HtmlUtils.htmlEscape(row.label());
            assertThat(tr).as(row.name())
                    .contains("<label for=\"limit-" + row.name() + "\">" + label + "</label>")
                    .contains("id=\"limit-" + row.name() + "\"")
                    .contains("<details class=\"help\" id=\"help-limit-" + row.name() + "\">")
                    .contains("<summary aria-label=\"Help: " + label + "\">?</summary>")
                    .contains("<div class=\"help-body small\">" + HtmlUtils.htmlEscape(row.help()) + "</div>")
                    .doesNotContain(" title=");
            assertThat(tr.contains("scope-agent\">agent</span>")).as(row.name()).isEqualTo(row.scope().agent());
            assertThat(tr.contains("scope-ui\">UI</span>")).as(row.name()).isEqualTo(row.scope().ui());
        }
    }

    @Test
    void launchWindowRowRendersLikeTheOtherRows() throws Exception {
        String settings = page(adminSession(), "/settings");
        String window = limitRow(settings, "launchConfirmWindowMinutes");
        assertThat(window).contains("scope-ui\">UI</span>").doesNotContain("scope-agent")
                .contains("<summary aria-label=\"Help: Launch confirmation window\">?</summary>")
                .contains("0 asks for it every time");
        // the description that used to be always visible under the label is now only inside the "?" help
        String outsideHelp = settings.replaceAll("(?s)<details class=\"help\".*?</details>", "");
        assertThat(outsideHelp).doesNotContain("need no password").doesNotContain("0 = the password every time")
                .doesNotContain("0 asks for it every time");
        assertThat(window).doesNotContain("<div class=\"small text-muted\">");
        // the security warning of the window is always visible: in its row, outside the "?" help
        String windowOutsideHelp = window.replaceAll("(?s)<details class=\"help\".*?</details>", "")
                .replaceAll("\\s+", " ");
        assertThat(windowOutsideHelp).contains("id=\"limit-window-warning\"")
                .contains("anyone who can use this browser session can launch, rerun or stop without the master password")
                .contains("Set it to 0 to be asked every time.");
        assertThat(settings.split("id=\"limit-window-warning\"", -1)).as("only in the window's row").hasSize(2);
        assertThat(settings).doesNotContain("Apply to agent calls from the next request on")
                .contains(">Unlaunched agent drafts per token</label>")
                .doesNotContain(">Unlaunched agent drafts</label>");
        assertThat(limitRow(settings, "draftsPerToken")).contains("<td>drafts</td>").doesNotContain("per token</td>");
    }

    /** The rendered {@code <tr>} of one limit row. */
    private static String limitRow(String html, String name) {
        int start = html.indexOf("<tr data-limit=\"" + name + "\">");
        assertThat(start).as("row " + name).isNotNegative();
        return html.substring(start, html.indexOf("</tr>", start) + "</tr>".length());
    }

    @Test
    void launchWindowIsSavedWithTheLimitsAndValidated() throws Exception {
        MockHttpSession admin = adminSession();
        Map<String, String> form = new java.util.LinkedHashMap<>();
        for (LimitsForm.Row row : LimitsForm.ROWS) {
            form.put(row.name(), Long.toString(row.value(view().limits())));
        }
        form.put("launchConfirmWindowMinutes", "31");
        long before = revision();
        var bad = post("/settings/limits").session(admin).with(csrf()).param("revision", Long.toString(before))
                .param("masterPassword", PASSWORD);
        form.forEach(bad::param);
        assertThat(mvc.perform(bad).andReturn().getResponse().getStatus()).isEqualTo(400);
        assertThat(revision()).isEqualTo(before);

        form.put("launchConfirmWindowMinutes", "0");
        form.put("artifactMaxBytes", "500");
        var ok = post("/settings/limits").session(admin).with(csrf()).param("revision", Long.toString(before))
                .param("masterPassword", PASSWORD);
        form.forEach(ok::param);
        assertThat(mvc.perform(ok).andReturn().getResponse().getStatus()).isIn(200, 302, 303);
        assertThat(revision()).isEqualTo(before + 1);
        assertThat(view().settings().launchConfirmWindowMinutes()).isZero();
        assertThat(view().limits().artifactMaxBytes()).isEqualTo(500L * Limits.MIB);
    }

    @Test
    void jenkinsTokenIsNeverEchoedWhenTheFormIsRejected() throws Exception {
        MockHttpSession admin = adminSession();
        for (String password : List.of(PASSWORD, "wrong password 99")) {
            MvcResult r = mvc.perform(post("/settings/jenkins").session(admin).with(csrf()).param("url", "ftp://bad.example/")
                    .param("username", "gateway-test").param("apiToken", JENKINS_TOKEN).param("caPem", "")
                    .param("revision", Long.toString(revision())).param("masterPassword", password)).andReturn();
            assertThat(r.getResponse().getStatus()).isIn(400, 403);
            String html = body(r);
            assertThat(html).doesNotContain(JENKINS_TOKEN).doesNotContain(password).contains("ftp://bad.example/");
            assertThat(html).containsPattern("<input type=\"password\" id=\"apiToken\" name=\"apiToken\"[^>]*value=\"\"");
            assertThat(html).containsPattern("<input type=\"password\" name=\"masterPassword\"(?![^>]*value=\"[^\"])");
        }
    }
}
