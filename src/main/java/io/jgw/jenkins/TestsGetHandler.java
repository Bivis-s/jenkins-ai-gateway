package io.jgw.jenkins;

import io.jgw.core.BuildRef;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JobName;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import io.jgw.core.Pagination;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * {@code tests.get}: summary and a filtered page of cases of the build's JUnit report. A missing report
 * (404 on {@code testReport} of an existing build) is {@code UNSUPPORTED_OBJECT}. Stack traces are only requested
 * from Jenkins when {@code details=true}.
 */
@Component
public class TestsGetHandler extends JenkinsOperationHandler {

    static final int SHORT_MESSAGE = 500;
    static final int LONG_MESSAGE = 4000;
    static final int STACKTRACE = 8000;
    /** Cap of className and test name. */
    static final int MAX_NAME = 1000;

    public TestsGetHandler(JenkinsClientFactory clients) {
        super("tests.get", clients);
    }

    @Override
    OperationResult run(OperationRequest request, OperationContext context, JenkinsSession s) {
        JobName job = request.job().orElseThrow();
        BuildRef ref = request.build().orElse(BuildRef.ofAlias(BuildRef.Alias.lastBuild));
        String status = request.params().string("status").orElse("failed");
        boolean details = request.params().bool("details");
        Jobs.ResolvedBuild rb = Jobs.resolve(s, job, ref, null);
        String caseFields = details ? "className,name,status,duration,errorDetails,errorStackTrace"
                : "className,name,status,duration,errorDetails";
        Optional<JsonNode> report = s.getJsonIfFound(Jobs.buildPath(job, rb.number()) + "/testReport/api/json"
                + Json.tree("failCount,passCount,skipCount,duration,suites[cases[" + caseFields + "]]"));
        if (report.isEmpty()) {
            throw new GatewayException(ErrorCode.UNSUPPORTED_OBJECT, "This build has no test report.", "build",
                    "Use logs.get with grep to find failures in the console log.");
        }
        JsonNode t = report.get();
        Set<String> wanted = switch (status) {
            case "passed" -> Set.of("PASSED", "FIXED");
            case "skipped" -> Set.of("SKIPPED");
            case "all" -> Set.of("PASSED", "FIXED", "FAILED", "REGRESSION", "SKIPPED");
            default -> Set.of("FAILED", "REGRESSION");
        };
        List<JsonNode> cases = new ArrayList<>();
        for (JsonNode suite : Json.array(t, "suites")) {
            for (JsonNode c : Json.array(suite, "cases")) {
                String st = Json.text(c, "status");
                if (st != null && wanted.contains(st)) {
                    cases.add(c);
                }
            }
        }
        int limit = context.limits().clampPageSize(request.params().integer("limit").orElse((long) context.limits().pageSize()));
        int offset = (int) Math.min(Integer.MAX_VALUE, request.params().integer("offset").orElse(0L));
        boolean truncated = false;
        boolean[] capped = new boolean[1];
        List<Map<String, Object>> page = new ArrayList<>();
        for (int i = offset; i < cases.size() && i < offset + limit; i++) {
            JsonNode c = cases.get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("className", Json.cap(line(Json.text(c, "className")), MAX_NAME, capped));
            m.put("name", Json.cap(line(Json.text(c, "name")), MAX_NAME, capped));
            m.put("status", Json.text(c, "status"));
            m.put("durationMs", millis(Json.number(c, "duration")));
            // untrusted text: cleaned like console logs (controls, bidi/zero-width format characters, separators)
            String msg = LogText.cleanMultiline(Json.text(c, "errorDetails"));
            int max = details ? LONG_MESSAGE : SHORT_MESSAGE;
            if (msg != null && msg.length() > max) {
                msg = Json.cut(msg, max);
                truncated = true;
            }
            m.put("errorDetails", msg);
            if (details) {
                String trace = LogText.cleanMultiline(Json.text(c, "errorStackTrace"));
                if (trace != null && trace.length() > STACKTRACE) {
                    trace = Json.cut(trace, STACKTRACE);
                    truncated = true;
                }
                m.put("errorStackTrace", trace);
            }
            page.add(m);
        }
        long failed = orZero(Json.integer(t, "failCount"));
        long passed = orZero(Json.integer(t, "passCount"));
        long skipped = orZero(Json.integer(t, "skipCount"));
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", failed + passed + skipped);
        summary.put("passed", passed);
        summary.put("failed", failed);
        summary.put("skipped", skipped);
        summary.put("durationMs", millis(Json.number(t, "duration")));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("job", job.fullName());
        r.put("build", rb.number());
        r.put("summary", summary);
        r.put("cases", page);
        return new OperationResult.JsonResult(r, truncated || capped[0], Pagination.of(offset, limit, cases.size()));
    }

    private static long orZero(Long v) {
        return v == null ? 0 : v;
    }

    private static String line(String s) {
        return s == null ? null : LogText.clean(s);
    }

    private static Long millis(Double seconds) {
        return seconds == null ? null : Math.round(seconds * 1000);
    }
}
