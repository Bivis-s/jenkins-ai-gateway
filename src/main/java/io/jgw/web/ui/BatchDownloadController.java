package io.jgw.web.ui;

import io.jgw.batch.ArchiveResult;
import io.jgw.batch.ArchiveService;
import io.jgw.batch.BatchJournal;
import io.jgw.batch.JenkinsCalls;
import io.jgw.batch.Selection;
import io.jgw.batch.SelectionTable;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.Limits;
import io.jgw.vault.VaultAdminService;
import io.jgw.web.api.ContentDispositions;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.View;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Downloading logs and artifacts of a batch as one zip archive. The selection page lists one row per file (console
 * log, every artifact path of at least one run) and one column per run with a build; runs without a build and builds
 * Jenkins no longer has are shown without checkboxes. The page works without JavaScript (one checkbox per file and
 * run); {@code app.js} adds row and column checkboxes, quick selections, a path filter and the counter.
 *
 * <p>The admin session is enough (decision H1: reading Jenkins never needs the password). The archive is read-only
 * towards Jenkins; it is a POST because the selection can be long. Cells refer to artifact rows by index, so the form
 * carries a fingerprint of the row list: when the artifact lists changed in Jenkins meanwhile, nothing is downloaded and
 * the page comes back. One {@code batch.download} journal record per download, also when it was aborted.
 */
@Controller
public class BatchDownloadController {

    static final String OPERATION = BatchJournal.DOWNLOAD;
    static final String CHANGED = "The artifacts in Jenkins changed since the table was shown. Nothing was downloaded; "
            + "check the selection and download again.";
    static final String NOTHING_SELECTED = "Select at least one file.";
    /** Row id of the console log. */
    static final String LOG_ROW = "log";

    private final ArchiveService archives;
    private final BatchJournal batchJournal;
    private final UiJournal journal;
    private final JenkinsCalls calls;
    private final VaultAdminService vault;

    public BatchDownloadController(ArchiveService archives, BatchJournal batchJournal, UiJournal journal,
                                   JenkinsCalls calls, VaultAdminService vault) {
        this.archives = archives;
        this.batchJournal = batchJournal;
        this.journal = journal;
        this.calls = calls;
        this.vault = vault;
    }

    /** The selection table; by default the console log of every run with a build is selected. */
    @GetMapping("/batches/{number}/download")
    String page(@PathVariable long number, Model model, HttpServletRequest request, HttpServletResponse response,
                RedirectAttributes flash) {
        model.addAttribute("active", "batches");
        model.addAttribute("number", number);
        SelectionTable table;
        try {
            table = archives.table(number);
        } catch (GatewayException e) {
            return refused(e, number, model, request, response, flash);
        }
        fill(model, table, defaults(table), null);
        return "batch-download";
    }

    /** Streams {@code batch-<n>_<name>.zip} with the selected files. */
    @PostMapping("/batches/{number}/archive")
    String archive(@PathVariable long number, @RequestParam(defaultValue = "") String fp,
                   @RequestParam(name = "row", required = false) List<String> rows,
                   @RequestParam(name = "c", required = false) List<String> cells, Model model,
                   HttpServletRequest request, HttpServletResponse response, RedirectAttributes flash)
            throws IOException {
        model.addAttribute("active", "batches");
        model.addAttribute("number", number);
        SelectionTable table;
        try {
            table = archives.table(number);
        } catch (GatewayException e) {
            return refused(e, number, model, request, response, flash);
        }
        if (!table.fingerprint().equals(fp)) {
            response.setStatus(HttpServletResponse.SC_CONFLICT);
            fill(model, table, defaults(table), UiMessage.plain(CHANGED));
            return "batch-download";
        }
        Set<String> selected = selected(table, rows, cells);
        Selection selection = selection(table, selected);
        if (selection.isEmpty()) {
            response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            fill(model, table, selected, UiMessage.plain(NOTHING_SELECTED));
            return "batch-download";
        }
        long start = System.nanoTime();
        LazyAttachment out = new LazyAttachment(response, ArchiveService.fileName(table.batch()));
        try {
            ArchiveResult result = archives.write(table, selection, out, ArchiveService.DownloadSlot.ACQUIRE);
            batchJournal.downloaded(table.batch(), result, start);
            out.flush();
            return null; // the response is complete
        } catch (ArchiveService.Aborted e) {
            batchJournal.downloaded(table.batch(), e.result(), start);
            try {
                response.flushBuffer(); // committed: the container cuts the connection instead of completing it
            } catch (IOException ignored) {
                // the browser is gone already
            }
            throw e;
        } catch (GatewayException e) {
            // refused before the first byte: the page comes back with the reason
            if (e.code() == ErrorCode.VAULT_LOCKED || out.started()) {
                throw e;
            }
            journal.failure(OPERATION, "#" + number, e.code(), e.getMessage(), start);
            response.setStatus(e.code() == ErrorCode.RATE_LIMITED ? 429 : HttpServletResponse.SC_BAD_GATEWAY);
            fill(model, table, selected, message(e));
            return "batch-download";
        }
    }

    // ================================================================================================ selection

    /** Cell keys ({@code <position>.log}, {@code <position>.<row index>}) selected by default: every log. */
    static Set<String> defaults(SelectionTable table) {
        Set<String> out = new LinkedHashSet<>();
        for (SelectionTable.Column c : table.columns()) {
            if (c.available()) {
                out.add(c.position() + "." + LOG_ROW);
            }
        }
        return out;
    }

