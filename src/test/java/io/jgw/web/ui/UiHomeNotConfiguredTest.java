package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.TestPropertySource;

/** A fresh gateway without a Jenkins connection: the screens that read Jenkins explain that instead of failing. */
@TestPropertySource(properties = "gateway.test-context=jenkins-not-configured")
class UiHomeNotConfiguredTest extends UiTestBase {

    @Test
    void screensThatReadJenkinsShowAMessageWhenItIsNotConfigured() throws Exception {
        MockHttpSession admin = adminSession();
        assertThat(view().jenkins().configured()).isFalse();
        String home = page(admin, "/");
        assertThat(home).contains("id=\"browse-error\"").contains("Jenkins is not configured yet.")
                .contains("href=\"/settings/jenkins\"").contains("id=\"status-strip\"").doesNotContain("role=\"search\"");
        assertCspClean(home, "/");
        assertThat(page(admin, "/browse?folder=demo")).contains("Jenkins is not configured yet.");
        assertThat(page(admin, "/agent/access?coverage=true")).contains("Coverage unknown").contains("Jenkins is not configured.");
        assertThat(page(admin, "/settings/display")).contains("id=\"display-tree\"").contains("alert");
        // the browser URL form appears only with a connection
        assertThat(page(admin, "/settings/jenkins")).doesNotContain("id=\"browser-url-form\"");
    }
}
