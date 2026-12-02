package io.jgw.jenkins;

import io.jgw.core.CancellationToken;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.Limits;
import io.jgw.core.MutationTracker;
import io.jgw.core.SecretLeakDetector;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateException;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import javax.net.ssl.SSLException;
import tools.jackson.databind.JsonNode;

/**
 * One operation's view of Jenkins (AGENTS.md §2 invariants 5-9): all requests of one agent call go through one session, which
 * binds the configured endpoint, limits, deadline, cancellation token and leak detector.
 *
 * <ul>
 *   <li>Only URIs built by {@link JenkinsEndpoint#uri(String)} from gateway-built paths are requested; the
 *       {@code Authorization} header is added only after re-checking that the target is the configured origin.</li>
 *   <li>Automatic redirects are off. API requests ({@code api/json}, {@code wfapi}, {@code logText},
 *       {@code testReport}, {@code crumbIssuer}, queue items) follow no redirect at all: a 3xx is
 *       {@code UPSTREAM_ERROR}. Only artifact downloads ({@link #openOkWithin}) follow at most
 *       {@value #MAX_REDIRECTS} redirects, within the same origin and below the same {@code .../artifact/} path.
 *       {@code POST} never follows redirects and is never re-sent automatically, except once after a {@code 403}
 *       that asks for a crumb (Jenkins rejected that request before acting on it).</li>
 *   <li>Every request is bounded by the per-request timeout ({@link Limits#operationTimeout()}, at most the time
 *       left until the deadline) and a watchdog that aborts the exchange (also while a body is being read) at the
 *       deadline. Cancellation aborts the in-flight exchange.</li>
 *   <li>JSON bodies are bounded ({@value #MAX_JSON_BYTES} bytes) and scanned for secrets before parsing.</li>
 * </ul>
 * Not thread-safe; one session per operation.
 */
final class JenkinsSession {

    static final int MAX_REDIRECTS = 3;
    /** Upper bound of any upstream JSON body. */
    static final long MAX_JSON_BYTES = 16L * Limits.MIB;
    private static final String USER_AGENT = "jenkins-ai-gateway";
    private static final Pattern CRUMB_FIELD = Pattern.compile("[A-Za-z][A-Za-z0-9_.-]{0,63}");
    private static final Pattern CRUMB_VALUE = Pattern.compile("[A-Za-z0-9+/=._-]{1,512}");

    private final HttpClient http;
    private final JenkinsEndpoint endpoint;
    private final Limits limits;
    private final Instant deadline;
    private final CancellationToken cancellation;
    private final SecretLeakDetector leakDetector;
    private final ScheduledExecutorService watchdog;
    private final MutationTracker mutations;

    JenkinsSession(HttpClient http, JenkinsEndpoint endpoint, Limits limits, Instant deadline,
                   CancellationToken cancellation, SecretLeakDetector leakDetector, ScheduledExecutorService watchdog,
                   MutationTracker mutations) {
        this.http = http;
        this.endpoint = endpoint;
        this.limits = limits;
        this.deadline = deadline;
        this.cancellation = cancellation;
        this.leakDetector = leakDetector;
        this.watchdog = watchdog;
        this.mutations = mutations;
    }

    JenkinsEndpoint endpoint() {
        return endpoint;
    }

    Limits limits() {
        return limits;
    }

    Instant deadline() {
        return deadline;
    }

    SecretLeakDetector leakDetector() {
        return leakDetector;
    }

    /** Time left until the deadline (never negative). */
    Duration remaining() {
        Duration d = Duration.between(Instant.now(), deadline);
        return d.isNegative() ? Duration.ZERO : d;
    }

    /** Throws if cancelled or past the deadline. */
    void checkActive() {
        cancellation.throwIfCancelled();
        if (!Instant.now().isBefore(deadline)) {
            throw timeout();
        }
    }

    static GatewayException timeout() {
        return new GatewayException(ErrorCode.TIMEOUT, "The operation timed out.", null,
                "Retry later or narrow the request (smaller limit, shorter wait).");
    }

