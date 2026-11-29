package io.jgw.web.ui;

import io.jgw.web.GatewayProperties;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.Locale;

/**
 * The address the administrator opened, for the page identity notes of the Setup and Unlock pages (decision G2): the
 * bookmark, the look-alike addresses and the port of the local-port check.
 *
 * <p>Taken only from the request's {@code Host} header <b>after</b> {@code HostFilter} accepted it, and then replaced
 * by the configured spelling of the matching {@code GATEWAY_ALLOWED_HOSTS} entry, so the page never shows a value that
 * is not configured. Forwarded headers are never read. If no entry matches (not possible behind the filter), the
 * configured {@code GATEWAY_PUBLIC_BASE_URL} is used. The values are rendered as text ({@code th:text}).
 *
 * @param host      host as configured, e.g. {@code 127.0.0.1}, {@code [::1]} or {@code gateway.test}
 * @param port      port as configured, or {@code 80} when the value has none (plain HTTP). An allowed host without a
 *                  port never passes {@code HostFilter} (it compares host and port), so a value without a port comes
 *                  only from a {@code GATEWAY_PUBLIC_BASE_URL} without one
 * @param authority {@code host:port}, or the host alone when the value has no port
 * @param url       {@code http://<authority>/}
 */
public record PageAddress(String host, String port, String authority, String url) {

    /** The address of the request, resolved against the configuration. */
    public static PageAddress of(HttpServletRequest request, GatewayProperties properties) {
        String header = request.getHeader("Host");
        if (header != null) {
            String wanted = header.trim().toLowerCase(Locale.ROOT);
            for (String allowed : properties.allowedHosts()) {
                if (allowed.equals(wanted)) {
                    return parse(allowed);
                }
            }
        }
        return parse(URI.create(properties.publicBaseUrl()).getRawAuthority());
    }

    /** {@code host[:port]} as configured (IPv6 literals in brackets). */
    static PageAddress parse(String authority) {
        String a = authority.trim();
        String host;
        String port;
        if (a.startsWith("[")) {
            int end = a.indexOf(']');
            String rest = end < 0 ? null : a.substring(end + 1);
            host = end < 0 ? "" : a.substring(0, end + 1);
            port = rest == null ? null : rest.isEmpty() ? "" : rest.startsWith(":") ? rest.substring(1) : null;
        } else {
            int colon = a.indexOf(':');
            host = colon < 0 ? a : a.substring(0, colon);
            port = colon < 0 ? "" : colon != a.lastIndexOf(':') ? null : a.substring(colon + 1);
        }
        boolean valid = !host.isEmpty() && port != null && !a.endsWith(":")
                && port.chars().allMatch(Character::isDigit);
        if (!valid) {
            // not a host[:port] value: show it as configured, the notes stay complete
            return new PageAddress(a, "80", a, "http://" + a + "/");
        }
        return new PageAddress(host, port.isEmpty() ? "80" : port, a, "http://" + a + "/");
    }

    /** {@code true} if the host is a name (not an IP literal): a name can resolve to another address. */
    public boolean name() {
        return !host.startsWith("[") && !host.chars().allMatch(c -> Character.isDigit(c) || c == '.');
    }

    /** {@code true} if the host is {@code localhost} (then the notes do not warn against it). */
    public boolean localhost() {
        return host.equalsIgnoreCase("localhost");
    }

    /** {@code true} if the host is the IPv6 loopback {@code [::1]}. */
    public boolean ipv6Loopback() {
        return host.equals("[::1]");
    }

    /**
     * The look-alike address named in the notes: the other loopback address on the same port, {@code 127.0.0.1:<port>}
     * when the page was opened on {@code [::1]}, otherwise {@code [::1]:<port>} (both are what {@code localhost} may
     * resolve to).
     */
    public String lookAlike() {
        return (ipv6Loopback() ? "127.0.0.1:" : "[::1]:") + port;
    }
}
