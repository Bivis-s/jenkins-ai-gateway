package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.history.JournalQueryService;
import io.jgw.history.JournalUsage;
import io.jgw.history.SqliteJournal;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.mock.web.MockHttpSession;

/**
 * The Journal screen's warning when the journal nears its size limit links that limit to its field on Settings →
 * Journal (AGENTS.md section 8). Own context whose journal queries report 90 % of the cap; everything else is the real
 * journal, and nothing in production code is changed for it.
 */
@SpringBootTest(properties = {"gateway.data-dir=build/test-data/ui-near-cap-${random.uuid}",
        "jgw.test.manual-tracking=true"})
class UiJournalNearCapTest extends UiTestBase {

    /** The real journal, except that {@code usage()} reports 90 % of the cap. */
    @TestConfiguration
    static class NearCap {
        @Bean
        @Primary
        JournalQueryService nearCapJournal(SqliteJournal real) {
            return (JournalQueryService) Proxy.newProxyInstance(JournalQueryService.class.getClassLoader(),
                    new Class<?>[]{JournalQueryService.class}, (proxy, method, args) -> {
                        if (method.getName().equals("usage")) {
                            JournalUsage u = real.usage();
                            return new JournalUsage(true, 900L << 20, 1000L << 20, u.retention());
                        }
                        try {
                            return method.invoke(real, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }
    }

    @Test
    void theNearCapWarningLinksTheSizeLimitToItsField() throws Exception {
        MockHttpSession admin = adminSession();
        String html = page(admin, "/history");
        String f = html.replaceAll("\\s+", " ");
        assertThat(f).contains("id=\"journal-size\"").contains("The journal uses 90 % of its size limit")
                .contains("Export the journal or raise <a href=\"/settings/journal#journal-max\">the journal size "
                        + "limit</a>.")
                .doesNotContain("Settings, Journal");
        // one link in the warning
        String warning = f.substring(f.indexOf("id=\"journal-size\""), f.indexOf("</div>", f.indexOf("id=\"journal-size\"")));
        assertThat(warning.split("<a ", -1)).hasSize(2);
        assertLinksToSetting(admin, html, "/settings/journal", "journal-max");
        assertCspClean(html, "/history near the cap");
    }
}
