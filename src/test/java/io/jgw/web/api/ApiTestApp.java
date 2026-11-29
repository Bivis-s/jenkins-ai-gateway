package io.jgw.web.api;

import io.jgw.core.JenkinsEndpointProvider;
import io.jgw.core.OperationCatalog;
import io.jgw.web.GatewayProperties;
import io.jgw.web.HealthController;
import io.jgw.web.security.WebSecurityConfig;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PostMapping;

/**
 * Slim application for the web API tests: only the web/API/security configuration of this package plus fakes for
 * every port. Deliberately no component scan of {@code io.jgw}, so real {@code vault}/{@code jenkins}/{@code history}
 * beans never enter this context. {@code @TestComponent} keeps it (and its nested classes) out of the component scan
 * of full-application tests.
 */
@Configuration(proxyBeanMethods = false)
@TestComponent
@EnableAutoConfiguration
@EnableConfigurationProperties(GatewayProperties.class)
@Import({ApiConfiguration.class, ApiController.class, ApiErrorController.class, WebSecurityConfig.class,
        HealthController.class, ApiTestApp.TestAdminLogin.class})
public class ApiTestApp {

    @Bean
    FakeGateway fakeGateway() {
        return new FakeGateway();
    }

    @Bean
    JenkinsEndpointProvider fakeEndpoints(FakeGateway fake) {
        return fake::endpoint;
    }

    /** One counting fake handler bean per catalog operation. */
    @Bean
    static BeanDefinitionRegistryPostProcessor fakeHandlers() {
        return new BeanDefinitionRegistryPostProcessor() {
            @Override
            public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) throws BeansException {
                for (String id : OperationCatalog.handlerOperationIds()) {
                    registry.registerBeanDefinition("fakeHandler." + id,
                            new RootBeanDefinition(FakeUpstream.FakeHandler.class, () -> new FakeUpstream.FakeHandler(id)));
                }
            }

            @Override
            public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) throws BeansException {
            }
        };
    }

    /**
     * Stand-in for the future admin UI: a session-based chain whose login endpoint stores an authenticated admin
     * in the HTTP session, so tests can check that such a session never authorizes {@code /api/**}.
     */
    @Bean
    @Order(5)
    SecurityFilterChain testAdminChain(HttpSecurity http) throws Exception {
        http.securityMatcher("/test-admin/**")
                .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
                .csrf(c -> c.disable());
        return http.build();
    }

    @Controller
    static class TestAdminLogin {
        @PostMapping("/test-admin/login")
        void login(HttpServletRequest request, HttpServletResponse response) {
            SecurityContext context = new SecurityContextImpl(UsernamePasswordAuthenticationToken.authenticated("admin",
                    null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
            new HttpSessionSecurityContextRepository().saveContext(context, request, response);
            request.getSession(true);
            response.setStatus(204);
        }
    }
}
