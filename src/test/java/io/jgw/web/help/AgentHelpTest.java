package io.jgw.web.help;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.OperationCatalog;
import io.jgw.core.OperationDescriptor;
import io.jgw.core.ParamSpec;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AgentHelpTest {

    @Test
    void indexWithAllOperationsFollowsTheSpecFormat() {
        String index = AgentHelp.index(OperationCatalog.ids());
        List<String> lines = index.lines().toList();
        assertThat(lines.size()).isLessThanOrEqualTo(AgentHelp.INDEX_MAX_LINES);
        assertThat(lines.subList(0, OperationCatalog.HELP_CONVENTIONS.size())).isEqualTo(OperationCatalog.HELP_CONVENTIONS);
        assertThat(OperationCatalog.HELP_CONVENTIONS.size()).isBetween(5, 8);
        assertThat(index).contains("jobs.list           GET  /jobs?folder=")
                .contains("builds.trigger      POST /builds/trigger")
                .contains("logs.get            GET  /builds/log?job=&build=")
                .contains("artifacts.download  GET  /builds/artifact?job=&build=&path=")
                .contains("Disabled by administrator: none");
        assertThat(lines.get(lines.size() - 4)).startsWith("Disabled by administrator:");
        assertThat(lines.get(lines.size() - 3)).isEqualTo(OperationCatalog.TYPICAL_FLOW);
        assertThat(lines.get(lines.size() - 2)).isEqualTo(OperationCatalog.BATCH_FLOW);
        assertThat(lines.getLast()).isEqualTo(OperationCatalog.UNTRUSTED_CONTENT_WARNING);
        // one aligned line per operation: the summary column starts at the same offset everywhere
        List<String> opLines = lines.stream().filter(l -> OperationCatalog.ids().stream().anyMatch(id -> l.startsWith(id + " "))).toList();
        assertThat(opLines).hasSize(OperationCatalog.all().size());
        int column = opLines.getFirst().indexOf(OperationCatalog.all().getFirst().summary());
        for (int i = 0; i < opLines.size(); i++) {
            assertThat(opLines.get(i).indexOf(OperationCatalog.all().get(i).summary())).isEqualTo(column);
        }
    }

    @Test
    void indexListsOnlyEnabledOperationsAndNamesTheDisabledOnes() {
        String index = AgentHelp.index(Set.of("jobs.get", "logs.get", "unknown.op"));
        assertThat(index).contains("jobs.get ").contains("logs.get ").doesNotContain("jobs.list           GET");
        assertThat(index.lines().filter(l -> l.startsWith("Disabled by administrator: ")).findFirst().orElseThrow())
                .contains("jobs.list, jobs.resolve").contains("builds.stop").doesNotContain("jobs.get,");
        assertThat(index.lines().count()).isLessThanOrEqualTo(AgentHelp.INDEX_MAX_LINES);
        String none = AgentHelp.index(Set.of());
        assertThat(none).contains("No operations are enabled yet");
        assertThat(none.lines().count()).isLessThanOrEqualTo(AgentHelp.INDEX_MAX_LINES);
    }

    @Test
    void operationDetailsRenderEveryPartOfTheDescriptor() {
        for (OperationDescriptor d : OperationCatalog.all()) {
            String md = AgentHelp.operation(d, true);
            assertThat(md).startsWith("# " + d.id() + " - " + d.summary() + "\n")
                    .contains("`" + d.method() + " " + d.fullPath() + "`")
                    .contains("## Parameters").contains("## Response").contains("## Errors").contains("## Examples")
                    .contains("## Tips").contains(OperationCatalog.UNTRUSTED_CONTENT_WARNING)
                    .doesNotContain("Currently disabled");
            for (ParamSpec p : d.params()) {
                assertThat(md).contains("| " + p.name() + " | " + p.type().label() + " | " + (p.required() ? "yes" : "no"));
            }
            for (String example : d.examples()) {
                assertThat(md).contains(example);
            }
            d.errors().forEach(code -> assertThat(md).contains("`" + code.name() + "` (" + code.httpStatus() + ")"));
        }
        String waits = AgentHelp.operation(OperationCatalog.get("builds.get"), true);
        assertThat(waits).contains("| waitSeconds | integer | no | 0 | 0..90 |");
    }

    @Test
    void disabledOperationDetailCarriesTheNote() {
        String md = AgentHelp.operation(OperationCatalog.get("builds.stop"), false);
        assertThat(md).contains("Currently disabled by the administrator").contains("enable `builds.stop`")
                .contains("| build |");
    }

    @Test
    void claudeMdSnippet() {
        String snippet = AgentHelp.claudeMdSnippet();
        assertThat(snippet).contains(OperationCatalog.BASE_URL).contains("$" + OperationCatalog.TOKEN_ENV)
                .contains(OperationCatalog.BASE_URL + "/help").contains("not an MCP server");
        assertThat(AgentHelp.claudeMdSnippet("http://localhost:8090/api/v1/")).contains("http://localhost:8090/api/v1/help`");
    }

    @Test
    void configuredBaseIsSubstitutedAtRenderTime() {
        String base = "http://[::1]:9000/api/v1";
        String index = AgentHelp.index(OperationCatalog.ids(), base + "/");
        assertThat(index).contains("Base: " + base).doesNotContain(OperationCatalog.BASE_URL);
        assertThat(index.lines().count()).isLessThanOrEqualTo(AgentHelp.INDEX_MAX_LINES);
        for (OperationDescriptor d : OperationCatalog.all()) {
            assertThat(AgentHelp.operation(d, true, base)).doesNotContain(OperationCatalog.BASE_URL).contains(base + "/");
        }
        // the default renders exactly the generated document's text
        assertThat(AgentHelp.index(OperationCatalog.ids(), OperationCatalog.BASE_URL))
                .isEqualTo(AgentHelp.index(OperationCatalog.ids()));
    }
}
