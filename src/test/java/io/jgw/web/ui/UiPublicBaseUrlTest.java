package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.web.help.AgentHelp;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.util.HtmlUtils;

/** The Agent guide and the CLAUDE.md snippet show the configured {@code gateway.public-base-url}. */
@TestPropertySource(properties = "gateway.public-base-url=http://localhost:8090")
class UiPublicBaseUrlTest extends UiTestBase {

    @Test
    void guideUsesTheConfiguredBase() throws Exception {
        String guide = page(adminSession(), "/agent/guide");
        assertThat(guide).contains("http://localhost:8090/api/v1").doesNotContain("127.0.0.1:8090/api/v1");
        assertThat(guide).contains(HtmlUtils.htmlEscape(AgentHelp.claudeMdSnippet("http://localhost:8090/api/v1"))
                .lines().filter(l -> l.contains("Start with")).findFirst().orElseThrow());
    }
}
