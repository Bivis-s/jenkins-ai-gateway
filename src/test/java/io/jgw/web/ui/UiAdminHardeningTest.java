package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.batch.BatchRecord;
import io.jgw.batch.BatchStatus;
import io.jgw.batch.BatchStore;
import io.jgw.batch.NewBatch;
import io.jgw.batch.NewRun;
import io.jgw.batch.RunRecord;
import io.jgw.batch.RunStatus;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.ParamDefinition;
import io.jgw.core.ParamKind;
import io.jgw.history.JournalQueryService;
import io.jgw.vault.JenkinsConnectionUpdate;
import io.jgw.vault.VaultStatus;
import io.jgw.vault.VaultView;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Admin-plane hardening (decisions E11 and E12): what a stolen or left-open admin session can do without the
 * master password, the absolute session lifetime, the connection-test limit and the journal loss notice.
 */
class UiAdminHardeningTest extends UiTestBase {

    /**
     * POST routes an admin session may use without re-entering the master password. The Job display routes change
     * only what the home screen shows (batch store, never the vault; decision H2).
     */
    static final Set<String> PASSWORDLESS = Set.of("/lock", "/logout", "/settings/jenkins/test", "/settings/display/save",
            "/settings/display/forget", "/cart/add", "/cart/remove", "/cart/duplicate", "/cart/clear",
            "/launch-window/end", "/settings/batches", "/batches/{number}/delete", "/batches/{number}/archive",
            "/templates/create",
            "/templates/{id}/delete");

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping mappings;
    @Autowired
    JournalQueryService journalQueries;
    @Autowired
    BatchStore batches;

    // ------------------------------------------------------------------ F3: every POST route is known

    @Test
    void theListOfPostRoutesIsComplete() {
        Set<String> actual = new TreeSet<>();
        mappings.getHandlerMethods().forEach((info, method) -> {
            Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
            boolean post = methods.isEmpty() || methods.contains(RequestMethod.POST);
            if (post && method.getBeanType().getPackageName().equals(UiJournal.class.getPackageName())) {
                actual.addAll(info.getPatternValues());
            }
        });
        Set<String> listed = allPostRoutes().map(a -> (String) a.get()[0]).collect(Collectors.toCollection(TreeSet::new));
        assertThat(actual).as("UI POST routes; a new one must be added to allPostRoutes() and checked here")
                .isEqualTo(listed);
    }

    @Test
    void aSessionWithoutTheMasterPasswordCannotChangeThePolicy() throws Exception {
        ensureFixtures();
        Map<String, Function<MockHttpServletRequestBuilder, MockHttpServletRequestBuilder>> forms = policyForms();
        long checked = 0;
        for (Object[] args : allPostRoutes().map(a -> a.get()).toList()) {
            String route = (String) args[0];
            if (PASSWORDLESS.contains(route)) {
                continue;
            }
            resetAttemptLimiter(); // one sign-in per route
            MockHttpSession admin = adminSession();
            VaultView before = view();
            Function<MockHttpServletRequestBuilder, MockHttpServletRequestBuilder> form =
                    forms.getOrDefault(route, b -> b);
            MockHttpServletRequestBuilder request = form.apply(post(route).session(admin).with(csrf()))
                    .param("revision", Long.toString(before.revision()));
            if (route.equals("/settings/password")) {
                request.param("newPassword", "a completely new password").param("confirmPassword", "a completely new password");
            }
            if (route.equals("/setup")) {
                request.param("setupCode", "000000").param("dockerConfirmed", "true");
            }
            MvcResult r = mvc.perform(request).andReturn();
            int status = r.getResponse().getStatus();
            assertThat(status).as(route).isIn(302, 400, 403);
            if (status == 302) {
                assertThat(r.getResponse().getRedirectedUrl()).as(route).isIn("/unlock", "/");
            }
            assertThat(view()).as(route + " changed the policy without the master password").isEqualTo(before);
            assertThat(vault.status()).as(route).isEqualTo(VaultStatus.UNLOCKED);
            assertThat(r.getResponse().getContentAsString()).as(route).doesNotContain("jgw_");
            checked++;
        }
        assertThat(checked).isEqualTo(allPostRoutes().count() - PASSWORDLESS.size());
        // the old password still works: /settings/password did not change it
        vault.unlock(PASSWORD.toCharArray());
    }

