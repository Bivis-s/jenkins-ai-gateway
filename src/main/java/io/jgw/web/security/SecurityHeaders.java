package io.jgw.web.security;

import jakarta.servlet.http.HttpServletResponse;

/** The security headers every response carries (AGENTS.md §2 invariant 11). No CORS headers are ever emitted. */
public final class SecurityHeaders {

    public static final String CSP = "default-src 'self'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'";
    public static final String REFERRER_POLICY = "no-referrer";
    public static final String CACHE_CONTROL = "no-store";
    public static final String CONTENT_TYPE_OPTIONS = "nosniff";

    private SecurityHeaders() {
    }

    /** Sets (replacing) the security headers on the response. */
    public static void apply(HttpServletResponse response) {
        response.setHeader("Content-Security-Policy", CSP);
        response.setHeader("Referrer-Policy", REFERRER_POLICY);
        response.setHeader("Cache-Control", CACHE_CONTROL);
        response.setHeader("X-Content-Type-Options", CONTENT_TYPE_OPTIONS);
    }
}
