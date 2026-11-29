package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.batch.BatchLauncher;
import io.jgw.batch.BatchQuery;
import io.jgw.batch.BatchRecord;
import io.jgw.batch.BatchStatus;
import io.jgw.batch.BatchStore;
import io.jgw.batch.DelayDefaults;
import io.jgw.batch.DelayedSending;
import io.jgw.batch.NewBatch;
import io.jgw.batch.NewRun;
import io.jgw.batch.NewTemplate;
import io.jgw.batch.RunRecord;
import io.jgw.batch.RunStatus;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.ParamDefinition;
import io.jgw.core.ParamKind;
import io.jgw.jenkins.FakeJenkins;
import io.jgw.vault.JenkinsConnectionUpdate;
import io.jgw.vault.VaultStatus;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
 * "Delay between runs" in the admin UI: the launch form's control in every mode (default from the threshold of
 * Settings, Batches, the draft's stored delay, no inheritance for reruns and templates, the posted state kept on every
 * re-render), its server-side validation (nothing stored or sent for an invalid value), the same control on the
 * one-click paths (Launch once of a draft: opens with the agent's delay, else by the threshold; the rerun confirmation:
 * by the threshold, never the source batch's delay; the administrator's choice is the one launched), and the batch
 * page's waiting texts.
 */
class UiDelayTest extends UiTestBase {

    private static final String APP = "delay/app";
    private static final String APP_PATH = "/job/delay/job/app";
    private static final String APP_DEF = """
            {"_class":"hudson.model.FreeStyleProject","fullName":"delay/app","name":"app","buildable":true,
             "property":[{"_class":"hudson.model.ParametersDefinitionProperty","parameterDefinitions":[
              {"_class":"hudson.model.StringParameterDefinition","name":"BRANCH",
               "defaultParameterValue":{"value":"main"}}]}]}""";
    private static final List<ParamDefinition> APP_DEFS = List.of(new ParamDefinition("BRANCH", ParamKind.STRING,
            "main", null, null));
    private static final Pattern INPUT = Pattern.compile("<input[^>]*>");
    private static final Pattern NAME = Pattern.compile("\\bname=\"([^\"]*)\"");
    private static final Pattern VALUE = Pattern.compile("\\bvalue=\"([^\"]*)\"");
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    BatchStore store;
    @Autowired
    BatchLauncher launcher;
    @Autowired
    BatchesController batches;

