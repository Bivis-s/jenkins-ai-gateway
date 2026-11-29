package io.jgw.web.help;

import io.jgw.core.OperationCatalog;
import io.jgw.core.OperationDescriptor;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Generates {@code AGENT_API.md} (AGENTS.md §3, acceptance criterion 13) from {@link OperationCatalog} via
 * {@link AgentHelp}: the help index with every operation shown as enabled, followed by every operation's
 * detail page. The file is committed at the repository root; {@code AgentApiDocumentTest} fails when it differs
 * from {@link #render()}.
 *
 * <p>Regenerate with {@code UPDATE_AGENT_API=true ./gradlew cleanTest test --tests io.jgw.web.help.AgentApiDocumentTest}
 * (or {@code -DupdateAgentApi=true} when running the test from the IDE), or run {@link #main(String[])}.
 */
public final class AgentApiDocument {

    /** File name at the repository root. */
    public static final String FILE_NAME = "AGENT_API.md";

    private AgentApiDocument() {
    }

    /** The complete document, {@code \n} line endings. */
    public static String render() {
        StringBuilder sb = new StringBuilder();
        sb.append("# Jenkins AI Gateway - Agent API\n\n");
        sb.append("<!-- Generated from io.jgw.core.OperationCatalog by io.jgw.web.help.AgentApiDocument. Do not edit by hand. -->\n");
        sb.append("<!-- Regenerate: UPDATE_AGENT_API=true ./gradlew cleanTest test --tests io.jgw.web.help.AgentApiDocumentTest -->\n\n");
        sb.append("This is the agent-facing HTTP API of the gateway, generated from the same operation catalog that the "
                + "gateway serves at `GET /api/v1/help` and `GET /api/v1/help/{id}`. Here every operation is shown as "
                + "enabled; the live index lists only the operations the administrator has enabled.\n\n");

        sb.append("## Always-available endpoints\n\n");
        sb.append("These need a valid agent token and an unlocked gateway, and cannot be disabled:\n\n");
        sb.append("- `GET /api/v1/help` - short index (text/markdown, at most ").append(AgentHelp.INDEX_MAX_LINES)
                .append(" lines).\n");
        sb.append("- `GET /api/v1/help/{id}` - details of one operation (text/markdown).\n");
        sb.append("- `GET /api/v1/status` - JSON: vault state, enabled operation ids, effective limits.\n\n");
        sb.append("`GET /health` needs no token and reports only process and vault state.\n\n");

        sb.append("## Index\n\n```text\n");
        sb.append(AgentHelp.index(OperationCatalog.ids()));
        sb.append("```\n\n");

        sb.append("## Operations\n");
        for (OperationDescriptor d : OperationCatalog.all()) {
            sb.append('\n').append(AgentHelp.operation(d, true, 3));
        }
        return sb.toString();
    }

    /** Writes the document to {@code args[0]} (default {@value #FILE_NAME} in the working directory). */
    public static void main(String[] args) throws IOException {
        Path target = Path.of(args.length > 0 ? args[0] : FILE_NAME);
        Files.writeString(target, render(), StandardCharsets.UTF_8);
        System.out.println("Wrote " + target.toAbsolutePath());
    }
}
