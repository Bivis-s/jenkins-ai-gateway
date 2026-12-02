package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.core.AllowRule;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * The rule {@code **} (all jobs, decision B8) on the Job access screens: saving a readable {@code **} needs the separate
 * confirmation {@code allJobsConfirmed}, which the vault checks. Without it the form is re-rendered with the warning and
 * a visible confirmation checkbox and nothing is stored; the flag is never carried into the re-rendered form. The rule
 * form carries the dialog template for app.js, and the access list marks a readable {@code **} with a badge.
 */
class UiAllJobsRuleTest extends UiTestBase {

    private static final String ALL = "**";
    private static final Pattern CONFIRM_BOX = Pattern.compile("<input[^>]*name=\"allJobsConfirmed\"[^>]*>");

    private MockHttpSession admin;

    @BeforeEach
    void setUp() throws Exception {
        admin = adminSession();
        removeAllJobsRule();
    }

    /** Other test classes share this context: "**" would make every job readable for them. */
    @AfterEach
    void removeAllJobsRule() {
        if (rule().isPresent()) {
            vault.deleteRule(PASSWORD.toCharArray(), revision(), ALL);
        }
    }

    private Optional<AllowRule> rule() {
        return view().rules().stream().filter(r -> r.pattern().equals(ALL)).findFirst();
    }

    private MockHttpServletRequestBuilder add() {
        return post("/agent/access/add").session(admin).with(csrf()).param("pattern", ALL).param("access", "allow")
                .param("read", "true").param("revision", Long.toString(revision()));
    }

    private MockHttpServletRequestBuilder update(String existing) {
        return post("/agent/access/update").session(admin).with(csrf()).param("existingPattern", existing)
                .param("pattern", ALL).param("access", "allow").param("read", "true")
                .param("revision", Long.toString(revision()));
    }

    private static String flat(String html) {
        return html.replaceAll("\\s+", " ");
    }

    private static String confirmBox(String html) {
        Matcher m = CONFIRM_BOX.matcher(html);
        assertThat(m.find()).as("confirmation checkbox").isTrue();
        return m.group();
    }

    /** The warning outside the dialog template and outside any "?" (AGENTS.md section 8). */
    private static void assertVisibleWarning(String html) {
        String visible = flat(html.replaceAll("(?s)<template.*?</template>", "").replaceAll("(?s)<details.*?</details>", ""));
        assertThat(visible).contains("This rule gives the agent access to ALL Jenkins jobs, now and in the future,")
                .contains("within the rights of the Jenkins user whose token the gateway uses")
                .contains("New jobs and folders are included automatically")
                .contains("including deploy and administrative jobs")
                .contains("including builds it did not start");
    }