    /**
     * The routes that launch, rerun or stop builds accept the launch confirmation window instead of the password
     * (decision H5). Without either, valid forms for a real job, a finished batch, a draft and a running batch must
     * send nothing to Jenkins (not even a read of the job), create no batch and leave every batch as it was.
     */
    @Test
    void launchRerunDraftLaunchAndStopWithoutTheMasterPasswordSendNothingAndChangeNothing() throws Exception {
        ensureFixtures();
        VaultView.JenkinsView connection = view().jenkins();
        if (!connection.configured() || !connection.url().startsWith(FAKE_JENKINS.baseUrl())) {
            vault.updateJenkinsConnection(PASSWORD.toCharArray(), revision(), new JenkinsConnectionUpdate(
                    fakeJenkinsUrl(), "gateway-test", JENKINS_TOKEN.toCharArray(), null, true));
        }
        int window = view().settings().launchConfirmWindowMinutes();
        vault.updateLimits(PASSWORD.toCharArray(), revision(), view().limits(), 0);
        String job = "harden/app" + System.nanoTime();
        String jobPath = "/job/harden/job/" + job.substring("harden/".length());
        FAKE_JENKINS.json(jobPath + "/api/json", "{\"_class\":\"hudson.model.FreeStyleProject\",\"fullName\":\"" + job
                + "\",\"name\":\"" + job.substring("harden/".length()) + "\",\"buildable\":true,\"property\":[{"
                + "\"_class\":\"hudson.model.ParametersDefinitionProperty\",\"parameterDefinitions\":[{\"_class\":"
                + "\"hudson.model.StringParameterDefinition\",\"name\":\"BRANCH\",\"defaultParameterValue\":"
                + "{\"value\":\"main\"}}]}]}");
        FAKE_JENKINS.queueOnPost(jobPath + "/buildWithParameters", 4242);
        long running = -1;
        try {
            List<ParamDefinition> defs = List.of(new ParamDefinition("BRANCH", ParamKind.STRING, "main", null, null));
            Instant t = Instant.now().minusSeconds(600);
            long finished = batches.insertBatch(new NewBatch("finished", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING,
                    t, t, null, null, null, null, "password"),
                    List.of(new NewRun(JobName.parse(job), JobKind.FREESTYLE, Map.of("BRANCH", "main"), defs)));
            assertThat(batches.markSending(finished, 1)).isTrue();
            batches.updateRun(batches.runs(finished).getFirst().update().status(RunStatus.QUEUED).queueId(4240L).build());
            batches.updateRun(batches.runs(finished).getFirst().update().status(RunStatus.SUCCESS)
                    .finished(t.plusSeconds(60)).build());
            batches.finishBatch(finished, BatchStatus.SUCCESS, t.plusSeconds(120));
            running = batches.insertBatch(new NewBatch("running", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING,
                    t, t, null, null, null, null, "password"),
                    List.of(new NewRun(JobName.parse(job), JobKind.FREESTYLE, Map.of("BRANCH", "main"), defs)));
            assertThat(batches.markSending(running, 1)).isTrue();
            batches.updateRun(batches.runs(running).getFirst().update().status(RunStatus.QUEUED).queueId(4241L).build());
            long draft = batches.insertBatch(new NewBatch("draft", "agent:ci-bot", "tok-harden", BatchStatus.DRAFT,
                    Instant.now(), null, null, null, null, null, null),
                    List.of(new NewRun(JobName.parse(job), JobKind.FREESTYLE, Map.of("BRANCH", "release"), null)));

            MockHttpSession admin = adminSession();
            String form = page(admin, "/launch?job=" + job);
            java.util.regex.Matcher key = java.util.regex.Pattern.compile("name=\"formKey\" value=\"([0-9a-f]+)\"")
                    .matcher(form);
            assertThat(key.find()).isTrue();
            assertThat(adminSessions.launchWindowLeft(admin)).as("signing in opens no launch window").isEmpty();
            Map<Long, BatchRecord> batchesBefore = new java.util.HashMap<>();
            Map<Long, List<RunRecord>> runsBefore = new java.util.HashMap<>();
            for (long n : List.of(finished, running, draft)) {
                batchesBefore.put(n, batches.batch(n).orElseThrow());
                runsBefore.put(n, batches.runs(n));
            }
            long newest = newestBatch();
            FAKE_JENKINS.clearRequests();

            List<MockHttpServletRequestBuilder> attempts = List.of(
                    post("/launch").session(admin).with(csrf()).param("source", "job").param("run", job)
                            .param("formKey", key.group(1)).param("v.j:" + job + ":BRANCH", "release"),
                    post("/batches/" + finished + "/rerun").session(admin).with(csrf()).param("scope", "all"),
                    post("/batches/" + draft + "/launch").session(admin).with(csrf()),
                    post("/batches/" + running + "/stop").session(admin).with(csrf()));
            for (MockHttpServletRequestBuilder attempt : attempts) {
                MvcResult r = mvc.perform(attempt).andReturn();
                String what = r.getRequest().getRequestURI();
                assertThat(r.getResponse().getStatus()).as(what).isEqualTo(400);
                assertThat(body(r)).as(what).contains("master password");
            }
            Thread.sleep(200);
            assertThat(FAKE_JENKINS.requests()).as("nothing about the job is requested without the password")
                    .noneMatch(x -> x.path().startsWith(jobPath) || x.path().startsWith("/queue/"));
            assertThat(newestBatch()).as("no batch was created").isEqualTo(newest);
            for (long n : List.of(finished, running, draft)) {
                assertThat(batches.batch(n).orElseThrow()).as("batch " + n).isEqualTo(batchesBefore.get(n));
                assertThat(batches.runs(n)).as("runs of batch " + n).isEqualTo(runsBefore.get(n));
            }
            assertThat(batches.batch(draft).orElseThrow().isDraft()).isTrue();
            assertThat(adminSessions.launchWindowLeft(admin)).isEmpty();
        } finally {
            vault.updateLimits(PASSWORD.toCharArray(), revision(), view().limits(), window);
            if (running > 0) { // finished, so that no later tracking tick of another test looks at it
                batches.updateRun(batches.runs(running).getFirst().update().status(RunStatus.ABORTED)
                        .finished(Instant.now()).build());
                batches.finishBatch(running, BatchStatus.ABORTED, Instant.now());
            }
        }
    }