    /** Sleeps up to {@code d} (bounded by the deadline); wakes early and throws on cancellation. */
    void sleep(Duration d) {
        checkActive();
        long ms = Math.min(d.toMillis(), remaining().toMillis());
        if (ms <= 0) {
            return;
        }
        CountDownLatch latch = new CountDownLatch(1);
        cancellation.onCancel(latch::countDown);
        try {
            latch.await(ms, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GatewayException(ErrorCode.TIMEOUT, "The operation was interrupted.", null, null);
        }
        cancellation.throwIfCancelled();
    }

    // ============================================================================================ JSON

    /** GET JSON; 404 becomes {@code NOT_FOUND} with {@code notFoundMessage}. */
    JsonNode getJson(String pathAndQuery, String notFoundMessage) {
        return getJsonIfFound(pathAndQuery).orElseThrow(() -> notFound(notFoundMessage));
    }

    /** GET JSON; empty on 404. */
    Optional<JsonNode> getJsonIfFound(String pathAndQuery) {
        return getJsonWithHeader(pathAndQuery, null).map(JsonWithHeader::json);
    }

    record JsonWithHeader(JsonNode json, String header) {
    }

    /** GET JSON and also return the value of one response header (read by the gateway only); empty on 404. */
    Optional<JsonWithHeader> getJsonWithHeader(String pathAndQuery, String headerName) {
        UpstreamResponse r = get("GET", pathAndQuery, "application/json");
        try {
            if (r.status() == 404) {
                return Optional.empty();
            }
            requireSuccess(r);
            byte[] body = r.readAll(MAX_JSON_BYTES);
            requireNoSecret(body, 0, body.length);
            String header = headerName == null ? null : r.header(headerName).orElse(null);
            return Optional.of(new JsonWithHeader(Json.parse(body), header));
        } finally {
            r.close();
        }
    }

    // ============================================================================================ raw

    /**
     * Opens a GET (or HEAD) response. <b>Redirects are not followed</b>: every gateway-built API path ({@code api/json},
     * {@code wfapi}, {@code logText}, {@code testReport}, {@code crumbIssuer}, queue items) answers directly on Jenkins
     * (integration/jenkins/API-NOTES.md, "Permalinks and redirects"), so a 3xx there fails with
     * {@code UPSTREAM_ERROR} without contacting the target. The caller must close the response. Status is NOT
     * checked otherwise; use {@link #requireSuccess}.
     */
    UpstreamResponse get(String method, String pathAndQuery, String accept) {
        UpstreamResponse r = send(method, build(pathAndQuery), accept, null, null, null);
        if (isRedirect(r.status())) {
            r.close();
            throw UpstreamException.of(UpstreamException.Kind.REDIRECT, "Jenkins answered with an unexpected redirect.", 0, null);
        }
        return r;
    }

    /**
     * Opens a GET that must succeed (2xx), following at most {@value #MAX_REDIRECTS} redirects whose target is in
     * the configured origin and whose path stays below {@code allowedPathPrefix} (gateway-built, raw, relative to
     * the Jenkins base, e.g. {@code /job/a/job/b/42/artifact/}): both the raw and the decoded target path must start
     * with it and the decoded path must not contain dot segments. Used only for artifact downloads. 404 becomes
     * {@code NOT_FOUND} with {@code notFoundMessage}.
     */
    UpstreamResponse openOkWithin(String pathAndQuery, String accept, String notFoundMessage, String allowedPathPrefix) {
        URI uri = build(pathAndQuery);
        URI prefixUri = build(allowedPathPrefix);
        for (int redirects = 0; ; redirects++) {
            UpstreamResponse r = send("GET", uri, accept, null, null, null);
            if (!isRedirect(r.status())) {
                return checkOk(r, notFoundMessage);
            }
            String location = r.header("Location").orElse(null);
            r.close();
            if (redirects >= MAX_REDIRECTS) {
                throw UpstreamException.of(UpstreamException.Kind.REDIRECT, "Jenkins redirected too many times.");
            }
            uri = redirectTarget(uri, location);
            if (!isWithin(uri, prefixUri)) {
                throw UpstreamException.of(UpstreamException.Kind.REDIRECT,
                        "Jenkins redirected outside the requested artifact; the gateway does not follow such redirects.");
            }
        }
    }

    /** {@code true} if the raw and decoded paths of {@code target} lie below {@code prefix} and have no dot segments. */
    static boolean isWithin(URI target, URI prefix) {
        String raw = target.getRawPath();
        String decoded = target.getPath();
        if (raw == null || decoded == null || !raw.startsWith(prefix.getRawPath()) || !decoded.startsWith(prefix.getPath())) {
            return false;
        }
        for (String seg : decoded.split("/", -1)) {
            if (seg.equals(".") || seg.equals("..") || seg.indexOf('\\') >= 0) {
                return false;
            }
        }
        return true;
    }

    /** Opens a GET that must succeed (2xx); 404 becomes {@code NOT_FOUND} with {@code notFoundMessage}. */
    UpstreamResponse openOk(String pathAndQuery, String accept, String notFoundMessage) {
        return checkOk(get("GET", pathAndQuery, accept), notFoundMessage);
    }

    private static UpstreamResponse checkOk(UpstreamResponse r, String notFoundMessage) {
        if (r.status() == 404) {
            r.close();
            throw notFound(notFoundMessage);
        }
        try {
            requireSuccess(r);
        } catch (RuntimeException e) {
            r.close();
            throw e;
        }
        return r;
    }

    /** Result of a POST: status and the raw {@code Location} header (never followed). */
    record PostResult(int status, String location) {
    }

    /**
     * Sends one POST. Redirects are not followed. On {@code 403} mentioning a crumb, fetches a crumb and
     * re-sends once (Jenkins rejected the first request before acting on it). Never retries otherwise. The
     * session's {@link MutationTracker} is marked before anything is sent, so a call whose POST may have reached
     * Jenkins is always charged against the hourly trigger/stop budget.
     *
     * @param formBody {@code application/x-www-form-urlencoded} body, or {@code null} for an empty body
     */
    PostResult post(String path, String formBody) {
        URI uri = build(path);
        mutations.markSent();
        String[] crumb = null;
        for (int attempt = 0; ; attempt++) {
            UpstreamResponse r = send("POST", uri, "*/*", formBody, crumb == null ? null : crumb[0], crumb == null ? null : crumb[1]);
            int status = r.status();
            if (status == 403 && attempt == 0 && mentionsCrumb(r)) {
                crumb = fetchCrumb();
                if (crumb == null) {
                    throw UpstreamException.of(UpstreamException.Kind.AUTH, "Jenkins rejected the request (CSRF crumb).", 403, null);
                }
                continue;
            }
            String location = r.header("Location").orElse(null);
            r.readPrefixAndClose(0);
            return new PostResult(status, location);
        }
    }

    private boolean mentionsCrumb(UpstreamResponse r) {
        byte[] prefix = r.readPrefixAndClose(16 * 1024);
        return new String(prefix, StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT).contains("crumb");
    }

    private String[] fetchCrumb() {
        Optional<JsonNode> n;
        try {
            n = getJsonIfFound("/crumbIssuer/api/json" + Json.tree("crumb,crumbRequestField"));
        } catch (UpstreamException e) {
            return null;
        }
        if (n.isEmpty()) {
            return null;
        }
        String field = Json.text(n.get(), "crumbRequestField");
        String value = Json.text(n.get(), "crumb");
        if (field == null || value == null) {
            return null;
        }
        if (!isUsableCrumbField(field) || !CRUMB_VALUE.matcher(value).matches()) {
            // a hostile or broken crumb issuer must not make the gateway set an arbitrary (or restricted) header
            throw UpstreamException.of(UpstreamException.Kind.PROTOCOL, "Jenkins sent an unusable CSRF crumb.");
        }
        return new String[]{field, value};
    }

    /**
     * {@code true} if {@code field} is an HTTP token that may carry a crumb: not one of the standard request headers
     * (in particular never {@code Authorization}, {@code Host}, {@code Content-*}, {@code Cookie}, hop-by-hop
     * headers) and not a {@code Proxy-}/{@code Sec-} header. Jenkins uses {@code Jenkins-Crumb}.
     */
    static boolean isUsableCrumbField(String field) {
        if (field == null || !CRUMB_FIELD.matcher(field).matches()) {
            return false;
        }
        String f = field.toLowerCase(Locale.ROOT);
        return !RESERVED_HEADERS.contains(f) && !f.startsWith("proxy-") && !f.startsWith("sec-")
                && !f.startsWith("content-") && !f.startsWith("x-forwarded-");
    }

    private static final java.util.Set<String> RESERVED_HEADERS = java.util.Set.of("accept", "accept-charset",
            "accept-encoding", "accept-language", "authorization", "cache-control", "connection", "cookie", "date",
            "expect", "forwarded", "from", "host", "if-match", "if-modified-since", "if-none-match", "if-range",
            "if-unmodified-since", "keep-alive", "max-forwards", "origin", "pragma", "range", "referer", "te",
            "trailer", "transfer-encoding", "upgrade", "user-agent", "via", "warning", "http2-settings");

    // ============================================================================================ checks

    /** 2xx passes; 401/403 → UPSTREAM_AUTH; 404 → NOT_FOUND; anything else → UPSTREAM_ERROR. */
    static void requireSuccess(UpstreamResponse r) {
        int s = r.status();
        if (s >= 200 && s < 300) {
            return;
        }
        throw statusError(s);
    }

    static UpstreamException statusError(int s) {
        if (s == 401 || s == 403) {
            return UpstreamException.of(UpstreamException.Kind.AUTH, "Jenkins rejected the gateway credentials (HTTP " + s + ").", s, null);
        }
        if (s == 404) {
            return UpstreamException.of(UpstreamException.Kind.NOT_FOUND, "Not found in Jenkins.", s, null);
        }
        if (isRedirect(s)) {
            return UpstreamException.of(UpstreamException.Kind.REDIRECT, "Jenkins answered with an unexpected redirect.", s, null);
        }
        return UpstreamException.of(UpstreamException.Kind.STATUS, "Jenkins returned HTTP " + s + ".", s, null);
    }

    static GatewayException notFound(String message) {
        return new GatewayException(ErrorCode.NOT_FOUND, message, null,
                "Check the job name (exact, case-sensitive) with GET /api/v1/jobs and the build with GET /api/v1/builds.");
    }

    /** Fails with UPSTREAM_ERROR if the bytes contain a gateway secret. */
    void requireNoSecret(byte[] bytes, int off, int len) {
        if (leakDetector != null && leakDetector.containsSecret(bytes, off, len)) {
            throw secretFound();
        }
    }

    /** Fails with UPSTREAM_ERROR if the text contains a gateway secret. */
    void requireNoSecret(CharSequence text) {
        if (leakDetector != null && leakDetector.containsSecret(text)) {
            throw secretFound();
        }
    }

    /**
     * The detector whose hold-back applies at the live end of a running build's log (decision D12), or {@code null}
     * when no detector is configured (then nothing is scanned and nothing needs to be held back).
     */
    SecretLeakDetector liveEnd() {
        return leakDetector;
    }

    /** {@link SecretLeakDetector#holdBackBytes()} of the configured detector, 0 without one. */
    int holdBackBytes() {
        return leakDetector == null ? 0 : leakDetector.holdBackBytes();
    }

    /** {@link SecretLeakDetector#holdBack} of the configured detector, 0 without one. */
    int holdBack(byte[] bytes, int offset, int length) {
        return leakDetector == null ? 0 : leakDetector.holdBack(bytes, offset, length);
    }

    /** A streaming scanner (never finds anything when no detector is configured). */
    SecretLeakDetector.Scanner newScanner() {
        if (leakDetector == null) {
            return new SecretLeakDetector.Scanner() {
                @Override
                public boolean feed(CharSequence chunk) {
                    return false;
                }

                @Override
                public boolean feed(byte[] bytes, int offset, int length) {
                    return false;
                }

                @Override
                public boolean found() {
                    return false;
                }
            };
        }
        return leakDetector.newScanner();
    }

    /**
     * A gateway secret was found. Agent-visibly identical to a generic upstream failure
     * ({@link GatewayException#UNEXPECTED_UPSTREAM_MESSAGE}, no hint); the journal gets
     * {@link GatewayException#SECRET_WITHHELD_JOURNAL_TEXT}.
     */
    static UpstreamException secretFound() {
        return UpstreamException.of(UpstreamException.Kind.SECRET, GatewayException.UNEXPECTED_UPSTREAM_MESSAGE);
    }

    // ============================================================================================ transport

    static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private URI build(String pathAndQuery) {
        try {
            return endpoint.uri(pathAndQuery);
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw UpstreamException.of(UpstreamException.Kind.PROTOCOL, "The gateway refused to build a Jenkins request.", 0, e);
        }
    }

    /** Resolves a redirect {@code Location} and enforces the same-origin rule. */
    URI redirectTarget(URI current, String location) {
        if (location == null || location.isEmpty() || location.length() > 8192) {
            throw UpstreamException.of(UpstreamException.Kind.REDIRECT, "Jenkins sent a redirect without a usable target.");
        }
        URI next;
        try {
            URI loc = new URI(location);
            URI resolved = current.resolve(loc);
            if (!resolved.isAbsolute() || resolved.getRawAuthority() == null) {
                throw new URISyntaxException(location, "not absolute");
            }
            // rebuild from the raw parts without the fragment, so no decode/encode round trip changes the path
            String path = resolved.getRawPath() == null || resolved.getRawPath().isEmpty() ? "/" : resolved.getRawPath();
            next = new URI(resolved.getScheme() + "://" + resolved.getRawAuthority() + path
                    + (resolved.getRawQuery() == null ? "" : "?" + resolved.getRawQuery()));
        } catch (URISyntaxException | IllegalArgumentException e) {
            throw UpstreamException.of(UpstreamException.Kind.REDIRECT, "Jenkins sent a malformed redirect.", 0, e);
        }
        if (!endpoint.isSameOrigin(next)) {
            throw UpstreamException.of(UpstreamException.Kind.REDIRECT,
                    "Jenkins redirected to a different origin; the gateway does not follow such redirects.");
        }
        return next;
    }

    private UpstreamResponse send(String method, URI uri, String accept, String formBody, String crumbField, String crumbValue) {
        checkActive();
        if (!endpoint.isSameOrigin(uri)) {
            // defence in depth: never send anything (in particular the Authorization header) elsewhere
            throw UpstreamException.of(UpstreamException.Kind.REDIRECT, "The gateway refused a request outside the configured Jenkins.");
        }
        if ("http".equalsIgnoreCase(uri.getScheme()) && !endpoint.allowPlainHttp()) {
            throw UpstreamException.of(UpstreamException.Kind.CONFIG, "Plain http to Jenkins is not allowed by the administrator.");
        }
        Duration perRequest = remaining();
        if (perRequest.compareTo(limits.operationTimeout()) > 0) {
            perRequest = limits.operationTimeout();
        }
        if (perRequest.isZero()) {
            throw timeout();
        }
        HttpRequest.BodyPublisher publisher = formBody == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(formBody, StandardCharsets.UTF_8);
        HttpRequest.Builder b = HttpRequest.newBuilder(uri)
                .timeout(perRequest)
                .method(method, publisher)
                .header("Accept", accept)
                .header("User-Agent", USER_AGENT);
        if (formBody != null) {
            b.header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
        }
        if (crumbField != null) {
            b.header(crumbField, crumbValue);
        }
        try {
            b.header("Authorization", endpoint.basicAuthorizationHeader());
        } catch (IllegalStateException e) {
            throw GatewayException.vaultLocked();
        }
        HttpRequest request = b.build();
        b = null; // the builder holds the Authorization value; drop the reference early

        Exchange ex = new Exchange();
        ex.future = http.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
        cancellation.onCancel(() -> ex.abort(Exchange.CANCELLED));
        long untilDeadline = Math.max(1, remaining().toMillis());
        ex.watchdog = watchdog.schedule(() -> ex.abort(Exchange.TIMED_OUT), untilDeadline, TimeUnit.MILLISECONDS);
        HttpResponse<InputStream> response;
        try {
            response = ex.future.get(perRequest.toMillis() + 2000, TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            ex.release();
            throw ex.failure(e.getCause() == null ? e : e.getCause());
        } catch (CancellationException e) {
            ex.release();
            throw ex.failure(e);
        } catch (TimeoutException e) {
            ex.abort(Exchange.TIMED_OUT);
            throw ex.failure(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ex.abort(Exchange.CANCELLED);
            throw ex.failure(e);
        }
        ex.body = response.body();
        if (ex.reason != 0) {
            ex.closeBodyQuietly();
            throw ex.failure(new IOException("aborted"));
        }
        return new UpstreamResponse(response, ex);
    }

    /** State of one in-flight exchange; aborted by the watchdog, cancellation or {@link #release()}. */
    final class Exchange {
        static final int TIMED_OUT = 1;
        static final int CANCELLED = 2;
        static final int RELEASED = 3;

        volatile CompletableFuture<HttpResponse<InputStream>> future;
        volatile ScheduledFuture<?> watchdog;
        volatile InputStream body;
        volatile int reason;

        void abort(int why) {
            synchronized (this) {
                if (reason != 0) {
                    return;
                }
                reason = why;
            }
            CompletableFuture<?> f = future;
            if (f != null) {
                f.cancel(true);
            }
            closeBodyQuietly();
        }

        /** Normal end of use: stops the watchdog and closes the body (aborting the connection if unread). */
        void release() {
            synchronized (this) {
                if (reason == 0) {
                    reason = RELEASED;
                }
            }
            ScheduledFuture<?> w = watchdog;
            if (w != null) {
                w.cancel(false);
            }
            closeBodyQuietly();
        }

        void closeBodyQuietly() {
            InputStream b = body;
            if (b != null) {
                try {
                    b.close();
                } catch (IOException ignored) {
                    // nothing to do
                }
            }
        }

        void ensureNotAborted() throws IOException {
            if (reason != 0) {
                throw new IOException(reason == TIMED_OUT ? "deadline reached" : reason == CANCELLED ? "cancelled" : "closed");
            }
        }

        /** Maps a low-level failure of this exchange to a safe gateway exception. */
        GatewayException failure(Throwable t) {
            if (reason == CANCELLED || cancellation.isCancelled()) {
                cancellation.throwIfCancelled();
                return new GatewayException(ErrorCode.TIMEOUT, "The operation was cancelled.", null, null);
            }
            if (reason == TIMED_OUT) {
                return UpstreamException.of(UpstreamException.Kind.TIMEOUT, "Jenkins did not respond in time.", 0, t);
            }
            return classify(t);
        }
    }

    /** Classifies a transport exception (from {@code sendAsync} or body reads) without exposing details. */
    static UpstreamException classify(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof HttpConnectTimeoutException) {
                return UpstreamException.of(UpstreamException.Kind.CONNECT_TIMEOUT, "Connecting to Jenkins timed out.", 0, t);
            }
            if (c instanceof HttpTimeoutException || c instanceof TimeoutException) {
                return UpstreamException.of(UpstreamException.Kind.TIMEOUT, "Jenkins did not respond in time.", 0, t);
            }
            if (c instanceof SSLException || c instanceof CertificateException) {
                return UpstreamException.of(UpstreamException.Kind.TLS,
                        "The TLS connection to Jenkins failed (untrusted certificate, host name mismatch or protocol error).", 0, t);
            }
            if (c instanceof ConnectException || c instanceof UnknownHostException || c instanceof NoRouteToHostException
                    || c instanceof UnresolvedAddressException) {
                return UpstreamException.of(UpstreamException.Kind.CONNECT, "Cannot connect to Jenkins.", 0, t);
            }
        }
        return UpstreamException.of(UpstreamException.Kind.IO, "The connection to Jenkins failed.", 0, t);
    }
}
