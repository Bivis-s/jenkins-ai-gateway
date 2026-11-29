package io.jgw.jenkins;

import io.jgw.core.CancellationToken;
import io.jgw.core.JenkinsCall;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.Limits;
import io.jgw.core.MutationTracker;
import io.jgw.core.OperationContext;
import io.jgw.core.SecretLeakDetector;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import javax.net.ssl.SSLContext;
import org.springframework.stereotype.Component;

/**
 * Creates {@link JenkinsSession}s and caches the underlying {@link HttpClient}s.
 *
 * <p>Clients are cached per (origin, CA PEM digest, connect timeout); they never contain credentials (the
 * {@code Authorization} header is built per request from the {@link JenkinsEndpoint}). Configuration of every
 * client: HTTP/1.1, redirects {@link HttpClient.Redirect#NEVER}, no proxy, no cookie handler, no authenticator,
 * TLS 1.2/1.3 with certificate and host name verification ({@link TlsSupport}).
 */
@Component
public class JenkinsClientFactory implements AutoCloseable {

    private static final int MAX_CACHED_CLIENTS = 4;

    private record ClientKey(String origin, String caDigest, int connectTimeoutSeconds) {
    }

    private final Map<ClientKey, HttpClient> clients = new LinkedHashMap<>(8, 0.75f, true);
    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "jenkins-client-watchdog");
        t.setDaemon(true);
        return t;
    });

    /** Opens a session for one operation call. Performs no network access. */
    JenkinsSession session(OperationContext ctx) {
        return new JenkinsSession(client(ctx.endpoint(), ctx.limits()), ctx.endpoint(), ctx.limits(), ctx.deadline(),
                ctx.cancellation(), ctx.leakDetector(), watchdog, ctx.mutations());
    }

    /** Opens a session for one {@link io.jgw.core.JenkinsPort} call. Performs no network access. */
    JenkinsSession session(JenkinsCall c) {
        return new JenkinsSession(client(c.endpoint(), c.limits()), c.endpoint(), c.limits(), c.deadline(),
                c.cancellation(), c.leakDetector(), watchdog, c.mutations());
    }

    /** Opens a session outside an agent call (connection test); its POSTs are tracked by a throwaway tracker. */
    JenkinsSession session(JenkinsEndpoint endpoint, Limits limits, Instant deadline, CancellationToken cancellation,
                           SecretLeakDetector leakDetector) {
        return new JenkinsSession(client(endpoint, limits), endpoint, limits, deadline, cancellation, leakDetector, watchdog,
                new MutationTracker());
    }

    HttpClient client(JenkinsEndpoint endpoint, Limits limits) {
        if ("http".equalsIgnoreCase(endpoint.baseUrl().getScheme()) && !endpoint.allowPlainHttp()) {
            throw UpstreamException.of(UpstreamException.Kind.CONFIG, "Plain http to Jenkins is not allowed by the administrator.");
        }
        String ca = endpoint.caPem().orElse(null);
        ClientKey key = new ClientKey(endpoint.origin(), ca == null ? "" : sha256(ca), limits.connectTimeoutSeconds());
        synchronized (clients) {
            HttpClient c = clients.get(key);
            if (c != null) {
                return c;
            }
            HttpClient.Builder b = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .proxy(HttpClient.Builder.NO_PROXY)
                    .connectTimeout(limits.connectTimeout());
            if ("https".equalsIgnoreCase(endpoint.baseUrl().getScheme())) {
                SSLContext ssl = TlsSupport.sslContext(ca);
                b.sslContext(ssl).sslParameters(TlsSupport.sslParameters(ssl));
            }
            c = b.build();
            clients.put(key, c);
            if (clients.size() > MAX_CACHED_CLIENTS) {
                var it = clients.entrySet().iterator();
                HttpClient eldest = it.next().getValue();
                it.remove();
                eldest.shutdown(); // in-flight requests of the evicted client still complete
            }
            return c;
        }
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() {
        watchdog.shutdownNow();
        synchronized (clients) {
            clients.values().forEach(HttpClient::shutdownNow);
            clients.clear();
        }
    }
}
