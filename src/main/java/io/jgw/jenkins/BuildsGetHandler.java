package io.jgw.jenkins;

import io.jgw.core.BuildRef;
import io.jgw.core.JobName;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * {@code builds.get}: build status, parameters (never values of password/credentials or other secret-like
 * parameter values), causes, short changeset, artifact count. With {@code waitSeconds > 0} the build is polled
 * (by its resolved number, so an alias cannot move) every {@value #POLL_SECONDS} s until it finishes, the wait
 * expires or the deadline approaches.
 */
@Component
public class BuildsGetHandler extends JenkinsOperationHandler {

    static final int POLL_SECONDS = 2;
    static final int MAX_CHANGES = 20;
    static final int MAX_MESSAGE = 200;
    static final int MAX_PARAM_VALUE = 4096;
    static final int MAX_DISPLAY_NAME = 500;
    static final int MAX_PARAM_NAME = 256;
    static final int MAX_CAUSE = 500;
    static final int MAX_CAUSES = 50;
    static final int MAX_AUTHOR = 200;
    private static final String TREE = "displayName,result,building,timestamp,duration,estimatedDuration,"
            + "actions[parameters[name,value],causes[shortDescription]],"
            + "changeSets[items[commitId,msg,author[fullName]]],changeSet[items[commitId,msg,author[fullName]]],"
            + "artifacts[relativePath]";

    public BuildsGetHandler(JenkinsClientFactory clients) {
        super("builds.get", clients);
    }

    @Override
    OperationResult run(OperationRequest request, OperationContext context, JenkinsSession s) {
        JobName job = request.job().orElseThrow();
        BuildRef ref = request.build().orElse(BuildRef.ofAlias(BuildRef.Alias.lastBuild));
        long waitSeconds = request.params().integer("waitSeconds").orElse(0L);
        Instant started = Instant.now();
        Jobs.fetchJob(s, job, null);
        JsonNode b = Jobs.fetchBuild(s, job, ref, TREE);
        int number = Jobs.number(b);
        if (waitSeconds > 0 && Json.bool(b, "building")) {
            Instant waitUntil = started.plusSeconds(waitSeconds);
            Instant latest = s.deadline().minus(reserve(s));
            if (latest.isBefore(waitUntil)) {
                waitUntil = latest;
            }
            boolean building = true;
            while (building && Instant.now().isBefore(waitUntil)) {
                Duration left = Duration.between(Instant.now(), waitUntil);
                s.sleep(left.compareTo(Duration.ofSeconds(POLL_SECONDS)) < 0 ? left : Duration.ofSeconds(POLL_SECONDS));
                JsonNode poll = Jobs.fetchBuild(s, job, BuildRef.ofNumber(number), "building");
                building = Json.bool(poll, "building");
            }
            if (!building) {
                b = Jobs.fetchBuild(s, job, BuildRef.ofNumber(number), TREE);
            }
        }
        long waited = waitSeconds > 0 ? Math.min(waitSeconds, Duration.between(started, Instant.now()).toSeconds()) : 0;
        return describe(job, b, number, waited);
    }

    private static Duration reserve(JenkinsSession s) {
        Duration half = s.limits().operationTimeout().dividedBy(2);
        return half.compareTo(Duration.ofSeconds(5)) < 0 ? half : Duration.ofSeconds(5);
    }

    private static OperationResult describe(JobName job, JsonNode b, int number, long waited) {
        boolean truncated = false;
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("job", job.fullName());
        r.put("number", number);
        boolean[] capped = new boolean[1];
        r.put("displayName", Json.cap(Json.text(b, "displayName"), MAX_DISPLAY_NAME, capped));
        r.put("result", Jobs.result(b));
        r.put("building", Json.bool(b, "building"));
        r.put("startedAt", Json.iso(Json.integer(b, "timestamp")));
        r.put("durationMs", Json.integer(b, "duration"));
        r.put("estimatedDurationMs", Json.integer(b, "estimatedDuration"));
        List<Map<String, Object>> params = new ArrayList<>();
        Set<String> causes = new LinkedHashSet<>();
        for (JsonNode action : Json.array(b, "actions")) {
            for (JsonNode p : Json.array(action, "parameters")) {
                String name = Json.text(p, "name");
                if (name == null) {
                    continue;
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", Json.cap(name, MAX_PARAM_NAME, capped));
                String value = safeParameterValue(p);
                if (value != null && value.length() > MAX_PARAM_VALUE) {
                    value = Json.cut(value, MAX_PARAM_VALUE);
                    truncated = true;
                }
                m.put("value", value);
                params.add(m);
            }
            for (JsonNode c : Json.array(action, "causes")) {
                String d = Json.text(c, "shortDescription");
                if (d != null) {
                    if (causes.size() >= MAX_CAUSES) {
                        capped[0] = true;
                        break;
                    }
                    causes.add(Json.cap(d, MAX_CAUSE, capped));
                }
            }
        }
        r.put("parameters", params);
        r.put("causes", new ArrayList<>(causes));
        List<Map<String, Object>> changes = new ArrayList<>();
        List<JsonNode> sets = new ArrayList<>();
        Json.array(b, "changeSets").forEach(sets::add);
        JsonNode single = Json.object(b, "changeSet");
        if (single != null) {
            sets.add(single);
        }
        outer:
        for (JsonNode set : sets) {
            for (JsonNode item : Json.array(set, "items")) {
                if (changes.size() >= MAX_CHANGES) {
                    truncated = true;
                    break outer;
                }
                Map<String, Object> c = new LinkedHashMap<>();
                String commit = Json.text(item, "commitId");
                c.put("commit", commit == null ? null : Json.cut(commit, 12));
                c.put("author", Json.cap(Json.text(Json.object(item, "author"), "fullName"), MAX_AUTHOR, capped));
                String msg = Json.text(item, "msg");
                if (msg != null) {
                    int nl = msg.indexOf('\n');
                    if (nl >= 0) {
                        msg = msg.substring(0, nl);
                    }
                    msg = Json.cap(msg, MAX_MESSAGE, capped);
                }
                c.put("message", msg);
                changes.add(c);
            }
        }
        r.put("changes", changes);
        int artifacts = 0;
        for (JsonNode ignored : Json.array(b, "artifacts")) {
            artifacts++;
        }
        r.put("artifactCount", artifacts);
        r.put("waitedSeconds", waited);
        return new OperationResult.JsonResult(r, truncated || capped[0], null);
    }

    /**
     * The value of a parameter, or {@code null} when it must not be shown: password, credentials and any other
     * secret-like or file parameter class, and non-scalar values.
     */
    static String safeParameterValue(JsonNode p) {
        String clazz = Json.text(p, "_class");
        if (clazz == null) {
            return null; // cannot tell whether it is a secret parameter
        }
        String c = clazz.toLowerCase(Locale.ROOT);
        if (c.contains("password") || c.contains("credential") || c.contains("secret") || c.contains("file")) {
            return null;
        }
        JsonNode v = p.get("value");
        if (v == null || v.isNull()) {
            return null;
        }
        if (v.isString()) {
            return v.stringValue();
        }
        if (v.isBoolean()) {
            return Boolean.toString(v.asBoolean());
        }
        if (v.isNumber()) {
            return v.asString();
        }
        return null;
    }
}
