package io.jgw.web.ui;

import io.jgw.vault.VaultAdminService;
import io.jgw.vault.VaultStatus;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;

/**
 * Where an unauthenticated UI request goes: the setup page before the first setup, the unlock page otherwise.
 * For a GET of a known screen the screen is passed as {@code next} (only paths from {@link LocalRedirects} are
 * ever used, so this cannot become an open redirect). HTMX requests get {@code HX-Redirect} instead of a 302, so
 * the page is replaced as a whole instead of a login form being swapped into a fragment. No session is created.
 */
final class UiAuthenticationEntryPoint implements AuthenticationEntryPoint {

    private final VaultAdminService vault;

    UiAuthenticationEntryPoint(VaultAdminService vault) {
        this.vault = vault;
    }

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response, AuthenticationException ex)
            throws IOException {
        String target = vault.status() == VaultStatus.UNINITIALIZED ? "/setup" : "/unlock";
        String uri = request.getRequestURI();
        if ("GET".equals(request.getMethod()) && !"/".equals(uri) && LocalRedirects.isAllowed(uri)) {
            target += "?next=" + uri;
        }
        if ("true".equals(request.getHeader("HX-Request"))) {
            response.setHeader("HX-Redirect", target);
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }
        response.sendRedirect(target);
    }
}
