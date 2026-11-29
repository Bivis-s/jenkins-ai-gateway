package io.jgw.history;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.core.ErrorCode;
import io.jgw.core.JournalEntry;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Journal export (decision E18): CSV per RFC 4180 with formula protection and JSON Lines, oldest first, filters
 * honoured, details decrypted (or marked unavailable, never an error mid-stream), paging over many rows, one export at
 * a time, refused before the first byte when the journal is unavailable.
 */
class JournalExportTest extends JournalTestSupport {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String HEADER = "time,requestId,source,operation,job,build,batch,status,durationMs,error,details";

    private static JournalEntry batchEvent(String requestId, long batch, String document) {
        return new JournalEntry(NOW.plusSeconds(batch), requestId, "ui", "batch.launch", "nightly", null, null, 5, null,
                new JournalEntry.Sensitive(Map.of(), null, document), batch);
    }

    private SqliteJournal seeded() {
        SqliteJournal j = journal();
        j.record(trigger(NOW.minusSeconds(30), "t1", "team/app", Map.of("BRANCH", "main", "B", "x,\"y\""), 42L));
        j.record(batchEvent("b7", 7, "{\"event\":\"batch.launch\",\"batch\":7,\"runs\":[{\"values\":{\"P\":\"v7\"}}]}"));
        j.record(entry(NOW.minusSeconds(20), "f1", "agent:ci-bot", "jobs.get", "=HYPERLINK(\"http://x\")",
                ErrorCode.FORBIDDEN, "Not allowed, really"));
        j.record(entry(NOW.minusSeconds(10), "u1", "ui", "admin.unlock", null, null, null));
        flush(j);
        return j;
    }

