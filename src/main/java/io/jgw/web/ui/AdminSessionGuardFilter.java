package io.jgw.web.ui;

import io.jgw.vault.VaultAdminService;
import io.jgw.vault.VaultStatus;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.util.List;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Defense in depth for the admin session: an admin authentication is honoured only while the vault is
 * {@link VaultStatus#UNLOCKED} and the session is registered in {@link AdminSessions} and younger than the absolute
 * lifetime (1 h after sign-in, decision E12). Otherwise the session is invalidated and the request continues
 * anonymously (so protected pages redirect to unlock). Not a Spring bean, so it is never registered as a plain
 * servlet filter.
 */
final class AdminSessionGuardFilter extends OncePerRequestFilter {

    private final VaultAdminService vault;
    private final AdminSessions sessions;
    private final SecurityContextHolderStrategy holder = SecurityContextHolder.getContextHolderStrategy();

    AdminSessionGuardFilter(VaultAdminService vault, AdminSessions sessions) {
        this.vault = vault;
        this.sessions = sessions;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication auth = holder.getContext().getAuthentication();
        if (UiModelAdvice.isAdmin(auth)) {
            HttpSession session = request.getSession(false);
            if (vault.status() != VaultStatus.UNLOCKED || !sessions.isActive(session)) {
                if (session != null) {
                    try {
                        session.invalidate();
                    } catch (IllegalStateException alreadyInvalid) {
                        // fine
                    }
                }
                SecurityContext anonymous = holder.createEmptyContext();
                anonymous.setAuthentication(new AnonymousAuthenticationToken("jgw-anonymous", "anonymousUser",
                        List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))));
                holder.setContext(anonymous);
            }
        }
        chain.doFilter(request, response);
    }
}
