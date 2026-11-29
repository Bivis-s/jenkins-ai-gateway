package io.jgw.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * Common leak checks (acceptance criterion 3) for every full-stack integration test class. Subclasses close their
 * gateways in their own {@code @AfterAll} (which runs before this one), so the captured process output covers the
 * whole life of every gateway started by the class, including shutdown.
 *
 * <ul>
 *   <li>the process output contains neither the Jenkins API token, nor any agent token, nor the master password;</li>
 *   <li>no agent-visible response (body or header) contains the Jenkins token or the Jenkins {@code host:port}
 *       ({@code jobs.resolve} calls excluded: their input is a Jenkins URL);</li>
 *   <li>no error response contains a stack trace or exception class names.</li>
 * </ul>
 */
@Tag("integration")
@ExtendWith(OutputCaptureExtension.class)
abstract class IntegrationTestBase {

    /** Every response the agent saw during the class. */
    static final AgentClient.Recorder RECORDER = new AgentClient.Recorder();
    /** Agent tokens created during the class (must never be logged). */
    static final List<String> AGENT_TOKENS = Collections.synchronizedList(new ArrayList<>());
    /** Additional strings that must never appear in responses (e.g. other Jenkins addresses used by a class). */
    static final List<String> FORBIDDEN_IN_RESPONSES = Collections.synchronizedList(new ArrayList<>());

    static AgentClient agent(GatewayInstance g, String tokenName) {
        String token = g.token(tokenName).plaintext();
        AGENT_TOKENS.add(token);
        return new AgentClient(g.baseUrl(), token, RECORDER);
    }

    @AfterAll
    static void noSecretsLeaked(CapturedOutput output) {
        try {
            String out = output.getAll();
            assertThat(out).as("the application log was captured").contains("Vault initialized and unlocked");
            assertThat(out).as("process output").doesNotContain(ItEnv.JENKINS_TOKEN).doesNotContain(ItEnv.MASTER_PASSWORD);
            for (String t : AGENT_TOKENS) {
                assertThat(out).as("process output must not contain an agent token").doesNotContain(t);
            }
            List<String> forbidden = new ArrayList<>(FORBIDDEN_IN_RESPONSES);
            forbidden.add(ItEnv.JENKINS_TOKEN);
            forbidden.add(ItEnv.JENKINS_AUTHORITY);
            synchronized (RECORDER.exchanges) {
                assertThat(RECORDER.exchanges).as("the class made agent calls").isNotEmpty();
                for (AgentClient.Exchange e : RECORDER.exchanges) {
                    String body = new String(e.body(), StandardCharsets.ISO_8859_1);
                    String headers = headers(e.headers().map());
                    for (String token : AGENT_TOKENS) {
                        assertThat(body + headers).as("agent token echoed by %s %s", e.method(), e.target()).doesNotContain(token);
                    }
                    if (!e.excluded()) {
                        for (String f : forbidden) {
                            assertThat(body).as("body of %s %s", e.method(), e.target()).doesNotContain(f);
                            assertThat(headers).as("headers of %s %s", e.method(), e.target()).doesNotContain(f);
                        }
                    }
                    // AGENTS.md §2 invariants 8 and 11: no Jenkins headers are forwarded; API security headers on every response
                    if (e.target().startsWith("/api/")) {
                        assertThat(e.headers().map().keySet()).as("headers of %s %s", e.method(), e.target())
                                .noneMatch(h -> h.toLowerCase().startsWith("x-jenkins") || h.toLowerCase().startsWith("x-hudson")
                                        || h.toLowerCase().startsWith("x-instance") || h.toLowerCase().startsWith("x-ssh")
                                        || h.equalsIgnoreCase("set-cookie") || h.toLowerCase().startsWith("access-control-"));
                        assertThat(e.headers().firstValue("Cache-Control")).as("%s %s", e.method(), e.target()).hasValue("no-store");
                        assertThat(e.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
                        assertThat(e.headers().firstValue("X-Gateway-Request-Id")).as("%s %s", e.method(), e.target()).isPresent();
                    }
                    if (e.status() >= 400) {
                        assertThat(body).as("error body of %s %s", e.method(), e.target())
                                .doesNotContain("\tat ", "Exception", "java.", "io.jgw.");
                    }
                }
            }
        } finally {
            RECORDER.exchanges.clear();
            AGENT_TOKENS.clear();
            FORBIDDEN_IN_RESPONSES.clear();
        }
    }

    private static String headers(Map<String, List<String>> map) {
        StringBuilder sb = new StringBuilder();
        map.forEach((k, v) -> sb.append(k).append(": ").append(String.join(",", v)).append('\n'));
        return sb.toString();
    }
}
