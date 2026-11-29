package io.jgw.web.security;

import io.jgw.core.GatewayException;
import io.jgw.web.GatewayProperties;
import io.jgw.web.api.ApiAuthenticator;
import io.jgw.web.api.ApiCall;
import io.jgw.web.api.ApiResponseWriter;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.context.RequestAttributeSecurityContextRepository;

/**
 * Security configuration.
 *
 * <ul>
 *   <li>{@link #hostFilter}: first filter of the whole application (Host check + security headers). Keep it.</li>
 *   <li>{@link #apiChain} ({@value #API_CHAIN_ORDER}): {@code /api/**} for the agent. Bearer token only
 *       ({@link ApiAuthenticationFilter}); stateless (never creates or reads an HTTP session, so an admin session
 *       cookie never authorizes it); no CSRF (no cookies are used); no CORS; only {@link AgentAuthentication}
 *       passes authorization.</li>
 *   <li>The admin UI chain ({@code io.jgw.web.ui.UiSecurityConfig}, order {@value #API_CHAIN_ORDER} + 10):
 *       session-based, CSRF, matches everything except {@code /api/**}.</li>
 *   <li>{@link #fallbackChain} (lowest precedence): safety net that denies everything except {@code /health} and
 *       {@code /error}. In the full application the UI chain matches every non-API request first, so it is only
 *       reached in slim contexts without the UI (tests).</li>
 * </ul>
 * Firewall rejections are rendered as JSON by the {@code ApiRequestRejectedHandler} bean.
 */
@Configuration
@EnableWebSecurity
public class WebSecurityConfig {

    /** Order of the agent API chain; other chains must use a larger value. */
    public static final int API_CHAIN_ORDER = 10;

    @Bean
    FilterRegistrationBean<HostFilter> hostFilter(GatewayProperties properties) {
        FilterRegistrationBean<HostFilter> registration = new FilterRegistrationBean<>(new HostFilter(properties.allowedHosts(),
                properties.publicBaseUrl()));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        registration.addUrlPatterns("/*");
        registration.setName("hostFilter");
        return registration;
    }

    /** Tomcat-level errors (rejected before any filter) as error JSON with security headers. */
    @Bean
    static JsonErrorReportValve.Installer jsonErrorReportValveInstaller() {
        return new JsonErrorReportValve.Installer();
    }

    @Bean
    @Order(API_CHAIN_ORDER)
    SecurityFilterChain apiChain(HttpSecurity http, ApiAuthenticator authenticator, ApiResponseWriter writer)
            throws Exception {
        http
                .securityMatcher("/api/**")
                .authorizeHttpRequests(auth -> auth.anyRequest().hasAuthority(AgentAuthentication.AUTHORITY))
                .addFilterBefore(new ApiAuthenticationFilter(authenticator), AuthorizationFilter.class)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .securityContext(c -> c.securityContextRepository(new RequestAttributeSecurityContextRepository()))
                .csrf(c -> c.disable())
                .cors(c -> c.disable())
                .requestCache(c -> c.disable())
                .httpBasic(b -> b.disable())
                .formLogin(f -> f.disable())
                .logout(l -> l.disable())
                .rememberMe(r -> r.disable())
                .anonymous(a -> a.disable())
                // Not reachable while ApiAuthenticationFilter works as designed; defense in depth.
                .exceptionHandling(e -> e
                        .authenticationEntryPoint((request, response, ex) ->
                                writer.writeError(response, ApiCall.begin(request).requestId(), GatewayException.unauthorized()))
                        .accessDeniedHandler((request, response, ex) ->
                                writer.writeError(response, ApiCall.begin(request).requestId(), GatewayException.unauthorized())));
        return http.build();
    }

    /**
     * Safety net behind the admin UI chain: {@code /health} and the error page are open, everything else is denied.
     * Never reached for UI paths in the full application (the UI chain matches them first).
     */
    @Bean
    @Order(Ordered.LOWEST_PRECEDENCE)
    SecurityFilterChain fallbackChain(HttpSecurity http) throws Exception {
        http
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/health", "/error").permitAll()
                        .anyRequest().denyAll())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .httpBasic(b -> b.disable())
                .formLogin(f -> f.disable())
                .logout(l -> l.disable())
                .requestCache(c -> c.disable())
                .anonymous(a -> { });
        return http.build();
    }

    /** No user store: prevents Spring Boot from generating (and logging) a default password. */
    @Bean
    UserDetailsService noUsers() {
        return new InMemoryUserDetailsManager();
    }
}
