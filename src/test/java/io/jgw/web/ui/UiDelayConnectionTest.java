package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.batch.Actor;
import io.jgw.batch.BatchLauncher;
import io.jgw.batch.BatchStatus;
import io.jgw.batch.BatchStore;
import io.jgw.batch.Confirmation;
import io.jgw.batch.LaunchPlan;
import io.jgw.batch.LaunchService;
import io.jgw.batch.RunRecord;
import io.jgw.batch.RunStatus;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.ParamDefinition;
import io.jgw.core.ParamKind;
import io.jgw.history.JournalFilter;
import io.jgw.history.JournalQueryService;
import io.jgw.history.JournalRow;
import io.jgw.jenkins.FakeJenkins;
import io.jgw.vault.JenkinsConnectionUpdate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;

/**
 * Decision H21 with the whole application: saving the Jenkins connection on Settings, Jenkins connection with another
 * URL or another user name ends the waiting runs of a batch with a delay at once, and nothing is posted to the new
 * Jenkins; a new API token alone is the same Jenkins and keeps them waiting. The Settings page says so next to the
 * fields, and the journal has the launch record at once and one record for the runs ended by the change (H22).
 */
class UiDelayConnectionTest extends UiTestBase {

    private static final String APP = "delay/app";
    private static final String APP_PATH = "/job/delay/job/app";
    private static final String APP_DEF = """
            {"_class":"hudson.model.FreeStyleProject","fullName":"delay/app","name":"app","buildable":true,
             "property":[{"_class":"hudson.model.ParametersDefinitionProperty","parameterDefinitions":[
              {"_class":"hudson.model.StringParameterDefinition","name":"BRANCH",
               "defaultParameterValue":{"value":"main"}}]}]}""";
    private static final List<ParamDefinition> APP_DEFS = List.of(new ParamDefinition("BRANCH", ParamKind.STRING,
            "main", null, null));
    private static final String CHANGED = "Not sent: the Jenkins connection was changed.";

    @Autowired
    BatchStore store;
    @Autowired
    BatchLauncher launcher;
    @Autowired
    LaunchService launches;
    @Autowired
    JournalQueryService journal;

