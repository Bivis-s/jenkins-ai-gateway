package io.jgw.web.security;

import io.jgw.core.AgentPrincipal;
import io.jgw.web.api.ApiAuthenticator;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authentication filter of the {@code /api/**} chain: runs pipeline steps 1-2 ({@link ApiAuthenticator}: vault
 * unlocked, bearer token) and, on success, puts an {@link AgentAuthentication} into the request's security
 * context. On failure the refusal is already written and the chain stops. Deliberately not a Spring bean, so it
 * is never registered as a plain servlet filter.
 */
final class ApiAuthenticationFilter extends OncePerRequestFilter {

    private final ApiAuthenticator authenticator;
    private final SecurityContextHolderStrategy contexts = SecurityContextHolder.getContextHolderStrategy();

    ApiAuthenticationFilter(ApiAuthenticator authenticator) {
        this.authenticator = authenticator;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Optional<AgentPrincipal> principal = authenticator.authenticate(request, response);
        if (principal.isEmpty()) {
            return;
        }
        SecurityContext context = contexts.createEmptyContext();
        context.setAuthentication(new AgentAuthentication(principal.get()));
        contexts.setContext(context);
        chain.doFilter(request, response);
    }
}
