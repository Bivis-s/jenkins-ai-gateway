package io.jgw.web;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.web.security.HostFilter;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * The {@code Host} check compares host and port (decision G2): an allowed entry without a port never matches, also
 * on port 80 (the server reports port 80 for a {@code Host} without one), and an entry matches only its own port.
 */
class HostFilterPortTest {

    private static boolean passes(List<String> allowed, String hostHeader, String serverName, int serverPort)
            throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/unlock");
        request.addHeader("Host", hostHeader);
        request.setServerName(serverName);
        request.setServerPort(serverPort);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean reached = new AtomicBoolean();
        new HostFilter(allowed, "http://127.0.0.1:8090").doFilter(request, response, (rq, rs) -> reached.set(true));
        assertThat(response.getStatus()).isEqualTo(reached.get() ? 200 : 400);
        return reached.get();
    }

    @Test
    void anEntryWithoutAPortNeverMatches() throws Exception {
        assertThat(passes(List.of("gateway.test"), "gateway.test", "gateway.test", 80)).isFalse();
        assertThat(passes(List.of("gateway.test"), "gateway.test:80", "gateway.test", 80)).isFalse();
    }

    @Test
    void anEntryWithAPortMatchesOnlyItsOwnPort() throws Exception {
        assertThat(passes(List.of("gateway.test:80"), "gateway.test:80", "gateway.test", 80)).isTrue();
        assertThat(passes(List.of("127.0.0.1:8090"), "127.0.0.1:8090", "127.0.0.1", 8090)).isTrue();
        assertThat(passes(List.of("127.0.0.1:8090"), "127.0.0.1:8091", "127.0.0.1", 8091)).isFalse();
        assertThat(passes(List.of("[::1]:8090"), "[::1]:8090", "[::1]", 8090)).isTrue();
    }
}
