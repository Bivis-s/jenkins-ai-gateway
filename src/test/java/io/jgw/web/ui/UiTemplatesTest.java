package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.batch.BatchRecord;
import io.jgw.batch.BatchStatus;
import io.jgw.batch.BatchStore;
import io.jgw.batch.NewBatch;
import io.jgw.batch.NewRun;
import io.jgw.batch.NewTemplate;
import io.jgw.batch.TemplateRecord;
import io.jgw.core.AllowRule;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.ParamDefinition;
import io.jgw.core.ParamKind;
import io.jgw.history.JournalFilter;
import io.jgw.history.JournalQueryService;
import io.jgw.history.JournalRow;
import io.jgw.jenkins.FakeJenkins;
import io.jgw.vault.JenkinsConnectionUpdate;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;

/**
 * The Templates screen, the template editor and launching a template (no edit: clone only; the admin session is
 * enough to save and delete; a launch needs the confirmation like every launch). Saving, cloning and deleting never
 * reach Jenkins; a template launch records the template, leaves the cart alone and can be filled from the last launch
 * with every change in Jenkins marked.
 */
class UiTemplatesTest extends UiTestBase {

    private static final Pattern FORM_KEY = Pattern.compile("name=\"formKey\" value=\"([0-9a-f]+)\"");
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    BatchStore store;
    @Autowired
    JournalQueryService journal;

    private FakeJenkins jenkins;
    private MockHttpSession admin;

    @BeforeEach
    void setUp() throws Exception {
        jenkins = FakeJenkins.http().json("/whoAmI/api/json", "{\"name\":\"gateway-test\",\"authenticated\":true}");
        admin = adminSession();
        connect(jenkins.baseUrl() + "/");
        vault.updateLimits(PASSWORD.toCharArray(), revision(), view().limits(), 0);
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

    private void connect(String url) {
        vault.updateJenkinsConnection(PASSWORD.toCharArray(), revision(),
                new JenkinsConnectionUpdate(url, "gateway-test", JENKINS_TOKEN.toCharArray(), null, true));
    }

    // ------------------------------------------------------------------------------- fixtures

    private static String unique(String prefix) {
        return prefix + SEQ.incrementAndGet();
    }

    private static String path(String job) {
        StringBuilder b = new StringBuilder();
        for (String s : job.split("/")) {
            b.append("/job/").append(s);
        }
        return b.toString();
    }

    private static String sJson(String name, String def) {
        return "{\"_class\":\"hudson.model.StringParameterDefinition\",\"name\":\"" + name
                + "\",\"defaultParameterValue\":{\"value\":\"" + def + "\"}}";
    }

    /** Defines {@code job} in the fake Jenkins (freestyle) with these parameter definitions (JSON objects). */
    private void define(String job, boolean buildable, String... params) {
        String name = job.substring(job.lastIndexOf('/') + 1);
        jenkins.json(path(job) + "/api/json", "{\"_class\":\"hudson.model.FreeStyleProject\",\"fullName\":\"" + job
                + "\",\"name\":\"" + name + "\",\"buildable\":" + buildable + ",\"property\":[{\"_class\":"
                + "\"hudson.model.ParametersDefinitionProperty\",\"parameterDefinitions\":[" + String.join(",", params)
                + "]}]}");
        jenkins.queueOnPost(path(job) + "/buildWithParameters", 700 + SEQ.incrementAndGet());
    }

    private TemplateRecord template(String name, String description, String... jobs) {
        long id = store.insertTemplate(new NewTemplate(name, description,
                java.util.Arrays.stream(jobs).map(JobName::parse).toList(), null, null, Instant.now()));
        return store.template(id).orElseThrow();
    }

    private static String flat(String html) {
        return html.replaceAll("\\s+", " ");
    }

    private static String escaped(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private static String formKey(String html) {
        Matcher m = FORM_KEY.matcher(html);
        assertThat(m.find()).as("form key").isTrue();
        return m.group(1);
    }

    private List<JournalRow> journalRows(String operation, String subject) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        List<JournalRow> rows;
        do {
            rows = journal.search(JournalFilter.all().withOperation(operation), 200, 0).rows().stream()
                    .filter(r -> subject.equals(r.job())).toList();
            if (!rows.isEmpty()) {
                return rows;
            }
            Thread.sleep(25);
        } while (System.currentTimeMillis() < deadline);
        return rows;
    }

    private Optional<JournalRow> batchJournal(long batch, String operation) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        do {
            Optional<JournalRow> row = journal.search(JournalFilter.all().withBatch(batch), 50, 0).rows().stream()
                    .filter(r -> r.operation().equals(operation)).findFirst();
            if (row.isPresent()) {
                return row;
            }
            Thread.sleep(25);
        } while (System.currentTimeMillis() < deadline);
        return Optional.empty();
    }