    private FakeJenkins jenkins;
    private MockHttpSession admin;
    private final List<Long> inserted = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        jenkins = FakeJenkins.http().json("/whoAmI/api/json", "{\"name\":\"gateway-test\",\"authenticated\":true}")
                .json(APP_PATH + "/api/json", APP_DEF).queueOnPost(APP_PATH + "/buildWithParameters", 4242);
        admin = adminSession();
        connect(jenkins.baseUrl() + "/");
        vault.updateLimits(PASSWORD.toCharArray(), revision(), view().limits(), 0);
        store.clearCart();
        defaults(DelayDefaults.DEFAULT);
    }

    @AfterEach
    void tearDown() throws Exception {
        batches.clock(Clock.systemUTC());
        try {
            ensureUnlocked();
            // batches inserted with waiting runs must not be continued by a later unlock
            for (long n : inserted) {
                for (RunRecord r : store.runs(n)) {
                    if (r.status() == RunStatus.PENDING) {
                        store.updateRun(r.update().status(RunStatus.CANCELLED).finished(Instant.now()).build());
                    }
                }
                store.finishBatch(n, BatchStatus.ABORTED, Instant.now());
            }
            defaults(DelayDefaults.DEFAULT);
            store.clearCart();
            connect(fakeJenkinsUrl());
        } finally {
            jenkins.close();
        }
    }

    private void connect(String url) {
        vault.updateJenkinsConnection(PASSWORD.toCharArray(), revision(),
                new JenkinsConnectionUpdate(url, "gateway-test", JENKINS_TOKEN.toCharArray(), null, true));
    }

    private void defaults(DelayDefaults d) {
        store.saveBatchSettings(BatchStore.DEFAULT_POLL_INTERVAL_SECONDS, d);
    }

    // ------------------------------------------------------------------------------- helpers

    private static String flat(String html) {
        return html.replaceAll("\\s+", " ");
    }

    private static String tag(String html, String id) {
        Matcher m = Pattern.compile("<input[^>]*\\bid=\"" + id + "\"[^>]*>").matcher(html);
        assertThat(m.find()).as("input " + id).isTrue();
        return m.group();
    }

    private static boolean ticked(String html) {
        return tag(html, "delay-on").contains("checked");
    }

    private static String seconds(String html) {
        Matcher m = VALUE.matcher(tag(html, "delay-seconds"));
        assertThat(m.find()).isTrue();
        return m.group(1);
    }

    private static void assertDelayControl(String html, boolean ticked, String seconds) {
        assertThat(ticked(html)).as("Delay between runs ticked").isEqualTo(ticked);
        assertThat(seconds(html)).as("delay seconds").isEqualTo(seconds);
    }

    /** The launch form's own fields (hidden inputs and text values), without the delay control and the password. */
    private static Map<String, List<String>> formFields(String html) {
        int start = html.indexOf("id=\"launch-form\"");
        assertThat(start).as("launch form").isPositive();
        String form = html.substring(start, html.indexOf("</form>", start));
        Map<String, List<String>> out = new LinkedHashMap<>();
        Matcher inputs = INPUT.matcher(form);
        while (inputs.find()) {
            String t = inputs.group();
            Matcher n = NAME.matcher(t);
            Matcher v = VALUE.matcher(t);
            if (!n.find() || t.contains("type=\"checkbox\"")) {
                continue;
            }
            String name = n.group(1);
            if (name.equals("delaySeconds") || name.equals("masterPassword") || name.equals("_csrf")) {
                continue;
            }
            out.computeIfAbsent(name, k -> new ArrayList<>()).add(v.find() ? v.group(1).replace("&amp;", "&") : "");
        }
        return out;
    }

    /** A POST of the form shown in {@code html} with the master password and the given delay control. */
    private MockHttpServletRequestBuilder submit(String html, Boolean tick, String delaySeconds) {
        MockHttpServletRequestBuilder b = post("/launch").session(admin).with(csrf()).param("masterPassword", PASSWORD);
        formFields(html).forEach((k, vs) -> b.param(k, vs.toArray(String[]::new)));
        if (Boolean.TRUE.equals(tick)) {
            b.param("delay", "true");
        }
        if (delaySeconds != null) {
            b.param("delaySeconds", delaySeconds);
        }
        return b;
    }

    private long launched(MvcResult r) throws Exception {
        assertThat(r.getResponse().getStatus()).as(body(r)).isEqualTo(303);
        String location = r.getResponse().getRedirectedUrl();
        assertThat(location).startsWith("/batches/");
        return Long.parseLong(location.substring("/batches/".length()));
    }

    private int batchCount() {
        return store.search(new BatchQuery(null, null, null), 500, 0).items().size();
    }

    private List<FakeJenkins.Recorded> triggers() {
        return jenkins.requests("POST").stream().filter(x -> x.path().endsWith("/buildWithParameters")).toList();
    }

    private void awaitTriggers(int count) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (triggers().size() < count && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
        Thread.sleep(200);
        assertThat(triggers()).hasSize(count);
    }

    private void awaitChainEnd(long batch) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (launcher.launching(batch) && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
        assertThat(launcher.launching(batch)).as("the launch of #" + batch + " ended").isFalse();
    }

    private void cart(int runs) throws Exception {
        store.clearCart();
        for (int i = 0; i < runs; i++) {
            mvc.perform(post("/cart/add").session(admin).with(csrf()).param("job", APP)).andReturn();
        }
        assertThat(store.cart()).hasSize(runs);
    }

    private NewRun appRun(String branch) {
        return new NewRun(JobName.parse(APP), JobKind.FREESTYLE, Map.of("BRANCH", branch), APP_DEFS);
    }

    private long draft(Integer delay, int runs) {
        List<NewRun> list = new ArrayList<>();
        for (int i = 0; i < runs; i++) {
            list.add(appRun("agent"));
        }
        return store.insertBatch(new NewBatch("agent draft", "agent:ci-bot", "tok-delay-" + SEQ.incrementAndGet(),
                BatchStatus.DRAFT, Instant.now(), null, null, null, null, null, null, delay), list);
    }

    /** A finished batch of {@value #APP} with one successful run, launched with {@code delay}. */
    private long finished(Integer delay) {
        return finished(delay, RunStatus.SUCCESS);
    }

    /** A finished batch of {@value #APP} launched with {@code delay}, one run per status, in order. */
    private long finished(Integer delay, RunStatus... statuses) {
        Instant t = Instant.now().minusSeconds(600);
        List<NewRun> list = new ArrayList<>();
        for (RunStatus ignored : statuses) {
            list.add(appRun("release"));
        }
        long n = store.insertBatch(new NewBatch("source", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING, t, t, null,
                null, null, null, "password", delay), list);
        boolean failed = false;
        for (int i = 0; i < statuses.length; i++) {
            int position = i + 1;
            assertThat(store.markSending(n, position, t)).isTrue();
            RunRecord r = store.runs(n).get(i);
            store.updateRun(r.update().status(RunStatus.QUEUED).queueId(9000L + n * 100 + position).build());
            r = store.runs(n).get(i);
            store.updateRun(r.update().status(statuses[i]).finished(t.plusSeconds(60)).build());
            failed |= statuses[i].failed();
        }
        store.finishBatch(n, failed ? BatchStatus.FAILED : BatchStatus.SUCCESS, t.plusSeconds(120));
        return n;
    }

    /** A POST of the rerun confirmation of {@code source} (scope all) with the given delay control. */
    private MockHttpServletRequestBuilder rerun(long source, String password, Boolean tick, String delaySeconds) {
        MockHttpServletRequestBuilder b = post("/batches/" + source + "/rerun").session(admin).with(csrf())
                .param("scope", "all");
        if (password != null) {
            b.param("masterPassword", password);
        }
        if (Boolean.TRUE.equals(tick)) {
            b.param("delay", "true");
        }
        if (delaySeconds != null) {
            b.param("delaySeconds", delaySeconds);
        }
        return b;
    }

    /** A POST of "Launch once" of draft {@code d} with the given delay control. */
    private MockHttpServletRequestBuilder launchOnce(long d, String password, Boolean tick, String delaySeconds) {
        MockHttpServletRequestBuilder b = post("/batches/" + d + "/launch").session(admin).with(csrf());
        if (password != null) {
            b.param("masterPassword", password);
        }
        if (Boolean.TRUE.equals(tick)) {
            b.param("delay", "true");
        }
        if (delaySeconds != null) {
            b.param("delaySeconds", delaySeconds);
        }
        return b;
    }

    // ------------------------------------------------------------------------------- launch form: default state

    @Test
    void theBoxIsTickedFromTheThresholdOnWithTheDefaultDelay() throws Exception {
        String single = page(admin, "/launch?job=" + APP);
        assertCspClean(single, "/launch");
        assertDelayControl(single, false, "60");
        String f = flat(single);
        assertThat(f).contains("<label class=\"form-check-label\" for=\"delay-on\">Delay between runs</label>")
                .contains("<span class=\"small\">seconds</span>")
                .contains("Sends the runs one by one in batch order and waits this long after each run that was sent. "
                        + "There is no pause after a run that was not sent (skipped or refused).")
                .contains("min=\"1\" max=\"3600\"")
                .contains("<details class=\"help ms-4\" id=\"help-delay\">")
                .contains("aria-label=\"Help: delay between runs\"")
                .contains("more than 30 minutes late is not sent").contains("Ticked by default from <span>10</span> runs");
        assertLinksToSetting(admin, single, "/settings/batches", "delay-threshold");
        assertAnchorLinksResolve(admin, single);

        cart(9);
        assertDelayControl(page(admin, "/launch?cart=true"), false, "60");
        cart(10);
        assertDelayControl(page(admin, "/launch?cart=true"), true, "60");

        defaults(new DelayDefaults(3, 45));
        assertDelayControl(page(admin, "/launch?job=" + APP), false, "45");
        cart(2);
        assertDelayControl(page(admin, "/launch?cart=true"), false, "45");
        cart(3);
        String at = page(admin, "/launch?cart=true");
        assertDelayControl(at, true, "45");
        assertThat(flat(at)).contains("Ticked by default from <span>3</span> runs, with <span>45</span> seconds");
        cart(4);
        assertDelayControl(page(admin, "/launch?cart=true"), true, "45");
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void aRerunOrTemplateInheritsNoDelayAndADraftOpensWithTheAgentsDelay() throws Exception {
        long source = finished(30);
        String rerun = page(admin, "/launch?rerun=" + source + "&scope=all");
        assertCspClean(rerun, "/launch?rerun");
        assertDelayControl(rerun, false, "60");

        long template = store.insertTemplate(new NewTemplate("delay tpl " + SEQ.incrementAndGet(), null,
                List.of(JobName.parse(APP), JobName.parse(APP), JobName.parse(APP)), null, null, Instant.now()));
        defaults(new DelayDefaults(3, 45));
        assertDelayControl(page(admin, "/launch?template=" + template), true, "45");
        defaults(new DelayDefaults(4, 45));
        assertDelayControl(page(admin, "/launch?template=" + template), false, "45");

        long d = draft(120, 1);
        String draft = page(admin, "/launch?draft=" + d);
        assertCspClean(draft, "/launch?draft");
        assertDelayControl(draft, true, "120");
        assertThat(flat(draft)).contains("id=\"delay-agent\">Delay between runs requested by the agent: 120s.");
        long plain = draft(null, 1);
        String noDelay = page(admin, "/launch?draft=" + plain);
        assertDelayControl(noDelay, false, "45");
        assertThat(noDelay).doesNotContain("id=\"delay-agent\"");
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    // ------------------------------------------------------------------------------- launch form: server side

    @Test
    void anUntickedBoxLaunchesWithoutDelayWhateverTheFieldHolds() throws Exception {
        String form = page(admin, "/launch?job=" + APP);
        long n = launched(mvc.perform(submit(form, false, "not a number")).andReturn());
        awaitTriggers(1);
        assertThat(store.batch(n).orElseThrow().delaySeconds()).isNull();
        long m = launched(mvc.perform(submit(form, false, null)).andReturn());
        awaitTriggers(2);
        assertThat(store.batch(m).orElseThrow().delaySeconds()).isNull();
    }

    @Test
    void aTickedBoxWithAnInvalidValueStoresAndSendsNothing() throws Exception {
        String form = page(admin, "/launch?job=" + APP);
        int before = batchCount();
        jenkins.clearRequests();
        for (String bad : new String[] {"0", "3601", "", "abc", "1.5", "-1", "1e3"}) {
            MvcResult r = mvc.perform(submit(form, true, bad)).andReturn();
            assertThat(r.getResponse().getStatus()).as(bad).isEqualTo(400);
            String html = body(r);
            assertCspClean(html, "/launch rejected");
            assertThat(tag(html, "delay-seconds")).as(bad).contains("is-invalid");
            assertThat(flat(html)).contains("Nothing was launched: Enter a whole number of seconds from 1 to 3600 for "
                    + "the delay between runs, or untick it.");
            assertDelayControl(html, true, bad);
        }
        MvcResult missing = mvc.perform(submit(form, true, null)).andReturn();
        assertThat(missing.getResponse().getStatus()).as("ticked without the field").isEqualTo(400);
        Thread.sleep(200);
        assertThat(batchCount()).as("nothing stored").isEqualTo(before);
        assertThat(jenkins.requests("POST")).as("nothing sent to Jenkins").isEmpty();
        assertThat(jenkins.requests()).as("Jenkins was only read (the job definition, to show the form again)")
                .allMatch(x -> x.method().equals("GET"));
    }

    @Test
    void aTickedValidDelayIsStoredInEveryModeOfTheForm() throws Exception {
        // plain job
        long plain = launched(mvc.perform(submit(page(admin, "/launch?job=" + APP), true, "7")).andReturn());
        awaitTriggers(1);
        assertThat(store.batch(plain).orElseThrow().delaySeconds()).isEqualTo(7);
        awaitChainEnd(plain);

        // cart: two runs, one second apart
        cart(2);
        long cart = launched(mvc.perform(submit(page(admin, "/launch?cart=true"), true, "1")).andReturn());
        awaitTriggers(3);
        assertThat(store.batch(cart).orElseThrow().delaySeconds()).isEqualTo(1);
        List<RunRecord> runs = store.runs(cart);
        assertThat(Duration.between(runs.get(0).sentAt(), runs.get(1).sentAt())).isGreaterThanOrEqualTo(Duration.ofSeconds(1));
        assertThat(store.cart()).as("a launched cart is emptied").isEmpty();
        awaitChainEnd(cart);

        // template
        long template = store.insertTemplate(new NewTemplate("delay one " + SEQ.incrementAndGet(), null,
                List.of(JobName.parse(APP)), null, null, Instant.now()));
        long fromTemplate = launched(mvc.perform(submit(page(admin, "/launch?template=" + template), true, "5"))
                .andReturn());
        awaitTriggers(4);
        BatchRecord t = store.batch(fromTemplate).orElseThrow();
        assertThat(t.delaySeconds()).isEqualTo(5);
        assertThat(t.templateId()).isEqualTo(template);
        awaitChainEnd(fromTemplate);

        // rerun with the form
        long source = finished(30);
        long rerun = launched(mvc.perform(submit(page(admin, "/launch?rerun=" + source + "&scope=all"), true, "9"))
                .andReturn());
        awaitTriggers(5);
        BatchRecord r = store.batch(rerun).orElseThrow();
        assertThat(r.delaySeconds()).isEqualTo(9);
        assertThat(r.rerunOf()).isEqualTo(source);
        awaitChainEnd(rerun);

        // draft: the value chosen on the form wins over the stored one, and unticked clears it
        long d1 = draft(120, 1);
        assertThat(launched(mvc.perform(submit(page(admin, "/launch?draft=" + d1), true, "4")).andReturn())).isEqualTo(d1);
        awaitTriggers(6);
        assertThat(store.batch(d1).orElseThrow().delaySeconds()).isEqualTo(4);
        awaitChainEnd(d1);
        long d2 = draft(120, 1);
        assertThat(launched(mvc.perform(submit(page(admin, "/launch?draft=" + d2), false, "120")).andReturn()))
                .isEqualTo(d2);
        awaitTriggers(7);
        BatchRecord cleared = store.batch(d2).orElseThrow();
        assertThat(cleared.isDraft()).isFalse();
        assertThat(cleared.delaySeconds()).isNull();
    }

    @Test
    void everyReRenderKeepsThePostedDelayState() throws Exception {
        defaults(new DelayDefaults(2, 45));
        cart(2);
        String form = page(admin, "/launch?cart=true");
        assertDelayControl(form, true, "45");

        // the jobs changed since the form was opened (409): the posted state, also an unticked one, wins
        MvcResult conflict = mvc.perform(submit(form, false, "17").param("formKey", "00")).andReturn();
        assertThat(conflict.getResponse().getStatus()).isEqualTo(409);
        assertDelayControl(body(conflict), false, "17");
        MvcResult conflictTicked = mvc.perform(submit(form, true, "18").param("formKey", "00")).andReturn();
        assertThat(conflictTicked.getResponse().getStatus()).isEqualTo(409);
        assertDelayControl(body(conflictTicked), true, "18");

        // invalid parameter values (400)
        MvcResult tooLong = mvc.perform(submit(form, true, "19").param("v.s:BRANCH", "x".repeat(5000))).andReturn();
        assertThat(tooLong.getResponse().getStatus()).isEqualTo(400);
        assertDelayControl(body(tooLong), true, "19");
        assertThat(tag(body(tooLong), "delay-seconds")).doesNotContain("is-invalid");

        // a missing password: the posted values, the delay included, are sent again unchanged
        MockHttpServletRequestBuilder noPassword = post("/launch").session(admin).with(csrf()).param("delay", "true")
                .param("delaySeconds", "21");
        formFields(form).forEach((k, vs) -> noPassword.param(k, vs.toArray(String[]::new)));
        MvcResult refused = mvc.perform(noPassword).andReturn();
        assertThat(refused.getResponse().getStatus()).isEqualTo(400);
        String again = flat(body(refused));
        assertThat(again).contains("id=\"launch-confirm\"")
                .contains("<input type=\"hidden\" name=\"delay\" value=\"true\">")
                .contains("<input type=\"hidden\" name=\"delaySeconds\" value=\"21\">");
        assertCspClean(again, "launch confirmation");

        // no CSRF token: refused before anything
        MockHttpServletRequestBuilder noCsrf = post("/launch").session(admin).param("masterPassword", PASSWORD)
                .param("delay", "true").param("delaySeconds", "5");
        formFields(form).forEach((k, vs) -> noCsrf.param(k, vs.toArray(String[]::new)));
        assertThat(mvc.perform(noCsrf).andReturn().getResponse().getStatus()).isEqualTo(403);

        Thread.sleep(200);
        assertThat(jenkins.requests("POST")).isEmpty();
        assertThat(store.cart()).as("nothing was launched").hasSize(2);
    }

    // ------------------------------------------------------------------------------- one-click paths: Launch once

    @Test
    void launchOnceOpensWithTheAgentsDelayElseTheThreshold() throws Exception {
        defaults(new DelayDefaults(2, 45));
        long d = draft(30, 1);
        String html = page(admin, "/batches/" + d);
        assertCspClean(html, "draft page");
        assertDelayControl(html, true, "30");
        String page = flat(html);
        assertThat(page).contains("id=\"draft-form\"")
                .contains("<label class=\"form-check-label\" for=\"delay-on\">Delay between runs</label>")
                .contains("id=\"delay-agent\">Delay between runs requested by the agent: 30s.")
                .contains("Ticked by default from <span>2</span> runs, with <span>45</span> seconds")
                .doesNotContain("id=\"draft-delay\"");
        assertThat(page).as("the header line shows a launched batch's delay only").doesNotContain("id=\"batch-delay\"");
        assertLinksToSetting(admin, html, "/settings/batches", "delay-threshold");
        assertAnchorLinksResolve(admin, html);

        String single = page(admin, "/batches/" + draft(null, 1));
        assertDelayControl(single, false, "45");
        assertThat(single).doesNotContain("id=\"delay-agent\"");
        assertDelayControl(page(admin, "/batches/" + draft(null, 2)), true, "45");
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void launchOnceLaunchesWithTheChosenDelayNotTheAgentsOne() throws Exception {
        long d = draft(30, 1);
        assertThat(launched(mvc.perform(launchOnce(d, PASSWORD, true, "4")).andReturn())).isEqualTo(d);
        awaitTriggers(1);
        BatchRecord b = store.batch(d).orElseThrow();
        assertThat(b.isDraft()).isFalse();
        assertThat(b.delaySeconds()).as("the administrator's choice wins").isEqualTo(4);
        awaitChainEnd(d);
        assertThat(flat(page(admin, "/batches/" + d))).contains("id=\"batch-delay\">delay between runs 4s</span>");

        long unticked = draft(30, 1);
        assertThat(launched(mvc.perform(launchOnce(unticked, PASSWORD, false, "30")).andReturn())).isEqualTo(unticked);
        awaitTriggers(2);
        assertThat(store.batch(unticked).orElseThrow().delaySeconds()).as("unticked: no delay, although the agent "
                + "asked for one").isNull();

        long none = draft(null, 1);
        assertThat(launched(mvc.perform(launchOnce(none, PASSWORD, true, "7")).andReturn())).isEqualTo(none);
        awaitTriggers(3);
        assertThat(store.batch(none).orElseThrow().delaySeconds()).isEqualTo(7);
        awaitChainEnd(none);
    }

    @Test
    void launchOnceStoresTheJobKindThatAnAgentsDraftWasSavedWithout() throws Exception {
        // an agent's draft is saved without reading Jenkins: no job kind, no definitions (BatchesCreateHandler)
        long d = store.insertBatch(new NewBatch("agent draft", "agent:ci-bot", "tok-delay-" + SEQ.incrementAndGet(),
                BatchStatus.DRAFT, Instant.now(), null, null, null, null, null, null, null),
                List.of(new NewRun(JobName.parse(APP), null, Map.of("BRANCH", "agent"), null)));
        assertThat(store.runs(d).getFirst().kind()).isNull();
        assertThat(launched(mvc.perform(launchOnce(d, PASSWORD, false, null)).andReturn())).isEqualTo(d);
        awaitTriggers(1);
        assertThat(store.runs(d).getFirst().kind()).as("read with the definitions for the launch")
                .isEqualTo(JobKind.FREESTYLE);
        assertThat(store.authenticatedBatch(d).orElseThrow().intact()).as("the seal covers the kind").isTrue();
    }

    @Test
    void launchOnceWithAnInvalidDelayLaunchesNothingAndKeepsTheChoice() throws Exception {
        long d = draft(30, 1);
        jenkins.clearRequests();
        for (String bad : new String[] {"0", "3601", "", "abc", "1.5", "-1", "1e3"}) {
            MvcResult r = mvc.perform(launchOnce(d, PASSWORD, true, bad)).andReturn();
            assertThat(r.getResponse().getStatus()).as(bad).isEqualTo(400);
            String html = body(r);
            assertCspClean(html, "Launch once rejected");
            assertThat(tag(html, "delay-seconds")).as(bad).contains("is-invalid");
            assertThat(flat(html)).contains("id=\"draft-form\"").contains("Nothing was launched: Enter a whole number "
                    + "of seconds from 1 to 3600 for the delay between runs, or untick it.");
            assertDelayControl(html, true, bad);
        }
        assertThat(mvc.perform(launchOnce(d, PASSWORD, true, null)).andReturn().getResponse().getStatus())
                .as("ticked without the field").isEqualTo(400);

        // shown again after a wrong or missing password: the posted choice, also an unticked one, is kept
        MvcResult wrong = mvc.perform(launchOnce(d, "not the password", false, "17")).andReturn();
        assertThat(wrong.getResponse().getStatus()).isEqualTo(403);
        assertDelayControl(body(wrong), false, "17");
        assertThat(flat(body(wrong))).contains("id=\"delay-agent\">Delay between runs requested by the agent: 30s.");
        MvcResult missing = mvc.perform(launchOnce(d, null, true, "18")).andReturn();
        assertThat(missing.getResponse().getStatus()).isEqualTo(400);
        assertDelayControl(body(missing), true, "18");

        Thread.sleep(200);
        assertThat(store.batch(d).orElseThrow().isDraft()).as("nothing launched").isTrue();
        assertThat(jenkins.requests("POST")).as("nothing sent to Jenkins").isEmpty();
    }

    // ------------------------------------------------------------------------------- one-click paths: rerun

    @Test
    void theRerunPageOpensByTheThresholdNeverWithTheSourcesDelay() throws Exception {
        defaults(new DelayDefaults(2, 45));
        long one = finished(600);
        String html = page(admin, "/batches/" + one + "/rerun?scope=all");
        assertCspClean(html, "rerun confirmation");
        assertDelayControl(html, false, "45");
        String confirm = flat(html);
        assertThat(confirm).contains("id=\"rerun-form\"")
                .contains("<label class=\"form-check-label\" for=\"delay-on\">Delay between runs</label>")
                .contains("Sends the runs one by one in batch order and waits this long after each run that was sent.")
                .contains("Ticked by default from <span>2</span> runs, with <span>45</span> seconds")
                .doesNotContain("id=\"rerun-no-delay\"").doesNotContain("id=\"delay-agent\"");
        assertLinksToSetting(admin, html, "/settings/batches", "delay-threshold");
        assertAnchorLinksResolve(admin, html);

        assertDelayControl(page(admin, "/batches/" + finished(null, RunStatus.SUCCESS, RunStatus.SUCCESS)
                + "/rerun?scope=all"), true, "45");
        // the threshold counts the runs of the rerun, not of the source batch
        long mixed = finished(30, RunStatus.SUCCESS, RunStatus.FAILURE, RunStatus.SUCCESS);
        assertDelayControl(page(admin, "/batches/" + mixed + "/rerun?scope=failed"), false, "45");
        assertDelayControl(page(admin, "/batches/" + mixed + "/rerun?scope=all"), true, "45");
        defaults(DelayDefaults.DEFAULT);
        assertDelayControl(page(admin, "/batches/" + finished(30) + "/rerun?scope=all"), false, "60");
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void aRerunWithoutChangesLaunchesWithTheChosenDelay() throws Exception {
        long source = finished(30, RunStatus.SUCCESS, RunStatus.SUCCESS);
        long delayed = launched(mvc.perform(rerun(source, PASSWORD, true, "1")).andReturn());
        assertThat(delayed).isNotEqualTo(source);
        awaitTriggers(2);
        BatchRecord b = store.batch(delayed).orElseThrow();
        assertThat(b.delaySeconds()).isEqualTo(1);
        assertThat(b.rerunOf()).isEqualTo(source);
        List<RunRecord> runs = store.runs(delayed);
        assertThat(Duration.between(runs.get(0).sentAt(), runs.get(1).sentAt())).isGreaterThanOrEqualTo(Duration.ofSeconds(1));
        awaitChainEnd(delayed);

        // unticked: no delay whatever the field holds (and none inherited from the source's 30 s)
        long plain = launched(mvc.perform(rerun(source, PASSWORD, false, "not a number")).andReturn());
        awaitTriggers(4);
        assertThat(store.batch(plain).orElseThrow().delaySeconds()).isNull();
        long noField = launched(mvc.perform(rerun(source, PASSWORD, false, null)).andReturn());
        awaitTriggers(6);
        assertThat(store.batch(noField).orElseThrow().delaySeconds()).isNull();
    }

    @Test
    void aRerunWithAnInvalidDelayLaunchesNothing() throws Exception {
        long source = finished(null);
        int before = batchCount();
        jenkins.clearRequests();
        for (String bad : new String[] {"0", "3601", "", "abc", "1.5", "-1", "1e3"}) {
            MvcResult r = mvc.perform(rerun(source, PASSWORD, true, bad)).andReturn();
            assertThat(r.getResponse().getStatus()).as(bad).isEqualTo(400);
            String html = body(r);
            assertCspClean(html, "rerun rejected");
            assertThat(tag(html, "delay-seconds")).as(bad).contains("is-invalid");
            assertThat(flat(html)).contains("id=\"rerun-form\"").contains("Nothing was launched: Enter a whole number "
                    + "of seconds from 1 to 3600 for the delay between runs, or untick it.");
            assertDelayControl(html, true, bad);
        }
        assertThat(mvc.perform(rerun(source, PASSWORD, true, null)).andReturn().getResponse().getStatus())
                .as("ticked without the field").isEqualTo(400);
        Thread.sleep(200);
        assertThat(batchCount()).as("nothing stored").isEqualTo(before);
        assertThat(jenkins.requests("POST")).as("nothing sent to Jenkins").isEmpty();
    }

    @Test
    void aPasswordThatOpensTheWindowWithAnInvalidDelayShowsTheWindowInTheNavbarToo() throws Exception {
        vault.updateLimits(PASSWORD.toCharArray(), revision(), view().limits(), 10);
        long source = finished(null);
        long d = draft(null, 1);
        int before = batchCount();
        jenkins.clearRequests();
        admin = adminSession();
        String form = page(admin, "/launch?job=" + APP);
        assertThat(form).doesNotContain("id=\"launch-window\"");
        MvcResult launch = mvc.perform(submit(form, true, "0")).andReturn();
        admin = adminSession();
        MvcResult once = mvc.perform(launchOnce(d, PASSWORD, true, "0")).andReturn();
        admin = adminSession();
        MvcResult rerun = mvc.perform(rerun(source, PASSWORD, true, "0")).andReturn();
        for (MvcResult r : List.of(launch, once, rerun)) {
            assertThat(r.getResponse().getStatus()).isEqualTo(400);
            String f = flat(body(r));
            // the window opening on a correct password is unchanged; the page only reports it consistently
            assertThat(f).contains("Nothing was launched: Enter a whole number")
                    .contains("Launches confirmed · 10 min left: no password needed.")
                    .contains("id=\"launch-window\"");
        }
        Thread.sleep(200);
        assertThat(batchCount()).as("nothing stored").isEqualTo(before);
        assertThat(jenkins.requests("POST")).as("nothing sent to Jenkins").isEmpty();
    }

    @Test
    void theRerunPageShownAgainKeepsTheChosenDelay() throws Exception {
        defaults(new DelayDefaults(2, 45));
        long source = finished(null, RunStatus.SUCCESS, RunStatus.SUCCESS);
        assertDelayControl(page(admin, "/batches/" + source + "/rerun?scope=all"), true, "45");
        int before = batchCount();

        MvcResult wrong = mvc.perform(rerun(source, "not the password", false, "17")).andReturn();
        assertThat(wrong.getResponse().getStatus()).isEqualTo(403);
        assertDelayControl(body(wrong), false, "17");
        assertCspClean(body(wrong), "rerun wrong password");
        MvcResult missing = mvc.perform(rerun(source, null, true, "18")).andReturn();
        assertThat(missing.getResponse().getStatus()).isEqualTo(400);
        assertDelayControl(body(missing), true, "18");

        // the failed runs changed since the page was shown: the page comes back with the choice
        long failed = finished(null, RunStatus.SUCCESS, RunStatus.FAILURE);
        MvcResult stale = mvc.perform(post("/batches/" + failed + "/rerun").session(admin).with(csrf())
                .param("scope", "failed").param("rerunRun", "1").param("masterPassword", PASSWORD)
                .param("delaySeconds", "19")).andReturn();
        assertThat(stale.getResponse().getStatus()).isEqualTo(303);
        String again = body(mvc.perform(get(stale.getResponse().getRedirectedUrl()).session(admin)
                .flashAttrs(stale.getFlashMap())).andReturn());
        assertThat(again).contains("id=\"rerun-form\"");
        assertDelayControl(again, false, "19");

        Thread.sleep(200);
        assertThat(batchCount()).as("nothing stored").isEqualTo(before + 1);
        assertThat(jenkins.requests("POST")).as("nothing sent to Jenkins").isEmpty();
    }

    // ------------------------------------------------------------------------------- batch page

    /** A launched batch with a delay of 120 s: run 1 really sent at {@code t0}, runs 2 and 3 waiting. */
    private long waitingBatch(Instant t0) {
        long n = store.insertBatch(new NewBatch("delayed", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING, t0, t0, null,
                null, null, null, "password", 120), List.of(appRun("a"), appRun("b"), appRun("c")));
        inserted.add(n);
        assertThat(store.markSending(n, 1, t0)).isTrue();
        RunRecord r = store.runs(n).getFirst();
        store.updateRun(r.update().status(RunStatus.QUEUED).queueId(7000L + n).build());
        r = store.runs(n).getFirst();
        store.updateRun(r.update().status(RunStatus.SUCCESS).finished(t0.plusSeconds(10)).build());
        return n;
    }

    @Test
    void waitingRunsShowWhenTheyAreExpectedToBeSent() throws Exception {
        Instant t0 = Instant.parse("2026-11-30T10:00:00Z");
        long n = waitingBatch(t0);

        // SCHEDULED: run 2 due at t0 + 120 s, run 3 one delay later
        batches.clock(Clock.fixed(t0.plusSeconds(30), ZoneOffset.UTC));
        String html = page(admin, "/batches/" + n);
        assertCspClean(html, "delayed batch page");
        String f = flat(html);
        assertThat(f).contains("id=\"batch-delay\">delay between runs 120s</span>")
                .contains("id=\"batch-delay-note\">Runs are sent one by one; next send in ~2 min.</p>")
                .contains("id=\"run-waiting-2\">Waiting to be sent, in ~2 min</span>")
                .contains("id=\"run-waiting-3\">Waiting to be sent, in ~4 min</span>")
                .doesNotContain("id=\"run-waiting-1\"").doesNotContain("The trigger requests are being sent.");
        batches.clock(Clock.fixed(t0.plusSeconds(100), ZoneOffset.UTC));
        assertThat(flat(page(admin, "/batches/" + n + "/grid")))
                .contains("id=\"run-waiting-2\">Waiting to be sent, in less than a minute</span>")
                .contains("next send in less than a minute.");

        // BEHIND: due one minute ago
        batches.clock(Clock.fixed(t0.plusSeconds(180), ZoneOffset.UTC));
        String behind = flat(page(admin, "/batches/" + n + "/grid"));
        assertThat(behind).contains("id=\"run-waiting-2\">Waiting to be sent</span>")
                .contains("id=\"run-waiting-3\">Waiting to be sent</span>")
                .contains("Runs are sent one by one; the next run is due now.");

        // OVERDUE: more than 30 minutes past the due time
        batches.clock(Clock.fixed(t0.plusSeconds(120).plus(Duration.ofMinutes(31)), ZoneOffset.UTC));
        String overdue = flat(page(admin, "/batches/" + n + "/grid"));
        assertThat(overdue).contains("id=\"run-waiting-2\">Will not be sent: more than 30 minutes late</span>")
                .contains("id=\"run-waiting-3\">Will not be sent: more than 30 minutes late</span>");
        assertCspClean(overdue, "grid");
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void aSleepingChainShowsTheNextSendAndCausesNoReloadLoop() throws Exception {
        cart(2);
        long n = launched(mvc.perform(submit(page(admin, "/launch?cart=true"), true, "600")).andReturn());
        awaitTriggers(1);
        assertThat(launcher.launching(n)).as("the chain sleeps until run 2 is due").isTrue();

        String html = page(admin, "/batches/" + n);
        assertCspClean(html, "delayed batch page");
        String f = flat(html);
        assertThat(f).contains("delay between runs 600s").contains("Runs are sent one by one; next send in ~10 min.")
                .contains("id=\"run-waiting-2\">Waiting to be sent, in ~10 min</span>")
                .doesNotContain("The trigger requests are being sent.");
        Matcher state = Pattern.compile("hx-get=\"/batches/" + n + "/grid\\?state=([^\"]+)\"").matcher(html);
        assertThat(state.find()).as("the grid is polled").isTrue();
        assertThat(state.group(1)).isEqualTo("LS--");
        for (int i = 0; i < 2; i++) {
            MvcResult poll = mvc.perform(get("/batches/" + n + "/grid").param("state", state.group(1)).session(admin))
                    .andReturn();
            assertThat(poll.getResponse().getStatus()).isEqualTo(200);
            assertThat(poll.getResponse().getHeader("HX-Refresh")).as("no reload while the chain sleeps").isNull();
            assertThat(body(poll)).contains("hx-trigger=\"every ").contains("id=\"run-waiting-2\"");
        }

        MvcResult stop = mvc.perform(post("/batches/" + n + "/stop").session(admin).with(csrf())
                .param("masterPassword", PASSWORD)).andReturn();
        assertThat(stop.getResponse().getStatus()).isEqualTo(303);
        awaitChainEnd(n);
        assertThat(store.runs(n).get(1).status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(triggers()).as("the waiting run was never sent").hasSize(1);
        MvcResult after = mvc.perform(get("/batches/" + n + "/grid").param("state", state.group(1)).session(admin))
                .andReturn();
        assertThat(after.getResponse().getHeader("HX-Refresh")).as("one reload after the stop").isEqualTo("true");
        assertThat(body(after)).doesNotContain("id=\"run-waiting-2\"").doesNotContain("id=\"batch-delay-note\"");
    }

    // ------------------------------------------------------------------------------- Lock and Sign out

    private static String batchesWithDelay(int n) {
        return n == 1 ? "1 batch with a delay is" : n + " batches with a delay are";
    }

    @Test
    void lockAndSignOutSayWhatHappensToBatchesStillSending() throws Exception {
        int before = DelayedSending.count(store, Instant.now());
        if (before == 0) {
            assertThat(page(admin, "/batches")).doesNotContain("id=\"lock-hint\"");
        }
        waitingBatch(Instant.now().minusSeconds(10));
        int expected = before + 1;
        assertThat(DelayedSending.count(store, Instant.now())).isEqualTo(expected);
        String html = page(admin, "/batches");
        assertCspClean(html, "lock hint");
        String them = expected == 1 ? "it" : "them";
        assertThat(flat(html)).contains("id=\"lock-hint\">" + batchesWithDelay(expected) + " still sending. Lock pauses "
                + them + " until the next unlock; runs more than 30 minutes late are then not sent. Sign out without "
                + "locking lets " + them + " continue.</p>");
        assertThat(html).as("Lock stays one immediate click").contains("action=\"/lock\"");
        waitingBatch(Instant.now().minusSeconds(10));
        expected++;
        assertThat(flat(page(admin, "/batches"))).as("the whole sentence agrees with the count")
                .contains("id=\"lock-hint\">" + batchesWithDelay(expected) + " still sending. Lock pauses them until"
                        + " the next unlock; runs more than 30 minutes late are then not sent. Sign out without locking"
                        + " lets them continue.</p>");

        // Lock: still immediate, the lock itself is unchanged; the count travels only with this browser
        MvcResult lock = mvc.perform(post("/lock").session(admin).with(csrf())).andReturn();
        assertThat(lock.getResponse().getRedirectedUrl()).isEqualTo("/unlock?locked");
        assertThat(vault.status()).isEqualTo(VaultStatus.LOCKED);
        assertThat(lock.getFlashMap().get("pausedBatches")).isEqualTo(expected);
        String unlock = body(mvc.perform(get("/unlock?locked").flashAttrs(lock.getFlashMap())).andReturn());
        assertCspClean(unlock, "unlock after lock");
        assertThat(flat(unlock)).contains("id=\"paused-batches\">" + batchesWithDelay(expected) + " paused. "
                + (expected == 1 ? "It continues" : "They continue")
                + " after you unlock; runs more than 30 minutes late will not be sent.</div>");
        int other = expected == 1 ? 2 : 1;
        assertThat(flat(body(mvc.perform(get("/unlock?locked").flashAttr("pausedBatches", other)).andReturn())))
                .as("the whole sentence agrees with the count").contains("id=\"paused-batches\">"
                        + batchesWithDelay(other) + " paused. " + (other == 1 ? "It continues" : "They continue"));
        String visitor = body(mvc.perform(get("/unlock?locked")).andReturn());
        assertThat(visitor).as("a visitor without the flash value learns nothing about batches")
                .contains("The vault is locked.").doesNotContain("paused-batches").doesNotContain("with a delay");
        assertThat(jenkins.requests("POST")).isEmpty();
    }
}
