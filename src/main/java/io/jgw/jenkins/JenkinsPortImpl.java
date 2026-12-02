package io.jgw.jenkins;

import io.jgw.core.ArtifactStream;
import io.jgw.core.BuildInfo;
import io.jgw.core.BuildRef;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.IndexedJob;
import io.jgw.core.JenkinsCall;
import io.jgw.core.JenkinsPort;
import io.jgw.core.JobDefinition;
import io.jgw.core.JobIndex;
import io.jgw.core.JobItem;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.LastBuild;
import io.jgw.core.LogStream;
import io.jgw.core.MutationOutcome;
import io.jgw.core.OperationCatalog;
import io.jgw.core.ParamDefinition;
import io.jgw.core.QueueItemState;
import io.jgw.core.SecretLeakDetector;
import io.jgw.core.StageInfo;
import io.jgw.core.StageLog;
import io.jgw.core.TestSummary;
import io.jgw.core.TriggerOutcome;
import io.jgw.core.TriggerParameters;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.Function;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * {@link JenkinsPort} on the same client as the operation handlers ({@link JenkinsSession}: configured origin only,
 * no redirects for API requests, bounded and secret-scanned JSON, deadline and cancellation). Every method verifies
 * Jenkins' {@code fullName} of the items it reads (decision B3) and builds paths only from validated job names.
 * Unexpected runtime failures become a safe {@code UPSTREAM_ERROR}, as in {@link JenkinsOperationHandler}.
 *
 * <p>Downloads: {@link #openArtifact} requests only a path from Jenkins' own artifact list of the same build and
 * follows redirects only within the build's {@code /artifact/} path, as {@code artifacts.download} does;
 * {@link #openConsole} reads {@code consoleText} without redirects and scans it while it is read; it first asks Jenkins
 * whether the log is still being written (decision D12).
 *
 * <p>The two state-changing requests besides the trigger are {@link #cancelQueueItem} (only for a waiting item whose {@code task.url} is the expected job, decision H7) and
 * {@link #stopBuild} (only for a running build, decision C12); each sends at most one POST and never retries it.
 */
@Component
public class JenkinsPortImpl implements JenkinsPort {

    /** Items of one folder level. */
    static final int MAX_CHILDREN = 2000;
    /** Levels of the whole-tree index. */
    static final int INDEX_DEPTH = 8;
    /** Items per level of the whole-tree index. */
    static final int INDEX_PER_LEVEL = 5000;
    /** Items of the whole-tree index in total. */
    static final int INDEX_MAX_ITEMS = 20_000;

    /** Parameter definitions without descriptions: enough to decide whether a job can be launched. */
    static final String CHILD_PARAMS_TREE = "property[parameterDefinitions[name,type,defaultParameterValue[value],choices]]";
    static final String CHILD_TREE = "jobs[name,fullName,_class,color,buildable," + Jobs.CONTAINER_PROBE_TREE
            + ",lastBuild[number,result,building,timestamp]," + CHILD_PARAMS_TREE + "]{0," + MAX_CHILDREN + "}";
    static final String INDEX_TREE = indexTree(INDEX_DEPTH);
    /** Builds of a job scanned for a queue id when Jenkins has forgotten the queue item. */
    static final int MAX_QUEUE_SCAN = 100;
    /** Longest queue {@code why} text kept. */
    static final int MAX_WHY = 1000;
    /** {@code _class} of a queue item that has left the queue (cancelled, or taken by an executor). */
    static final String LEFT_ITEM_CLASS = "hudson.model.Queue$LeftItem";
    /** Longest stage name kept. */
    static final int MAX_STAGE_NAME = 256;
    static final String BUILD_TREE = "number,result,building,timestamp,duration,estimatedDuration,"
            + "actions[failCount,skipCount,totalCount]";
    /** Statuses of {@code wfapi/runs} entries that count as completed builds for the slow-stage history. */
    static final Set<String> COMPLETED_RUN_STATUSES = Set.of("SUCCESS", "UNSTABLE", "FAILED");
    /** Artifacts of one build read for downloads. */
    static final int MAX_ARTIFACTS = 10_000;
    static final String ARTIFACTS_TREE = "artifacts[relativePath,fileName]{0," + MAX_ARTIFACTS + "}";
    static final String NOT_AN_ARTIFACT = "The path is not an artifact of this build.";

    private final JenkinsClientFactory clients;

    public JenkinsPortImpl(JenkinsClientFactory clients) {
        this.clients = clients;
    }

    /** {@code fullName,_class,jobs[fullName,_class,jobs[...]{0,5000}]{0,5000}} with {@code depth} levels of jobs. */
    static String indexTree(int depth) {
        String inner = "fullName,_class";
        for (int i = 0; i < depth; i++) {
            inner = "fullName,_class,jobs[" + inner + "]{0," + INDEX_PER_LEVEL + "}";
        }
        // the root itself has no fullName/_class worth reading; only its jobs
        return inner.substring("fullName,_class,".length());
    }

    // ================================================================================================ reads

    @Override
    public List<JobItem> children(JenkinsCall c, Optional<JobName> folder) {
        return run(c, s -> {
            JsonNode node;
            if (folder.isPresent()) {
                node = Jobs.fetchJob(s, folder.get(), "_class," + CHILD_TREE);
                if (!Jobs.isContainer(node)) {
                    throw GatewayException.invalidArgument("folder", "The item is not a folder.");
                }
            } else {
                node = s.getJson("/api/json" + Json.tree(CHILD_TREE), "Jenkins root not found.");
            }
            List<JobItem> items = new ArrayList<>();
            for (JsonNode child : Json.array(node, "jobs")) {
                JobItem item = item(child, folder);
                if (item != null) {
                    items.add(item);
                }
            }
            return List.copyOf(items);
        });
    }

    /** One child of a folder listing, or {@code null} if its names do not fit the folder or cannot be addressed. */
    private static JobItem item(JsonNode child, Optional<JobName> folder) {
        String name = Json.text(child, "name");
        String fullName = Json.text(child, "fullName");
        JobName full;
        try {
            full = folder.map(f -> f.child(name)).orElseGet(() -> JobName.topLevel(name));
        } catch (RuntimeException e) {
            return null; // a name the gateway cannot address is never shown
        }
        if (fullName == null || !fullName.equals(full.fullName())) {
            return null; // Jenkins' own full name must be exactly folder + "/" + name (decision B3)
        }
        JobKind kind = Jobs.kind(child);
        if (kind.isContainer()) {
            return new JobItem(full, full.name(), kind, false, null, List.of());
        }
        String color = Json.text(child, "color");
        boolean disabled = (color != null && color.startsWith("disabled"))
                || (child.has("buildable") && !Json.bool(child, "buildable"));
        LastBuild last = null;
        JsonNode lb = Json.object(child, "lastBuild");
        Long number = Json.integer(lb, "number");
        if (number != null && number >= 1 && number <= Integer.MAX_VALUE) {
            Long ts = Json.integer(lb, "timestamp");
            last = new LastBuild(number.intValue(), Jobs.result(lb), Json.bool(lb, "building"),
                    ts == null || ts <= 0 ? null : Instant.ofEpochMilli(ts));
        }
        return new JobItem(full, full.name(), kind, disabled, last,
                List.copyOf(ParameterDefinitions.parse(child).values()));
    }

    @Override
    public JobIndex index(JenkinsCall c) {
        return run(c, s -> {
            JsonNode root = s.getJson("/api/json" + Json.tree(INDEX_TREE), "Jenkins root not found.");
            List<IndexedJob> out = new ArrayList<>();
            boolean[] truncated = new boolean[1];
            collect(root, Optional.empty(), 1, out, truncated);
            return new JobIndex(out, truncated[0]);
        });
    }

    private static void collect(JsonNode parent, Optional<JobName> parentName, int level, List<IndexedJob> out,
                                boolean[] truncated) {
        int count = 0;
        for (JsonNode item : Json.array(parent, "jobs")) {
            count++;
            if (out.size() >= INDEX_MAX_ITEMS) {
                truncated[0] = true;
                return;
            }
            String raw = Json.text(item, "fullName");
            JobName name;
            try {
                name = JobName.parse(raw);
            } catch (GatewayException e) {
                continue; // a name the gateway cannot address is never listed (nor its subtree)
            }
            if (!name.parent().equals(parentName)) {
                continue; // must sit directly below the item it was listed in (decision B3)
            }
            JobKind kind = Jobs.kind(item);
            out.add(new IndexedJob(name, kind));
            if (kind.isContainer()) {
                if (level >= INDEX_DEPTH) {
                    truncated[0] = true; // children of the deepest level were not requested
                } else {
                    collect(item, Optional.of(name), level + 1, out, truncated);
                }
            }
        }
        if (count >= INDEX_PER_LEVEL) {
            truncated[0] = true;
        }
    }

    @Override
    public Optional<JobDefinition> definition(JenkinsCall c, JobName job) {
        return run(c, s -> {
            JsonNode n;
            try {
                n = Jobs.fetchJob(s, job, "_class,buildable," + ParameterDefinitions.TREE + "," + Jobs.CONTAINER_PROBE_TREE);
            } catch (GatewayException e) {
                if (e.code() == ErrorCode.NOT_FOUND) {
                    return Optional.empty();
                }
                throw e;
            }
            JobKind kind = Jobs.kind(n);
            boolean buildable = !kind.isContainer() && Json.bool(n, "buildable");
            return Optional.of(new JobDefinition(job, kind, buildable, List.copyOf(ParameterDefinitions.parse(n).values())));
        });
    }

    private <T> T run(JenkinsCall c, Function<JenkinsSession, T> work) {
        c.cancellation().throwIfCancelled();
        try {
            return work.apply(clients.session(c));
        } catch (GatewayException e) {
            throw e;
        } catch (RuntimeException e) {
            throw GatewayException.unexpectedUpstream(e);
        }
    }

    // ================================================================================================ launch

    @Override
    public TriggerOutcome trigger(JenkinsCall c, JobName job, Map<String, String> values,
                                  Map<String, List<String>> constraintsOrNull, TriggerParameters.Mode mode,
                                  String fieldPrefix) {
        c.cancellation().throwIfCancelled();
        JenkinsSession s;
        JsonNode n;
        try {
            s = clients.session(c);
            n = TriggerCore.definition(s, job);
        } catch (GatewayException e) {
            if (e.code() == ErrorCode.NOT_FOUND) {
                return new TriggerOutcome.Skipped(TriggerOutcome.SkipReason.NOT_FOUND);
            }
            throw e;
        } catch (RuntimeException e) {
            throw GatewayException.unexpectedUpstream(e);
        }
        List<ParamDefinition> defs;
        Map<String, String> form;
        try {
            JobKind kind = Jobs.kind(n);
            if (kind.isContainer()) {
                return new TriggerOutcome.Skipped(TriggerOutcome.SkipReason.CONTAINER);
            }
            if (!TriggerCore.buildable(n)) {
                return new TriggerOutcome.Skipped(TriggerOutcome.SkipReason.DISABLED);
            }
            defs = List.copyOf(ParameterDefinitions.parse(n).values());
            if (mode == TriggerParameters.Mode.ALL_SUPPORTED && !TriggerParameters.batchBlockers(defs).isEmpty()) {
                return new TriggerOutcome.Skipped(TriggerOutcome.SkipReason.UNSUPPORTED);
            }
        } catch (RuntimeException e) {
            throw GatewayException.unexpectedUpstream(e);
        }
        try {
            form = TriggerParameters.check(defs, values, constraintsOrNull, mode, fieldPrefix);
        } catch (GatewayException e) {
            return new TriggerOutcome.Refused(e);
        }
        // From here on the POST may reach Jenkins: never thrown, never retried (invariant 7, decision C10).
        try {
            TriggerCore.Post post = TriggerCore.post(s, job, !defs.isEmpty(), form);
            if (!(post instanceof TriggerCore.Answered answered)) {
                return new TriggerOutcome.Unknown(form, defs);
            }
            Optional<GatewayException> error = TriggerCore.error(answered.status());
            if (error.isPresent()) {
                return new TriggerOutcome.Failed(error.get());
            }
            Optional<Long> queueId = TriggerCore.queueId(answered.location());
            return queueId.<TriggerOutcome>map(q -> new TriggerOutcome.Queued(q, form, defs))
                    .orElseGet(() -> new TriggerOutcome.QueuedWithoutId(form, defs));
        } catch (UpstreamException e) {
            return new TriggerOutcome.Failed(e); // Jenkins answered with an error, or no connection was made
        } catch (RuntimeException e) {
            return new TriggerOutcome.Unknown(form, defs); // cancelled or failed while the request may be in flight
        }
    }

    // ================================================================================================ tracking

    @Override
    public QueueItemState queueItem(JenkinsCall c, long queueId) {
        requirePositive(queueId);
        return run(c, s -> {
            Optional<JsonNode> found = s.getJsonIfFound(queuePath(queueId));
            if (found.isEmpty()) {
                return new QueueItemState(QueueItemState.State.GONE, null, null, Optional.empty());
            }
            JsonNode item = found.get();
            Optional<JobName> job = QueueGetHandler.jobOf(s, item);
            QueueGetHandler.State st = QueueGetHandler.state(item);
            return switch (st.state()) {
                case "cancelled" -> new QueueItemState(QueueItemState.State.CANCELLED, null, null, job);
                case "started" -> new QueueItemState(QueueItemState.State.STARTED, null, buildNumber(st.build()), job);
                default -> leftWithoutBuild(item)
                        ? new QueueItemState(QueueItemState.State.LEFT, null, null, job)
                        : new QueueItemState(QueueItemState.State.WAITING,
                                Json.cut(LogText.cleanMultiline(Json.text(item, "why")), MAX_WHY), null, job);
            };
        });
    }

    /**
     * An item that {@link QueueGetHandler#state} calls waiting (neither cancelled nor with a build number) but whose
     * {@code _class} is Jenkins' {@code LeftItem}: an executor took it and the build does not exist yet
     * (integration/jenkins/API-NOTES.md, summary item 17). Only the internal batch code makes this distinction; the
     * agent's {@code queue.get} still reports such an item as waiting.
     */
    static boolean leftWithoutBuild(JsonNode item) {
        return LEFT_ITEM_CLASS.equals(Json.text(item, "_class"));
    }

    @Override
    public OptionalInt buildByQueueId(JenkinsCall c, JobName job, long queueId) {
        requirePositive(queueId);
        return run(c, s -> {
            JsonNode n;
            try {
                n = Jobs.fetchJob(s, job, "builds[number,queueId]{0," + MAX_QUEUE_SCAN + "}");
            } catch (GatewayException e) {
                if (e.code() == ErrorCode.NOT_FOUND) {
                    return OptionalInt.empty();
                }
                throw e;
            }
            for (JsonNode b : Json.array(n, "builds")) {
                Long q = Json.integer(b, "queueId");
                Long number = Json.integer(b, "number");
                if (q != null && q == queueId && number != null && number >= 1 && number <= Integer.MAX_VALUE) {
                    return OptionalInt.of(number.intValue());
                }
            }
            return OptionalInt.empty();
        });
    }

    @Override
    public Optional<BuildInfo> build(JenkinsCall c, JobName job, int number) {
        requirePositive(number);
        return run(c, s -> {
            if (!jobExists(s, job)) {
                return Optional.empty();
            }
            Optional<JsonNode> found = s.getJsonIfFound(Jobs.buildPath(job, number) + "/api/json"
                    + Json.tree(BUILD_TREE));
            if (found.isEmpty()) {
                return Optional.empty();
            }
            JsonNode b = found.get();
            if (Jobs.number(b) != number) {
                throw UpstreamException.of(UpstreamException.Kind.PROTOCOL, "Jenkins returned another build.");
            }
            Long ts = Json.integer(b, "timestamp");
            Long duration = Json.integer(b, "duration");
            Long estimated = Json.integer(b, "estimatedDuration");
            return Optional.of(new BuildInfo(number, Jobs.result(b), Json.bool(b, "building"),
                    ts == null || ts <= 0 ? null : Instant.ofEpochMilli(ts),
                    duration == null || duration < 0 ? 0 : duration, estimated == null ? -1 : estimated, tests(b)));
        });
    }

    /** Test counts from the build's test result action ({@code totalCount}), or {@code null} without a report. */
    private static TestSummary tests(JsonNode build) {
        for (JsonNode action : Json.array(build, "actions")) {
            Long total = Json.integer(action, "totalCount");
            if (total == null) {
                continue;
            }
            Long failed = Json.integer(action, "failCount");
            Long skipped = Json.integer(action, "skipCount");
            long f = failed == null ? 0 : failed;
            long k = skipped == null ? 0 : skipped;
            if (total < 0 || f < 0 || k < 0 || total > Integer.MAX_VALUE || f > Integer.MAX_VALUE
                    || k > Integer.MAX_VALUE) {
                return null;
            }
            return new TestSummary(total.intValue(), (int) f, (int) k);
        }
        return null;
    }

    @Override
    public Optional<List<StageInfo>> stages(JenkinsCall c, JobName job, int number) {
        requirePositive(number);
        return run(c, s -> {
            if (!jobExists(s, job)) {
                return Optional.empty();
            }
            Optional<JsonNode> d = s.getJsonIfFound(Jobs.buildPath(job, number) + "/wfapi/describe");
            if (d.isEmpty()) {
                return Optional.empty();
            }
            List<StageInfo> out = new ArrayList<>();
            for (JsonNode st : Json.array(d.get(), "stages")) {
                if (out.size() >= StagesListHandler.MAX_STAGES) {
                    break;
                }
                String id = Json.text(st, "id");
                Long start = Json.integer(st, "startTimeMillis");
                Long duration = Stages.duration(st);
                out.add(new StageInfo(id != null && Stages.NODE_ID.matcher(id).matches() ? id : null,
                        stageName(Json.text(st, "name")), StagesListHandler.status(Json.text(st, "status")),
                        start == null || start <= 0 ? null : Instant.ofEpochMilli(start),
                        duration == null || duration < 0 ? 0 : duration));
            }
            return Optional.of(List.copyOf(out));
        });
    }

    @Override
    public Map<String, List<Long>> recentStageDurations(JenkinsCall c, JobName job, int completedRuns) {
        if (completedRuns < 1) {
            throw new IllegalArgumentException("completedRuns must be positive");
        }
        return run(c, s -> {
            if (!jobExists(s, job)) {
                return Map.of();
            }
            Optional<JsonNode> found = s.getJsonIfFound(job.toJenkinsPath() + "/wfapi/runs");
            if (found.isEmpty() || !found.get().isArray()) {
                return Map.of();
            }
            List<JsonNode> runs = new ArrayList<>();
            for (JsonNode r : found.get().values()) {
                if (COMPLETED_RUN_STATUSES.contains(Json.text(r, "status"))) {
                    runs.add(r);
                }
            }
            // newest first, whatever order Jenkins used
            runs.sort(Comparator.comparingLong(JenkinsPortImpl::runId).reversed());
            Map<String, List<Long>> out = new LinkedHashMap<>();
            for (JsonNode r : runs.subList(0, Math.min(completedRuns, runs.size()))) {
                int stages = 0;
                for (JsonNode st : Json.array(r, "stages")) {
                    if (++stages > StagesListHandler.MAX_STAGES) {
                        break;
                    }
                    String status = Json.text(st, "status");
                    Long duration = Stages.duration(st);
                    String name = stageName(Json.text(st, "name"));
                    if (name == null || duration == null || duration < 0 || "IN_PROGRESS".equals(status)
                            || "NOT_EXECUTED".equals(status)) {
                        continue;
                    }
                    out.computeIfAbsent(name, k -> new ArrayList<>()).add(duration);
                }
            }
            Map<String, List<Long>> copy = new LinkedHashMap<>();
            out.forEach((k, v) -> copy.put(k, List.copyOf(v)));
            return Collections.unmodifiableMap(copy);
        });
    }

    private static long runId(JsonNode run) {
        String id = Json.text(run, "id");
        try {
            return id == null ? -1 : Long.parseLong(id);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** A stage name as the batch page and the slow-stage rule compare it: one line, at most 256 characters. */
    static String stageName(String raw) {
        String name = LogText.cleanMultiline(raw);
        return name == null ? null : Json.cut(name.replace('\n', ' '), MAX_STAGE_NAME);
    }

    // ================================================================================================ stop

    @Override
    public MutationOutcome cancelQueueItem(JenkinsCall c, long queueId, JobName expectedJob) {
        requirePositive(queueId);
        return run(c, s -> {
            Optional<JsonNode> found = s.getJsonIfFound(queuePath(queueId));
            if (found.isEmpty()) {
                return MutationOutcome.ALREADY_LEFT_QUEUE;
            }
            Optional<JobName> job = QueueGetHandler.jobOf(s, found.get());
            if (job.isEmpty() || !job.get().equals(expectedJob)) {
                return MutationOutcome.JOB_MISMATCH; // never cancel an item that is not a build of the run's job
            }
            if (!QueueGetHandler.state(found.get()).state().equals("waiting") || leftWithoutBuild(found.get())) {
                return MutationOutcome.ALREADY_LEFT_QUEUE; // no POST: the item is no longer in the queue
            }
            // the one cancel request, never retried; the id is a positive number (integration/jenkins/API-NOTES.md)
            int status = s.post("/queue/cancelItem?id=" + queueId, null).status();
            if ((status >= 200 && status < 300) || status == 302 || status == 303) {
                return MutationOutcome.SENT;
            }
            if (status == 404 || status == 422 || status == 500) {
                // Jenkins no longer had a cancellable item: it answers 500 for an item that left the queue between
                // the read above and this POST (integration/jenkins/API-NOTES.md, summary item 14; decision H7). The
                // caller reads the item again and acts on its real state; nothing is re-sent.
                return MutationOutcome.ALREADY_LEFT_QUEUE;
            }
            throw JenkinsSession.statusError(status);
        });
    }

    @Override
    public MutationOutcome stopBuild(JenkinsCall c, JobName job, int number) {
        requirePositive(number);
        return run(c, s -> {
            JsonNode item = Jobs.fetchJob(s, job, Jobs.CONTAINER_PROBE_TREE);
            if (Jobs.isContainer(item)) {
                throw new GatewayException(ErrorCode.UNSUPPORTED_OBJECT,
                        "The item is a folder or multibranch project, not a job with builds.", "job", null);
            }
            Optional<JsonNode> b = s.getJsonIfFound(Jobs.buildPath(job, number) + "/api/json"
                    + Json.tree("number,building"));
            if (b.isEmpty() || !Json.bool(b.get(), "building")) {
                return MutationOutcome.NOT_RUNNING; // finished or unknown: nothing is sent (decision C12)
            }
            BuildsStopHandler.sendStop(s, job, number);
            return MutationOutcome.SENT;
        });
    }

    @Override
    public StageLog stageLog(JenkinsCall c, JobName job, int number, String nodeId, int maxBytes) {
        requirePositive(number);
        if (nodeId == null || !Stages.NODE_ID.matcher(nodeId).matches()
                || OperationCatalog.STAGE_FIRST_FAILED.equals(nodeId)) {
            throw GatewayException.invalidArgument("stage", "Unknown stage.");
        }
        if (maxBytes < 1) {
            throw new IllegalArgumentException("maxBytes must be positive");
        }
        return run(c, s -> {
            Stages.Run r = Stages.describe(s, job, BuildRef.ofNumber(number));
            StagesLogHandler.Selected selected = StagesLogHandler.select(r, nodeId, null);
            StagesLogHandler.StageText text = StagesLogHandler.read(s, job, r.number(), selected.id(), maxBytes,
                    Stages.finished(r.describe()));
            return new StageLog(new String(text.body(), StandardCharsets.UTF_8), text.truncated(), selected.status());
        });
    }

    private static boolean jobExists(JenkinsSession s, JobName job) {
        try {
            Jobs.fetchJob(s, job, null);
            return true;
        } catch (GatewayException e) {
            if (e.code() == ErrorCode.NOT_FOUND) {
                return false;
            }
            throw e;
        }
    }

    private static String queuePath(long queueId) {
        return "/queue/item/" + queueId + "/api/json" + Json.tree(QueueGetHandler.TREE);
    }

    private static Integer buildNumber(Long n) {
        if (n == null || n < 1 || n > Integer.MAX_VALUE) {
            throw UpstreamException.of(UpstreamException.Kind.PROTOCOL,
                    "Jenkins returned a build without a valid number.");
        }
        return n.intValue();
    }

    private static void requirePositive(long id) {
        if (id < 1) {
            throw new IllegalArgumentException("ids and build numbers are positive");
        }
    }

    // ================================================================================================ downloads

    @Override
    public Optional<List<String>> artifacts(JenkinsCall c, JobName job, int number) {
        requirePositive(number);
        return run(c, s -> artifactList(s, job, number));
    }

    /** Jenkins' own artifact list of a build (job {@code fullName} verified); empty for an unknown job or build. */
    private static Optional<List<String>> artifactList(JenkinsSession s, JobName job, int number) {
        if (!jobExists(s, job)) {
            return Optional.empty();
        }
        Optional<JsonNode> found = s.getJsonIfFound(Jobs.buildPath(job, number) + "/api/json"
                + Json.tree("number," + ARTIFACTS_TREE));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        if (Jobs.number(found.get()) != number) {
            throw UpstreamException.of(UpstreamException.Kind.PROTOCOL, "Jenkins returned another build.");
        }
        Set<String> paths = new LinkedHashSet<>();
        for (ArtifactsListHandler.Artifact a : ArtifactsListHandler.artifacts(found.get())) {
            paths.add(a.relativePath());
        }
        return Optional.of(List.copyOf(paths));
    }

    @Override
    public ArtifactStream openArtifact(JenkinsCall c, JobName job, int number, String relativePath) {
        requirePositive(number);
        if (relativePath == null || relativePath.isEmpty()) {
            throw new IllegalArgumentException("relativePath must not be empty");
        }
        return run(c, s -> {
            List<String> listed = artifactList(s, job, number)
                    .orElseThrow(() -> JenkinsSession.notFound(Jobs.BUILD_NOT_FOUND));
            if (!listed.contains(relativePath)) {
                // only a path from Jenkins' own list of the same build is ever requested (invariant 8)
                throw JenkinsSession.notFound(NOT_AN_ARTIFACT);
            }
            UpstreamResponse r = ArtifactsDownloadHandler.open(s, job, number, relativePath);
            return new ArtifactStream(r.contentLength(), r.body());
        });
    }

    @Override
    public LogStream openConsole(JenkinsCall c, JobName job, int number) {
        requirePositive(number);
        return run(c, s -> {
            Jobs.fetchJob(s, job, null); // fullName verified (decision B3); NOT_FOUND for an unknown job
            boolean live = Jobs.logStillWritten(s, job, number); // before the log is opened (decision D12)
            UpstreamResponse r = Jobs.openConsoleText(s, job, number);
            return new LogStream(new ScanningStream(r.body(), s.newScanner()), live);
        });
    }

    /** A text body that fails with {@link LogStream.SecretFound} (and is closed) as soon as a secret is complete. */
    static final class ScanningStream extends FilterInputStream {
        private final SecretLeakDetector.Scanner scanner;

        ScanningStream(InputStream in, SecretLeakDetector.Scanner scanner) {
            super(in);
            this.scanner = scanner;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n == -1 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (scanner.found()) {
                throw new LogStream.SecretFound();
            }
            int n = super.read(b, off, len);
            if (n > 0 && scanner.feed(b, off, n)) {
                close();
                throw new LogStream.SecretFound();
            }
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            throw new IOException("skipping would bypass the secret scan");
        }
    }
}