    /**
     * The cells of the posted form: single cells ({@code c=<position>.<row>}) plus whole rows ({@code row=<row>}, sent
     * by {@code app.js} instead of every cell of a fully selected row). Only cells that exist in the table count.
     */
    static Set<String> selected(SelectionTable table, List<String> rows, List<String> cells) {
        Set<String> rowSet = new LinkedHashSet<>(rows == null ? List.of() : rows);
        Set<String> cellSet = new LinkedHashSet<>(cells == null ? List.of() : cells);
        Set<String> out = new LinkedHashSet<>();
        for (SelectionTable.Column c : table.columns()) {
            if (!c.available()) {
                continue;
            }
            String log = c.position() + "." + LOG_ROW;
            if (rowSet.contains(LOG_ROW) || cellSet.contains(log)) {
                out.add(log);
            }
            List<String> paths = table.paths();
            for (int i = 0; i < paths.size(); i++) {
                String key = c.position() + "." + i;
                if (c.has(paths.get(i)) && (rowSet.contains(Integer.toString(i)) || cellSet.contains(key))) {
                    out.add(key);
                }
            }
        }
        return out;
    }

    /** The archive selection of a set of cell keys. */
    static Selection selection(SelectionTable table, Set<String> selected) {
        List<Selection.Pick> picks = new ArrayList<>();
        for (SelectionTable.Column c : table.columns()) {
            if (!c.available()) {
                continue;
            }
            boolean log = selected.contains(c.position() + "." + LOG_ROW);
            List<String> artifacts = new ArrayList<>();
            for (int i = 0; i < table.paths().size(); i++) {
                if (selected.contains(c.position() + "." + i)) {
                    artifacts.add(table.paths().get(i));
                }
            }
            if (log || !artifacts.isEmpty()) {
                picks.add(new Selection.Pick(c.position(), log, artifacts));
            }
        }
        return new Selection(picks);
    }

    // ================================================================================================ model

    private void fill(Model model, SelectionTable table, Set<String> selected, UiMessage error) {
        model.addAttribute("table", table);
        model.addAttribute("selected", selected);
        model.addAttribute("problem", error);
        model.addAttribute("links", JenkinsLinks.of(vault.view()));
        Limits limits = calls.snapshot().limits();
        model.addAttribute("artifactMax", limits.artifactMaxBytes());
        model.addAttribute("archiveMax", limits.archiveMaxBytes());
        model.addAttribute("timeLimit", limits.archiveDownloadTimeoutSeconds() / 60);
    }

    private static String refused(GatewayException e, long number, Model model, HttpServletRequest request,
                                  HttpServletResponse response, RedirectAttributes flash) {
        switch (e.code()) {
            case VAULT_LOCKED -> throw e;
            case NOT_FOUND -> {
                response.setStatus(HttpServletResponse.SC_NOT_FOUND);
                model.addAttribute("table", null);
                model.addAttribute("problem", "There is no batch with this number.");
                return "batch-download";
            }
            case INVALID_ARGUMENT -> {
                flash.addFlashAttribute("warning", "Nothing to download: " + e.getMessage());
                request.setAttribute(View.RESPONSE_STATUS_ATTRIBUTE, HttpStatus.SEE_OTHER);
                return "redirect:/batches/" + number;
            }
            default -> {
                response.setStatus(e.code() == ErrorCode.RATE_LIMITED ? 429 : HttpServletResponse.SC_BAD_GATEWAY);
                model.addAttribute("table", null);
                model.addAttribute("problem", message(e));
                return "batch-download";
            }
        }
    }

    /** The reason a download page or archive was refused; package-private for its test. */
    static UiMessage message(GatewayException e) {
        return switch (e.code()) {
            case RATE_LIMITED -> UiMessage.plain("The gateway is busy (" + e.getMessage() + ") Try again in a moment.");
            case UPSTREAM_AUTH -> HomeController.credentialsRejected("");
            default -> UiMessage.plain("Could not read the batch from Jenkins: " + e.getMessage());
        };
    }

    /** The response body; the attachment headers are set only when the first byte is written. */
    static final class LazyAttachment extends OutputStream {
        private final HttpServletResponse response;
        private final String fileName;
        private final String contentType;
        private OutputStream out;

        LazyAttachment(HttpServletResponse response, String fileName) {
            this(response, fileName, "application/zip");
        }

        LazyAttachment(HttpServletResponse response, String fileName, String contentType) {
            this.response = response;
            this.fileName = fileName;
            this.contentType = contentType;
        }

        boolean started() {
            return out != null;
        }

        private OutputStream start() throws IOException {
            if (out == null) {
                response.setStatus(HttpServletResponse.SC_OK);
                response.setContentType(contentType);
                response.setHeader("Content-Disposition", ContentDispositions.attachment(fileName));
                response.setHeader("Cache-Control", "no-store");
                response.setHeader("X-Content-Type-Options", "nosniff");
                out = response.getOutputStream();
            }
            return out;
        }

        @Override
        public void write(int b) throws IOException {
            start().write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            start().write(b, off, len);
        }

        @Override
        public void flush() throws IOException {
            if (out != null) {
                out.flush();
            }
        }

        @Override
        public void close() throws IOException {
            flush();
        }
    }
}
