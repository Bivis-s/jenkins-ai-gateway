package io.jgw.history;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.JournalEntry;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Journal schema 3: the {@code batch} column (filter, display), its binding into the encrypted details (format 2),
 * and the JSON document of batch events.
 */
class JournalBatchColumnTest extends JournalTestSupport {

    private static JournalEntry batchEvent(String requestId, Long batch, String document) {
        return new JournalEntry(NOW, requestId, "ui", "batch.launch", "nightly", null, null, 5, null,
                new JournalEntry.Sensitive(Map.of(), null, document), batch);
    }

    @Test
    void batchNumberIsStoredFilteredAndBoundToTheDetails() throws Exception {
        SqliteJournal j = journal();
        j.record(batchEvent("b7", 7L, "{\"batch\":7,\"runs\":[{\"values\":{\"P\":\"SECRET-DOC-VALUE\"}}]}"));
        j.record(batchEvent("b8", 8L, "{\"batch\":8}"));
        j.record(entry(NOW, "plain", "ui", "admin.unlock", null, null, null));
        flush(j);

        List<JournalRow> rows = j.search(JournalFilter.all().withBatch(7L), 10, 0).rows();
        assertThat(rows).extracting(JournalRow::requestId).containsExactly("b7");
        assertThat(rows.getFirst().batch()).isEqualTo(7L);
        assertThat(rows.getFirst().details()).isEqualTo(JournalRow.DetailsState.ENCRYPTED);
        assertThat(j.search(JournalFilter.all(), 10, 0).rows()).extracting(JournalRow::batch).containsOnly(7L, 8L, null);

        JournalDetails d = j.details(SqliteJournalTest.rowId(j, "b7"));
        assertThat(d.status()).isEqualTo(JournalDetails.Status.AVAILABLE);
        assertThat(d.document()).contains("SECRET-DOC-VALUE");
        assertThat(d.toString()).doesNotContain("SECRET");
        assertThat(new String(rawBytes(), StandardCharsets.ISO_8859_1)).doesNotContain("SECRET-DOC-VALUE");

        // moving a row to another batch breaks the authentication of its details
        stop(j);
        try (Connection c = rawConnection(); Statement st = c.createStatement()) {
            st.execute("UPDATE journal SET batch = 9 WHERE request_id = 'b7'");
            st.execute("UPDATE journal SET batch = NULL WHERE request_id = 'b8'");
        }
        SqliteJournal again = journal();
        assertThat(again.details(SqliteJournalTest.rowId(again, "b7")).status()).isEqualTo(JournalDetails.Status.UNREADABLE);
        assertThat(again.details(SqliteJournalTest.rowId(again, "b8")).status()).isEqualTo(JournalDetails.Status.UNREADABLE);
    }

    @Test
    void anOversizedDocumentIsStoredAsATruncationMarker() {
        SqliteJournal j = journal();
        j.record(batchEvent("big", 3L, "{\"x\":\"" + "a".repeat(JournalEntry.Sensitive.MAX_DOCUMENT_BYTES) + "\"}"));
        flush(j);
        assertThat(j.details(SqliteJournalTest.rowId(j, "big")).document()).isEqualTo(DetailsCodec.TRUNCATED_DOCUMENT);
    }

    @Test
    void detailsOfThePreReleaseFormatAreUnavailable() throws Exception {
        SqliteJournal j = journal();
        j.record(batchEvent("b1", 1L, "{\"batch\":1}"));
        flush(j);
        long id = SqliteJournalTest.rowId(j, "b1");
        stop(j);
        try (Connection c = rawConnection(); Statement st = c.createStatement()) {
            byte[] blob;
            try (ResultSet rs = st.executeQuery("SELECT details FROM journal WHERE id = " + id)) {
                blob = rs.getBytes(1);
            }
            blob[0] = 1; // the format of pre-release builds (decision E21)
            try (PreparedStatement ps = c.prepareStatement("UPDATE journal SET details = ? WHERE id = ?")) {
                ps.setBytes(1, blob);
                ps.setLong(2, id);
                ps.executeUpdate();
            }
        }
        SqliteJournal again = journal();
        JournalDetails d = again.details(id);
        assertThat(d.status()).isEqualTo(JournalDetails.Status.UNSUPPORTED_FORMAT);
        assertThat(d.available()).isFalse();
        assertThat(d.document()).isNull();
    }
}
