package io.jgw.jenkins;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JobName;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * The Jenkins side of launching one build, shared by {@code builds.trigger} ({@link BuildsTriggerHandler}) and batch
 * launches ({@link JenkinsPortImpl#trigger}): the definition request, exactly one POST (never retried, except the
 * crumb re-send of {@link JenkinsSession#post}), the interpretation of the answer and the queue id from the
 * {@code Location} path. The parameter checks themselves are {@link io.jgw.core.TriggerParameters#check}.
 */
final class TriggerCore {

    static final Pattern QUEUE_LOCATION = Pattern.compile("(?:/[A-Za-z0-9._~%-]+)*/queue/item/([1-9][0-9]{0,17})/?");

    /** Result of the POST. */
    sealed interface Post {
    }

    /** Jenkins answered with this status and {@code Location} header (never followed). */
    record Answered(int status, String location) implements Post {
    }

    /** The request may have reached Jenkins, but no answer arrived (timeout or connection loss after sending). */
    record MaybeSent() implements Post {
    }

    private TriggerCore() {
    }

    /** The job's definition with everything a launch needs ({@code fullName} verified, decision B3). */
    static JsonNode definition(JenkinsSession s, JobName job) {
        return Jobs.fetchJob(s, job, "_class,buildable," + ParameterDefinitions.TREE + "," + Jobs.CONTAINER_PROBE_TREE);
    }

    /** {@code true} if the definition is a buildable job (not disabled, not a folder or multibranch project). */
    static boolean buildable(JsonNode definition) {
        return Json.bool(definition, "buildable") && !Jobs.isContainer(definition);
    }

    /**
     * Sends the single POST: {@code /buildWithParameters} (form-encoded) when the job has parameters, else
     * {@code /build}. Errors raised before anything was sent are thrown; a failure after sending is
     * {@link MaybeSent}.
     */
    static Post post(JenkinsSession s, JobName job, boolean withParameters, Map<String, String> form) {
        String path = job.toJenkinsPath() + (withParameters ? "/buildWithParameters" : "/build");
        try {
            JenkinsSession.PostResult r = s.post(path, withParameters ? encode(form) : null);
            return new Answered(r.status(), r.location());
        } catch (UpstreamException e) {
            if (e.maybeSent()) {
                return new MaybeSent();
            }
            throw e;
        }
    }

    /**
     * The error for a POST answer, or empty when Jenkins accepted it (2xx, 302, 303): 409 means the job is disabled
     * ({@code UNSUPPORTED_OBJECT}), 404 that it does not exist, anything else an upstream error.
     */
    static Optional<GatewayException> error(int status) {
        if (status == 409) {
            return Optional.of(new GatewayException(ErrorCode.UNSUPPORTED_OBJECT,
                    "Jenkins refused to build the job (it is disabled).", "job", null));
        }
        if (status == 404) {
            return Optional.of(JenkinsSession.notFound(Jobs.JOB_NOT_FOUND));
        }
        if (!(status >= 200 && status < 300) && status != 302 && status != 303) {
            return Optional.of(JenkinsSession.statusError(status));
        }
        return Optional.empty();
    }

    /** Extracts the queue id from the path of a (possibly absolute, possibly hostile) {@code Location}. */
    static Optional<Long> queueId(String location) {
        if (location == null || location.length() > 2048) {
            return Optional.empty();
        }
        String path;
        try {
            path = new URI(location.trim()).getRawPath();
        } catch (Exception e) {
            return Optional.empty();
        }
        if (path == null) {
            return Optional.empty();
        }
        // the path must END with /queue/item/<id>[/] (a context path may precede it); the host is ignored
        Matcher m = QUEUE_LOCATION.matcher(path);
        return m.matches() ? Optional.of(Long.parseLong(m.group(1))) : Optional.empty();
    }

    static String encode(Map<String, String> form) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : form.entrySet()) {
            if (!sb.isEmpty()) {
                sb.append('&');
            }
            sb.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
        }
        return sb.toString();
    }
}
