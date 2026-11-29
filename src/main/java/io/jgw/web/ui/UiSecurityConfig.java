package io.jgw.web.ui;

import io.jgw.vault.VaultAdminService;
import io.jgw.web.security.WebSecurityConfig;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.NegatedRequestMatcher;

/**
 * Security filter chain of the admin UI. Order {@value #UI_CHAIN_ORDER}, after the agent API
 * chain, and it explicitly never matches {@code /api/**}.
 *
 * <ul>
 *   <li><b>Server-side session</b> ({@code JGW_SESSION}, HttpOnly, SameSite=Strict). Admin sessions: 15 min idle
 *       (see {@code application.yaml}) and at most 1 h after sign-in regardless of activity; anonymous sessions
 *       (setup/unlock pages): 2 min idle and a global cap ({@link AdminSessions}, decisions E12, E13).
 *       The admin is signed in only by {@link AdminSessions#signIn} after a successful {@code setup} or
 *       {@code unlock} with the master password; nothing else (no bearer token, no form login, no HTTP Basic, no
 *       remember-me) can create an admin session.</li>
 *   <li><b>CSRF</b> token (session-stored, BREACH-masked) on every state-changing request, including setup,
 *       unlock, lock, sign-out and HTMX requests. Missing/invalid token: 403.</li>
 *   <li><b>Lock invalidates every admin session</b> ({@link AdminSessions} is a {@code VaultLockListener});
 *       {@link AdminSessionGuardFilter} additionally drops a session whenever the vault is not unlocked or the
 *       session is not registered.</li>
 *   <li>Open without a session: {@code /health}, {@code /error}, static assets, {@code /setup}, {@code /unlock}.
 *       Everything else needs the admin authority; otherwise {@link UiAuthenticationEntryPoint} redirects to the
 *       setup or unlock page.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class UiSecurityConfig {

    /** After the API chain ({@link WebSecurityConfig#API_CHAIN_ORDER}). */
    public static final int UI_CHAIN_ORDER = WebSecurityConfig.API_CHAIN_ORDER + 10;

    /** Authority of a signed-in administrator session (never granted to an agent). */
    public static final String ADMIN_AUTHORITY = "JGW_ADMIN";

    static final String[] PUBLIC_PATHS = {"/health", "/error", "/setup", "/unlock", "/webjars/**", "/css/**",
            "/js/**", "/img/**", "/favicon.ico"};

    @Bean
    HttpSessionSecurityContextRepository uiSecurityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    HttpSessionCsrfTokenRepository uiCsrfTokenRepository() {
        return new HttpSessionCsrfTokenRepository();
    }

    @Bean
    @Order(UI_CHAIN_ORDER)
    SecurityFilterChain uiChain(HttpSecurity http, VaultAdminService vault, AdminSessions sessions,
                                HttpSessionSecurityContextRepository contextRepository,
                                HttpSessionCsrfTokenRepository csrfTokenRepository) throws Exception {
        UiAuthenticationEntryPoint entryPoint = new UiAuthenticationEntryPoint(vault);
        http
                .securityMatcher(new NegatedRequestMatcher(PathPatternRequestMatcher.withDefaults().matcher("/api/**")))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(PUBLIC_PATHS).permitAll()
                        .anyRequest().hasAuthority(ADMIN_AUTHORITY))
                .securityContext(c -> c.securityContextRepository(contextRepository))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
                .csrf(c -> c.csrfTokenRepository(csrfTokenRepository))
                .addFilterBefore(new AdminSessionGuardFilter(vault, sessions), AuthorizationFilter.class)
                .exceptionHandling(e -> e
                        .authenticationEntryPoint(entryPoint)
                        .accessDeniedHandler((request, response, ex) -> response.sendError(403)))
                .requestCache(c -> c.disable())
                .cors(c -> c.disable())
                .httpBasic(b -> b.disable())
                .formLogin(f -> f.disable())
                .logout(l -> l.disable())
                .rememberMe(r -> r.disable());
        return http.build();
    }
}