    private long newestBatch() {
        return batches.scanNewestFirst(Long.MAX_VALUE, 1).stream().mapToLong(BatchRecord::number).max().orElse(0);
    }

    // ------------------------------------------------------------------ F3: absolute lifetime

    @Test
    void anAdminSessionEndsOneHourAfterSignInEvenWhenActive() throws Exception {
        MockHttpSession admin = adminSession();
        try {
            adminSessions.clock(Clock.offset(Clock.systemUTC(), Duration.ofMinutes(59)));
            assertThat(mvc.perform(get("/agent/operations").session(admin)).andReturn().getResponse().getStatus())
                    .as("still within the hour").isEqualTo(200);
            adminSessions.clock(Clock.offset(Clock.systemUTC(), AdminSessions.MAX_ADMIN_LIFETIME.plusSeconds(1)));
            MvcResult r = mvc.perform(get("/agent/operations").session(admin)).andReturn();
            assertThat(r.getResponse().getStatus()).isEqualTo(302);
            assertThat(r.getResponse().getRedirectedUrl()).contains("/unlock");
            // and a state-changing form of that session is refused too
            VaultView before = view();
            MvcResult post = mvc.perform(post("/agent/operations/enable-read").session(admin).with(csrf())
                    .param("revision", Long.toString(before.revision())).param("masterPassword", PASSWORD)).andReturn();
            assertThat(post.getResponse().getStatus()).isIn(302, 403);
            assertThat(view()).isEqualTo(before);
            assertThat(vault.status()).as("the lifetime ends the session, not the vault").isEqualTo(VaultStatus.UNLOCKED);
        } finally {
            adminSessions.clock(Clock.systemUTC());
        }
        // a fresh sign-in works again
        assertThat(mvc.perform(get("/agent/operations").session(adminSession())).andReturn().getResponse().getStatus())
                .isEqualTo(200);
    }

    // ------------------------------------------------------------------ F3: connection test limit

