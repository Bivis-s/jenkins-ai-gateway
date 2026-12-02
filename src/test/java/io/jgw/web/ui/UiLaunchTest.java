package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.batch.BatchRecord;
import io.jgw.batch.BatchStore;
import io.jgw.batch.RunRecord;
import io.jgw.core.Limits;
import io.jgw.history.JournalDetails;
import io.jgw.history.JournalFilter;
import io.jgw.history.JournalQueryService;
import io.jgw.history.JournalRow;
import io.jgw.jenkins.FakeJenkins;
import io.jgw.vault.JenkinsConnectionUpdate;
import io.jgw.vault.VaultView;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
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
 * Launching jobs from the UI (decisions H4-H6): the master password or the launch confirmation window is required
 * for every launch, the window never confirms a policy change and ends on End now, sign-out, lock and session
 * expiry; refused launches never reach Jenkins; the cart respects the batch limit; Jenkins text is escaped.
 */
class UiLaunchTest extends UiTestBase {

    private static final String APP = "launch/app";
    private static final String APP_PATH = "/job/launch/job/app";
    private static final String HOSTILE = "launch/<img_src=x>";
    private static final String HOSTILE_PATH = "/job/launch/job/%3Cimg_src%3Dx%3E";
    private static final Pattern FORM_KEY = Pattern.compile("name=\"formKey\" value=\"([0-9a-f]+)\"");

    private static final String APP_DEF = """
            {"_class":"hudson.model.FreeStyleProject","fullName":"launch/app","name":"app","buildable":true,
             "property":[{"_class":"hudson.model.ParametersDefinitionProperty","parameterDefinitions":[
              {"_class":"hudson.model.StringParameterDefinition","defaultParameterValue":{"value":"main"},"name":"BRANCH",
               "type":"StringParameterDefinition","description":"<script>alert(1)</script>"}]}]}""";
    private static final String HOSTILE_DEF = """
            {"_class":"hudson.model.FreeStyleProject","fullName":"launch/<img_src=x>","name":"<img_src=x>","buildable":true,
             "property":[{"_class":"hudson.model.ParametersDefinitionProperty","parameterDefinitions":[
              {"_class":"hudson.model.ChoiceParameterDefinition","name":"<b>TARGET</b>","type":"ChoiceParameterDefinition",
               "choices":["<i>dev</i>","prod\\"><svg>"]}]}]}""";

    @Autowired
    BatchStore store;
    @Autowired
    JournalQueryService journal;

    private FakeJenkins jenkins;
    private MockHttpSession admin;

    @BeforeEach
    void setUp() throws Exception {
        jenkins = FakeJenkins.http().json("/whoAmI/api/json", "{\"name\":\"gateway-test\",\"authenticated\":true}")
                .json(APP_PATH + "/api/json", APP_DEF).json(HOSTILE_PATH + "/api/json", HOSTILE_DEF)
                .queueOnPost(APP_PATH + "/buildWithParameters", 77).queueOnPost(HOSTILE_PATH + "/buildWithParameters", 78);
        admin = adminSession();
        connect(jenkins.baseUrl() + "/");
        setWindowAndMaxRuns(10, Limits.DEFAULT_MAX_BATCH_RUNS);
        store.clearCart();
    }

    @AfterEach
    void tearDown() {
        adminSessions.clock(Clock.systemUTC());
        try {
            ensureUnlocked();
            connect(fakeJenkinsUrl());
            store.clearCart();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            jenkins.close();
        }
    }

    private void connect(String url) {
        vault.updateJenkinsConnection(PASSWORD.toCharArray(), revision(),
                new JenkinsConnectionUpdate(url, "gateway-test", JENKINS_TOKEN.toCharArray(), null, true));
    }

    private void setWindowAndMaxRuns(int minutes, int maxRuns) {
        Limits l = view().limits();
        Limits changed = new Limits(l.connectTimeoutSeconds(), l.operationTimeoutSeconds(), l.triggersPerHour(),
                l.stopsPerHour(), l.maxConcurrentOperations(), l.maxConcurrentDownloads(), l.logChunkBytes(),
                l.logScanBytes(), l.artifactMaxBytes(), l.artifactDownloadTimeoutSeconds(), l.pageSize(), maxRuns,
                l.draftsPerToken(), l.archiveMaxBytes(), l.archiveDownloadTimeoutSeconds());
        vault.updateLimits(PASSWORD.toCharArray(), revision(), changed, minutes);
    }