    private void awaitPosts(int count) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (jenkins.requests("POST").size() < count && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
        Thread.sleep(200);
        assertThat(jenkins.requests("POST")).hasSize(count);
    }

    private long redirectedBatch(MvcResult r) {
        assertThat(r.getResponse().getStatus()).as("redirect to the batch page").isEqualTo(303);
        String location = r.getResponse().getRedirectedUrl();
        assertThat(location).startsWith("/batches/");
        return Long.parseLong(location.substring("/batches/".length()));
    }

    private List<TemplateRecord> named(String name) {
        return store.templates(name).stream().filter(t -> t.name().equals(name)).toList();
    }

    // ------------------------------------------------------------------------------- Templates screen

    @Test
    void theScreenListsTemplatesEscapedWithLastLaunchAndAgentPlaquesWithoutAskingJenkins() throws Exception {
        String readable = unique("tpl/read");
        String hidden = unique("tpl/hidden");
        vault.addRule(PASSWORD.toCharArray(), revision(), AllowRule.of(readable, true, false, false));
        TemplateRecord t = template("<b>Release</b> " + readable, "<i>notes</i>\nsecond line", readable, hidden,
                readable);
        TemplateRecord visible = template("Visible " + readable, null, readable);
        long n = store.insertBatch(new NewBatch("from template", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING,
                Instant.now(), Instant.now(), null, null, t.id(), t.name(), "password"),
                List.of(new NewRun(JobName.parse(readable), JobKind.FREESTYLE, Map.of(), List.of())));

        String html = page(admin, "/templates?q=" + readable);
        assertCspClean(html, "/templates");
        String f = flat(html);
        assertThat(f).contains("href=\"/templates\"").contains("class=\"nav-link active\"");
        assertThat(html).doesNotContain("<b>Release</b>").contains(escaped("<b>Release</b> " + readable))
                .doesNotContain("<i>notes</i>").contains("&lt;i&gt;notes&lt;/i&gt;");
        assertThat(f).contains("3 jobs").contains("href=\"/batches/" + n + "\"").contains("never launched");
        assertThat(f).contains("Hidden from agent: <span class=\"mono text-break-all\">" + hidden + "</span>")
                .contains("(no read)").contains("Visible to agent");
        assertThat(f).contains("Agent can't launch: no trigger on").contains("batches.create is disabled")
                .contains("href=\"/agent/access/grant?template=" + t.id() + "\"");
        assertThat(f).contains("href=\"/launch?template=" + t.id() + "\"")
                .contains("href=\"/templates/new?clone=" + t.id() + "\"")
                .contains("action=\"/templates/" + t.id() + "/delete\"")
                .contains("hx-get=\"/templates/" + t.id() + "/check\"")
                .contains("href=\"/templates?q=" + readable + "&amp;check=" + t.id() + "\"");
        assertThat(f).contains("Visible " + readable);
        assertThat(visible.jobs()).hasSize(1);
        assertThat(jenkins.requests()).as("the list reads only the store and the policy").isEmpty();

        assertThat(flat(page(admin, "/templates?q=no-such-template-anywhere"))).contains("No templates.");
    }

    @Test
    void theJobCheckWarnsAboutJobsThatWouldBeSkipped() throws Exception {
        String ok = unique("chk/ok");
        String off = unique("chk/off");
        String gone = unique("chk/<gone>");
        define(ok, true, sJson("A", "x"));
        define(off, false, sJson("A", "x"));
        TemplateRecord t = template(unique("checked"), null, ok, off, gone);

        String fragment = flat(page(admin, "/templates/" + t.id() + "/check"));
        assertCspClean(fragment, "check fragment");
        assertThat(fragment).contains("id=\"check-" + t.id() + "\"")
                .contains("Job 2 · " + off + ": Disabled in Jenkins — will be skipped")
                .contains("Job 3 · " + escaped(gone) + ": Not found in Jenkins — will be skipped")
                .doesNotContain("Job 1 ·");
        String inline = flat(page(admin, "/templates?q=" + t.name() + "&check=" + t.id()));
        assertThat(inline).contains("Disabled in Jenkins — will be skipped");
        assertThat(jenkins.requests("POST")).isEmpty();

        TemplateRecord fine = template(unique("fine"), null, ok);
        assertThat(flat(page(admin, "/templates/" + fine.id() + "/check"))).contains("Every job can be launched.");
        MvcResult missing = mvc.perform(get("/templates/999999/check").session(admin)).andReturn();
        assertThat(missing.getResponse().getStatus()).isEqualTo(404);
    }

    // ------------------------------------------------------------------------------- editor and saving