    @Test
    void connectionTestIsLimitedToSixPerMinuteAcrossSessions() throws Exception {
        MockHttpSession first = adminSession();
        MockHttpSession second = adminSession();
        for (int i = 0; i < JenkinsController.MAX_TESTS_PER_MINUTE; i++) {
            MvcResult r = mvc.perform(connectionTest(i % 2 == 0 ? first : second)).andReturn();
            assertThat(r.getResponse().getStatus()).isEqualTo(200);
            assertThat(body(r)).as("call " + (i + 1)).contains("Connection test succeeded.")
                    .doesNotContain("Too many connection tests");
        }
        MvcResult limited = mvc.perform(connectionTest(second)).andReturn();
        assertThat(body(limited)).contains("Too many connection tests: at most 6 per minute. Wait a minute and try again.");
        // a new session does not get a fresh budget, and neither does a save (it runs the same test)
        assertThat(body(mvc.perform(connectionTest(adminSession())).andReturn())).contains("Too many connection tests");
        VaultView before = view();
        MvcResult save = mvc.perform(post("/settings/jenkins").session(first).with(csrf()).param("url", fakeJenkinsUrl())
                .param("username", "u").param("apiToken", JENKINS_TOKEN).param("allowPlainHttp", "true")
                .param("revision", Long.toString(before.revision())).param("masterPassword", PASSWORD)).andReturn();
        assertThat(save.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(save)).contains("Too many connection tests");
        assertThat(view()).isEqualTo(before);
        // the limiter recovers after the window
        jenkinsController.testLimiter.clock(Clock.offset(Clock.systemUTC(), Duration.ofSeconds(61)));
        try {
            MvcResult later = mvc.perform(connectionTest(first)).andReturn();
            assertThat(body(later)).doesNotContain("Too many connection tests").contains("Connection test succeeded.");
        } finally {
            jenkinsController.testLimiter.clock(Clock.systemUTC());
            jenkinsController.testLimiter.reset();
        }
    }

    private static MockHttpServletRequestBuilder connectionTest(MockHttpSession session) {
        return post("/settings/jenkins/test").session(session).with(csrf()).param("url", fakeJenkinsUrl()).param("username", "u")
                .param("apiToken", JENKINS_TOKEN).param("allowPlainHttp", "true");
    }

    // ------------------------------------------------------------------ F4: journal loss shown on History

    @Test
    void historyShowsDroppedAndEvictedRecordCounts() throws Exception {
        MockHttpSession admin = adminSession();
        assertThat(page(admin, "/history")).doesNotContain("journal-loss");
        setStats(7, 2, 5, 1);
        try {
            assertThat(journalQueries.lossStats().dropped()).isEqualTo(7);
            String html = page(admin, "/history");
            assertThat(html).contains("id=\"journal-loss\"").contains("7 records were dropped")
                    .contains("5 evicted early by the size limit");
            // the notice is part of the HTMX-swapped results, so filtering keeps it
            assertThat(page(admin, "/history?operation=x")).contains("id=\"journal-loss\"");
            assertCspClean(html, "/history");
        } finally {
            setStats(0, 0, 0, 0);
        }
        assertThat(page(admin, "/history")).doesNotContain("journal-loss");
    }

    private void setStats(long dropped, long droppedImportant, long evicted, long evictedImportant) throws Exception {
        // the journal's own directory: the test property contains ${random.uuid}, which every @Value resolves anew
        Path db = ((Path) ReflectionTestUtils.getField(journalQueries, "dataDir")).toAbsolutePath().resolve("journal.db");
        journalQueries.lossStats(); // opens (and creates) the journal if it was not open yet
        assertThat(db).isRegularFile();
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement st = c.createStatement()) {
            st.execute("PRAGMA busy_timeout = 5000");
            st.executeUpdate("UPDATE journal_stats SET dropped = " + dropped + ", dropped_important = " + droppedImportant
                    + ", evicted = " + evicted + ", evicted_important = " + evictedImportant + " WHERE id = 1");
        }
    }

    // ------------------------------------------------------------------ Jenkins token kind, exclusion help

    @Test
    void aShortJenkinsTokenIsAFieldErrorOnTokenAndTheScreensExplainTheRules() throws Exception {
        MockHttpSession admin = adminSession();
        assertThat(page(admin, "/settings/jenkins")).contains("id=\"token-kind-hint\"")
                .contains("Store a Jenkins API token (20+ characters), never the account password.");
        String jobs = page(admin, "/agent/access");
        assertThat(jobs).contains("id=\"rule-exclusion-note\"").contains("<code>a/secret/**</code>")
                .contains("Folders and multibranch projects are never triggered or stopped");

        VaultView before = view();
        String shortToken = "account-pass-12"; // looks like a password: too short
        MvcResult r = mvc.perform(post("/settings/jenkins").session(admin).with(csrf()).param("url", "http://127.0.0.1:18093/")
                .param("username", "u").param("apiToken", shortToken).param("allowPlainHttp", "true")
                .param("revision", Long.toString(before.revision())).param("masterPassword", PASSWORD)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(400);
        String html = body(r);
        assertThat(html).contains("too short").contains("never the account password").doesNotContain(shortToken);
        assertThat(html).containsPattern("id=\"apiToken\"[^>]*is-invalid|is-invalid[^>]*id=\"apiToken\"");
        assertThat(view()).isEqualTo(before);
    }
}
