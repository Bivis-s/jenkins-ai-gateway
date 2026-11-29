package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.web.GatewayProperties;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** The address of the page identity notes: only an allowed {@code Host}, in its configured spelling (decision G2). */
class PageAddressTest {

    private static final GatewayProperties PROPERTIES = new GatewayProperties(
            List.of("127.0.0.1:8090", "gateway.test", "[::1]:9000"), null, "http://127.0.0.1:8091");

    private static PageAddress of(String host) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        if (host != null) {
            r.addHeader("Host", host);
        }
        r.addHeader("X-Forwarded-Host", "evil.example:1");
        return PageAddress.of(r, PROPERTIES);
    }

    @Test
    void anAllowedHostIsUsedAsConfigured() {
        assertThat(of("127.0.0.1:8090")).isEqualTo(new PageAddress("127.0.0.1", "8090", "127.0.0.1:8090",
                "http://127.0.0.1:8090/"));
        assertThat(of("127.0.0.1:8090").name()).isFalse();
        assertThat(of("[::1]:9000")).isEqualTo(new PageAddress("[::1]", "9000", "[::1]:9000", "http://[::1]:9000/"));
        assertThat(of("[::1]:9000").ipv6Loopback()).isTrue();
    }

    @Test
    void theLookAlikeIsTheOtherLoopbackAddressOnTheSamePort() {
        assertThat(of("127.0.0.1:8090").lookAlike()).isEqualTo("[::1]:8090");
        assertThat(of("[::1]:9000").lookAlike()).isEqualTo("127.0.0.1:9000");
        assertThat(PageAddress.parse("localhost:8090").lookAlike()).isEqualTo("[::1]:8090");
        assertThat(PageAddress.parse("gateway.test:8090").lookAlike()).isEqualTo("[::1]:8090");
        assertThat(PageAddress.parse("127.0.0.1").lookAlike()).isEqualTo("[::1]:80");
    }

    /** Such a value comes only from a public base URL without a port: HostFilter never accepts a port-less entry. */
    @Test
    void aValueWithoutPortIsShownWithPort80() {
        PageAddress a = of("GATEWAY.test");
        assertThat(a).isEqualTo(new PageAddress("gateway.test", "80", "gateway.test", "http://gateway.test/"));
        assertThat(a.name()).isTrue();
        assertThat(a.localhost()).isFalse();
    }

    @Test
    void aHostThatIsNotAllowedOrMissingFallsBackToThePublicBaseUrl() {
        PageAddress fallback = new PageAddress("127.0.0.1", "8091", "127.0.0.1:8091", "http://127.0.0.1:8091/");
        assertThat(of("evil.example:1")).isEqualTo(fallback);
        assertThat(of(null)).isEqualTo(fallback);
    }

    @Test
    void malformedValuesAreShownAsConfigured() {
        assertThat(PageAddress.parse("host:").port()).isEqualTo("80");
        assertThat(PageAddress.parse("host:").authority()).isEqualTo("host:");
        assertThat(PageAddress.parse("a:b:c").host()).isEqualTo("a:b:c");
        assertThat(PageAddress.parse("[::1").host()).isEqualTo("[::1");
        assertThat(PageAddress.parse("[::1]x").host()).isEqualTo("[::1]x");
        assertThat(PageAddress.parse("localhost:8090").localhost()).isTrue();
    }
}
