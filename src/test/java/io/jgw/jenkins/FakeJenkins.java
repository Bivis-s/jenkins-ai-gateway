package io.jgw.jenkins;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Predicate;
import javax.net.ssl.SSLContext;

/**
 * In-JVM fake Jenkins on {@code com.sun.net.httpserver}. Routes are matched by method and exact raw path (or raw
 * path prefix); unmatched requests get 404. Every received request is recorded (method, raw path, raw query,
 * headers, body) so tests can assert both what the gateway asked for and what it did NOT ask for.
 */
public final class FakeJenkins implements AutoCloseable {

    /** One recorded request. Header names are lower-cased. */
    public record Recorded(String method, String path, String query, Map<String, List<String>> headers, byte[] body) {

        String header(String name) {
            List<String> v = headers.get(name.toLowerCase(Locale.ROOT));
            return v == null || v.isEmpty() ? null : v.getFirst();
        }

        String bodyText() {
            return new String(body, StandardCharsets.UTF_8);
        }

        @Override
        public String toString() {
            return method + " " + path + (query == null ? "" : "?" + query);
        }
    }

    @FunctionalInterface
    public interface Handler {
        void handle(HttpExchange ex) throws Exception;
    }

    private record Route(String method, Predicate<String> path, Handler handler) {
    }

    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "fake-jenkins");
        t.setDaemon(true);
        return t;
    });
    private final List<Route> routes = new CopyOnWriteArrayList<>();
    private final List<Recorded> requests = new CopyOnWriteArrayList<>();
    private final String scheme;

    private FakeJenkins(HttpServer server, String scheme) {
        this.server = server;
        this.scheme = scheme;
        server.setExecutor(executor);
        server.createContext("/", this::dispatch);
        server.start();
    }

    public static FakeJenkins http() throws IOException {
        return new FakeJenkins(HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0), "http");
    }

    static FakeJenkins https(SSLContext ssl) throws IOException {
        HttpsServer s = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        s.setHttpsConfigurator(new HttpsConfigurator(ssl));
        return new FakeJenkins(s, "https");
    }

    int port() {
        return server.getAddress().getPort();
    }

    /** {@code http://127.0.0.1:<port>} */
    public String baseUrl() {
        return scheme + "://127.0.0.1:" + port();
    }

    public FakeJenkins on(String method, String rawPath, Handler h) {
        routes.addFirst(new Route(method, rawPath::equals, h));
        return this;
    }

    FakeJenkins onPrefix(String method, String rawPathPrefix, Handler h) {
        routes.addFirst(new Route(method, p -> p.startsWith(rawPathPrefix), h));
        return this;
    }

    /** GET (and HEAD) {@code rawPath} answers 200 with the JSON body. */
    public FakeJenkins json(String rawPath, String json) {
        return on("GET", rawPath, ex -> respond(ex, 200, "application/json;charset=utf-8", json));
    }

    /**
     * HEAD {@code buildPath/logText/progressiveText} answers like Jenkins for a finished or, with {@code running}, a
     * running build ({@code X-More-Data: true}). The gateway asks this before it reads a {@code consoleText} (decision
     * D12).
     */
    public FakeJenkins logState(String buildPath, boolean running) {
        String[] headers = running ? new String[] {"X-Text-Size", "0", "X-More-Data", "true"}
                : new String[] {"X-Text-Size", "0"};
        return on("HEAD", buildPath + "/logText/progressiveText",
                ex -> respond(ex, 200, "text/plain;charset=utf-8", "", headers));
    }

    /** POST {@code rawPath} answers 201 with the Location of queue item {@code queueId}, as a build request does. */
    public FakeJenkins queueOnPost(String rawPath, long queueId) {
        return on("POST", rawPath, ex -> respond(ex, 201, null, "", "Location", "/queue/item/" + queueId + "/"));
    }

    public List<Recorded> requests() {
        return Collections.unmodifiableList(new ArrayList<>(requests));
    }

    public List<Recorded> requests(String method) {
        return requests.stream().filter(r -> r.method().equals(method)).toList();
    }

    public void clearRequests() {
        requests.clear();
    }

    private void dispatch(HttpExchange ex) throws IOException {
        Map<String, List<String>> headers = new TreeMap<>();
        ex.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), List.copyOf(v)));
        byte[] body = ex.getRequestBody().readAllBytes();
        String path = ex.getRequestURI().getRawPath();
        requests.add(new Recorded(ex.getRequestMethod(), path, ex.getRequestURI().getRawQuery(), headers, body));
        try {
            for (Route r : routes) {
                if (r.method().equals(ex.getRequestMethod()) && r.path().test(path)) {
                    r.handler().handle(ex);
                    return;
                }
            }
            respond(ex, 404, "text/html", "<html>Not found</html>");
        } catch (IOException e) {
            // client went away
        } catch (Exception e) {
            try {
                respond(ex, 500, "text/plain", "fake error");
            } catch (IOException ignored) {
                // ignore
            }
        } finally {
            ex.close();
        }
    }

    public static void respond(HttpExchange ex, int status, String contentType, String body, String... headerPairs) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        if (contentType != null) {
            ex.getResponseHeaders().set("Content-Type", contentType);
        }
        for (int i = 0; i + 1 < headerPairs.length; i += 2) {
            ex.getResponseHeaders().add(headerPairs[i], headerPairs[i + 1]);
        }
        boolean head = ex.getRequestMethod().equals("HEAD");
        if (head || b.length == 0) {
            ex.sendResponseHeaders(status, -1);
            return;
        }
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(b);
        }
    }

    /** Redirect with the given Location. */
    static Handler redirect(int status, String location) {
        return ex -> respond(ex, status, null, "", "Location", location);
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
