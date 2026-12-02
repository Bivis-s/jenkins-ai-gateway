package io.jgw.web.ui;

import io.jgw.core.ErrorCode;
import io.jgw.core.JournalEntry;
import io.jgw.history.JournalAvailability;
import io.jgw.history.JournalDetails;
import io.jgw.history.JournalExportFormat;
import io.jgw.history.JournalExportRefusedException;
import io.jgw.history.JournalExportResult;
import io.jgw.history.JournalFacets;
import io.jgw.history.JournalFilter;
import io.jgw.history.JournalLossStats;
import io.jgw.history.JournalPage;
import io.jgw.history.JournalQueryService;
import io.jgw.history.JournalUsage;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * History screen: the journal, newest first, filtered by operation, job, status, source and batch number,
 * paginated.
 * Trigger parameters are decrypted only on demand (details page). Everything shown is untrusted data and is
 * rendered escaped. The journal is display-only: nothing here influences any policy decision.
 *
 * <p><b>Export.</b> {@code GET /history/export?format=csv|jsonl} with the same filters streams the matching records
 * with decrypted details (decision E18). Like the details page it needs only the admin session (decision E12); the
 * agent API has no export. Each export is journaled once as {@value #EXPORT_OPERATION} (format, filters, row count).
 */
@Controller
public class HistoryController {

    static final int PAGE_SIZE = JournalQueryService.DEFAULT_LIMIT;
    static final int MAX_PAGE = 100_000;
    static final String EXPORT_OPERATION = "journal.export";
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(ZoneOffset.UTC);

    private static final JsonMapper PRETTY = JsonMapper.builder().build();

    /**
     * Short labels shown under the ids of the batch events (and in the operation filter), so that a reader can tell
     * the records of one batch apart without opening them. Display only; filtering and export use the ids.
     */
    static final Map<String, String> OPERATION_LABELS = Map.of(
            io.jgw.batch.BatchJournal.LAUNCH, "Batch launched",
            io.jgw.batch.BatchJournal.RERUN, "Rerun launched",
            io.jgw.batch.BatchJournal.RUN_SEND, "Later run of a batch with a delay",
            io.jgw.batch.BatchJournal.RESUME, "Batch with a delay continued",
            io.jgw.batch.BatchJournal.STOP, "Batch stopped",
            io.jgw.batch.BatchJournal.FINISHED, "Batch finished",
            io.jgw.batch.BatchJournal.DELETE, "Batch deleted from the history",
            io.jgw.batch.BatchJournal.DOWNLOAD, "Batch archive downloaded");

    private final ObjectProvider<JournalQueryService> journal;
    private final UiJournal uiJournal;
    private final ObjectProvider<io.jgw.batch.BatchStore> batches;

    public HistoryController(ObjectProvider<JournalQueryService> journal, UiJournal uiJournal,
                             ObjectProvider<io.jgw.batch.BatchStore> batches) {
        this.journal = journal;
        this.uiJournal = uiJournal;
        this.batches = batches;
    }

    /**
     * The batch numbers of {@code rows} that have no batch page any more (deleted from the history): shown without a
     * link. Display only; when the batch store cannot be read, every number keeps its link.
     */
    private java.util.Set<Long> goneBatches(List<io.jgw.history.JournalRow> rows) {
        java.util.Set<Long> gone = new java.util.HashSet<>();
        io.jgw.batch.BatchStore store = batches.getIfAvailable();
        if (store == null) {
            return gone;
        }
        try {
            for (io.jgw.history.JournalRow r : rows) {
                if (r.batch() != null && !gone.contains(r.batch()) && store.batch(r.batch()).isEmpty()) {
                    gone.add(r.batch());
                }
            }
        } catch (RuntimeException unavailable) {
            return new java.util.HashSet<>();
        }
        return gone;
    }

    @GetMapping("/history")
    String page(@RequestParam(defaultValue = "") String operation, @RequestParam(defaultValue = "") String job,
                @RequestParam(defaultValue = "") String status, @RequestParam(defaultValue = "") String source,
                @RequestParam(defaultValue = "") String batch, @RequestParam(defaultValue = "0") int page, Model model) {
        int p = Math.clamp(page, 0, MAX_PAGE);
        Long batchNumber = batchNumber(batch);
        String batchText = batchNumber == null ? "" : batchNumber.toString();
        model.addAttribute("active", "history");
        model.addAttribute("operation", operation);
        model.addAttribute("job", job);
        model.addAttribute("status", status);
        model.addAttribute("source", source);
        model.addAttribute("batch", batchText);
        model.addAttribute("labels", OPERATION_LABELS);
        JournalQueryService q = journal.getIfAvailable();
        if (q == null) {
            model.addAttribute("availability", JournalAvailability.UNAVAILABLE.name());
            model.addAttribute("rows", List.of());
            model.addAttribute("facets", null);
            model.addAttribute("loss", null);
            model.addAttribute("usage", null);
            return "history";
        }
        JournalFilter filter = new JournalFilter(operation, job, JournalFilter.JobMatch.CONTAINS, status, source, null, null,
                batchNumber);
        JournalPage result = q.search(filter, PAGE_SIZE, p * PAGE_SIZE);
        JournalFacets facets = q.facets();
        JournalLossStats loss = q.lossStats();
        model.addAttribute("loss", loss.any() ? loss : null);
        JournalUsage usage = q.usage();
        model.addAttribute("usage", usage);
        model.addAttribute("csvUrl", exportUrl("csv", operation, job, status, source, batchText));
        model.addAttribute("jsonlUrl", exportUrl("jsonl", operation, job, status, source, batchText));
        model.addAttribute("availability", result.availability().name());
        model.addAttribute("rows", result.rows());
        model.addAttribute("goneBatches", goneBatches(result.rows()));
        model.addAttribute("facets", facets.availability() == JournalAvailability.AVAILABLE ? facets : null);
        model.addAttribute("page", p);
        model.addAttribute("prevUrl", p > 0 ? url(operation, job, status, source, batchText, p - 1) : null);
        model.addAttribute("nextUrl", result.hasMore() ? url(operation, job, status, source, batchText, p + 1) : null);
        return "history";
    }

    /**
     * Streams the records matching the filters as an attachment. Refusals before the first byte (unknown format,
     * another export running, journal unavailable) come back as a page; if the journal becomes unavailable during the
     * export, the connection is cut instead of completing a file that looks whole.
     */
    @GetMapping("/history/export")
    String export(@RequestParam(defaultValue = "") String format, @RequestParam(defaultValue = "") String operation,
                  @RequestParam(defaultValue = "") String job, @RequestParam(defaultValue = "") String status,
                  @RequestParam(defaultValue = "") String source, @RequestParam(defaultValue = "") String batch,
                  HttpServletResponse response, Model model) throws IOException {
        long start = System.nanoTime();
        model.addAttribute("active", "history");
        JournalFilter filter = new JournalFilter(operation, job, JournalFilter.JobMatch.CONTAINS, status, source,
                null, null, batchNumber(batch));
        Optional<JournalExportFormat> fmt = JournalExportFormat.of(format);
        if (fmt.isEmpty()) {
            uiJournal.failure(EXPORT_OPERATION, null, ErrorCode.INVALID_ARGUMENT, "Unknown export format.", start);
            return refused(model, response, HttpServletResponse.SC_BAD_REQUEST, "Unknown export format",
                    "Choose CSV or JSON Lines.");
        }
        JournalQueryService q = journal.getIfAvailable();
        if (q == null) {
            return refused(model, response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Journal unavailable",
                    "The journal is unavailable; nothing was exported.");
        }
        String fileName = "journal-" + FILE_TIME.format(Instant.now()) + "." + fmt.get().extension();
        BatchDownloadController.LazyAttachment out = new BatchDownloadController.LazyAttachment(response, fileName,
                fmt.get().contentType());
        JournalExportResult result;
        try {
            result = q.export(filter, fmt.get(), out);
        } catch (JournalExportRefusedException e) {
            boolean busy = e.reason() == JournalExportRefusedException.Reason.BUSY;
            uiJournal.failure(EXPORT_OPERATION, fmt.get().extension(), busy ? ErrorCode.RATE_LIMITED
                    : ErrorCode.UPSTREAM_ERROR, e.getMessage(), start);
            return refused(model, response, busy ? 429 : HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    busy ? "Export running" : "Journal unavailable", busy
                            ? "Another journal export is running. Try again when it has finished."
                            : "The journal is unavailable; nothing was exported.");
        } catch (IOException e) {
            exported(fmt.get(), filter, -1, false, "The export was interrupted: the connection was closed.", start);
            throw e;
        }
        if (!result.complete()) {
            exported(fmt.get(), filter, result.rows(), false,
                    "The export ended early: the journal became unavailable.", start);
            try {
                response.flushBuffer(); // committed: the container cuts the connection instead of completing it
            } catch (IOException ignored) {
                // the browser is gone already
            }
            throw new IOException("The journal export ended early.");
        }
        exported(fmt.get(), filter, result.rows(), true, null, start);
        out.flush();
        return null; // the response is complete
    }

    /** The one {@value #EXPORT_OPERATION} record of an export: format, filters and row count (encrypted). */
    private void exported(JournalExportFormat format, JournalFilter f, long rows, boolean complete, String error,
                          long startNanos) {
        ObjectNode d = PRETTY.createObjectNode();
        d.put("event", EXPORT_OPERATION);
        d.put("format", format.extension());
        ObjectNode filters = d.putObject("filters");
        filters.put("operation", f.operation());
        filters.put("job", f.job());
        filters.put("status", f.status());
        filters.put("source", f.source());
        filters.put("batch", f.batch());
        if (rows >= 0) {
            d.put("rows", rows);
        }
        d.put("complete", complete);
        long ms = Math.max(0, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
        String subject = format.extension() + (rows >= 0 ? ", " + rows + " records" : "");
        uiJournal.record(new JournalEntry(Instant.now(), null, JournalEntry.SOURCE_UI, EXPORT_OPERATION, subject,
                null, complete ? null : ErrorCode.UPSTREAM_ERROR, ms, error,
                new JournalEntry.Sensitive(Map.of(), null, PRETTY.writeValueAsString(d)), null));
    }

    private static String refused(Model model, HttpServletResponse response, int status, String title,
                                  String message) {
        response.setStatus(status);
        model.addAttribute("status", status);
        model.addAttribute("title", title);
        model.addAttribute("message", message);
        model.addAttribute("back", "/history");
        return "message";
    }

    @GetMapping("/history/details")
    String details(@RequestParam long id, Model model) {
        JournalQueryService q = journal.getIfAvailable();
        JournalDetails details = q == null ? new JournalDetails(JournalDetails.Status.JOURNAL_UNAVAILABLE, null, null)
                : q.details(id);
        model.addAttribute("active", "history");
        model.addAttribute("id", id);
        model.addAttribute("details", details);
        model.addAttribute("statusText", describe(details.status()));
        model.addAttribute("document", details.available() ? pretty(details.document()) : null);
        return "history-details";
    }

    /** The document of a batch event, indented for reading; shown as stored if it is not valid JSON. */
    static String pretty(String document) {
        if (document == null) {
            return null;
        }
        try {
            return PRETTY.writerWithDefaultPrettyPrinter().writeValueAsString(PRETTY.readTree(document));
        } catch (RuntimeException e) {
            return document;
        }
    }

    static String describe(JournalDetails.Status status) {
        return switch (status) {
            case AVAILABLE -> "Decrypted and verified.";
            case NONE -> "This entry has no details.";
            case NOT_STORED_VAULT_LOCKED -> "The details were not stored because the vault was locked at the time.";
            case VAULT_LOCKED -> "The vault is locked; unlock it to see the details.";
            case UNREADABLE -> "The details are unreadable (failed authentication: the journal file was modified).";
            case UNSUPPORTED_FORMAT -> "The details are unavailable: they were written by a pre-release build in a "
                    + "format this version does not read.";
            case NOT_FOUND -> "No journal entry with this id.";
            case JOURNAL_UNAVAILABLE -> "The journal is unavailable.";
        };
    }

    /** A batch number filter: a positive number of at most 18 digits, anything else means no filter. */
    static Long batchNumber(String text) {
        String t = text == null ? "" : text.strip();
        if (!t.matches("[1-9][0-9]{0,17}")) {
            return null;
        }
        return Long.parseLong(t);
    }

    /** The export link of a format with the current filters (values encoded). */
    static String exportUrl(String format, String operation, String job, String status, String source, String batch) {
        StringBuilder sb = new StringBuilder("/history/export?");
        append(sb, "operation", operation);
        append(sb, "job", job);
        append(sb, "status", status);
        append(sb, "source", source);
        append(sb, "batch", batch);
        return sb.append("format=").append(format).toString();
    }

    private static String url(String operation, String job, String status, String source, String batch, int page) {
        StringBuilder sb = new StringBuilder("/history?");
        append(sb, "operation", operation);
        append(sb, "job", job);
        append(sb, "status", status);
        append(sb, "source", source);
        append(sb, "batch", batch);
        return sb.append("page=").append(page).toString();
    }

    private static void append(StringBuilder sb, String name, String value) {
        if (!value.isEmpty()) {
            sb.append(name).append('=').append(URLEncoder.encode(value, StandardCharsets.UTF_8)).append('&');
        }
    }
}
