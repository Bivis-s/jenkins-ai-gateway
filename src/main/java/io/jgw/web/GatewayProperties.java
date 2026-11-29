package io.jgw.web;

import io.jgw.core.OperationCatalog;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Process-level configuration (not policy; policy lives only in the vault).
 *
 * @param allowedHosts  exact {@code Host} header values accepted (case-insensitive), e.g.
 *                      {@code 127.0.0.1:8090}; env {@code GATEWAY_ALLOWED_HOSTS} (comma-separated)
 * @param dataDir       {@code gateway.data-dir} as configured (env {@code GATEWAY_DATA_DIR}, default {@code ./data}),
 *                      for reference only: the vault, the journal and the batch store each read the property
 *                      themselves and resolve a relative value against the working directory. It is bound as text
 *                      because Spring's conversion to {@code Path} reads a value as a resource location and rejects a
 *                      relative path that starts with {@code ..}, such as the documented
 *                      {@code ../jenkins-gateway-dev-data}, which would stop the application at startup.
 * @param publicBaseUrl origin under which the agent reaches the gateway, used only in the help texts
 *                      ({@code /api/v1/help}, {@code /api/v1/help/{id}}, the UI Agent guide and the {@code CLAUDE.md}
 *                      snippet); env {@code GATEWAY_PUBLIC_BASE_URL}, default {@value #DEFAULT_PUBLIC_BASE_URL}.
 *                      Validated at startup (the application fails to start otherwise): absolute {@code http} URL,
 *                      loopback host ({@code 127.0.0.1}, {@code localhost}, {@code [::1]}), optional port, no
 *                      user info, path (a single trailing {@code /} is tolerated), query or fragment. Stored
 *                      normalized as {@code http://host[:port]}.
 */
@ConfigurationProperties(prefix = "gateway")
public record GatewayProperties(List<String> allowedHosts, String dataDir, String publicBaseUrl) {

    /** The documented default origin (compose publishes the container on {@code 127.0.0.1:8090}). */
    public static final String DEFAULT_PUBLIC_BASE_URL = "http://127.0.0.1:8090";
    private static final Set<String> LOOPBACK_HOSTS = Set.of("127.0.0.1", "localhost", "[::1]");

    public GatewayProperties {
        allowedHosts = allowedHosts == null ? List.of()
                : allowedHosts.stream().map(String::trim).filter(s -> !s.isEmpty())
                        .map(s -> s.toLowerCase(Locale.ROOT)).distinct().toList();
        dataDir = dataDir == null ? "./data" : dataDir;
        publicBaseUrl = normalizePublicBaseUrl(publicBaseUrl);
    }

    /** Agent API base: {@link #publicBaseUrl()} + {@code /api/v1}. */
    public String apiBaseUrl() {
        return publicBaseUrl + OperationCatalog.API_PREFIX;
    }

    /**
     * Validates and normalizes {@code gateway.public-base-url}; {@code null}/blank gives the default.
     *
     * @throws IllegalArgumentException if the value is not an http URL of a loopback host without path, query,
     *                                  fragment or user info
     */
    static String normalizePublicBaseUrl(String value) {
        if (value == null || value.isBlank()) {
            return DEFAULT_PUBLIC_BASE_URL;
        }
        String v = value.strip();
        URI uri;
        try {
            uri = new URI(v);
        } catch (URISyntaxException e) {
            throw invalid("not a valid URL");
        }
        if (!uri.isAbsolute() || uri.isOpaque() || !"http".equalsIgnoreCase(uri.getScheme())) {
            throw invalid("must be an absolute http:// URL");
        }
        if (uri.getRawUserInfo() != null) {
            throw invalid("must not contain user info");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw invalid("must not contain a query or fragment");
        }
        String path = uri.getRawPath();
        if (path != null && !path.isEmpty() && !path.equals("/")) {
            throw invalid("must not contain a path (the gateway serves /api/v1 at the root)");
        }
        String host = uri.getHost();
        if (host == null || !LOOPBACK_HOSTS.contains(host.toLowerCase(Locale.ROOT))) {
            throw invalid("host must be 127.0.0.1, localhost or [::1] (the gateway is published on loopback only)");
        }
        int port = uri.getPort();
        if (port == 0 || port > 65535) {
            throw invalid("port out of range");
        }
        return "http://" + host.toLowerCase(Locale.ROOT) + (port < 0 ? "" : ":" + port);
    }

    private static IllegalArgumentException invalid(String reason) {
        // the value itself is not echoed (it is not secret, but keeps startup errors uniform and short)
        return new IllegalArgumentException("gateway.public-base-url (GATEWAY_PUBLIC_BASE_URL) " + reason + ".");
    }
}