    @Test
    void saveAsTemplateFromTheCartKeepsRepeatsEmptiesTheCartAndIsJournaled() throws Exception {
        String job = unique("cart/app");
        String other = unique("cart/lib");
        store.clearCart();
        store.addToCart(JobName.parse(job), 50);
        store.addToCart(JobName.parse(other), 50);
        store.addToCart(JobName.parse(job), 50);
        List<JobName> cart = store.cart();

        assertThat(flat(page(admin, "/"))).contains("href=\"/templates/new?from=cart\"");
        jenkins.clearRequests();
        String editor = page(admin, "/templates/new?from=cart");
        assertCspClean(editor, "editor");
        assertThat(flat(editor)).contains("name=\"job\" value=\"" + job + "\"").contains("3 of at most")
                .contains("id=\"from-cart\"");
        // the count names its limit as a link to that setting (AGENTS.md section 8)
        assertThat(flat(editor)).contains(" jobs</span> (<a href=\"/settings#limit-maxBatchRuns\">the batch limit</a>)</p>")
                .doesNotContain("the batch limit in Settings");
        assertLinksToSetting(admin, editor, "/settings", "limit-maxBatchRuns");
        assertThat(cartJobs(editor)).containsExactly(job, other, job);

        String name = unique("From cart ");
        MvcResult noName = mvc.perform(post("/templates/create").session(admin).with(csrf()).param("op", "save")
                .param("name", " ").param("job", job, other, job).param("cartJob", job, other, job)).andReturn();
        assertThat(noName.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(noName)).contains("Enter a name for the template.").contains("is-invalid");
        assertThat(cartJobs(body(noName))).as("a failed save keeps the cart's marker").containsExactly(job, other, job);
        assertThat(store.cart()).as("a failed save leaves the cart alone").isEqualTo(cart);
        String moved = body(mvc.perform(post("/templates/create").session(admin).with(csrf()).param("op", "down-1")
                .param("name", name).param("job", job, other, job).param("cartJob", job, other, job)).andReturn());
        assertThat(cartJobs(moved)).as("editing the list keeps the cart as it was").containsExactly(job, other, job);
        MvcResult tooLong = mvc.perform(post("/templates/create").session(admin).with(csrf()).param("op", "save")
                .param("name", "n".repeat(121)).param("job", job)).andReturn();
        assertThat(tooLong.getResponse().getStatus()).isEqualTo(400);
        MvcResult longText = mvc.perform(post("/templates/create").session(admin).with(csrf()).param("op", "save")
                .param("name", name).param("description", "d".repeat(1001)).param("job", job)).andReturn();
        assertThat(longText.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(longText)).contains("at most 1000 characters");
        MvcResult empty = mvc.perform(post("/templates/create").session(admin).with(csrf()).param("op", "save")
                .param("name", name)).andReturn();
        assertThat(empty.getResponse().getStatus()).isEqualTo(400);
        assertThat(named(name)).isEmpty();

        MvcResult saved = mvc.perform(post("/templates/create").session(admin).with(csrf()).param("op", "save")
                .param("name", name).param("description", "for <nightly>").param("job", job, other, job)
                .param("cartJob", job, other, job)).andReturn();
        assertThat(saved.getResponse().getStatus()).isEqualTo(303);
        assertThat(saved.getResponse().getRedirectedUrl()).isEqualTo("/templates");
        TemplateRecord t = named(name).getFirst();
        assertThat(t.jobs()).extracting(JobName::fullName).containsExactly(job, other, job);
        assertThat(t.description()).isEqualTo("for <nightly>");
        assertThat(store.cart()).as("saving the cart as a template empties it, like a launch").isEmpty();
        assertThat(saved.getFlashMap().get("notice")).isEqualTo("Template " + name + " was saved. The batch was emptied.");

        JournalRow row = journalRows("template.create", name).getFirst();
        assertThat(row.source()).isEqualTo("ui");
        assertThat(journal.details(row.id()).document()).contains("\"jobs\":[\"" + job + "\",\"" + other + "\",\"" + job
                + "\"]");
        assertThat(jenkins.requests()).as("saving never asks Jenkins").isEmpty();
        store.clearCart();
    }

    private static final Pattern CART_JOB = Pattern.compile("name=\"cartJob\" value=\"([^\"]*)\"");

    /** The cart as the editor was opened from it (hidden {@code cartJob} inputs). */
    private static List<String> cartJobs(String html) {
        return CART_JOB.matcher(html).results().map(m -> m.group(1)).toList();
    }

