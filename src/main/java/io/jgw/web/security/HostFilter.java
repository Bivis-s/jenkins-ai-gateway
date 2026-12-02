package io.jgw.web.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * First filter of the whole application (registered with the highest precedence, before Spring Security):
 * sets the security headers and rejects every request whose {@code Host} header is not exactly one of the
 * configured values (DNS-rebinding protection, AGENTS.md §2 invariant 11). A rejected request gets {@code 400} with the
 * standard error JSON and is not processed further.
 *
 * <p>Rejected as well: a missing {@code Host}, more than one {@code Host} header, and a request whose
 * effective server name/port (e.g. from an absolute-form request target) differs from the header.
 *
 * <p>The rejection names the configured {@code GATEWAY_PUBLIC_BASE_URL}, never the rejected (untrusted) {@code Host}.
 */
public final class HostFilter extends OncePerRequestFilter {

    private final Set<String> allowedHosts;
    private final byte[] rejectionTail;

    /**
     * @param allowedHosts  lower-case {@code host:port} values
     * @param publicBaseUrl the configured origin of the gateway, named in the rejection's hint
     */
    public HostFilter(List<String> allowedHosts, String publicBaseUrl) {
        this.allowedHosts = Set.copyOf(allowedHosts.stream().map(h -> h.toLowerCase(Locale.ROOT)).toList());
        this.rejectionTail = ("\"code\":\"INVALID_ARGUMENT\","
                + "\"message\":\"Request rejected: the Host header is not allowed.\",\"field\":\"Host\","
                + "\"hint\":\"" + jsonText("Use the gateway at " + publicBaseUrl + ", or ask the administrator to add "
                + "this host to GATEWAY_ALLOWED_HOSTS.") + "\"}").getBytes(StandardCharsets.UTF_8);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        SecurityHeaders.apply(response);
        if (!isAllowed(request)) {
            reject(response);
            return;
        }
        chain.doFilter(request, response);
    }

    @Override
    protected boolean shouldNotFilterErrorDispatch() {
        return false;
    }

    private boolean isAllowed(HttpServletRequest request) {
        List<String> hosts = Collections.list(request.getHeaders("Host"));
        if (hosts.size() != 1) {
            return false;
        }
        String host = hosts.getFirst().trim().toLowerCase(Locale.ROOT);
        if (!allowedHosts.contains(host)) {
            return false;
        }
        String effective = (request.getServerName() + ":" + request.getServerPort()).toLowerCase(Locale.ROOT);
        return effective.equals(host) || stripBrackets(effective).equals(stripBrackets(host));
    }

    private static String stripBrackets(String s) {
        return s.replace("[", "").replace("]", "");
    }

    private void reject(HttpServletResponse response) throws IOException {
        response.resetBuffer();
        response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("Connection", "close");
        String requestId = UUID.randomUUID().toString();
        response.setHeader("X-Gateway-Request-Id", requestId); // like every response of the gateway
        String head = "{\"requestId\":\"" + requestId + "\",";
        response.getOutputStream().write(head.getBytes(StandardCharsets.UTF_8));
        response.getOutputStream().write(rejectionTail);
        response.flushBuffer();
    }

    /** {@code s} as the content of a JSON string: quotes, backslashes and control characters escaped. */
    static String jsonText(String s) {
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20 || c == '<' || c == '>' || c == '&' || c == 0x2028 || c == 0x2029) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
                }
            }
        }
        return b.toString();
    }
}