    @Test
    void addWithoutTheConfirmationReRendersTheWarningAndCheckboxAndStoresNothing() throws Exception {
        long before = revision();
        int attempts = vault.reentryAttemptStatus().attemptsInWindow();
        MvcResult r = mvc.perform(add().param("masterPassword", PASSWORD)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(400);
        String html = body(r);
        assertVisibleWarning(html);
        String box = confirmBox(html);
        assertThat(box).contains("type=\"checkbox\"").contains("is-invalid").doesNotContain("checked");
        assertThat(flat(html)).contains("Confirm this explicitly to save it.").contains("value=\"**\"");
        assertThat(html).doesNotContain(PASSWORD);
        assertCspClean(html, "/agent/access/add without allJobsConfirmed");
        assertThat(rule()).isEmpty();
        assertThat(revision()).isEqualTo(before);
        assertThat(vault.reentryAttemptStatus().attemptsInWindow()).isEqualTo(attempts);

        // "false" is no confirmation either
        MvcResult f = mvc.perform(add().param("allJobsConfirmed", "false").param("masterPassword", PASSWORD)).andReturn();
        assertThat(f.getResponse().getStatus()).isEqualTo(400);
        assertThat(rule()).isEmpty();
    }

    @Test
    void addWithTheConfirmationAndMasterPasswordStoresTheRuleAndTheListShowsTheBadge() throws Exception {
        MvcResult r = mvc.perform(add().param("trigger", "true").param("allJobsConfirmed", "true")
                .param("masterPassword", PASSWORD)).andReturn();
        assertThat(r.getResponse().getStatus()).as(body(r)).isEqualTo(302);
        assertThat(rule()).contains(AllowRule.of(ALL, true, true, false));

        String list = body(mvc.perform(get("/agent/access").session(admin)).andReturn());
        assertThat(list).contains("all-jobs-badge").contains(">all jobs</span>");
        assertCspClean(list, "/agent/access with **");

        // the edit page shows the warning at once; without JavaScript the checkbox is ticked on the first submit
        String edit = body(mvc.perform(get("/agent/access/edit").param("pattern", ALL).session(admin)).andReturn());
        assertVisibleWarning(edit);
        assertThat(confirmBox(edit)).doesNotContain("checked").doesNotContain("is-invalid");
    }

    @Test
    void aHiddenDoubleStarNeedsNoConfirmationAndGetsNoBadge() throws Exception {
        MvcResult r = mvc.perform(post("/agent/access/add").session(admin).with(csrf()).param("pattern", ALL)
                .param("access", "hide").param("revision", Long.toString(revision())).param("masterPassword", PASSWORD))
                .andReturn();
        assertThat(r.getResponse().getStatus()).as(body(r)).isEqualTo(302);
        assertThat(rule()).contains(AllowRule.exclude(ALL));
        String list = body(mvc.perform(get("/agent/access").session(admin)).andReturn());
        assertThat(list).doesNotContain("all-jobs-badge");
    }

    @Test
    void updateOfAnExistingDoubleStarNeedsTheConfirmationEveryTime() throws Exception {
        vault.addRule(PASSWORD.toCharArray(), revision(), AllowRule.of(ALL, true, false, false), true);
        long before = revision();
        MvcResult refused = mvc.perform(update(ALL).param("note", "changed").param("masterPassword", PASSWORD)).andReturn();
        assertThat(refused.getResponse().getStatus()).isEqualTo(400);
        String html = body(refused);
        assertVisibleWarning(html);
        assertThat(confirmBox(html)).contains("is-invalid").doesNotContain("checked");
        assertThat(flat(html)).contains("value=\"changed\"");
        assertThat(revision()).isEqualTo(before);
        assertThat(rule().orElseThrow().note()).isEmpty();

        MvcResult saved = mvc.perform(update(ALL).param("note", "changed").param("allJobsConfirmed", "true")
                .param("masterPassword", PASSWORD)).andReturn();
        assertThat(saved.getResponse().getStatus()).as(body(saved)).isEqualTo(302);
        assertThat(rule().orElseThrow()).isEqualTo(new AllowRule(ALL, true, false, false, Map.of(), "changed"));
    }

    @Test
    void aWrongPasswordDoesNotCarryTheConfirmationIntoTheReRenderedForm() throws Exception {
        MvcResult r = mvc.perform(add().param("allJobsConfirmed", "true").param("masterPassword", "wrong password"))
                .andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(403);
        String html = body(r);
        assertThat(html).contains("data-mp-error=");
        assertThat(confirmBox(html)).doesNotContain("checked");
        assertThat(rule()).isEmpty();
    }

    @Test
    void renamingAnotherRuleToDoubleStarNeedsTheConfirmation() throws Exception {
        String other = "alljobs-rename/**";
        vault.addRule(PASSWORD.toCharArray(), revision(), AllowRule.of(other, true, false, false));
        try {
            MvcResult r = mvc.perform(update(other).param("masterPassword", PASSWORD)).andReturn();
            assertThat(r.getResponse().getStatus()).isEqualTo(400);
            assertThat(rule()).isEmpty();
            assertThat(view().rules()).extracting(AllowRule::pattern).contains(other);
        } finally {
            if (view().rules().stream().anyMatch(x -> x.pattern().equals(other))) {
                vault.deleteRule(PASSWORD.toCharArray(), revision(), other);
            }
        }
    }

    @Test
    void theRuleFormCarriesTheDialogTemplateAndAppJsUsesIt() throws Exception {
        for (String page : List.of("/agent/access")) {
            String html = body(mvc.perform(get(page).session(admin)).andReturn());
            assertThat(html).contains("<template id=\"all-jobs-dialog-template\">")
                    .contains("id=\"all-jobs-dialog-title\"").contains("data-all-jobs-right=\"trigger\"")
                    .contains("data-all-jobs-right=\"stop\"").contains("data-all-jobs-rights")
                    .contains("data-all-jobs-cancel").contains("id=\"all-jobs-dialog-ok\"");
            String template = html.substring(html.indexOf("<template id=\"all-jobs-dialog-template\">"),
                    html.indexOf("</template>"));
            assertThat(flat(template)).contains("This rule gives the agent access to ALL Jenkins jobs")
                    .doesNotContain("<details");
            // a blank add form shows no inline confirmation yet
            assertThat(CONFIRM_BOX.matcher(html).find()).isFalse();
            // the syntax help explains "**"
            assertThat(flat(html)).contains("<code>**</code> alone matches every job and folder");
            assertCspClean(html, page);
        }
        String js;
        try (InputStream in = getClass().getResourceAsStream("/static/js/app.js")) {
            js = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertThat(js).contains("all-jobs-dialog-template").contains("allJobsConfirmed").contains("askPassword(form, failed");
    }
}
