package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewaySettings;
import io.jgw.core.JournalEntry;
import io.jgw.core.JournalRetention;
import io.jgw.history.JournalDetails;
import io.jgw.history.JournalFilter;
import io.jgw.history.JournalQueryService;
import io.jgw.history.JournalRow;
import io.jgw.history.SqliteJournal;
import io.jgw.vault.VaultView;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The Journal screen's export, the Journal settings (retention and size cap, master password every time) and the
 * journal records of these and other admin UI events: one record per decision, none per page view (decision E18).
 */
class UiJournalExportTest extends UiTestBase {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired
    JournalQueryService journal;
    @Autowired
    SqliteJournal recorder;

    MockHttpSession admin;

    @BeforeEach
    void signIn() throws Exception {
        admin = adminSession();
    }

    private static long uniqueBatch() {
        return 800_000_000L + (System.nanoTime() & 0xFFFFFF);
    }

    private Optional<JournalRow> await(JournalFilter filter, Predicate<JournalRow> match) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        do {
            Optional<JournalRow> row = journal.search(filter, 500, 0).rows().stream().filter(match).findFirst();
            if (row.isPresent()) {
                return row;
            }
            Thread.sleep(25);
        } while (System.currentTimeMillis() < deadline);
        return Optional.empty();
    }

    /** Records a batch event and an ordinary refusal of batch {@code n}; waits until both are visible. */
    private void seed(long n) throws InterruptedException {
        recorder.record(new JournalEntry(Instant.now().minusSeconds(2), null, "ui", "batch.launch", "nightly", null, null,
                9, null, new JournalEntry.Sensitive(Map.of(), null,
                "{\"event\":\"batch.launch\",\"batch\":" + n + ",\"runs\":[{\"values\":{\"TARGET\":\"export-value\"}}]}"),
                n));
        recorder.record(new JournalEntry(Instant.now().minusSeconds(1), "req-export", "agent:ci-bot", "batches.get",
                "=HYPERLINK(\"http://x\")", null, ErrorCode.NOT_FOUND, 3, "Unknown batch.", null, n));
        assertThat(await(JournalFilter.all().withBatch(n), r -> r.operation().equals("batches.get"))).isPresent();
        assertThat(await(JournalFilter.all().withBatch(n), r -> r.operation().equals("batch.launch"))).isPresent();
    }

    // ------------------------------------------------------------------ export

    @Test
    void csvExportHoldsTheFilteredRecordsWithDecryptedDetailsAndIsJournaledOnce() throws Exception {
        long n = uniqueBatch();
        seed(n);
        MvcResult r = mvc.perform(get("/history/export?format=csv&batch=" + n).session(admin)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        assertThat(r.getResponse().getContentType()).startsWith("text/csv");
        assertThat(r.getResponse().getHeader("Content-Disposition"))
                .matches("attachment; filename=\"journal-\\d{8}T\\d{6}Z\\.csv\"");
        assertThat(r.getResponse().getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(r.getResponse().getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        String csv = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String[] lines = csv.split("\r\n");
        assertThat(lines[0]).isEqualTo("time,requestId,source,operation,job,build,batch,status,durationMs,error,details");
        assertThat(lines).hasSize(3);
        assertThat(lines[1]).contains(",ui,batch.launch,nightly,," + n + ",OK,9,,").contains("\"\"export-value\"\"");
        assertThat(lines[2]).contains("req-export,agent:ci-bot,batches.get,\"'=HYPERLINK(\"\"http://x\"\")\",,")
                .contains(n + ",NOT_FOUND,3,Unknown batch.,");

        JournalRow record = await(JournalFilter.all().withOperation("journal.export"),
                x -> x.job() != null && x.job().equals("csv, 2 records")).orElseThrow();
        assertThat(record.source()).isEqualTo("ui");
        assertThat(record.status()).isEqualTo("OK");
        assertThat(record.batch()).as("an export is not a batch event").isNull();
        JournalDetails d = journal.details(record.id());
        JsonNode doc = JSON.readTree(d.document());
        assertThat(doc.get("format").asString()).isEqualTo("csv");
        assertThat(doc.get("rows").asLong()).isEqualTo(2);
        assertThat(doc.get("filters").get("batch").asLong()).isEqualTo(n);
        assertThat(doc.get("complete").asBoolean()).isTrue();
    }

    @Test
    void jsonLinesExportHonoursEveryFilter() throws Exception {
        long n = uniqueBatch();
        seed(n);
        MvcResult r = mvc.perform(get("/history/export").param("format", "jsonl").param("batch", Long.toString(n))
                .param("source", "agent:ci-bot").param("status", "NOT_FOUND").param("operation", "batches.get")
                .param("job", "HYPERLINK").session(admin)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        assertThat(r.getResponse().getContentType()).startsWith("application/x-ndjson");
        assertThat(r.getResponse().getHeader("Content-Disposition")).endsWith(".jsonl\"");
        String text = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String[] lines = text.split("\n");
        assertThat(lines).hasSize(1);
        JsonNode row = JSON.readTree(lines[0]);
        assertThat(row.get("requestId").asString()).isEqualTo("req-export");
        assertThat(row.get("job").asString()).as("JSON keeps the value; only CSV cells get the prefix")
                .isEqualTo("=HYPERLINK(\"http://x\")");
        assertThat(row.get("details").isNull()).isTrue();
        assertThat(Instant.parse(row.get("time").asString())).isBefore(Instant.now());

        MvcResult launch = mvc.perform(get("/history/export").param("format", "jsonl").param("batch", Long.toString(n))
                .param("operation", "batch.launch").session(admin)).andReturn();
        JsonNode l = JSON.readTree(launch.getResponse().getContentAsString(StandardCharsets.UTF_8).strip());
        assertThat(l.get("details").get("document").get("runs").get(0).get("values").get("TARGET").asString())
                .isEqualTo("export-value");
    }

    @Test
    void anUnknownFormatIsRefusedWithAPageAndJournaled() throws Exception {
        for (String format : List.of("xlsx", "", "csv;", "../csv")) {
            MvcResult r = mvc.perform(get("/history/export").param("format", format).session(admin)).andReturn();
            assertThat(r.getResponse().getStatus()).as(format).isEqualTo(400);
            assertThat(r.getResponse().getHeader("Content-Disposition")).isNull();
            assertThat(body(r)).contains("Unknown export format").contains("Choose CSV or JSON Lines.");
            assertCspClean(body(r), "export refusal");
        }
        assertThat(await(JournalFilter.all().withOperation("journal.export").withStatus("INVALID_ARGUMENT"),
                x -> true)).isPresent();
    }

    @Test
    void theExportNeedsTheAdminSessionAndIsNotPartOfTheAgentApi() throws Exception {
        MvcResult anonymous = mvc.perform(get("/history/export?format=csv")).andReturn();
        assertThat(anonymous.getResponse().getStatus()).isEqualTo(302);
        assertThat(anonymous.getResponse().getRedirectedUrl()).contains("/unlock");
        assertThat(anonymous.getResponse().getHeader("Content-Disposition")).isNull();

        MvcResult bearer = mvc.perform(get("/history/export?format=csv")
                .header("Authorization", "Bearer jgw_" + "0".repeat(43))).andReturn();
        assertThat(bearer.getResponse().getStatus()).isEqualTo(302);
        assertThat(bearer.getResponse().getRedirectedUrl()).contains("/unlock");
        assertThat(bearer.getResponse().getContentAsString()).doesNotContain("requestId");

        for (String path : List.of("/api/v1/history/export?format=csv", "/api/v1/journal/export?format=csv",
                "/api/v1/me/journal/export")) {
            MvcResult api = mvc.perform(get(path).session(admin)).andReturn();
            assertThat(api.getResponse().getStatus()).as(path).isIn(401, 404);
            assertThat(api.getResponse().getHeader("Content-Disposition")).as(path).isNull();
        }
    }

    @Test
    void theJournalScreenOffersTheExportWithTheCurrentFilters() throws Exception {
        String html = page(admin, "/history?operation=batch.launch&batch=12&job=a b");
        assertThat(html).contains("id=\"journal-export\"")
                .contains("href=\"/history/export?operation=batch.launch&amp;job=a+b&amp;batch=12&amp;format=csv\"")
                .contains("href=\"/history/export?operation=batch.launch&amp;job=a+b&amp;batch=12&amp;format=jsonl\"");
        assertCspClean(html, "/history");
        assertThat(page(admin, "/history")).contains("href=\"/history/export?format=csv\"");
    }

    // ------------------------------------------------------------------ settings

    @Test
    void journalSettingsChangeOnlyWithTheMasterPasswordAndApplyAtOnce() throws Exception {
        try {
            String html = page(admin, "/settings/journal");
            assertThat(html).contains("Keep journal records").contains("Forever (default)").contains("1 year")
                    .contains("90 days").contains("30 days").contains("Size limit, MiB").contains("id=\"journal-usage\"")
                    .contains("Journal</a>");
            assertCspClean(html, "/settings/journal");

            VaultView before = view();
            // invalid values: a field error, nothing changes
            for (List<String> bad : List.of(List.of("DAYS_30", "99"), List.of("WEEK", "500"), List.of("DAYS_30", "1e3"),
                    List.of("forever ", "-100"))) {
                MvcResult r = mvc.perform(post("/settings/journal").session(admin).with(csrf())
                        .param("journalRetention", bad.get(0)).param("journalMaxMiB", bad.get(1))
                        .param("revision", Long.toString(before.revision())).param("masterPassword", PASSWORD))
                        .andReturn();
                assertThat(r.getResponse().getStatus()).as(bad.toString()).isEqualTo(400);
                resetAttemptLimiter();
                assertThat(body(r)).contains("is-invalid");
                assertThat(view()).isEqualTo(before);
            }
            MvcResult tooBig = mvc.perform(post("/settings/journal").session(admin).with(csrf())
                    .param("journalRetention", "FOREVER").param("journalMaxMiB", "10241")
                    .param("revision", Long.toString(before.revision())).param("masterPassword", PASSWORD)).andReturn();
            assertThat(tooBig.getResponse().getStatus()).isEqualTo(400);
            // a stale form is a conflict
            MvcResult stale = mvc.perform(post("/settings/journal").session(admin).with(csrf())
                    .param("journalRetention", "DAYS_30").param("journalMaxMiB", "500")
                    .param("revision", Long.toString(before.revision() - 1)).param("masterPassword", PASSWORD))
                    .andReturn();
            assertThat(stale.getResponse().getStatus()).isEqualTo(409);
            assertThat(view()).isEqualTo(before);

            // the boundaries are accepted
            MvcResult ok = mvc.perform(post("/settings/journal").session(admin).with(csrf())
                    .param("journalRetention", "DAYS_90").param("journalMaxMiB", "100")
                    .param("revision", Long.toString(before.revision())).param("masterPassword", PASSWORD)).andReturn();
            assertThat(ok.getResponse().getStatus()).isEqualTo(302);
            assertThat(ok.getResponse().getRedirectedUrl()).isEqualTo("/settings/journal");
            GatewaySettings saved = view().settings();
            assertThat(saved.journalRetention()).isEqualTo(JournalRetention.DAYS_90);
            assertThat(saved.journalMaxBytes()).isEqualTo(GatewaySettings.MIN_JOURNAL_MAX_BYTES);
            assertThat(saved.launchConfirmWindowMinutes()).as("other settings kept")
                    .isEqualTo(before.settings().launchConfirmWindowMinutes());
            assertThat(view().revision()).isEqualTo(before.revision() + 1);
            assertThat(journal.usage().retention()).isEqualTo(JournalRetention.DAYS_90);
            assertThat(journal.usage().maxBytes()).isEqualTo(GatewaySettings.MIN_JOURNAL_MAX_BYTES);
            assertThat(await(JournalFilter.all().withOperation("admin.settings.journal"),
                    x -> "DAYS_90, 100 MiB".equals(x.job()) && x.status().equals("OK"))).isPresent();
            assertThat(page(admin, "/settings/journal")).contains("value=\"DAYS_90\" selected=\"selected\"");

            MvcResult max = mvc.perform(post("/settings/journal").session(admin).with(csrf())
                    .param("journalRetention", "ONE_YEAR").param("journalMaxMiB", "10240")
                    .param("revision", Long.toString(revision())).param("masterPassword", PASSWORD)).andReturn();
            assertThat(max.getResponse().getStatus()).isEqualTo(302);
            assertThat(view().settings().journalMaxBytes()).isEqualTo(GatewaySettings.MAX_JOURNAL_MAX_BYTES);
        } finally {
            vault.updateJournalSettings(PASSWORD.toCharArray(), revision(), JournalRetention.FOREVER,
                    GatewaySettings.DEFAULT_JOURNAL_MAX_BYTES);
            resetAttemptLimiter();
        }
    }

    // ------------------------------------------------------------------ other events

    @Test
    void eachJobDisplaySaveIsOneSettingsDisplayRecordWithWhatChanged() throws Exception {
        mvc.perform(post("/settings/display/save").session(admin).with(csrf()).param("item", "top-job", "demo")
                .param("shown", "top-job", "demo").param("home", "")).andReturn();
        Thread.sleep(200);
        try {
            Instant since = Instant.now();
            MvcResult save = mvc.perform(post("/settings/display/save").session(admin).with(csrf())
                    .param("item", "demo", "top-job").param("shown", "demo").param("home", "demo")).andReturn();
            assertThat(save.getResponse().getStatus()).isEqualTo(302);
            JournalRow row = await(JournalFilter.all().withOperation("settings.display"),
                    x -> x.time().isAfter(since) && x.job() != null && x.job().startsWith("1 hidden")).orElseThrow();
            assertThat(row.source()).isEqualTo("ui");
            assertThat(row.job()).isEqualTo("1 hidden, 0 shown, home: demo");
            JsonNode doc = JSON.readTree(journal.details(row.id()).document());
            assertThat(doc.get("hidden").get(0).asString()).isEqualTo("top-job");
            assertThat(doc.get("homeBefore").asString()).isEmpty();
            assertThat(doc.get("homeAfter").asString()).isEqualTo("demo");

            mvc.perform(post("/settings/display/save").session(admin).with(csrf()).param("item", "top-job")
                    .param("shown", "top-job").param("home", "")).andReturn();
            JournalRow second = await(JournalFilter.all().withOperation("settings.display"),
                    x -> "0 hidden, 1 shown, home: (root)".equals(x.job())).orElseThrow();
            assertThat(JSON.readTree(journal.details(second.id()).document()).get("shown").get(0).asString())
                    .isEqualTo("top-job");

            mvc.perform(post("/settings/display/forget").session(admin).with(csrf()).param("name", "top-job")).andReturn();
            assertThat(await(JournalFilter.all().withOperation("settings.display"),
                    x -> "removed the setting of top-job".equals(x.job()))).isPresent();
            Thread.sleep(200);
            List<JournalRow> rows = journal.search(JournalFilter.all().withSource("ui"), 500, 0).rows().stream()
                    .filter(x -> x.time().isAfter(since)).toList();
            assertThat(rows).filteredOn(x -> x.operation().equals("settings.display")).hasSize(3);
            assertThat(rows).noneMatch(x -> x.operation().startsWith("admin.settings.display"));
        } finally {
            mvc.perform(post("/settings/display/save").session(admin).with(csrf()).param("item", "top-job", "demo")
                    .param("shown", "top-job", "demo").param("home", "")).andReturn();
        }
    }

    @Test
    void hideAllAndSetAsHomeAreOrdinarySettingsDisplayRecords() throws Exception {
        mvc.perform(post("/settings/display/save").session(admin).with(csrf()).param("item", "top-job", "demo")
                .param("shown", "top-job", "demo").param("home", "")).andReturn();
        Thread.sleep(200);
        try {
            Instant since = Instant.now();
            mvc.perform(post("/settings/display/save").session(admin).with(csrf()).param("item", "top-job", "demo")
                    .param("shown", "demo").param("all", "hide")).andReturn();
            assertThat(await(JournalFilter.all().withOperation("settings.display"),
                    x -> x.time().isAfter(since) && "2 hidden, 0 shown".equals(x.job()))).isPresent();
            mvc.perform(post("/settings/display/save").session(admin).with(csrf()).param("home", "demo")).andReturn();
            JournalRow home = await(JournalFilter.all().withOperation("settings.display"),
                    x -> x.time().isAfter(since) && "0 hidden, 0 shown, home: demo".equals(x.job())).orElseThrow();
            assertThat(JSON.readTree(journal.details(home.id()).document()).get("homeAfter").asString())
                    .isEqualTo("demo");
            Thread.sleep(200);
            assertThat(journal.search(JournalFilter.all().withSource("ui"), 500, 0).rows().stream()
                    .filter(x -> x.time().isAfter(since) && x.operation().contains("display")).toList())
                    .as("one settings.display record per save").hasSize(2)
                    .allMatch(x -> x.operation().equals("settings.display"));
        } finally {
            mvc.perform(post("/settings/display/save").session(admin).with(csrf()).param("item", "top-job", "demo")
                    .param("shown", "top-job", "demo").param("home", "")).andReturn();
        }
    }

    @Test
    void pageViewsAreNeverJournaled() throws Exception {
        Thread.sleep(300); // let the sign-in record land
        long newest = newestId();
        for (String path : ADMIN_PAGES) {
            mvc.perform(get(path).session(admin)).andReturn();
        }
        mvc.perform(get("/history/details?id=" + newest).session(admin)).andReturn();
        mvc.perform(get("/settings/journal").session(admin)).andReturn();
        Thread.sleep(500);
        assertThat(newestId()).as("viewing pages writes no journal record").isEqualTo(newest);
    }

    private long newestId() {
        return journal.search(JournalFilter.all(), 1, 0).rows().stream().mapToLong(JournalRow::id).findFirst().orElse(0);
    }

    @Test
    void aLaunchWindowThatRunsOutIsJournaledAsEndedByTheTimerAtItsEnd() throws Exception {
        assertThat(adminSessions.openLaunchWindow(admin, Duration.ofMinutes(1))).isTrue();
        Instant until = Instant.now().plus(adminSessions.launchWindowLeft(admin).orElseThrow());
        try {
            adminSessions.clock(Clock.offset(Clock.systemUTC(), Duration.ofMinutes(2)));
            assertThat(adminSessions.launchWindowLeft(admin)).isEmpty();
            assertThat(adminSessions.launchWindowLeft(admin)).isEmpty(); // noticed again: no second record
        } finally {
            adminSessions.clock(Clock.systemUTC());
        }
        JournalRow end = await(JournalFilter.all().withOperation("admin.launch-window"),
                x -> "ended: timer".equals(x.job()) && Duration.between(x.time(), until).abs().toSeconds() <= 2)
                .orElseThrow();
        Thread.sleep(200);
        assertThat(journal.search(JournalFilter.all().withOperation("admin.launch-window"), 500, 0).rows())
                .filteredOn(x -> "ended: timer".equals(x.job()) && x.time().equals(end.time())).hasSize(1);
        // ending a window that already ran out journals nothing more
        assertThat(adminSessions.endLaunchWindow(admin)).isFalse();
    }
}