    private static String export(SqliteJournal j, JournalFilter f, JournalExportFormat format) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        JournalExportResult r = j.export(f, format, out);
        assertThat(r.complete()).isTrue();
        return out.toString(StandardCharsets.UTF_8);
    }

    private static List<JsonNode> lines(String jsonl) {
        List<JsonNode> out = new ArrayList<>();
        for (String line : jsonl.split("\n")) {
            out.add(JSON.readTree(line));
        }
        return out;
    }

    @Test
    void jsonLinesHoldEveryFieldOldestFirstWithDecryptedDetails() throws Exception {
        SqliteJournal j = seeded();
        String text = export(j, null, JournalExportFormat.JSONL);
        assertThat(text).endsWith("\n");
        List<JsonNode> rows = lines(text);
        assertThat(rows).extracting(n -> n.get("requestId").asString()).containsExactly("t1", "f1", "u1", "b7");
        List<String> names = new ArrayList<>();
        rows.getFirst().propertyNames().forEach(names::add);
        assertThat(names).containsExactly("time", "requestId", "source", "operation", "job", "build", "batch", "status",
                "durationMs", "error", "details");

        JsonNode trigger = rows.getFirst();
        assertThat(trigger.get("time").asString()).isEqualTo("2026-11-17T11:59:30Z");
        assertThat(trigger.get("operation").asString()).isEqualTo("builds.trigger");
        assertThat(trigger.get("status").asString()).isEqualTo("OK");
        assertThat(trigger.get("durationMs").asLong()).isEqualTo(40);
        assertThat(trigger.get("batch").isNull()).isTrue();
        assertThat(trigger.get("details").get("parameters").get("BRANCH").asString()).isEqualTo("main");
        assertThat(trigger.get("details").get("queueId").asLong()).isEqualTo(42);

        JsonNode refused = rows.get(1);
        assertThat(refused.get("status").asString()).isEqualTo("FORBIDDEN");
        assertThat(refused.get("error").asString()).isEqualTo("Not allowed, really");
        assertThat(refused.get("details").isNull()).as("no details").isTrue();

        JsonNode launch = rows.get(3);
        assertThat(launch.get("batch").asLong()).isEqualTo(7);
        assertThat(launch.get("details").get("document").get("runs").get(0).get("values").get("P").asString())
                .isEqualTo("v7");
    }

    @Test
    void csvFollowsRfc4180AndNeutralizesFormulas() throws Exception {
        SqliteJournal j = seeded();
        String csv = export(j, null, JournalExportFormat.CSV);
        String[] records = csv.split("\r\n", -1);
        assertThat(records[0]).isEqualTo(HEADER);
        assertThat(records).hasSize(6); // header, 4 rows, empty after the last CRLF
        assertThat(records[5]).isEmpty();

        // details are one JSON text cell, quoted because it contains quotes and commas
        assertThat(records[1]).startsWith("2026-11-17T11:59:30Z,t1,agent:ci-bot,builds.trigger,team/app,,,OK,40,,\"{");
        String detailsCell = records[1].substring(records[1].indexOf(",\"{") + 1);
        String json = detailsCell.substring(1, detailsCell.length() - 1).replace("\"\"", "\"");
        JsonNode details = JSON.readTree(json);
        assertThat(details.get("parameters").get("B").asString()).isEqualTo("x,\"y\"");
        assertThat(details.get("queueId").asLong()).isEqualTo(42);

        // a job name that is a spreadsheet formula gets a leading apostrophe (and quoting for its quotes)
        assertThat(records[2]).contains(",\"'=HYPERLINK(\"\"http://x\"\")\",").contains(",FORBIDDEN,")
                .contains(",\"Not allowed, really\",");
        assertThat(records[4]).contains(",7,OK,").contains("\"\"v7\"\"");
    }

    @Test
    void formulaPrefixesAndQuotingRules() {
        assertThat(JournalExportWriter.csvCell("=1+1")).isEqualTo("'=1+1");
        assertThat(JournalExportWriter.csvCell("+cmd")).isEqualTo("'+cmd");
        assertThat(JournalExportWriter.csvCell("-2")).isEqualTo("'-2");
        assertThat(JournalExportWriter.csvCell("@SUM(A1)")).isEqualTo("'@SUM(A1)");
        assertThat(JournalExportWriter.csvCell("  =x")).isEqualTo("'  =x");
        assertThat(JournalExportWriter.csvCell("\tx")).isEqualTo("'\tx");
        assertThat(JournalExportWriter.csvCell("\rx")).isEqualTo("\"'\rx\"");
        assertThat(JournalExportWriter.csvCell("a=b")).isEqualTo("a=b");
        assertThat(JournalExportWriter.csvCell("team/app")).isEqualTo("team/app");
        assertThat(JournalExportWriter.csvCell("a\nb")).isEqualTo("\"a\nb\"");
        assertThat(JournalExportWriter.csvCell("say \"hi\"")).isEqualTo("\"say \"\"hi\"\"\"");
        assertThat(JournalExportWriter.csvCell(null)).isEmpty();
        assertThat(JournalExportWriter.csvCell("")).isEmpty();
    }

    @Test
    void filtersAreHonoured() throws Exception {
        SqliteJournal j = seeded();
        assertThat(lines(export(j, JournalFilter.all().withBatch(7L), JournalExportFormat.JSONL)))
                .extracting(n -> n.get("requestId").asString()).containsExactly("b7");
        assertThat(lines(export(j, JournalFilter.all().withSource("ui"), JournalExportFormat.JSONL)))
                .extracting(n -> n.get("requestId").asString()).containsExactly("u1", "b7");
        assertThat(lines(export(j, JournalFilter.all().withOperation("jobs.get").withStatus("FORBIDDEN"),
                JournalExportFormat.JSONL))).extracting(n -> n.get("requestId").asString()).containsExactly("f1");
        assertThat(lines(export(j, JournalFilter.all().withJob("APP", JournalFilter.JobMatch.CONTAINS),
                JournalExportFormat.JSONL))).extracting(n -> n.get("requestId").asString()).containsExactly("t1");
        // a filter that matches nothing: the CSV is the header alone, JSON Lines is empty
        JournalFilter none = JournalFilter.all().withOperation("nothing.here");
        assertThat(export(j, none, JournalExportFormat.CSV)).isEqualTo(HEADER + "\r\n");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThat(j.export(none, JournalExportFormat.JSONL, out)).isEqualTo(new JournalExportResult(0, true));
        assertThat(out.size()).isZero();
    }

    @Test
    void detailsThatCannotBeDecryptedAreExportedAsUnavailableAndTheExportGoesOn() throws Exception {
        SqliteJournal j = journal();
        key.set(null); // locked while recording: details not stored
        j.record(trigger(NOW.minusSeconds(3), "not-stored", "team/app", Map.of("P", "v"), null));
        flush(j);
        key.set(newKey());
        j.record(trigger(NOW.minusSeconds(2), "tampered", "team/app", Map.of("P", "v"), null));
        j.record(trigger(NOW.minusSeconds(1), "fine", "team/app", Map.of("P", "ok"), null));
        flush(j);
        stop(j);
        try (Connection c = rawConnection(); Statement st = c.createStatement()) {
            st.execute("UPDATE journal SET job = 'team/other' WHERE request_id = 'tampered'");
        }
        SqliteJournal again = journal();
        // The journal opens in the background; until that open has run, export() is refused as unavailable
        // (availability() never waits for the writer's lock). Wait for it, as after a real restart.
        flush(again);
        List<JsonNode> rows = lines(export(again, null, JournalExportFormat.JSONL));
        assertThat(rows).extracting(n -> n.get("requestId").asString()).containsExactly("not-stored", "tampered", "fine");
        assertThat(rows.get(0).get("details").asString()).isEqualTo("unavailable");
        assertThat(rows.get(1).get("details").asString()).isEqualTo("unavailable");
        assertThat(rows.get(2).get("details").get("parameters").get("P").asString()).isEqualTo("ok");

        key.set(null); // vault locked now: nothing can be decrypted, still no error
        rows = lines(export(again, null, JournalExportFormat.JSONL));
        assertThat(rows).allSatisfy(n -> assertThat(n.get("details").asString()).isEqualTo("unavailable"));
        assertThat(export(again, null, JournalExportFormat.CSV)).contains(",unavailable\r\n").doesNotContain("ok");
    }

    @Test
    void manyRowsAreStreamedInPagesWithoutLosingOrRepeatingAny() throws Exception {
        SqliteJournal j = journal();
        int n = SqliteJournal.EXPORT_PAGE * 2 + 37;
        for (int i = 0; i < n; i++) {
            // many rows share one timestamp: paging must still be exact
            j.record(entry(NOW.plusSeconds(i / 700), "r" + i, "ui", "jobs.list", null, null, null));
        }
        flush(j);
        CountingStream out = new CountingStream();
        JournalExportResult r = j.export(JournalFilter.all(), JournalExportFormat.JSONL, out);
        assertThat(r).isEqualTo(new JournalExportResult(n, true));
        List<JsonNode> rows = lines(out.text());
        assertThat(rows).hasSize(n);
        for (int i = 0; i < n; i++) {
            assertThat(rows.get(i).get("requestId").asString()).isEqualTo("r" + i);
        }
        assertThat(out.flushes).as("written page by page").isGreaterThanOrEqualTo(3);
    }

    @Test
    void oneExportAtATime() throws Exception {
        SqliteJournal j = seeded();
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        OutputStream slow = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                write(new byte[]{(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) {
                writing.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        CompletableFuture<JournalExportResult> first = CompletableFuture.supplyAsync(() -> {
            try {
                return j.export(null, JournalExportFormat.CSV, slow);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        assertThat(writing.await(30, TimeUnit.SECONDS)).isTrue();
        ByteArrayOutputStream second = new ByteArrayOutputStream();
        assertThatThrownBy(() -> j.export(null, JournalExportFormat.CSV, second))
                .isInstanceOfSatisfying(JournalExportRefusedException.class,
                        e -> assertThat(e.reason()).isEqualTo(JournalExportRefusedException.Reason.BUSY));
        assertThat(second.size()).as("nothing written by the refused export").isZero();
        // the journal keeps working for writers and readers meanwhile
        j.record(entry(NOW, "during", "ui", "jobs.list", null, null, null));
        flush(j);
        assertThat(SqliteJournalTest.ids(j.search(null, 10, 0))).contains("during");
        release.countDown();
        assertThat(first.get(30, TimeUnit.SECONDS).complete()).isTrue();
        assertThat(export(j, null, JournalExportFormat.CSV)).contains("during");
    }

    @Test
    void anUnavailableJournalIsRefusedBeforeTheFirstByte() throws Exception {
        Path notADir = dir.resolve("file-not-dir");
        Files.writeString(notADir, "x");
        SqliteJournal j = new SqliteJournal(notADir, keys(), clock, FIXED_MAX_AGE, FIXED_MAX_BYTES);
        try {
            flush(j);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            assertThatThrownBy(() -> j.export(null, JournalExportFormat.CSV, out))
                    .isInstanceOfSatisfying(JournalExportRefusedException.class,
                            e -> assertThat(e.reason()).isEqualTo(JournalExportRefusedException.Reason.UNAVAILABLE));
            assertThat(out.size()).isZero();
            assertThat(j.usage().available()).isFalse();
        } finally {
            j.close();
        }
    }

    @Test
    void formatsAreParsedStrictly() {
        assertThat(JournalExportFormat.of("csv")).contains(JournalExportFormat.CSV);
        assertThat(JournalExportFormat.of(" JSONL ")).contains(JournalExportFormat.JSONL);
        assertThat(JournalExportFormat.of("json")).isEmpty();
        assertThat(JournalExportFormat.of("xlsx")).isEmpty();
        assertThat(JournalExportFormat.of("")).isEmpty();
        assertThat(JournalExportFormat.of(null)).isEmpty();
    }

    /** Collects the bytes and counts flushes. */
    private static final class CountingStream extends ByteArrayOutputStream {
        int flushes;

        @Override
        public void flush() {
            flushes++;
        }

        String text() {
            return toString(StandardCharsets.UTF_8);
        }
    }
}
