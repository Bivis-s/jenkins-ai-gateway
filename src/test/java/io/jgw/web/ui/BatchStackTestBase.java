package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.batch.BatchStatus;
import io.jgw.batch.BatchStore;
import io.jgw.batch.NewBatch;
import io.jgw.batch.NewRun;
import io.jgw.batch.RunRecord;
import io.jgw.batch.RunStatus;
import io.jgw.core.AllowRule;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.Limits;
import io.jgw.core.OperationCatalog;
import io.jgw.history.JournalFilter;
import io.jgw.history.JournalQueryService;
import io.jgw.history.JournalRow;
import io.jgw.jenkins.FakeJenkins;
import io.jgw.vault.CreatedAgentToken;
import io.jgw.vault.JenkinsConnectionUpdate;
import io.jgw.vault.VaultView;
import io.jgw.web.api.OperationLimiter;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The full application for the agent's batch operations: the real vault, batch store, journal, launcher and API
 * pipeline, and a fresh fake Jenkins per test. Each test gets its own agent token and its own job folder
 * ({@link #folder}); the policy, limits and Jenkins connection that a test changes are restored afterwards, because
 * every full-application test class shares one context.
 */
abstract class BatchStackTestBase extends UiTestBase {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final List<String> BATCH_OPERATIONS = List.of("batches.params", "batches.create", "batches.list",
            "batches.get", "batches.rerun", "batches.stop", "batches.download", "templates.list");
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    BatchStore store;
    @Autowired
    JournalQueryService journal;
    @Autowired
    OperationLimiter limiter;

    FakeJenkins jenkins;
    /** Unique job folder of this test, e.g. {@code bs17}. */
    String folder;
    /** Agent token of this test. */
    CreatedAgentToken token;

    private Set<String> enabledBefore;
    private List<AllowRule> rulesBefore;
    private Limits limitsBefore;

    @BeforeEach
    void setUpBatchStack() throws Exception {
        ensureUnlocked();
        VaultView v = view();
        enabledBefore = enabledOperations(v);
        rulesBefore = List.copyOf(v.rules());
        limitsBefore = v.limits();
        folder = "bs" + SEQ.incrementAndGet() + "x" + System.nanoTime() % 100_000;
        jenkins = FakeJenkins.http().json("/whoAmI/api/json", "{\"name\":\"gateway-test\",\"authenticated\":true}");
        connect(jenkins.baseUrl() + "/");
        enable(BATCH_OPERATIONS);
        limits(l -> withRates(l, Limits.MAX_TRIGGERS_PER_HOUR, Limits.MAX_STOPS_PER_HOUR));
        limiter.reset();
        token = vault.createAgentToken(PASSWORD.toCharArray(), revision(), "batch-agent-" + folder, null, true);
        jenkins.clearRequests();
        resetAttemptLimiter(); // every policy change verifies the master password; the test gets a fresh budget
    }

    @AfterEach
    void tearDownBatchStack() throws Exception {
        try {
            resetAttemptLimiter();
            ensureUnlocked();
            connect(fakeJenkinsUrl());
            VaultView v = view();
            Set<String> now = enabledOperations(v);
            List<String> off = now.stream().filter(id -> !enabledBefore.contains(id)).toList();
            List<String> on = enabledBefore.stream().filter(id -> !now.contains(id)).toList();
            if (!off.isEmpty()) {
                vault.setOperationsEnabled(PASSWORD.toCharArray(), revision(), off, false);
            }
            enable(on);
            vault.replaceRules(PASSWORD.toCharArray(), revision(), rulesBefore);
            vault.updateLimits(PASSWORD.toCharArray(), revision(), limitsBefore);
            vault.revokeAgentToken(PASSWORD.toCharArray(), revision(), token.id());
            limiter.reset();
        } finally {
            jenkins.close();
        }
    }

    /** Enables operations: reads together, each mutating one on its own (the only way the vault allows). */
    void enable(List<String> ids) {
        List<String> reads = ids.stream().filter(id -> !isMutating(id)).toList();
        if (!reads.isEmpty()) {
            vault.setOperationsEnabled(PASSWORD.toCharArray(), revision(), reads, true);
        }
        for (String id : ids.stream().filter(BatchStackTestBase::isMutating).toList()) {
            vault.setOperationEnabled(PASSWORD.toCharArray(), revision(), id, true);
        }
    }

    private static Set<String> enabledOperations(VaultView v) {
        return v.operations().stream().filter(VaultView.OperationView::enabled).map(VaultView.OperationView::id)
                .collect(Collectors.toSet());
    }

    // ------------------------------------------------------------------------------- policy

    void connect(String url) {
        vault.updateJenkinsConnection(PASSWORD.toCharArray(), revision(),
                new JenkinsConnectionUpdate(url, "gateway-test", JENKINS_TOKEN.toCharArray(), null, true));
    }

    void rule(String pattern, boolean read, boolean trigger, boolean stop) {
        vault.addRule(PASSWORD.toCharArray(), revision(), AllowRule.of(pattern, read, trigger, stop));
    }

    void rule(AllowRule rule) {
        vault.addRule(PASSWORD.toCharArray(), revision(), rule);
    }

    void limits(UnaryOperator<Limits> change) {
        vault.updateLimits(PASSWORD.toCharArray(), revision(), change.apply(view().limits()));
    }

    static Limits withRates(Limits l, int triggers, int stops) {
        return new Limits(l.connectTimeoutSeconds(), l.operationTimeoutSeconds(), triggers, stops,
                l.maxConcurrentOperations(), l.maxConcurrentDownloads(), l.logChunkBytes(), l.logScanBytes(),
                l.artifactMaxBytes(), l.artifactDownloadTimeoutSeconds(), l.pageSize(), l.maxBatchRuns(),
                l.draftsPerToken(), l.archiveMaxBytes(), l.archiveDownloadTimeoutSeconds());
    }

    static Limits withBatchLimits(Limits l, int maxBatchRuns, int draftsPerToken) {
        return new Limits(l.connectTimeoutSeconds(), l.operationTimeoutSeconds(), l.triggersPerHour(),
                l.stopsPerHour(), l.maxConcurrentOperations(), l.maxConcurrentDownloads(), l.logChunkBytes(),
                l.logScanBytes(), l.artifactMaxBytes(), l.artifactDownloadTimeoutSeconds(), l.pageSize(),
                maxBatchRuns, draftsPerToken, l.archiveMaxBytes(), l.archiveDownloadTimeoutSeconds());
    }

    // ------------------------------------------------------------------------------- fake Jenkins

    /** {@code a/b} -> {@code /job/a/job/b}. */
    static String path(String job) {
        StringBuilder b = new StringBuilder();
        for (String s : job.split("/")) {
            b.append("/job/").append(s);
        }
        return b.toString();
    }

    /** A job of this test's folder: {@code <folder>/<name>}. */
    String job(String name) {
        return folder + "/" + name;
    }

    /** Defines a freestyle job with these parameter definitions (JSON objects) that queues item {@code queueId}. */
    void define(String job, boolean buildable, long queueId, String... params) {
        String name = job.substring(job.lastIndexOf('/') + 1);
        jenkins.json(path(job) + "/api/json", "{\"_class\":\"hudson.model.FreeStyleProject\",\"fullName\":\"" + job
                + "\",\"name\":\"" + name + "\",\"buildable\":" + buildable + ",\"property\":[{\"_class\":"
                + "\"hudson.model.ParametersDefinitionProperty\",\"parameterDefinitions\":[" + String.join(",", params)
                + "]}]}");
        jenkins.queueOnPost(path(job) + "/buildWithParameters", queueId);
    }

    static String sJson(String name, String def) {
        return "{\"_class\":\"hudson.model.StringParameterDefinition\",\"name\":\"" + name
                + "\",\"defaultParameterValue\":{\"value\":\"" + def + "\"}}";
    }

    static String sJson(String name, String def, String description) {
        return "{\"_class\":\"hudson.model.StringParameterDefinition\",\"name\":\"" + name
                + "\",\"description\":\"" + description + "\",\"defaultParameterValue\":{\"value\":\"" + def + "\"}}";
    }

    static String cJson(String name, String... choices) {
        return "{\"_class\":\"hudson.model.ChoiceParameterDefinition\",\"name\":\"" + name
                + "\",\"defaultParameterValue\":{\"value\":\"" + choices[0] + "\"},\"choices\":[\""
                + String.join("\",\"", choices) + "\"]}";
    }

    static String pwJson(String name) {
        return "{\"_class\":\"hudson.model.PasswordParameterDefinition\",\"name\":\"" + name + "\"}";
    }

    /** Requests of the fake Jenkins other than the connection check. */
    List<FakeJenkins.Recorded> upstream() {
        return jenkins.requests().stream().filter(r -> !r.path().equals("/whoAmI/api/json")).toList();
    }

    void awaitPosts(int count) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (jenkins.requests("POST").size() < count && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
        Thread.sleep(200); // nothing else may follow
        assertThat(jenkins.requests("POST")).hasSize(count);
    }

    // ------------------------------------------------------------------------------- store fixtures

    static NewRun run(String job) {
        return new NewRun(JobName.parse(job), JobKind.FREESTYLE, Map.of(), List.of());
    }

    /** A launched batch from the UI with these runs, all still PENDING and unsent. */
    long launched(String name, List<NewRun> runs) {
        Instant t = Instant.now().minusSeconds(600);
        return store.insertBatch(new NewBatch(name, BatchStore.UI_SOURCE, null, BatchStatus.RUNNING, t, t, null, null,
                null, null, "password"), runs);
    }

    /** Moves run {@code position} of {@code batch} to QUEUED with {@code queueId}. */
    void queued(long batch, int position, long queueId) {
        assertThat(store.markSending(batch, position)).isTrue();
        store.updateRun(runOf(batch, position).update().status(RunStatus.QUEUED).queueId(queueId)
                .queued(Instant.now()).build());
    }

    /** Moves run {@code position} through QUEUED to {@code status} with build {@code build}. */
    void finished(long batch, int position, RunStatus status, int build) {
        queued(batch, position, 5000L + batch * 10 + position);
        store.updateRun(runOf(batch, position).update().status(status).build(build).started(Instant.now())
                .finished(Instant.now()).build());
    }

    RunRecord runOf(long batch, int position) {
        return store.runs(batch).stream().filter(r -> r.position() == position).findFirst().orElseThrow();
    }

    /** Number of the newest batch (0 if none): numbers are assigned in order, so it grows with every stored batch. */
    long newestBatch() {
        return store.scanNewestFirst(Long.MAX_VALUE, 1).stream().findFirst().map(b -> b.number()).orElse(0L);
    }

    // ------------------------------------------------------------------------------- API calls

    MvcResult apiGet(String target) throws Exception {
        return apiGet(token.plaintext(), target);
    }

    MvcResult apiGet(String bearer, String target) throws Exception {
        return mvc.perform(get("/api/v1" + target).header("Authorization", "Bearer " + bearer)).andReturn();
    }

    MvcResult apiPost(String target, String json) throws Exception {
        return mvc.perform(apiPostRequest(target, json).header("Authorization", "Bearer " + token.plaintext()))
                .andReturn();
    }

    static MockHttpServletRequestBuilder apiPostRequest(String target, String json) {
        return MockMvcRequestBuilders.post("/api/v1" + target).header("Host", HOST)
                .contentType(MediaType.APPLICATION_JSON).content(json.getBytes(StandardCharsets.UTF_8));
    }

    /** The {@code result} of a 200 answer. */
    static JsonNode ok(MvcResult r) throws Exception {
        assertThat(r.getResponse().getStatus()).as(body(r)).isEqualTo(200);
        return JSON.readTree(body(r)).get("result");
    }

    /** The error body of an answer with {@code status} and {@code code}. */
    static JsonNode error(MvcResult r, int status, String code) throws Exception {
        assertThat(r.getResponse().getStatus()).as(body(r)).isEqualTo(status);
        JsonNode e = JSON.readTree(body(r));
        assertThat(e.get("code").asString()).isEqualTo(code);
        return e;
    }

    /** An error body without its request id, for byte-for-byte comparisons. */
    static String withoutRequestId(MvcResult r) throws Exception {
        return body(r).replaceAll("\"requestId\"\\s*:\\s*\"[^\"]*\"", "\"requestId\":\"-\"");
    }

    static List<String> texts(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asString()));
        return out;
    }

    // ------------------------------------------------------------------------------- journal

    /** Journal rows of {@code batch} for {@code operation}; journal writes are asynchronous. */
    List<JournalRow> journalRows(long batch, String operation, int atLeast) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        List<JournalRow> rows;
        do {
            rows = journal.search(JournalFilter.all().withBatch(batch), 100, 0).rows().stream()
                    .filter(r -> r.operation().equals(operation)).toList();
            if (rows.size() >= atLeast) {
                Thread.sleep(150); // a second record would arrive now
                return journal.search(JournalFilter.all().withBatch(batch), 100, 0).rows().stream()
                        .filter(r -> r.operation().equals(operation)).toList();
            }
            Thread.sleep(25);
        } while (System.currentTimeMillis() < deadline);
        return rows;
    }

    static boolean isMutating(String id) {
        return OperationCatalog.get(id).riskClass() == io.jgw.core.RiskClass.MUTATE;
    }
}
