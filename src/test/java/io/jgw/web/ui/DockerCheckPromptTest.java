package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The prompt for the agent's own Docker access check (AGENTS.md section 0) exists twice: in the UI fragment used by
 * the Setup and Agent tokens screens, and in docs/agent-isolation.md for the check before the gateway starts. The two
 * copies must stay identical and must keep the fail-closed verdict rules.
 */
class DockerCheckPromptTest {

    private static final Pattern PRE = Pattern.compile("<pre id=\"docker-check-prompt\"[^>]*>(.*?)</pre>",
            Pattern.DOTALL);

    @Test
    void uiPromptMatchesTheDocumentationAndFailsClosed() throws Exception {
        String layout = Files.readString(Path.of("src/main/resources/templates/fragments/layout.html"),
                StandardCharsets.UTF_8);
        Matcher m = PRE.matcher(layout);
        assertThat(m.find()).isTrue();
        String prompt = m.group(1).replace("&quot;", "\"");
        assertThat(prompt).doesNotContain("<").doesNotContain("&");

        String docs = Files.readString(Path.of("docs/agent-isolation.md"), StandardCharsets.UTF_8);
        assertThat(docs).contains("```text\n" + prompt + "\n```");

        // every way to Docker access of AGENTS.md section 0 is asked about
        assertThat(prompt).contains("docker ps", "docker-compose", "podman", "nerdctl", "colima", "limactl",
                "excludedCommands", "allowUnsandboxedCommands", "allowUnixSockets", "allowAllUnixSockets",
                "MCP server", "bypassPermissions", "whether the sandbox is on");
        // fail closed: no retry outside the sandbox, an unknown item is not a pass
        assertThat(prompt).contains("do not retry it outside the sandbox")
                .contains("VERDICT: NO DOCKER ACCESS\" only if all of this is true")
                .contains("if you could not determine an item, write \"VERDICT: DOCKER ACCESS\"");
    }
}
