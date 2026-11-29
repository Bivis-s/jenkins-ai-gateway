package io.jgw.integration;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * Test-side direct access to the test Jenkins (Basic auth with the API token), used only to observe or prepare
 * state that the agent must not be able to reach: build counters, queue contents, items of forbidden jobs, recorded
 * build parameters and console logs, and job definitions that a test changes and restores.
 */
final class JenkinsDirect {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build();
    private static final Pattern QUEUE_ID = Pattern.compile("/queue/item/(\\d+)/?$");

    private JenkinsDirect() {
    }

    static String jobPath(String fullName) {
        StringBuilder sb = new StringBuilder();
        for (String seg : fullName.split("/")) {
            sb.append("/job/").append(AgentClient.enc(seg).replace("+", "%20"));
        }
        return sb.toString();
    }

    static HttpResponse<String> request(String method, String path) {
        String auth = Base64.getEncoder().encodeToString((ItEnv.JENKINS_USER + ":" + ItEnv.JENKINS_TOKEN)
                .getBytes(StandardCharsets.UTF_8));
        HttpRequest req = HttpRequest.newBuilder(URI.create(ItEnv.JENKINS_URL + path))
                .header("Authorization", "Basic " + auth)
                .timeout(Duration.ofSeconds(30))
                .method(method, HttpRequest.BodyPublishers.noBody())
                .build();
        try {
            return HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    static JsonNode json(String path) {
        HttpResponse<String> r = request("GET", path);
        if (r.statusCode() != 200) {
            throw new IllegalStateException("Jenkins " + path + " -> " + r.statusCode());
        }
        return AgentClient.JSON.readTree(r.body());
    }

    static long nextBuildNumber(String job) {
        return json(jobPath(job) + "/api/json?tree=nextBuildNumber").path("nextBuildNumber").asLong();
    }

    /** Full names (derived from task URLs) of the items currently in the Jenkins queue. */
    static List<String> queuedTaskUrls() {
        List<String> out = new ArrayList<>();
        for (JsonNode item : json("/queue/api/json?tree=items%5Bid,task%5Burl%5D%5D").path("items")) {
            out.add(item.path("task").path("url").asString());
        }
        return out;
    }

    /** Triggers a job directly (bypassing the gateway) with a long quiet period; returns the queue id. */
    static long enqueueDirectly(String job, int delaySeconds) {
        HttpResponse<String> r = request("POST", jobPath(job) + "/build?delay=" + delaySeconds + "sec");
        String location = r.headers().firstValue("Location").orElseThrow(
                () -> new IllegalStateException("no Location, status " + r.statusCode()));
        Matcher m = QUEUE_ID.matcher(URI.create(location).getPath());
        if (!m.find()) {
            throw new IllegalStateException("unexpected Location " + location);
        }
        return Long.parseLong(m.group(1));
    }

    /** Queues a parameterized job directly with a long quiet period; returns the queue id. */
    static long enqueueWithParameters(String job, String query, int delaySeconds) {
        HttpResponse<String> r = request("POST", jobPath(job) + "/buildWithParameters?" + query + "&delay=" + delaySeconds + "sec");
        Matcher m = QUEUE_ID.matcher(URI.create(r.headers().firstValue("Location").orElseThrow(
                () -> new IllegalStateException("no Location, status " + r.statusCode()))).getPath());
        if (!m.find()) {
            throw new IllegalStateException("no queue id");
        }
        return Long.parseLong(m.group(1));
    }

    /** Starts {@code demo/long-running} directly and returns its build number once it runs. */
    static long startLongRunning(int seconds) {
        HttpResponse<String> r = request("POST", jobPath("demo/long-running") + "/buildWithParameters?SLEEP_SECONDS="
                + seconds + "&delay=0sec");
        Matcher m = QUEUE_ID.matcher(URI.create(r.headers().firstValue("Location").orElseThrow()).getPath());
        if (!m.find()) {
            throw new IllegalStateException("no queue id");
        }
        long queueId = Long.parseLong(m.group(1));
        long until = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < until) {
            JsonNode n = json("/queue/item/" + queueId + "/api/json?tree=executable%5Bnumber%5D").path("executable").path("number");
            if (n.isIntegralNumber()) {
                return n.asLong();
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new IllegalStateException("long-running did not start");
    }

    static void stopBuild(String job, long number) {
        request("POST", jobPath(job) + "/" + number + "/stop");
    }

    static void cancelQueueItem(long id) {
        request("POST", "/queue/cancelItem?id=" + id);
    }

    // ------------------------------------------------------------------------------------ batch tests

    /** {@code tree=} value with the brackets encoded. */
    static String tree(String tree) {
        return "tree=" + tree.replace("[", "%5B").replace("]", "%5D").replace("{", "%7B").replace("}", "%7D");
    }

    /** A request with a body, Basic auth with the API token (no crumb needed). */
    static HttpResponse<String> send(String method, String path, String contentType, String body) {
        HttpRequest req = HttpRequest.newBuilder(URI.create(ItEnv.JENKINS_URL + path))
                .header("Authorization", "Basic " + basic())
                .header("Content-Type", contentType)
                .timeout(Duration.ofSeconds(60))
                .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        try {
            return HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** GET as raw bytes (console logs). */
    static byte[] bytes(String path) {
        HttpRequest req = HttpRequest.newBuilder(URI.create(ItEnv.JENKINS_URL + path))
                .header("Authorization", "Basic " + basic())
                .timeout(Duration.ofSeconds(60))
                .GET()
                .build();
        try {
            HttpResponse<byte[]> r = HTTP.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (r.statusCode() != 200) {
                throw new IllegalStateException("Jenkins " + path + " -> " + r.statusCode());
            }
            return r.body();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static String basic() {
        return Base64.getEncoder().encodeToString((ItEnv.JENKINS_USER + ":" + ItEnv.JENKINS_TOKEN)
                .getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Runs a Groovy script in the Jenkins script console ({@code POST /scriptText}; the test user is an administrator
     * of the disposable Jenkins). The script must print {@code jgw-ok} as its last line; anything else fails.
     */
    static void script(String groovy) {
        HttpResponse<String> r = send("POST", "/scriptText", "application/x-www-form-urlencoded",
                "script=" + AgentClient.enc(groovy));
        if (r.statusCode() != 200 || !r.body().strip().endsWith("jgw-ok")) {
            throw new IllegalStateException("script console -> " + r.statusCode() + ": " + r.body());
        }
    }

    /** The parameter values Jenkins recorded for a build (password values are not readable and come back empty). */
    static Map<String, String> buildParameters(String job, long build) {
        Map<String, String> out = new LinkedHashMap<>();
        JsonNode actions = json(jobPath(job) + "/" + build + "/api/json?" + tree("actions[parameters[name,value]]"))
                .path("actions");
        for (JsonNode a : actions) {
            for (JsonNode p : a.path("parameters")) {
                out.put(p.path("name").asString(), p.path("value").isNull() ? "" : p.path("value").asString());
            }
        }
        return out;
    }

    /** The build's result ({@code null} while it runs). */
    static String result(String job, long build) {
        JsonNode n = json(jobPath(job) + "/" + build + "/api/json?" + tree("result,building")).path("result");
        return n.isNull() || n.isMissingNode() ? null : n.asString();
    }

    /** The full console log of a build. */
    static byte[] consoleText(String job, long build) {
        return bytes(jobPath(job) + "/" + build + "/consoleText");
    }

    /** Ids of the items currently in the Jenkins queue. */
    static List<Long> queuedIds() {
        List<Long> out = new ArrayList<>();
        for (JsonNode item : json("/queue/api/json?" + tree("items[id]")).path("items")) {
            out.add(item.path("id").asLong());
        }
        return out;
    }

    /** Queue id of each of the job's recent builds, by build number. */
    static Map<Long, Long> buildQueueIds(String job) {
        Map<Long, Long> out = new LinkedHashMap<>();
        for (JsonNode b : json(jobPath(job) + "/api/json?" + tree("builds[number,queueId]{0,100}")).path("builds")) {
            out.put(b.path("number").asLong(), b.path("queueId").asLong());
        }
        return out;
    }

    /** Builds a parameterized job directly (no quiet period) and waits until the build has finished. */
    static long buildAndWait(String job, String query, Duration timeout) {
        long queueId = enqueueWithParameters(job, query, 0);
        long until = System.currentTimeMillis() + timeout.toMillis();
        long number = -1;
        while (System.currentTimeMillis() < until) {
            if (number < 0) {
                JsonNode n = json("/queue/item/" + queueId + "/api/json?" + tree("executable[number]"))
                        .path("executable").path("number");
                if (n.isIntegralNumber()) {
                    number = n.asLong();
                }
            } else if (result(job, number) != null) {
                return number;
            }
            pause(500);
        }
        throw new IllegalStateException(job + " did not finish within " + timeout);
    }

    static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