    @Test
    void aTemplateFromTheCartKeepsACartChangedMeanwhileAndOtherSourcesNeverTouchIt() throws Exception {
        String a = unique("keep/a");
        String b = unique("keep/b");
        store.clearCart();
        store.addToCart(JobName.parse(a), 50);
        store.addToCart(JobName.parse(b), 50);
        String editor = page(admin, "/templates/new?from=cart");
        assertThat(cartJobs(editor)).containsExactly(a, b);

        // the cart changed in another tab after the editor was opened: the template is saved, the cart is kept
        store.addToCart(JobName.parse(a), 50);
        List<JobName> changed = store.cart();
        String name = unique("Changed meanwhile ");
        MvcResult saved = mvc.perform(post("/templates/create").session(admin).with(csrf()).param("op", "save")
                .param("name", name).param("job", a, b).param("cartJob", a, b)).andReturn();
        assertThat(saved.getResponse().getStatus()).isEqualTo(303);
        assertThat(named(name)).hasSize(1);
        assertThat(store.cart()).isEqualTo(changed);
        assertThat(saved.getFlashMap().get("notice")).isEqualTo("Template " + name + " was saved.");

        // a clone never touches the cart, even with a (forged) cart marker
        TemplateRecord source = template(unique("Clone source "), null, a, b, a);
        assertThat(cartJobs(page(admin, "/templates/new?clone=" + source.id()))).isEmpty();
        String cloneName = unique("Clone ");
        MvcResult clone = mvc.perform(post("/templates/create").session(admin).with(csrf()).param("op", "save")
                .param("name", cloneName).param("job", a, b, a).param("clonedFrom", Long.toString(source.id()))
                .param("cartJob", a, b, a)).andReturn();
        assertThat(clone.getResponse().getStatus()).isEqualTo(303);
        assertThat(named(cloneName)).hasSize(1);
        assertThat(store.cart()).isEqualTo(changed);

        // a template from a batch: the editor carries no cart marker, saving leaves the cart alone
        long n = store.insertBatch(new NewBatch("for a template", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING,
                Instant.now(), Instant.now(), null, null, null, null, "password"),
                List.of(new NewRun(JobName.parse(a), JobKind.FREESTYLE, Map.of(), List.of()),
                        new NewRun(JobName.parse(b), JobKind.FREESTYLE, Map.of(), List.of()),
                        new NewRun(JobName.parse(a), JobKind.FREESTYLE, Map.of(), List.of())));
        assertThat(store.finishBatch(n, BatchStatus.SUCCESS, Instant.now())).isTrue();
        String fromBatch = page(admin, "/templates/new?batch=" + n);
        assertThat(cartJobs(fromBatch)).isEmpty();
        assertThat(fromBatch).doesNotContain("id=\"from-cart\"");
        String batchName = unique("From batch ");
        MvcResult fromBatchSaved = mvc.perform(post("/templates/create").session(admin).with(csrf())
                .param("op", "save").param("name", batchName).param("job", a, b, a)).andReturn();
        assertThat(fromBatchSaved.getResponse().getStatus()).isEqualTo(303);
        assertThat(store.cart()).as("the same jobs as the cart, but not from the cart").isEqualTo(changed);

        // a failed save from the cart (no name) leaves the cart alone, although the marker equals the cart now
        assertThat(changed).extracting(JobName::fullName).containsExactly(a, b, a);
        MvcResult failed = mvc.perform(post("/templates/create").session(admin).with(csrf()).param("op", "save")
                .param("name", " ").param("job", a, b, a).param("cartJob", a, b, a)).andReturn();
        assertThat(failed.getResponse().getStatus()).isEqualTo(400);
        assertThat(store.cart()).isEqualTo(changed);
        // a malformed cart marker is a malformed form
        MvcResult malformed = mvc.perform(post("/templates/create").session(admin).with(csrf()).param("op", "save")
                .param("name", unique("Malformed ")).param("job", a).param("cartJob", "../etc")).andReturn();
        assertThat(malformed.getResponse().getStatus()).isEqualTo(400);
        assertThat(store.cart()).isEqualTo(changed);
        assertThat(jenkins.requests()).as("saving never asks Jenkins").isEmpty();
        store.clearCart();
    }

