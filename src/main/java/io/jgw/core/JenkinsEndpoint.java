package io.jgw.core;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Connection settings of the single Jenkins instance (decision A1): base URL, user name, API token,
 * optional custom CA (PEM) and the explicit "plain HTTP allowed" flag.
 *
 * <p><b>Secret handling.</b> The API token is held as a private {@code char[]} copy. It is exposed only via
 * {@link #basicAuthorizationHeader()} (for the Jenkins client, to be sent only to {@link #origin()}) and
 * {@link #apiTokenCopy()} (for leak detection). {@link #toString()} never prints it. {@link #destroy()} zeroes
 * the copy when the vault locks; afterwards the token accessors throw {@link IllegalStateException}.
 * Instances are otherwise immutable and thread-safe.
 *
 * <p><b>Base URL rules</b> ({@link #validateBaseUrl}): absolute {@code https} URL (or {@code http} only when
 * {@code allowPlainHttp}), with a host, no user-info, no query, no fragment; an optional context path such
 * as {@code /jenkins}. It is normalized to have no trailing slash.
 */
public final class JenkinsEndpoint {

    /** Minimum length of a new API token. Jenkins API tokens are 32-34 hex characters. */
    public static final int MIN_API_TOKEN_LENGTH = 20;
    public static final int MAX_API_TOKEN_LENGTH = 1024;

    private final URI baseUrl;
    private final String username;
    private final char[] apiToken;
    private final String caPem;
    private final boolean allowPlainHttp;
    private volatile boolean destroyed;

    /**
     * @param baseUrl        Jenkins base URL, e.g. {@code https://jenkins.example.com} or {@code https://ci.example.com/jenkins/}
     * @param username       Jenkins user name for Basic authentication (non-blank)
     * @param apiToken       Jenkins API token (non-empty); copied, the caller may wipe its array
     * @param caPem          additional trusted CA certificate(s) in PEM, or {@code null}
     * @param allowPlainHttp administrator explicitly allowed {@code http://} (token travels in clear text)
     * @throws GatewayException {@link ErrorCode#INVALID_ARGUMENT} (fields {@code url}, {@code username},
     *                          {@code token}) if invalid
     */
    public JenkinsEndpoint(URI baseUrl, String username, char[] apiToken, String caPem, boolean allowPlainHttp) {
        this.baseUrl = validateBaseUrl(baseUrl, allowPlainHttp);
        if (username == null || username.isBlank() || username.length() > 255 || username.chars().anyMatch(Character::isISOControl)) {
            throw GatewayException.invalidArgument("username", "Jenkins user name must be 1..255 characters without control characters.");
        }
        if (apiToken == null || apiToken.length == 0 || apiToken.length > MAX_API_TOKEN_LENGTH) {
            throw GatewayException.invalidArgument("token", "Jenkins API token must be 1.." + MAX_API_TOKEN_LENGTH + " characters.");
        }
        if (apiToken.length < MIN_API_TOKEN_LENGTH) {
            // A short secret makes the leak scanner usable as an equality oracle (an agent could print guesses into a
            // log it controls). Real Jenkins API tokens are 32-34 hex characters; an account password is refused.
            throw GatewayException.invalidArgument("token", "The Jenkins API token is too short (at least "
                    + MIN_API_TOKEN_LENGTH + " characters): store a Jenkins API token, never the account password.");
        }
        this.username = username;
        this.apiToken = apiToken.clone();
        this.caPem = caPem == null || caPem.isBlank() ? null : caPem;
        this.allowPlainHttp = allowPlainHttp;
    }

    /**
     * Validates and normalizes a Jenkins base URL (see class doc).
     *
     * @throws GatewayException {@link ErrorCode#INVALID_ARGUMENT} with field {@code url}
     */
    public static URI validateBaseUrl(URI url, boolean allowPlainHttp) {
        if (url == null || !url.isAbsolute() || url.isOpaque()) {
            throw GatewayException.invalidArgument("url", "Jenkins URL must be an absolute http(s) URL.");
        }
        String scheme = url.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("https") && !scheme.equals("http")) {
            throw GatewayException.invalidArgument("url", "Jenkins URL must use https (or http when explicitly allowed).");
        }
        if (scheme.equals("http") && !allowPlainHttp) {
            throw GatewayException.invalidArgument("url",
                    "Plain http requires the explicit 'allow plain HTTP' setting; the token would travel unencrypted.");
        }
        if (url.getHost() == null || url.getHost().isEmpty()) {
            throw GatewayException.invalidArgument("url", "Jenkins URL must contain a host name.");
        }
        if (url.getRawUserInfo() != null || url.getRawQuery() != null || url.getRawFragment() != null) {
            throw GatewayException.invalidArgument("url", "Jenkins URL must not contain user info, query or fragment.");
        }
        String path = url.getRawPath() == null ? "" : url.getRawPath();
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        if (path.contains("/../") || path.endsWith("/..") || path.contains("/./") || path.endsWith("/.") || path.contains("//")) {
            throw GatewayException.invalidArgument("url", "Jenkins URL path must be normalized.");
        }
        try {
            return new URI(scheme + "://" + url.getRawAuthority().toLowerCase(Locale.ROOT) + path);
        } catch (URISyntaxException e) {
            throw GatewayException.invalidArgument("url", "Jenkins URL is malformed.");
        }
    }

    /** Normalized base URL without trailing slash, e.g. {@code https://ci.example.com/jenkins}. */
    public URI baseUrl() {
        return baseUrl;
    }

    /** Raw base path without trailing slash ({@code ""} for root installations). */
    public String basePath() {
        return baseUrl.getRawPath() == null ? "" : baseUrl.getRawPath();
    }

    public String username() {
        return username;
    }

    /** Custom CA PEM, if configured. */
    public Optional<String> caPem() {
        return Optional.ofNullable(caPem);
    }

    public boolean allowPlainHttp() {
        return allowPlainHttp;
    }

    /** {@code scheme://host:port} of the configured Jenkins, with the effective port always explicit. */
    public String origin() {
        return baseUrl.getScheme() + "://" + baseUrl.getHost() + ":" + effectivePort(baseUrl);
    }

    /**
     * {@code true} if {@code other} has the same origin as the configured Jenkins: same scheme, same host
     * (case-insensitive) and same effective port (default ports 80/443 made explicit). Use it for redirects
     * and for {@code jobs.resolve}; relative URIs are never same-origin.
     */
    public boolean isSameOrigin(URI other) {
        if (other == null || !other.isAbsolute() || other.isOpaque() || other.getHost() == null) {
            return false;
        }
        return baseUrl.getScheme().equalsIgnoreCase(other.getScheme())
                && baseUrl.getHost().equalsIgnoreCase(other.getHost())
                && effectivePort(baseUrl) == effectivePort(other)
                && other.getRawUserInfo() == null;
    }

    /**
     * Builds the absolute request URI for a gateway-built, already encoded path (and optional query),
     * relative to the base URL, e.g. {@code uri(job.toJenkinsPath() + "/api/json?tree=...")}.
     *
     * @param encodedPathAndQuery must start with {@code /}; must not contain {@code ..} path segments or a fragment
     */
    public URI uri(String encodedPathAndQuery) {
        Objects.requireNonNull(encodedPathAndQuery, "encodedPathAndQuery");
        if (!encodedPathAndQuery.startsWith("/") || encodedPathAndQuery.startsWith("//") || encodedPathAndQuery.contains("#")) {
            throw new IllegalArgumentException("path must start with a single '/' and contain no fragment");
        }
        String pathOnly = encodedPathAndQuery.split("\\?", 2)[0];
        for (String seg : pathOnly.split("/")) {
            if (seg.equals("..") || seg.equals(".")) {
                throw new IllegalArgumentException("dot segments are not allowed");
            }
        }
        URI result = URI.create(baseUrl + encodedPathAndQuery);
        if (!isSameOrigin(result)) {
            throw new IllegalStateException("built URI escaped the configured origin");
        }
        return result;
    }

    /** {@code Basic base64(username:token)} header value. Send it only to {@link #origin()}. */
    public String basicAuthorizationHeader() {
        char[] token = requireAlive();
        CharBuffer cb = CharBuffer.allocate(username.length() + 1 + token.length);
        cb.put(username).put(':').put(token).flip();
        ByteBuffer bb = StandardCharsets.UTF_8.encode(cb);
        byte[] raw = new byte[bb.remaining()];
        bb.get(raw);
        try {
            return "Basic " + Base64.getEncoder().encodeToString(raw);
        } finally {
            Arrays.fill(raw, (byte) 0);
            Arrays.fill(cb.array(), '\0');
            if (bb.hasArray()) {
                Arrays.fill(bb.array(), (byte) 0);
            }
        }
    }

    /** A fresh copy of the API token (for {@link SecretLeakDetector} implementations). Caller should wipe it. */
    public char[] apiTokenCopy() {
        return requireAlive().clone();
    }

    /**
     * Fresh copies of every secret literal of this endpoint for a {@link SecretScanner}: the API token and the
     * Basic credential {@code base64(username:token)} as sent in the {@code Authorization} header (a Jenkins page
     * echoing request headers would otherwise leak it unnoticed). The caller should wipe the arrays.
     */
    public List<char[]> secretLiterals() {
        String header = basicAuthorizationHeader();
        char[] credential = header.substring("Basic ".length()).toCharArray();
        return List.of(apiTokenCopy(), credential);
    }

    /** Zeroes the token copy held by this instance. Idempotent. */
    public void destroy() {
        destroyed = true;
        Arrays.fill(apiToken, '\0');
    }

    public boolean isDestroyed() {
        return destroyed;
    }

    private char[] requireAlive() {
        if (destroyed) {
            throw new IllegalStateException("Jenkins endpoint credentials were destroyed (vault locked)");
        }
        return apiToken;
    }

    static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : "http".equalsIgnoreCase(uri.getScheme()) ? 80 : -1;
    }

    /** Never contains the token. */
    @Override
    public String toString() {
        return "JenkinsEndpoint[baseUrl=" + baseUrl + ", username=" + username + ", apiToken=<redacted>, caPem="
                + (caPem == null ? "none" : "set") + ", allowPlainHttp=" + allowPlainHttp + "]";
    }
}
