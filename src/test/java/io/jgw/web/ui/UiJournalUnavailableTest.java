package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The History page while the journal is unavailable (no journal facets): it still renders and explains why. Own
 * context whose data directory holds, before the start, a {@code journal.db} of a pre-release schema version, which is
 * refused and left as found (decision E21).
 */
@SpringBootTest(properties = {"jgw.test.manual-tracking=true", "jgw.test.context=journal-unavailable"})
class UiJournalUnavailableTest extends UiTestBase {

    private static final Path DATA_DIR = Path.of("build/test-data/ui-journal-unavailable-" + UUID.randomUUID());
    private static final Path JOURNAL = DATA_DIR.resolve("journal.db");
    /** "JGWJ", the journal's application id. */
    private static final int JOURNAL_APPLICATION_ID = 0x4A47574A;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        try {
            Files.createDirectories(DATA_DIR);
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + JOURNAL.toAbsolutePath());
                 Statement st = c.createStatement()) {
                st.execute("CREATE TABLE journal (id INTEGER PRIMARY KEY, time_ms INTEGER NOT NULL)");
                st.execute("PRAGMA application_id = " + JOURNAL_APPLICATION_ID);
                st.execute("PRAGMA user_version = 1");
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        registry.add("gateway.data-dir", DATA_DIR::toString);
    }

    @Test
    void historyRendersWithoutFacetsWhenTheJournalIsUnavailable() throws Exception {
        byte[] before = Files.readAllBytes(JOURNAL);
        MockHttpSession admin = adminSession();

        String html = page(admin, "/history"); // 200, not an error page
        assertThat(html).contains("The journal is unavailable (<span>OLDER_SCHEMA</span>)")
                .contains("was written by a pre-release").doesNotContain("id=\"journal-export\"");
        // the filter selects offer only "any": no facets were read
        assertThat(html).contains("id=\"f-operation\"").doesNotContain("value=\"jobs.list\"");
        assertThat(page(admin, "/history?operation=x&status=OK&source=ui")).contains("OLDER_SCHEMA");
        assertCspClean(html, "/history");

        // the refused file is left as found
        assertThat(Files.readAllBytes(JOURNAL)).isEqualTo(before);
        assertThat(DATA_DIR.resolve("journal.db-wal")).doesNotExist();
        assertThat(DATA_DIR.resolve("journal.db-shm")).doesNotExist();
    }
}