    @Test
    void theEditorMovesRemovesAndAddsJobsWithoutStoringAnything() throws Exception {
        String a = unique("ed/a");
        String b = unique("ed/b");
        String c = unique("ed/c");
        define(c, true, sJson("A", "x"));
        jenkins.json("/api/json", "{\"_class\":\"hudson.model.Hudson\",\"jobs\":[{\"_class\":"
                + "\"com.cloudbees.hudson.plugins.folder.Folder\",\"name\":\"ed\",\"fullName\":\"ed\",\"jobs\":[{\"_class\":"
                + "\"hudson.model.FreeStyleProject\",\"name\":\"" + c.substring(3) + "\",\"fullName\":\"" + c + "\"}]}]}");
        String name = unique("editor ");
        int before = store.templateCount();

        String down = flat(body(mvc.perform(post("/templates/create").session(admin).with(csrf()).param("name", name)
                .param("job", a, b).param("op", "down-1")).andReturn()));
        assertThat(down.indexOf("value=\"" + b + "\"")).isLessThan(down.indexOf("value=\"" + a + "\""));
        assertThat(down).contains("value=\"" + name + "\"");
        String up = flat(body(mvc.perform(post("/templates/create").session(admin).with(csrf()).param("name", name)
                .param("job", a, b).param("op", "up-2")).andReturn()));
        assertThat(up.indexOf("value=\"" + b + "\"")).isLessThan(up.indexOf("value=\"" + a + "\""));
        String removed = flat(body(mvc.perform(post("/templates/create").session(admin).with(csrf()).param("name", name)
                .param("job", a, b).param("op", "remove-1")).andReturn()));
        assertThat(removed).doesNotContain("name=\"job\" value=\"" + a + "\"").contains("name=\"job\" value=\"" + b + "\"");
        String bogus = flat(body(mvc.perform(post("/templates/create").session(admin).with(csrf()).param("name", name)
                .param("job", a, b).param("op", "remove-99")).andReturn()));
        assertThat(bogus).contains("value=\"" + a + "\"").contains("value=\"" + b + "\"");

        String search = flat(body(mvc.perform(post("/templates/create").session(admin).with(csrf()).param("name", name)
                .param("job", a).param("op", "search").param("q", c)).andReturn()));
        assertThat(search).contains("name=\"add\" value=\"" + c + "\"");
        MvcResult added = mvc.perform(post("/templates/create").session(admin).with(csrf()).param("name", name)
                .param("job", a).param("add", c)).andReturn();
        assertThat(added.getResponse().getStatus()).isEqualTo(200);
        assertThat(flat(body(added))).contains("name=\"job\" value=\"" + a + "\"").contains("name=\"job\" value=\"" + c + "\"");
        MvcResult unknown = mvc.perform(post("/templates/create").session(admin).with(csrf()).param("name", name)
                .param("job", a).param("add", unique("ed/none"))).andReturn();
        assertThat(unknown.getResponse().getStatus()).isIn(400, 404);
        assertThat(body(unknown)).contains("Not added: Jenkins does not know this job.");
        MvcResult malformed = mvc.perform(post("/templates/create").session(admin).with(csrf()).param("name", name)
                .param("job", "../etc").param("op", "save")).andReturn();
        assertThat(malformed.getResponse().getStatus()).isEqualTo(400);

        assertThat(store.templateCount()).as("only Save stores a template").isEqualTo(before);
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void theEditorRefusesToAddBeyondTheBatchLimit() throws Exception {
        String c = unique("lim/c");
        define(c, true);
        String[] full = new String[view().limits().maxBatchRuns()];
        java.util.Arrays.fill(full, c);
        MvcResult r = mvc.perform(post("/templates/create").session(admin).with(csrf()).param("name", "x")
                .param("job", full).param("add", c)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(r)).contains("A batch can have at most " + full.length + " runs (Settings).");
    }

    @Test
    void aCloneOpensANewTemplateAndNeverChangesTheSource() throws Exception {
        String job = unique("clone/a");
        String other = unique("clone/b");
        TemplateRecord source = template(unique("Source "), "keep me", job, other);

        String editor = flat(page(admin, "/templates/new?clone=" + source.id()));
        assertThat(editor).contains("value=\"Copy of " + source.name() + "\"").contains("keep me")
                .contains("name=\"clonedFrom\" value=\"" + source.id() + "\"").contains("id=\"clone-source\"");
        assertThat(mvc.perform(get("/templates/new?clone=999999").session(admin)).andReturn().getResponse().getStatus())
                .isEqualTo(404);

        String name = "Copy of " + source.name();
        MvcResult saved = mvc.perform(post("/templates/create").session(admin).with(csrf()).param("op", "save")
                .param("name", name).param("description", "keep me").param("job", other, job)
                .param("clonedFrom", Long.toString(source.id()))).andReturn();
        assertThat(saved.getResponse().getStatus()).isEqualTo(303);
        TemplateRecord clone = named(name).getFirst();
        assertThat(clone.id()).isNotEqualTo(source.id());
        assertThat(clone.clonedFrom()).isEqualTo(source.id());
        assertThat(clone.jobs()).extracting(JobName::fullName).containsExactly(other, job);
        assertThat(store.template(source.id())).contains(source);
        assertThat(flat(page(admin, "/templates?q=" + name))).contains("cloned from " + source.name());
        assertThat(mvc.perform(get("/templates/" + source.id() + "/edit").session(admin)).andReturn().getResponse()
                .getStatus()).as("there is no editor for an existing template").isEqualTo(404);
    }

    @Test
    void deleteRemovesTheTemplateAndBatchesKeepItsName() throws Exception {
        String job = unique("del/a");
        TemplateRecord t = template(unique("Doomed "), null, job);
        long n = store.insertBatch(new NewBatch("launched", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING,
                Instant.now(), Instant.now(), null, null, t.id(), t.name(), "password"),
                List.of(new NewRun(JobName.parse(job), JobKind.FREESTYLE, Map.of(), List.of())));
        assertThat(flat(page(admin, "/batches/" + n))).contains("id=\"batch-template\"")
                .contains("href=\"/templates?q=" + t.name().replace(" ", "%20") + "\"");

        MvcResult r = mvc.perform(post("/templates/" + t.id() + "/delete").session(admin).with(csrf())).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(303);
        assertThat(r.getResponse().getRedirectedUrl()).isEqualTo("/templates");
        assertThat(store.template(t.id())).isEmpty();
        BatchRecord b = store.batch(n).orElseThrow();
        assertThat(b.templateName()).isEqualTo(t.name());
        assertThat(flat(page(admin, "/batches/" + n))).contains(t.name() + " (deleted)");
        assertThat(journalRows("template.delete", t.name())).hasSize(1);

        MvcResult again = mvc.perform(post("/templates/" + t.id() + "/delete").session(admin).with(csrf())).andReturn();
        assertThat(again.getResponse().getStatus()).isEqualTo(303);
        assertThat(again.getFlashMap().get("warning").toString()).contains("no such template");
        assertThat(journalRows("template.delete", t.name())).hasSize(1);
        assertThat(jenkins.requests()).isEmpty();
    }

    @Test
    void aBatchCanBeSavedAsATemplate() throws Exception {
        String job = unique("bt/a");
        long n = store.insertBatch(new NewBatch("<b>batch</b>", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING,
                Instant.now(), Instant.now(), null, null, null, null, "password"),
                List.of(new NewRun(JobName.parse(job), JobKind.FREESTYLE, Map.of(), List.of()),
                        new NewRun(JobName.parse(job), JobKind.FREESTYLE, Map.of(), List.of())));
        assertThat(flat(page(admin, "/batches/" + n))).as("not offered while the batch runs")
                .doesNotContain("id=\"save-template\"");
        assertThat(store.finishBatch(n, BatchStatus.SUCCESS, Instant.now())).isTrue();
        assertThat(flat(page(admin, "/batches/" + n))).contains("href=\"/templates/new?batch=" + n + "\"");
        String editor = flat(page(admin, "/templates/new?batch=" + n));
        assertCspClean(editor, "editor from batch");
        assertThat(editor).contains("value=\"&lt;b&gt;batch&lt;/b&gt;\"").contains("2 of at most");
        assertThat(mvc.perform(get("/templates/new?batch=999999").session(admin)).andReturn().getResponse().getStatus())
                .isEqualTo(404);
    }

    @Test
    void grantAccessForATemplateGoesBackToTheTemplates() throws Exception {
        TemplateRecord t = template(unique("grant "), null, unique("grant/a"));
        assertThat(flat(page(admin, "/agent/access/grant?template=" + t.id()))).contains("href=\"/templates\"");
    }

    // ------------------------------------------------------------------------------- damaged templates (H10)

    /**
     * Decision H10: a template's job names are authenticated with its tag. A template whose stored data was edited in
     * batches.db is shown as damaged and every use fails before Jenkins is asked and before rights are proposed; it
     * can still be deleted.
     */
    @Test
    void aTemplateWhoseStoredJobWasEditedIsShownDamagedAndRefusedEverywhereButCanBeDeleted() throws Exception {
        String job = unique("damaged/app");
        String forged = unique("damaged/forged");
        define(job, true, sJson("BRANCH", "main"));
        define(forged, true, sJson("BRANCH", "main"));
        TemplateRecord t = template(unique("Damaged "), "notes", job);
        String formKey = formKey(page(admin, "/launch?template=" + t.id()));
        int requests = jenkins.requests().size();

        BatchDbTamper.exec(store, "UPDATE template_item SET job = '" + forged + "' WHERE template = " + t.id());

        String html = page(admin, "/templates?q=" + t.name());
        assertCspClean(html, "templates with a damaged one");
        String f = flat(html);
        assertThat(f).contains("id=\"template-damaged-" + t.id() + "\"").contains("failed the integrity check")
                .contains("cannot be verified: it was changed in")
                .contains("Delete it and save the template again")
                .contains("Stored data damaged: hidden from agent").contains("(and 1 damaged)")
                .doesNotContain(forged).doesNotContain("href=\"/launch?template=" + t.id())
                .doesNotContain("/templates/new?clone=" + t.id()).doesNotContain("/agent/access/grant?template=" + t.id())
                .doesNotContain("/templates/" + t.id() + "/check")
                .contains("action=\"/templates/" + t.id() + "/delete\"");

        // launch form, "Fill from last launch", the launch itself (with the master password), the Jenkins check
        for (String path : List.of("/launch?template=" + t.id(), "/launch?template=" + t.id() + "&fill=last",
                "/templates/" + t.id() + "/check")) {
            MvcResult r = mvc.perform(get(path).session(admin)).andReturn();
            assertThat(r.getResponse().getStatus()).as(path).isEqualTo(400);
            assertThat(r.getResponse().getContentAsString()).as(path).contains("failed the integrity check")
                    .doesNotContain(forged);
        }
        MvcResult launch = mvc.perform(post("/launch").session(admin).with(csrf()).param("source", "template")
                .param("template", Long.toString(t.id())).param("run", forged).param("formKey", formKey)
                .param("v.j:" + forged + ":BRANCH", "x").param("masterPassword", PASSWORD)).andReturn();
        assertThat(launch.getResponse().getStatus()).isEqualTo(400);
        assertThat(launch.getResponse().getContentAsString()).contains("Nothing was launched")
                .contains("failed the integrity check");

        // clone: neither the editor nor a save that names the damaged template as its source
        MvcResult clone = mvc.perform(get("/templates/new?clone=" + t.id()).session(admin)).andReturn();
        assertThat(clone.getResponse().getStatus()).isEqualTo(400);
        assertThat(clone.getResponse().getContentAsString()).contains("failed the integrity check").doesNotContain(forged);
        int count = store.templateCount();
        MvcResult save = mvc.perform(post("/templates/create").session(admin).with(csrf()).param("op", "save")
                .param("name", "Copy").param("job", job).param("clonedFrom", Long.toString(t.id()))).andReturn();
        assertThat(save.getResponse().getStatus()).isEqualTo(400);
        assertThat(store.templateCount()).isEqualTo(count);
        // the editor says why: the source cannot be verified (it was not deleted)
        assertThat(flat(save.getResponse().getContentAsString())).contains("id=\"clone-source\"")
                .contains("failed the integrity check, so it cannot be verified").doesNotContain("was deleted");


        // Grant access: no proposal, also not with the master password
        MvcResult grantPage = mvc.perform(get("/agent/access/grant").param("template", Long.toString(t.id())).session(admin))
                .andReturn();
        assertThat(grantPage.getResponse().getStatus()).isEqualTo(400);
        assertThat(grantPage.getResponse().getContentAsString()).contains("failed the integrity check")
                .doesNotContain(forged).doesNotContain("name=\"masterPassword\"");
        long revision = revision();
        MvcResult grant = mvc.perform(post("/agent/access/grant").session(admin).with(csrf())
                .param("template", Long.toString(t.id())).param("option", "exact").param("key", "x")
                .param("revision", Long.toString(revision)).param("masterPassword", PASSWORD)).andReturn();
        assertThat(grant.getResponse().getStatus()).isEqualTo(400);
        assertThat(grant.getResponse().getContentAsString()).contains("failed the integrity check");
        assertThat(revision()).as("no rule was added").isEqualTo(revision);

        Thread.sleep(200);
        assertThat(jenkins.requests()).as("Jenkins was never asked").hasSize(requests);
        assertThat(store.lastBatchOfTemplate(t.id())).as("nothing was launched").isEmpty();
        assertThat(store.templates(t.name())).isEmpty();

        // a batch launched from it names it as unverifiable, not as deleted
        long launchedFrom = store.insertBatch(new NewBatch("from damaged", BatchStore.UI_SOURCE, null,
                BatchStatus.RUNNING, Instant.now(), Instant.now(), null, null, t.id(), t.name(), "password"),
                List.of(new NewRun(JobName.parse(job), JobKind.FREESTYLE, Map.of(), List.of())));
        assertThat(flat(page(admin, "/batches/" + launchedFrom))).contains(t.name() + " (cannot be verified)")
                .doesNotContain(t.name() + " (deleted)");

        // deleting stays possible and is journaled without the (possibly forged) jobs
        MvcResult delete = mvc.perform(post("/templates/" + t.id() + "/delete").session(admin).with(csrf())).andReturn();
        assertThat(delete.getResponse().getStatus()).isEqualTo(303);
        assertThat(store.damagedTemplate(t.id())).isEmpty();
        assertThat(journalRows("template.delete", t.name())).isNotEmpty();
        assertThat(jenkins.requests()).hasSize(requests);
    }

    // ------------------------------------------------------------------------------- launch

    @Test
    void launchingATemplateUsesTheFormRecordsTheTemplateAndLeavesTheCartAlone() throws Exception {
        String job = unique("launch/app");
        define(job, true, sJson("BRANCH", "main"));
        TemplateRecord t = template(unique("Nightly "), null, job);
        store.clearCart();
        String cartJob = unique("launch/cart");
        store.addToCart(JobName.parse(cartJob), 50);

        String html = page(admin, "/launch?template=" + t.id());
        assertCspClean(html, "template launch form");
        String f = flat(html);
        assertThat(f).contains("Launch template").contains(t.name())
                .contains("name=\"template\" value=\"" + t.id() + "\"")
                .contains("Default: the template name and the time (UTC)").doesNotContain("id=\"fill-last\"");
        String key = formKey(html);
        String field = "v.j:" + job + ":BRANCH";

        // the posted jobs must be the template's
        MvcResult forged = mvc.perform(post("/launch").session(admin).with(csrf()).param("source", "template")
                .param("template", Long.toString(t.id())).param("run", job, job).param("formKey", key)
                .param(field, "x").param("masterPassword", PASSWORD)).andReturn();
        assertThat(forged.getResponse().getStatus()).isEqualTo(400);
        MvcResult noPassword = mvc.perform(post("/launch").session(admin).with(csrf()).param("source", "template")
                .param("template", Long.toString(t.id())).param("run", job).param("formKey", key)
                .param(field, "x")).andReturn();
        assertThat(noPassword.getResponse().getStatus()).isEqualTo(400);
        Thread.sleep(200);
        assertThat(jenkins.requests("POST")).isEmpty();

        long n = redirectedBatch(mvc.perform(post("/launch").session(admin).with(csrf()).param("source", "template")
                .param("template", Long.toString(t.id())).param("run", job).param("formKey", key)
                .param(field, "release").param("masterPassword", PASSWORD)).andReturn());
        awaitPosts(1);
        BatchRecord b = store.batch(n).orElseThrow();
        assertThat(b.templateId()).isEqualTo(t.id());
        assertThat(b.templateName()).isEqualTo(t.name());
        assertThat(b.name()).startsWith(t.name() + "_");
        assertThat(store.cart()).extracting(JobName::fullName).containsExactly(cartJob);
        assertThat(journal.details(batchJournal(n, "batch.launch").orElseThrow().id()).document())
                .contains("\"templateId\":" + t.id()).contains("\"template\":\"" + t.name() + "\"");
        assertThat(flat(page(admin, "/batches/" + n))).contains("id=\"batch-template\"");
        store.clearCart();

        // the template list shows the launch and the form offers its values
        assertThat(flat(page(admin, "/templates?q=" + t.name()))).contains("href=\"/batches/" + n + "\"");
        String again = flat(page(admin, "/launch?template=" + t.id()));
        assertThat(again).contains("id=\"fill-last\"").contains("Fill from last launch (#" + n + ")")
                .contains("href=\"/launch?template=" + t.id() + "&amp;fill=last\"");
        String filled = flat(page(admin, "/launch?template=" + t.id() + "&fill=last"));
        assertThat(filled).contains("id=\"fill-summary\"").contains("Nothing changed in Jenkins since it ran.")
                .contains("value=\"release\"");

        // a changed default is marked like on a rerun; the old value is kept
        define(job, true, sJson("BRANCH", "develop"));
        String drifted = flat(page(admin, "/launch?template=" + t.id() + "&fill=last"));
        assertThat(drifted).contains("1 change in Jenkins since batch #" + n).contains("drift-default")
                .contains("value=\"release\"");

        // deleted template: nothing launched
        store.deleteTemplate(t.id());
        MvcResult gone = mvc.perform(post("/launch").session(admin).with(csrf()).param("source", "template")
                .param("template", Long.toString(t.id())).param("run", job).param("formKey", key)
                .param(field, "release").param("masterPassword", PASSWORD)).andReturn();
        assertThat(gone.getResponse().getStatus()).isEqualTo(404);
        assertThat(mvc.perform(get("/launch?template=" + t.id()).session(admin)).andReturn().getResponse().getStatus())
                .isEqualTo(404);
        Thread.sleep(200);
        assertThat(jenkins.requests("POST")).hasSize(1);
        assertThat(new String(jenkins.requests("POST").getFirst().body(), StandardCharsets.UTF_8))
                .isEqualTo("BRANCH=release");
    }

    @Test
    void fillingFromALastLaunchWithOtherJobsIsRefusedButTheFormStillWorks() throws Exception {
        String job = unique("fill/app");
        define(job, true, sJson("A", "x"));
        TemplateRecord t = template(unique("Fill "), null, job, job);
        store.insertBatch(new NewBatch("odd", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING, Instant.now(),
                Instant.now(), null, null, t.id(), t.name(), "password"), List.of(new NewRun(JobName.parse(job),
                JobKind.FREESTYLE, Map.of("A", "1"), List.of(new ParamDefinition("A", ParamKind.STRING, "x", null, null)))));
        String f = flat(page(admin, "/launch?template=" + t.id() + "&fill=last"));
        assertThat(f).contains("id=\"fill-error\"").contains("does not have the jobs of this template")
                .contains("id=\"launch-form\"");
        assertThat(jenkins.requests("POST")).isEmpty();
    }
}