    private static String flat(String html) {
        return html.replaceAll("\\s+", " ");
    }

    private String formKey(String job) throws Exception {
        String html = launchPage(job);
        Matcher m = FORM_KEY.matcher(html);
        assertThat(m.find()).as("form key on the launch page").isTrue();
        return m.group(1);
    }

    private String launchPage(String job) throws Exception {
        MvcResult r = mvc.perform(get("/launch").param("job", job).session(admin)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        return body(r);
    }

    private MockHttpServletRequestBuilder launchForm(String password) throws Exception {
        MockHttpServletRequestBuilder b = post("/launch").session(admin).with(csrf()).param("source", "job")
                .param("run", APP).param("formKey", formKey(APP)).param("name", "nightly")
                .param("v.j:" + APP + ":BRANCH", "release");
        return password == null ? b : b.param("masterPassword", password);
    }

    private long launchedBatch(MvcResult r) {
        assertThat(r.getResponse().getStatus()).as("launch redirects to the batch page").isEqualTo(303);
        String location = r.getResponse().getRedirectedUrl();
        assertThat(location).startsWith("/batches/");
        return Long.parseLong(location.substring("/batches/".length()));
    }

    private void awaitPosts(int count) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (jenkins.requests("POST").size() < count && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
        Thread.sleep(200); // nothing else may follow
        assertThat(jenkins.requests("POST")).hasSize(count);
    }

    private List<RunRecord> awaitQueued(long batch) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        List<RunRecord> runs;
        do {
            runs = store.runs(batch);
            if (!runs.isEmpty() && runs.stream().allMatch(r -> r.queueId() != null)) {
                return runs;
            }
            Thread.sleep(25);
        } while (System.currentTimeMillis() < deadline);
        return runs;
    }

