package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.vault.VaultStatus;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Decision G2: the page identity notes of the Setup and Unlock pages name the address the administrator opened (the
 * allowed {@code Host} of the request, never a forwarded header), and the Host rejection names the configured
 * {@code GATEWAY_PUBLIC_BASE_URL}, never the rejected value. Own context with non-default hosts and an
 * uninitialized vault.
 */
@SpringBootTest(properties = {"gateway.data-dir=build/test-data/ui-address-${random.uuid}",
        "jgw.test.context=address",
        "gateway.allowed-hosts=127.0.0.1:18095,Gateway.Test:18096,localhost:18098,[::1]:18097",
        "gateway.public-base-url=http://127.0.0.1:18095"})
class UiPageAddressTest extends UiTestBase {

    private String html(String path, String host, String... forwarded) throws Exception {
        var request = MockMvcRequestBuilders.get(path).header("Host", host);
        if (forwarded.length > 0) {
            request = request.header("X-Forwarded-Host", forwarded[0]).header("Forwarded", "host=" + forwarded[0]);
        }
        MvcResult r = mvc.perform(request).andReturn();
        assertThat(r.getResponse().getStatus()).as(path + " via " + host).isEqualTo(200);
        return r.getResponse().getContentAsString(StandardCharsets.UTF_8).replaceAll("\\s+", " ");
    }

    private static void assertNotes(String html, String url, String authority, String port) {
        assertThat(html).contains("This page cannot prove that it is the real gateway.")
                .contains("<code>" + url + "</code>")
                .contains("<code>" + authority + "</code> while the gateway is stopped")
                .contains("docker compose ps")
                .contains("Stop agent sessions while the gateway is down")
                .contains("<code>nc -l " + port + "</code>")
                .contains("<code>python3 -m http.server " + port + "</code>")
                .contains("End that agent session and check that port " + port
                        + " is free before you start the gateway.")
                .doesNotContain("8090");
    }

    @Test
    void setupAndUnlockNameTheAddressThatWasOpened() throws Exception {
        assertThat(vault.status()).isEqualTo(VaultStatus.UNINITIALIZED);
        String setup = html("/setup", "127.0.0.1:18095", "evil.example:8090");
        assertNotes(setup, "http://127.0.0.1:18095/", "127.0.0.1:18095", "18095");
        assertThat(setup).contains("<code>[::1]:18095</code> (what <code>localhost</code> may resolve to)")
                .contains("never via <code>localhost</code> and never via a link the agent produced")
                .doesNotContain("evil.example").doesNotContain("is a name");
        assertCspClean(setup, "/setup");

        // a host name: the configured spelling, and the advice that the name must resolve to the gateway
        String named = html("/setup", "gateway.TEST:18096");
        assertNotes(named, "http://gateway.test:18096/", "gateway.test:18096", "18096");
        assertThat(named).contains("<code>gateway.test</code> is a name: make sure it resolves only to the address "
                + "where the gateway is published.").doesNotContain("Gateway.Test");

        // opened on [::1]: the look-alike is the IPv4 loopback on the same port
        String setupV6 = html("/setup", "[::1]:18097");
        assertNotes(setupV6, "http://[::1]:18097/", "[::1]:18097", "18097");
        assertThat(setupV6).contains("e.g. on <code>127.0.0.1:18097</code> (what <code>localhost</code> may resolve "
                + "to) or on <code>[::1]:18097</code> while the gateway is stopped");
        assertCspClean(setupV6, "/setup via [::1]");

        ensureUnlocked();
        String unlock = html("/unlock", "127.0.0.1:18095", "evil.example:8090");
        assertNotes(unlock, "http://127.0.0.1:18095/", "127.0.0.1:18095", "18095");
        assertThat(unlock).doesNotContain("evil.example");

        // localhost, when the administrator allowed it, is not warned against as such
        String local = html("/unlock", "localhost:18098");
        assertNotes(local, "http://localhost:18098/", "localhost:18098", "18098");
        assertThat(local).contains("never via a link the agent produced")
                .doesNotContain("never via <code>localhost</code>");

        // opened on [::1]: the look-alike is the IPv4 loopback on the same port, so a concrete address is always named
        String v6 = html("/unlock", "[::1]:18097");
        assertNotes(v6, "http://[::1]:18097/", "[::1]:18097", "18097");
        assertThat(v6).contains("e.g. on <code>127.0.0.1:18097</code> (what <code>localhost</code> may resolve to) "
                + "or on <code>[::1]:18097</code> while the gateway is stopped");
        assertThat(unlock).contains("e.g. on <code>[::1]:18095</code> (what <code>localhost</code> may resolve to) "
                + "or on <code>127.0.0.1:18095</code> while the gateway is stopped");
        assertThat(local).contains("<code>[::1]:18098</code> (what <code>localhost</code> may resolve to)");
    }


    @Test
    void theHostRejectionNamesTheConfiguredBaseUrlAndNeverTheRejectedHost() throws Exception {
        for (String host : new String[] {"127.0.0.1:8090", "evil.example:18095", "evil\"<b>x</b>'.example:1",
                "a\\\"},\"hint\":\"http://evil.example"}) {
            MvcResult r = mvc.perform(MockMvcRequestBuilders.get("/unlock").header("Host", host)).andReturn();
            assertThat(r.getResponse().getStatus()).as(host).isEqualTo(400);
            String body = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
            JsonNode json = JsonMapper.builder().build().readTree(body);
            assertThat(json.get("hint").asString()).isEqualTo("Use the gateway at http://127.0.0.1:18095, or ask the "
                    + "administrator to add this host to GATEWAY_ALLOWED_HOSTS.");
            assertThat(json.get("field").asString()).isEqualTo("Host");
            assertThat(body).doesNotContain("evil").doesNotContain("<b>").doesNotContain("8090");
        }
    }
}
