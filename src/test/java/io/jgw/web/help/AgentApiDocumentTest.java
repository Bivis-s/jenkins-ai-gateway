package io.jgw.web.help;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.OperationCatalog;
import io.jgw.core.OperationDescriptor;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * Acceptance criterion 13: the committed {@code AGENT_API.md} equals what the catalog generates.
 *
 * <p>Regenerate after changing the catalog or the renderer:
 * {@code UPDATE_AGENT_API=true ./gradlew cleanTest test --tests io.jgw.web.help.AgentApiDocumentTest}
 * (in the IDE: system property {@code -DupdateAgentApi=true}).
 */
class AgentApiDocumentTest {

    @Test
    void committedAgentApiMdIsUpToDate() throws IOException {
        Path file = repositoryRoot().resolve(AgentApiDocument.FILE_NAME);
        String expected = AgentApiDocument.render();
        if (Boolean.getBoolean("updateAgentApi") || "true".equalsIgnoreCase(System.getenv("UPDATE_AGENT_API"))) {
            Files.writeString(file, expected, StandardCharsets.UTF_8);
        }
        assertThat(file).as("%s is missing; regenerate it (see class javadoc)", file).exists();
        String committed = Files.readString(file, StandardCharsets.UTF_8).replace("\r\n", "\n");
        assertThat(committed)
                .as("AGENT_API.md is out of date. Regenerate: UPDATE_AGENT_API=true ./gradlew cleanTest test "
                        + "--tests io.jgw.web.help.AgentApiDocumentTest")
                .isEqualTo(expected);
    }

    @Test
    void documentContainsTheIndexAndEveryOperation() {
        String doc = AgentApiDocument.render();
        assertThat(doc).contains(AgentHelp.index(OperationCatalog.ids())).contains("Disabled by administrator: none");
        for (OperationDescriptor d : OperationCatalog.all()) {
            assertThat(doc).contains("### " + d.id() + " - " + d.summary());
        }
        assertThat(doc).doesNotContain("Currently disabled");
    }

    private static Path repositoryRoot() {
        Path dir = Path.of("").toAbsolutePath();
        for (Path p = dir; p != null; p = p.getParent()) {
            if (Files.exists(p.resolve("settings.gradle"))) {
                return p;
            }
        }
        return dir;
    }
}