    private Optional<JournalRow> journalRow(long batch) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        do {
            Optional<JournalRow> row = journal.search(JournalFilter.all().withBatch(batch), 50, 0).rows().stream()
                    .filter(r -> r.operation().equals("batch.launch")).findFirst();
            if (row.isPresent()) {
                return row;
            }
            Thread.sleep(25);
        } while (System.currentTimeMillis() < deadline);
        return Optional.empty();
    }

    // ------------------------------------------------------------------ confirmation

    @Test
    void launchWithoutPasswordOrWithAWrongOneSendsNothing() throws Exception {
        setWindowAndMaxRuns(0, Limits.DEFAULT_MAX_BATCH_RUNS);
        long before = store.search(new io.jgw.batch.BatchQuery(null, null, null), 500, 0).items().size();

        MockHttpServletRequestBuilder noneForm = launchForm(null);
        MockHttpServletRequestBuilder emptyForm = launchForm("");
        MockHttpServletRequestBuilder wrongForm = launchForm("not the password");
        jenkins.clearRequests(); // the forms were opened; from here on Jenkins must not be contacted at all
        MvcResult none = mvc.perform(noneForm).andReturn();
        assertThat(none.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(none)).as("the values are kept for the confirmation").contains("id=\"launch-confirm\"")
                .contains("value=\"release\"").contains("Enter the master password");
        MvcResult empty = mvc.perform(emptyForm).andReturn();
        assertThat(empty.getResponse().getStatus()).isEqualTo(400);
        MvcResult wrong = mvc.perform(wrongForm).andReturn();
        assertThat(wrong.getResponse().getStatus()).isEqualTo(403);
        assertThat(body(wrong)).doesNotContain("not the password");
        assertCspClean(body(wrong), "/launch");

        Thread.sleep(200);
        assertThat(jenkins.requests()).as("the job definition is not read before the confirmation")
                .noneMatch(x -> x.path().startsWith(APP_PATH + "/api/"));
        assertThat(jenkins.requests("POST")).isEmpty();
        assertThat(store.search(new io.jgw.batch.BatchQuery(null, null, null), 500, 0).items()).hasSize((int) before);
        assertThat(adminSessions.launchWindowLeft(admin)).as("a wrong password opens no window").isEmpty();
    }

    @Test
    void passwordLaunchSendsOnePostOpensTheWindowAndJournalsTheBatch() throws Exception {
        long n = launchedBatch(mvc.perform(launchForm(PASSWORD)).andReturn());
        awaitPosts(1);
        FakeJenkins.Recorded postRequest = jenkins.requests("POST").getFirst();
        assertThat(postRequest.path()).isEqualTo(APP_PATH + "/buildWithParameters");
        assertThat(new String(postRequest.body(), java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("BRANCH=release");

        List<RunRecord> runs = awaitQueued(n);
        assertThat(runs).singleElement().extracting(RunRecord::queueId).isEqualTo(77L);
        BatchRecord batch = store.batch(n).orElseThrow();
        assertThat(batch.name()).isEqualTo("nightly");
        assertThat(batch.confirmedBy()).isEqualTo("password");

        JournalRow row = journalRow(n).orElseThrow();
        assertThat(row.batch()).isEqualTo(n);
        assertThat(row.source()).isEqualTo("ui");
        assertThat(row.status()).isEqualTo("OK");
        JournalDetails d = journal.details(row.id());
        assertThat(d.document()).contains("\"confirmedBy\":\"password\"").contains("\"queueId\":77")
                .contains("release");
        assertThat(journal.search(JournalFilter.all().withSource("ui"), 100, 0).rows())
                .anyMatch(r -> r.operation().equals("admin.launch-window") && r.status().equals("OK"));

        assertThat(adminSessions.launchWindowLeft(admin)).isPresent();
        String home = flat(page(admin, "/"));
        assertThat(home).contains("id=\"launch-window\"").contains("Launches confirmed")
                .contains("min left").contains("End now")
                .as("the status and End now stay on one line: no separator is left dangling")
                .contains("class=\"d-flex align-items-center gap-1 text-light small text-nowrap\" id=\"launch-window\"");

        String batchPage = flat(page(admin, "/batches/" + n));
        assertThat(batchPage).contains("id=\"batch-runs\"").contains(APP).contains("/history?batch=" + n);
        assertCspClean(batchPage, "/batches/n");
        assertThat(mvc.perform(get("/batches/999999").session(admin)).andReturn().getResponse().getStatus()).isEqualTo(404);
        assertThat(flat(page(admin, "/history?batch=" + n))).contains("batch.launch").contains("href=\"/batches/" + n + "\"");
    }

    @Test
    void theWindowConfirmsLaunchesButNeverAPolicyChange() throws Exception {
        launchedBatch(mvc.perform(launchForm(PASSWORD)).andReturn());
        awaitPosts(1);
        assertThat(launchPage(APP)).contains("id=\"launch-window-note\"");

        long second = launchedBatch(mvc.perform(launchForm(null)).andReturn());
        awaitPosts(2);
        assertThat(store.batch(second).orElseThrow().confirmedBy()).isEqualTo("window");
        assertThat(journal.details(journalRow(second).orElseThrow().id()).document())
                .contains("\"confirmedBy\":\"window\"");

        // a policy change still needs the master password while the window is open
        var forms = policyFormsWithoutPassword();
        VaultView before = view();
        for (var form : forms.entrySet()) {
            MvcResult r = mvc.perform(form.getValue().apply(post(form.getKey()).session(admin).with(csrf())
                    .param("revision", Long.toString(before.revision())))).andReturn();
            assertThat(r.getResponse().getStatus()).as(form.getKey()).isNotIn(200, 302, 303);
        }
        assertThat(view()).isEqualTo(before);
        // and the API is still closed to the admin session
        assertThat(mvc.perform(get("/api/v1/help").session(admin)).andReturn().getResponse().getStatus()).isEqualTo(401);
    }

    private java.util.Map<String, java.util.function.Function<MockHttpServletRequestBuilder, MockHttpServletRequestBuilder>>
            policyFormsWithoutPassword() throws Exception {
        ensureFixtures();
        return policyForms();
    }

    @Test
    void endNowEndsTheWindow() throws Exception {
        launchedBatch(mvc.perform(launchForm(PASSWORD)).andReturn());
        awaitPosts(1);
        MvcResult end = mvc.perform(post("/launch-window/end").session(admin).with(csrf())).andReturn();
        assertThat(end.getResponse().getStatus()).isEqualTo(302);
        assertThat(adminSessions.launchWindowLeft(admin)).isEmpty();
        assertThat(mvc.perform(launchForm(null)).andReturn().getResponse().getStatus()).isEqualTo(400);
        assertThat(flat(page(admin, "/"))).doesNotContain("id=\"launch-window\"");
        Thread.sleep(200);
        assertThat(jenkins.requests("POST")).hasSize(1);
    }

    @Test
    void signOutLockAndExpiryEndTheWindow() throws Exception {
        launchedBatch(mvc.perform(launchForm(PASSWORD)).andReturn());
        awaitPosts(1);
        mvc.perform(post("/logout").session(admin).with(csrf())).andReturn();
        assertThat(adminSessions.launchWindowLeft(admin)).isEmpty();

        admin = adminSession();
        launchedBatch(mvc.perform(launchForm(PASSWORD)).andReturn());
        awaitPosts(2);
        mvc.perform(post("/lock").session(admin).with(csrf())).andReturn();
        assertThat(adminSessions.launchWindowLeft(admin)).isEmpty();

        admin = adminSession();
        launchedBatch(mvc.perform(launchForm(PASSWORD)).andReturn());
        awaitPosts(3);
        assertThat(adminSessions.launchWindowLeft(admin)).isPresent();
        adminSessions.clock(Clock.offset(Clock.systemUTC(), Duration.ofMinutes(11)));
        assertThat(adminSessions.launchWindowLeft(admin)).as("the window runs out on its own").isEmpty();
        adminSessions.clock(Clock.systemUTC());
        assertThat(adminSessions.launchWindowLeft(admin)).as("an elapsed window never comes back").isEmpty();

        launchedBatch(mvc.perform(launchForm(PASSWORD)).andReturn());
        awaitPosts(4);
        MockHttpServletRequestBuilder afterExpiry = launchForm(null);
        adminSessions.clock(Clock.offset(Clock.systemUTC(), AdminSessions.MAX_ADMIN_LIFETIME.plusSeconds(1)));
        MvcResult expired = mvc.perform(afterExpiry).andReturn();
        assertThat(expired.getResponse().getStatus()).isEqualTo(302);
        assertThat(expired.getResponse().getRedirectedUrl()).contains("/unlock");
        adminSessions.clock(Clock.systemUTC());
        Thread.sleep(200);
        assertThat(jenkins.requests("POST")).hasSize(4);
        List<String> ends = journal.search(JournalFilter.all().withSource("ui"), 500, 0).rows().stream()
                .filter(r -> r.operation().equals("admin.launch-window")).map(JournalRow::status).toList();
        assertThat(ends).isNotEmpty();
    }

    @Test
    void launchesNeedASessionAndACsrfTokenNeverABearerToken() throws Exception {
        String key = formKey(APP);
        MvcResult noCsrf = mvc.perform(post("/launch").session(admin).param("source", "job").param("run", APP)
                .param("formKey", key).param("masterPassword", PASSWORD)).andReturn();
        assertThat(noCsrf.getResponse().getStatus()).isEqualTo(403);
        MvcResult bearer = mvc.perform(post("/launch").with(csrf()).header("Authorization", "Bearer jgw_" + "0".repeat(43))
                .param("source", "job").param("run", APP).param("formKey", key).param("masterPassword", PASSWORD))
                .andReturn();
        assertThat(bearer.getResponse().getStatus()).isEqualTo(302);
        assertThat(bearer.getResponse().getRedirectedUrl()).contains("/unlock");
        Thread.sleep(200);
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void aChangedFormIsRefusedAndNothingIsLaunched() throws Exception {
        MvcResult r = mvc.perform(post("/launch").session(admin).with(csrf()).param("source", "job").param("run", APP)
                .param("formKey", "00").param("v.j:" + APP + ":BRANCH", "x").param("masterPassword", PASSWORD)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(409);
        MvcResult tooLong = mvc.perform(launchForm(PASSWORD).param("v.j:" + APP + ":BRANCH",
                "x".repeat(Limits.TRIGGER_PARAMETER_MAX_LENGTH + 1))).andReturn();
        assertThat(tooLong.getResponse().getStatus()).isEqualTo(400);
        Thread.sleep(200);
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    // ------------------------------------------------------------------ escaping, cart

    @Test
    void jenkinsTextOnTheLaunchFormIsEscaped() throws Exception {
        String html = launchPage(HOSTILE);
        assertThat(html).doesNotContain("<img_src=x>").doesNotContain("<b>TARGET</b>").doesNotContain("<i>dev</i>")
                .doesNotContain("<svg>").contains("&lt;b&gt;TARGET&lt;/b&gt;");
        assertCspClean(html, "/launch hostile");
        String app = launchPage(APP);
        assertThat(app).doesNotContain("<script>alert(1)</script>").contains("&lt;script&gt;");
        assertCspClean(app, "/launch");
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void theJobSectionsHaveTheirOwnHeadingWithOrWithoutSharedParameters() throws Exception {
        String heading = "<h2 class=\"h5\" id=\"job-parameters\">Parameters of each job</h2>";
        String single = flat(launchPage(APP));
        assertCspClean(single, "/launch");
        assertThat(single).as("one run: no shared parameters, the job section still has a heading")
                .doesNotContain("id=\"shared-parameters\"").contains(heading);
        assertThat(single.indexOf(heading)).isLessThan(single.indexOf("launch-section"));

        for (int i = 0; i < 2; i++) {
            mvc.perform(post("/cart/add").session(admin).with(csrf()).param("job", APP)).andReturn();
        }
        String cart = flat(page(admin, "/launch?cart=true"));
        assertThat(cart).contains("<h2 class=\"h5\">Shared parameters</h2>").contains(heading);
        assertThat(cart.indexOf(heading)).as("below the shared parameters, above the job sections")
                .isGreaterThan(cart.indexOf("id=\"shared-parameters\"")).isLessThan(cart.indexOf("launch-section"));
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void theCartRespectsTheBatchLimitAndLaunchesAllItsRuns() throws Exception {
        setWindowAndMaxRuns(10, 2);
        for (int i = 0; i < 3; i++) {
            MvcResult r = mvc.perform(post("/cart/add").session(admin).with(csrf()).param("job", APP)).andReturn();
            assertThat(r.getResponse().getStatus()).isEqualTo(303);
            if (i == 2) {
                assertThat((String) r.getFlashMap().get("warning")).contains("at most 2 runs");
            }
        }
        assertThat(store.cart()).hasSize(2);
        MvcResult missing = mvc.perform(post("/cart/add").session(admin).with(csrf()).param("job", "launch/none")).andReturn();
        assertThat((String) missing.getFlashMap().get("warning")).startsWith("Not added");

        String home = flat(page(admin, "/"));
        assertThat(home).contains("Batch (2)");
        String launch = flat(page(admin, "/launch?cart=true"));
        assertThat(launch).contains("2 runs").contains("2 identical runs of launch/app");
        assertThat(launch).as("two runs of one job share their parameters").contains("id=\"shared-parameters\"")
                .contains("used by " + APP + " ×2").contains("name=\"v.s:BRANCH\"")
                .doesNotContain("name=\"v.j:" + APP + ":BRANCH\"");
        Matcher m = FORM_KEY.matcher(launch);
        assertThat(m.find()).isTrue();
        // the note is computed from the values each time the form is rendered (not live while typing): a form
        // rendered again with a per-run value that makes the runs differ no longer shows it (an invalid delay
        // re-renders the form with the posted values; nothing is launched)
        String same = flat(body(mvc.perform(post("/launch").session(admin).with(csrf()).param("source", "cart")
                .param("run", APP, APP).param("formKey", m.group(1)).param("v.s:BRANCH", "main")
                .param("delay", "true").param("delaySeconds", "0").param("masterPassword", PASSWORD)).andReturn()));
        assertThat(same).contains("Nothing was launched").contains("2 identical runs of launch/app");
        String differ = flat(body(mvc.perform(post("/launch").session(admin).with(csrf()).param("source", "cart")
                .param("run", APP, APP).param("formKey", m.group(1)).param("v.s:BRANCH", "main")
                .param("o.2.s:BRANCH", "other").param("delay", "true").param("delaySeconds", "0")
                .param("masterPassword", PASSWORD)).andReturn()));
        assertThat(differ).contains("Nothing was launched").doesNotContain("identical runs");
        assertThat(jenkins.requests("POST")).isEmpty();
        MvcResult r = mvc.perform(post("/launch").session(admin).with(csrf()).param("source", "cart")
                .param("run", APP, APP).param("formKey", m.group(1)).param("v.s:BRANCH", "main")
                .param("masterPassword", PASSWORD)).andReturn();
        long n = launchedBatch(r);
        awaitPosts(2);
        assertThat(store.runs(n)).hasSize(2);
        assertThat(store.cart()).as("a launched cart is emptied").isEmpty();
    }
}
