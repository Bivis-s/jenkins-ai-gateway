package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.batch.BatchStatus;
import io.jgw.batch.BatchStore;
import io.jgw.batch.NewBatch;
import io.jgw.batch.NewRun;
import io.jgw.batch.NewTemplate;
import io.jgw.core.AllowRule;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.history.JournalFilter;
import io.jgw.history.JournalQueryService;
import io.jgw.vault.VaultView;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * "Grant access" (decision H11) is a policy change: the master password every time (an admin session alone and the
 * launch confirmation window are never enough), the form's revision (stale gives 409), and exactly the proposed rules
 * are stored, never dropping the parameter constraints of the rule that decided before. A grant of trigger includes
 * stop (decision H25); a read-only grant never adds it.
 */
class UiGrantTest extends UiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final Map<String, List<String>> ENV_DEV = Map.of("ENV", List.of("dev"));

    @Autowired
    BatchStore store;
    @Autowired
    JournalQueryService journal;

    private MockHttpSession admin;
    private String folder;
    private long draft;

    @BeforeEach
    void setUp() throws Exception {
        admin = adminSession();
        folder = "grant" + SEQ.incrementAndGet() + "x" + System.nanoTime() % 100_000;
        vault.addRule(PASSWORD.toCharArray(), revision(), new AllowRule(folder + "/**", true, false, false, ENV_DEV,
                "team rule"));
        draft = store.insertBatch(new NewBatch("d", "agent:ci-bot", "tok-g" + SEQ.get(), BatchStatus.DRAFT, Instant.now(),
                null, null, null, null, null, null), List.of(
                new NewRun(JobName.parse(folder + "/app"), JobKind.FREESTYLE, Map.of(), null),
                new NewRun(JobName.parse(folder + "/lib"), JobKind.FREESTYLE, Map.of(), null)));
    }

    @AfterEach
    void tearDown() throws Exception {
        ensureUnlocked();
        // other classes share the store: a leftover draft would push their batches off the first page of /batches
        store.deleteBatch(draft);
        for (AllowRule r : view().rules()) {
            if (r.pattern().startsWith(folder + "/")) {
                vault.deleteRule(PASSWORD.toCharArray(), revision(), r.pattern());
            }
        }
    }

    private static String field(String html, String form, String name) {
        int start = html.indexOf("id=\"" + form + "\"");
        assertThat(start).as(form).isPositive();
        Matcher m = Pattern.compile("name=\"" + name + "\" value=\"([^\"]*)\"").matcher(html);
        assertThat(m.find(start)).as(name).isTrue();
        return m.group(1);
    }

    private MockHttpServletRequestBuilder grant(String option, String key, long revision) {
        return post("/agent/access/grant").session(admin).with(csrf()).param("batch", Long.toString(draft))
                .param("need", "read").param("option", option).param("key", key)
                .param("revision", Long.toString(revision));
    }

    @Test
    void thePageShowsExactlyWhatWillBeStored() throws Exception {
        String html = page(admin, "/agent/access/grant?batch=" + draft);
        assertCspClean(html, "/agent/access/grant");
        String f = html.replaceAll("\\s+", " ");
        assertThat(f).contains("Draft #" + draft).contains("read and trigger").contains(folder + "/app")
                .contains(folder + "/lib").contains("One exact rule per job").contains("One folder rule")
                .contains("ENV=dev").contains("team rule").contains("adds rights to the existing rule")
                .contains("id=\"grant-exact\"").contains("id=\"grant-prefix\"").contains("name=\"masterPassword\"");
        assertThat(field(html, "grant-exact", "revision")).isEqualTo(Long.toString(revision()));
        assertThat(mvc.perform(get("/agent/access/grant?batch=999999").session(admin)).andReturn().getResponse().getStatus())
                .isEqualTo(404);
        assertThat(mvc.perform(get("/agent/access/grant").session(admin)).andReturn().getResponse().getStatus()).isEqualTo(400);
    }

    @Test
    void aSessionAloneOrTheLaunchWindowCannotGrantAndAWrongPasswordIsRefused() throws Exception {
        String html = page(admin, "/agent/access/grant?batch=" + draft);
        String key = field(html, "grant-exact", "key");
        VaultView before = view();

        MvcResult none = mvc.perform(grant("exact", key, before.revision())).andReturn();
        assertThat(none.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(none)).contains("Enter the master password");

        assertThat(adminSessions.openLaunchWindow(admin, Duration.ofMinutes(10))).isTrue();
        assertThat(adminSessions.launchWindowLeft(admin)).isPresent();
        MvcResult window = mvc.perform(grant("exact", key, before.revision())).andReturn();
        assertThat(window.getResponse().getStatus()).as("the launch window never confirms a grant").isEqualTo(400);

        MvcResult wrong = mvc.perform(grant("exact", key, before.revision()).param("masterPassword", "wrong password 1"))
                .andReturn();
        assertThat(wrong.getResponse().getStatus()).isEqualTo(403);
        assertThat(body(wrong)).doesNotContain("wrong password 1");
        assertThat(view()).isEqualTo(before);
    }

    @Test
    void aStaleRevisionOrAChangedProposalIsAConflict() throws Exception {
        String html = page(admin, "/agent/access/grant?batch=" + draft);
        String key = field(html, "grant-exact", "key");
        long stale = revision();
        vault.addRule(PASSWORD.toCharArray(), revision(), AllowRule.of(folder + "/other", true, false, false));
        VaultView before = view();
        MvcResult r = mvc.perform(grant("exact", key, stale).param("masterPassword", PASSWORD)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(409);
        assertThat(view()).isEqualTo(before);

        MvcResult forged = mvc.perform(grant("exact", "00000000000000000000000000000000", before.revision())
                .param("masterPassword", PASSWORD)).andReturn();
        assertThat(forged.getResponse().getStatus()).as("a key that is not the current proposal").isEqualTo(409);
        MvcResult forgedWrongPassword = mvc.perform(grant("exact", "00000000000000000000000000000000",
                before.revision()).param("masterPassword", "wrong password 2")).andReturn();
        assertThat(forgedWrongPassword.getResponse().getStatus()).as("the password is checked first").isEqualTo(403);
        assertThat(view()).isEqualTo(before);
    }

    @Test
    void grantingStoresTheProposedRulesWithTheirConstraintsAndJournalsIt() throws Exception {
        String html = page(admin, "/agent/access/grant?batch=" + draft);
        String key = field(html, "grant-exact", "key");
        MvcResult ok = mvc.perform(grant("exact", key, revision()).param("masterPassword", PASSWORD)).andReturn();
        assertThat(ok.getResponse().getStatus()).isEqualTo(302);
        assertThat(ok.getResponse().getRedirectedUrl()).isEqualTo("/agent/access");
        List<AllowRule> added = view().rules().stream().filter(r -> r.pattern().startsWith(folder + "/")).toList();
        assertThat(added).containsExactly(new AllowRule(folder + "/**", true, false, false, ENV_DEV, "team rule"),
                new AllowRule(folder + "/app", true, true, true, ENV_DEV, "team rule"),
                new AllowRule(folder + "/lib", true, true, true, ENV_DEV, "team rule"));
        assertThat(journal.search(JournalFilter.all().withSource("ui"), 200, 0).rows())
                .anyMatch(r -> r.operation().equals("admin.rule.grant") && r.status().equals("OK"));
        String after = page(admin, "/agent/access/grant?batch=" + draft);
        assertThat(after).contains("Nothing to grant");
        assertThat(page(admin, "/batches/" + draft)).doesNotContain("Agent has no trigger right on");
    }

    @Test
    void theFolderOptionWidensTheExistingFolderRuleInPlace() throws Exception {
        String html = page(admin, "/agent/access/grant?batch=" + draft);
        String key = field(html, "grant-prefix", "key");
        MvcResult ok = mvc.perform(grant("prefix", key, revision()).param("masterPassword", PASSWORD)).andReturn();
        assertThat(ok.getResponse().getStatus()).isEqualTo(302);
        assertThat(view().rules()).contains(new AllowRule(folder + "/**", true, true, true, ENV_DEV, "team rule"));
        assertThat(view().rules()).noneMatch(r -> r.pattern().equals(folder + "/app"));
    }

    @Test
    void aTemplateGrantSaysThatStopIsGrantedWithTriggerAndStoresIt() throws Exception {
        long template = store.insertTemplate(new NewTemplate("Grant " + folder, null,
                List.of(JobName.parse(folder + "/app"), JobName.parse(folder + "/lib")), null, null, Instant.now()));
        String html = page(admin, "/agent/access/grant?template=" + template);
        assertCspClean(html, "/agent/access/grant");
        String f = html.replaceAll("\\s+", " ");
        assertThat(f).contains("Template Grant " + folder + ": the agent needs read and trigger rights to launch it. The "
                        + "stop right is granted with trigger so that it can stop what it starts.")
                .contains(folder + "/app</span>: <span>read + trigger + stop</span>")
                .contains("See jobs and builds (read), Start builds (trigger), Stop builds (stop)")
                .contains("id=\"grant-stop-warning\"")
                .contains("lets the agent stop any running build of these jobs, including builds it did not start")
                .contains("also need the matching operations to be enabled");
        // the warning is always visible, never behind a "?"
        assertThat(html.replaceAll("(?s)<details.*?</details>", "")).contains("id=\"grant-stop-warning\"");

        String key = field(html, "grant-exact", "key");
        MvcResult ok = mvc.perform(post("/agent/access/grant").session(admin).with(csrf())
                .param("template", Long.toString(template)).param("option", "exact").param("key", key)
                .param("revision", Long.toString(revision())).param("masterPassword", PASSWORD)).andReturn();
        assertThat(ok.getResponse().getStatus()).isEqualTo(302);
        assertThat(view().rules().stream().filter(r -> r.pattern().startsWith(folder + "/")).toList()).containsExactly(
                new AllowRule(folder + "/**", true, false, false, ENV_DEV, "team rule"),
                new AllowRule(folder + "/app", true, true, true, ENV_DEV, "team rule"),
                new AllowRule(folder + "/lib", true, true, true, ENV_DEV, "team rule"));
        store.deleteTemplate(template);
    }

    @Test
    void aReadOnlyGrantStoresReadOnlyAndShowsNoStopWarning() throws Exception {
        String job = folder + "z/app";
        String html = page(admin, "/agent/access/grant?job=" + job + "&need=read");
        String f = html.replaceAll("\\s+", " ");
        assertThat(f).contains("The agent needs read rights on these jobs.").doesNotContain("stop right is granted")
                .doesNotContain("id=\"grant-stop-warning\"").doesNotContain("Stop builds (stop)");
        String key = field(html, "grant-exact", "key");
        try {
            MvcResult ok = mvc.perform(post("/agent/access/grant").session(admin).with(csrf()).param("job", job)
                    .param("need", "read").param("option", "exact").param("key", key)
                    .param("revision", Long.toString(revision())).param("masterPassword", PASSWORD)).andReturn();
            assertThat(ok.getResponse().getStatus()).isEqualTo(302);
            assertThat(view().rules()).contains(AllowRule.of(job, true, false, false));
        } finally {
            if (view().rules().stream().anyMatch(r -> r.pattern().equals(job))) {
                vault.deleteRule(PASSWORD.toCharArray(), revision(), job);
            }
        }
    }

    @Test
    void aJobThatCanBeTriggeredButNotStoppedGetsNoGrant() throws Exception {
        vault.addRule(PASSWORD.toCharArray(), revision(), AllowRule.of(folder + "/app", true, true, false));
        String html = page(admin, "/agent/access/grant?job=" + folder + "/app&need=trigger");
        assertThat(html).contains("Nothing to grant").doesNotContain("id=\"grant-exact\"");
        assertThat(view().rules()).contains(AllowRule.of(folder + "/app", true, true, false));
    }
}