    private FakeJenkins first;
    private FakeJenkins second;
    private MockHttpSession admin;
    private final List<Long> launched = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        first = jenkins(4242);
        second = jenkins(4343);
        admin = adminSession();
        connect(first.baseUrl() + "/", "gateway-test");
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            ensureUnlocked();
            for (long n : launched) {
                for (RunRecord r : store.runs(n)) {
                    if (r.status() == RunStatus.PENDING) {
                        store.updateRun(r.update().status(RunStatus.CANCELLED).finished(Instant.now()).build());
                    }
                }
                store.finishBatch(n, BatchStatus.ABORTED, Instant.now());
            }
            connect(fakeJenkinsUrl(), "gateway-test");
        } finally {
            first.close();
            second.close();
        }
    }

    private static FakeJenkins jenkins(long queueId) throws Exception {
        return FakeJenkins.http().json("/whoAmI/api/json", "{\"name\":\"gateway-test\",\"authenticated\":true}")
                .json(APP_PATH + "/api/json", APP_DEF).queueOnPost(APP_PATH + "/buildWithParameters", queueId);
    }

    private void connect(String url, String username) {
        vault.updateJenkinsConnection(PASSWORD.toCharArray(), revision(),
                new JenkinsConnectionUpdate(url, username, JENKINS_TOKEN.toCharArray(), null, true));
    }

    /** Saves the connection through the Settings form (connection test, master password, revision). */
    private void save(String url, String username, String token) throws Exception {
        MvcResult r = mvc.perform(post("/settings/jenkins").session(admin).with(csrf()).param("url", url)
                .param("username", username).param("apiToken", token).param("allowPlainHttp", "true")
                .param("revision", Long.toString(revision())).param("masterPassword", PASSWORD)).andReturn();
        assertThat(r.getResponse().getStatus()).as(body(r)).isEqualTo(302);
    }

    /** A batch of three runs of {@value #APP} with a delay of an hour, launched as from the admin UI. */
    private long launchDelayed() throws Exception {
        List<LaunchPlan.Run> runs = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            runs.add(new LaunchPlan.Run(JobName.parse(APP), JobKind.FREESTYLE, Map.of("BRANCH", "b" + i), APP_DEFS,
                    null));
        }
        long n = launches.launchFromUi(new LaunchPlan("", runs, null, null, null, null, 3600),
                new Actor.Ui(Confirmation.PASSWORD));
        launched.add(n);
        long deadline = System.currentTimeMillis() + 10_000;
        while (launcher.nextSendAt(n).isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
        assertThat(launcher.nextSendAt(n)).as("the chain sleeps until run 2").isPresent();
        assertThat(triggers(first)).hasSize(1);
        return n;
    }

    private static List<FakeJenkins.Recorded> triggers(FakeJenkins j) {
        return j.requests("POST").stream().filter(x -> x.path().endsWith("/buildWithParameters")).toList();
    }

    private Map<Integer, RunRecord> runs(long n) {
        Map<Integer, RunRecord> m = new TreeMap<>();
        store.runs(n).forEach(r -> m.put(r.position(), r));
        return m;
    }

    private void awaitChainEnd(long n) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (launcher.launching(n) && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
        assertThat(launcher.launching(n)).as("the chain of #" + n + " ended").isFalse();
    }

    private void assertEndedByTheChange(long n) {
        Map<Integer, RunRecord> r = runs(n);
        assertThat(r.get(1).status()).isEqualTo(RunStatus.QUEUED);
        for (int p : List.of(2, 3)) {
            assertThat(r.get(p).status()).as("run " + p).isEqualTo(RunStatus.ERROR);
            assertThat(r.get(p).reason()).as("run " + p).isEqualTo(CHANGED);
            assertThat(r.get(p).sent()).as("run " + p).isFalse();
        }
    }

    @Test
    void anotherUrlEndsTheWaitingRunsAndNothingGoesToTheNewJenkins() throws Exception {
        long n = launchDelayed();
        save(second.baseUrl() + "/", "gateway-test", JENKINS_TOKEN);
        awaitChainEnd(n);
        assertEndedByTheChange(n);
        assertThat(triggers(first)).as("run 1 only").hasSize(1);
        assertThat(second.requests("POST")).as("nothing posted to the new Jenkins").isEmpty();
        String page = page(admin, "/batches/" + n);
        assertThat(page).contains(CHANGED);
    }

    @Test
    void anotherUserNameEndsTheWaitingRuns() throws Exception {
        long n = launchDelayed();
        save(first.baseUrl() + "/", "other-user", JENKINS_TOKEN);
        awaitChainEnd(n);
        assertEndedByTheChange(n);
        assertThat(triggers(first)).hasSize(1);
    }

    @Test
    void aNewTokenAloneKeepsTheWaitingRuns() throws Exception {
        long n = launchDelayed();
        save(first.baseUrl() + "/", "gateway-test", "99aabbccddeeff00112233445566778800");
        Thread.sleep(300);
        assertThat(launcher.nextSendAt(n)).as("still sleeping until run 2").isPresent();
        assertThat(runs(n).get(2).status()).isEqualTo(RunStatus.PENDING);
        assertThat(runs(n).get(3).status()).isEqualTo(RunStatus.PENDING);
        assertThat(triggers(first)).hasSize(1);
    }

    /** Rows of the journal for batch {@code n} with {@code operation}, waiting up to 10 s for {@code count} of them. */
    private List<JournalRow> journalRows(long n, String operation, int count) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        List<JournalRow> rows;
        do {
            rows = journal.search(JournalFilter.all().withBatch(n).withOperation(operation), 50, 0).rows();
            if (rows.size() >= count) {
                return rows;
            }
            Thread.sleep(25);
        } while (System.currentTimeMillis() < deadline);
        return rows;
    }

    /** The Settings page says that another URL or user name ends the waiting runs, and how many batches send now. */
    @Test
    void theSettingsPageSaysThatAChangeEndsTheWaitingRuns() throws Exception {
        String before = page(admin, "/settings/jenkins");
        assertThat(before).contains("id=\"connection-change-hint\"")
                .contains("Saving another URL or user name ends the waiting")
                .doesNotContain("sending now.");
        assertCspClean(before, "/settings/jenkins");
        launchDelayed();
        String during = page(admin, "/settings/jenkins");
        assertThat(during).contains("id=\"connection-change-hint\"").contains("1 batch with a delay is sending now.");
        assertCspClean(during, "/settings/jenkins");
    }

    /**
     * The launch of a batch with a delay is journaled as soon as its first run was handled (not when the chain ends),
     * with the waiting runs marked; the runs ended by the change get one record, with the reason, attributed to the
     * administrator; the History page labels it and links to the batch.
     */
    @Test
    void theJournalHasTheLaunchAtOnceAndOneRecordForTheRunsEndedByTheChange() throws Exception {
        long n = launchDelayed();
        List<JournalRow> launch = journalRows(n, "batch.launch", 1);
        assertThat(launch).as("written while the chain sleeps").hasSize(1);
        String document = journal.details(launch.getFirst().id()).document();
        assertThat(document).contains("\"delaySeconds\":3600").contains("\"waitingRuns\":2")
                .contains("\"waiting\":true");
        assertThat(journalRows(n, "batch.run.send", 0)).as("run 1 is in the launch record").isEmpty();

        save(second.baseUrl() + "/", "gateway-test", JENKINS_TOKEN);
        awaitChainEnd(n);
        List<JournalRow> ended = journalRows(n, "batch.run.send", 1);
        assertThat(ended).hasSize(1);
        JournalRow row = ended.getFirst();
        assertThat(row.source()).isEqualTo("ui");
        assertThat(row.job()).isEqualTo("2 runs");
        assertThat(row.status()).isEqualTo("FORBIDDEN");
        assertThat(row.error()).isEqualTo(CHANGED);
        assertThat(row.requestId()).isNull();
        String sent = journal.details(row.id()).document();
        assertThat(sent).contains("\"continued\":true").contains("\"position\":2").contains("\"position\":3")
                .contains("\"job\":\"" + APP + "\"").doesNotContain("\"values\"").doesNotContain("b1");
        Thread.sleep(200);
        assertThat(journalRows(n, "batch.launch", 1)).as("no second launch record when the chain ends").hasSize(1);

        String history = page(admin, "/history?batch=" + n);
        assertThat(history).contains("batch.run.send").contains("Later run of a batch with a delay")
                .contains("href=\"/batches/" + n + "\"");
        assertThat(page(admin, "/history?operation=batch.run.send")).contains(CHANGED);
        assertCspClean(history, "/history");
    }
}
