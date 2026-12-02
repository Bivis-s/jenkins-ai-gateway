package io.jgw.web.ui;

import io.jgw.batch.Actor;
import io.jgw.batch.AgentAccess;
import io.jgw.batch.BatchGrid;
import io.jgw.batch.BatchJournal;
import io.jgw.batch.BatchLauncher;
import io.jgw.batch.BatchQuery;
import io.jgw.batch.BatchRecord;
import io.jgw.batch.BatchStatus;
import io.jgw.batch.BatchStore;
import io.jgw.batch.BatchStoreUnavailableException;
import io.jgw.batch.BatchSummary;
import io.jgw.batch.Confirmation;
import io.jgw.batch.DamagedRunException;
import io.jgw.batch.DelaySchedule;
import io.jgw.batch.DraftService;
import io.jgw.batch.JenkinsCalls;
import io.jgw.batch.Page;
import io.jgw.batch.RerunKind;
import io.jgw.batch.RerunService;
import io.jgw.batch.RunRecord;
import io.jgw.batch.RunStatus;
import io.jgw.batch.RunValues;
import io.jgw.batch.StopReport;
import io.jgw.batch.StopService;
import io.jgw.core.ConcurrencyGate;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JenkinsPort;
import io.jgw.core.JobName;
import io.jgw.core.Permission;
import io.jgw.core.PolicySnapshot;
import io.jgw.core.StageLog;
import io.jgw.vault.VaultAdminService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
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
 * The Batches screen (the history of batches, drafts first) and the page of one batch: header (with the template it
 * was launched from), agent visibility, the stage grid with an expandable detail row per run, the stop button and
 * "Save as template". The page and its
 * grid fragment read only the batch store (the background tracker writes what Jenkins reports); the grid fragment is
 * polled by htmx with the poll interval while the batch is not finished. Only the stage log page asks Jenkins, for
 * one stage of a run of this batch. Everything shown is escaped; job names, stage names, queue reasons and the batch
 * name are untrusted text. Links to Jenkins open in a new tab and are never requested by the gateway (decision H3).
 *
 * <p>A launched batch, also one that is still running, can be rerun (decision H11: always a new batch; without changes
 * in Jenkins after a short confirmation, otherwise on the pre-filled launch form). A finished batch can be deleted
 * from the history (decision H10, session only: the
 * builds in Jenkins are untouched). A draft of the agent is launched with "Launch once", which never sends stored
 * values that no longer fit the jobs.
 */
@Controller
public class BatchesController {

    static final String STOP_OPERATION = "batch.stop";
    static final String STOP_PASSWORD_REQUIRED = "Enter the master password to stop the batch.";
    static final String RERUN_PASSWORD_REQUIRED = "Enter the master password to launch the rerun.";
    static final String DRAFT_PASSWORD_REQUIRED = "Enter the master password to launch the draft.";
    /** Flash attributes that carry the posted delay choice to the rerun confirmation shown again after a redirect. */
    private static final String KEPT_DELAY_ON = "rerunDelayOn";
    private static final String KEPT_DELAY_FIELD = "rerunDelayField";
    /** Batches per page of the Batches screen. */
    static final int PAGE_SIZE = 25;
    /** Longest search text of the Batches screen. */
    static final int MAX_QUERY_LENGTH = 200;
    /** How long the stage log page waits for a free Jenkins connection. */
    static final Duration GATE_WAIT = Duration.ofSeconds(10);

    private final BatchStore store;
    private final BatchLauncher launcher;
    private final StopService stops;
    private final LaunchConfirmation confirmation;
    private final UiJournal journal;
    private final VaultAdminService vault;
    private final JenkinsCalls calls;
    private final JenkinsPort port;
    private final ObjectProvider<ConcurrencyGate> gate;
    private final RerunService reruns;
    private final DraftService drafts;
    private final BatchJournal batchJournal;
    /** The time the grid's durations and the waiting times of a batch with a delay are computed at (tests set it). */
    private volatile Clock clock = Clock.systemUTC();

    public BatchesController(BatchStore store, BatchLauncher launcher, StopService stops,
                             LaunchConfirmation confirmation, UiJournal journal, VaultAdminService vault,
                             JenkinsCalls calls, JenkinsPort port, ObjectProvider<ConcurrencyGate> gate,
                             RerunService reruns, DraftService drafts, BatchJournal batchJournal) {
        this.reruns = reruns;
        this.drafts = drafts;
        this.batchJournal = batchJournal;
        this.store = store;
        this.launcher = launcher;
        this.stops = stops;
        this.confirmation = confirmation;
        this.journal = journal;
        this.vault = vault;
        this.calls = calls;
        this.port = port;
        this.gate = gate;
    }

    /** Parameter values of one run as the details show them, or why they cannot be shown. */
    public record RunDetails(Map<String, String> values, String problem) {
    }

    /**
     * One row of the Batches screen.
     *
     * @param damaged the batch failed the integrity check ({@link BatchStore#verifyIntegrity}): its job names may be
     *                forged, so a match of the job search is not genuine
     */
    public record ListRow(BatchRecord batch, String source, Long durationMs, String summary, boolean damaged) {
    }

    /** The Batches screen: drafts first, then newest first; filters by status, source and batch or job name. */
    @GetMapping("/batches")
    String list(@RequestParam(defaultValue = "") String status, @RequestParam(defaultValue = "") String source,
                @RequestParam(defaultValue = "") String q, @RequestParam(defaultValue = "1") int page, Model model,
                HttpServletResponse response) {
        model.addAttribute("active", "batches");
        BatchStatus st = null;
        for (BatchStatus s : BatchStatus.values()) {
            if (s.name().equalsIgnoreCase(status.strip())) {
                st = s;
            }
        }
        String src = switch (source.strip()) {
            case "ui" -> BatchStore.UI_SOURCE;
            case "agent" -> "agent";
            default -> null;
        };
        String text = q.strip();
        if (text.length() > MAX_QUERY_LENGTH) {
            text = text.substring(0, MAX_QUERY_LENGTH);
        }
        int p = Math.max(1, Math.min(page, 10_000));
        model.addAttribute("status", st == null ? "" : st.name());
        model.addAttribute("source", src == null ? "" : src);
        model.addAttribute("q", text);
        model.addAttribute("page", p);
        model.addAttribute("statuses", BatchStatus.values());
        model.addAttribute("badges", Badges.INSTANCE);
        try {
            Page<BatchRecord> result = store.search(new BatchQuery(st, src, text.isEmpty() ? null : text), PAGE_SIZE,
                    (p - 1) * PAGE_SIZE);
            Map<Long, Map<RunStatus, Integer>> counts = store.runCounts(
                    result.items().stream().map(BatchRecord::number).toList());
            Instant now = Instant.now();
            // the search matches the plain-text job column; every listed batch (at most one page) is checked like on
            // its own page, so a batch whose job names may have been edited is marked damaged, never shown as genuine
            List<ListRow> rows = result.items().stream().map(b -> new ListRow(b, sourceText(b),
                    b.started() == null ? null : Math.max(0, Duration.between(b.started(),
                            b.finished() != null ? b.finished() : now).toMillis()),
                    BatchSummary.of(counts.get(b.number()), b.isDraft()), !intact(b.number()))).toList();
            model.addAttribute("rows", rows);
            model.addAttribute("hasMore", result.hasMore());
        } catch (BatchStoreUnavailableException e) {
            model.addAttribute("rows", List.of());
            model.addAttribute("hasMore", false);
            model.addAttribute("storeError", e.getMessage());
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        }
        return "batches";
    }

    /** "UI" or "Agent: ci-bot". */
    static String sourceText(BatchRecord b) {
        return b.fromAgent() ? "Agent: " + b.source().substring(BatchStore.AGENT_SOURCE_PREFIX.length()) : "UI";
    }

    @GetMapping("/batches/{number}")
    String batch(@PathVariable long number, HttpServletRequest request, Model model, HttpServletResponse response) {
        model.addAttribute("active", "batches");
        model.addAttribute("number", number);
        if (!fillPage(number, request, model)) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
        }
        return "batch";
    }

    /**
     * The grid alone (htmx polling); reads only the batch store. The poll carries the {@link #headerState} the page was
     * rendered with; when it differs from the current one (the launch requests were sent, a stop was requested, the
     * batch finished), the answer asks htmx for one full reload ({@code HX-Refresh}) so that the header, its times and
     * the buttons that depend on the status (Stop batch, Save as template, Delete) are current. Between such
     * changes only the grid is replaced; it carries the detail row of each run (from the same read), the page's script
     * keeps the open ones open, and typed passwords outside the grid are kept.
     */
    @GetMapping("/batches/{number}/grid")
    String grid(@PathVariable long number, @RequestParam(required = false) String state, Model model,
                HttpServletResponse response) {
        Optional<BatchStore.AuthenticatedBatch> read = number > 0 ? store.authenticatedBatch(number) : Optional.empty();
        if (read.isEmpty()) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return "fragments/batch-grid :: missing";
        }
        fillGrid(read.get(), model);
        if (state != null && !state.equals(model.getAttribute("headerState"))) {
            response.setHeader("HX-Refresh", "true");
        }
        return "fragments/batch-grid :: grid";
    }

    /**
     * What the header of the batch page depends on: launched, launch requests still being sent, stop requested,
     * finished. One letter or {@code -} each. For a batch with a delay between its runs, "being sent" stays set while
     * its chain sleeps between two sends ({@link BatchLauncher#launching}), so the waiting causes no reload; the
     * waiting texts and the next send time are in the grid and change with every poll.
     */
    static String headerState(BatchRecord b, boolean launching) {
        return (b.started() != null ? "L" : "-") + (launching ? "S" : "-") + (b.stopRequested() != null ? "X" : "-")
                + (b.finished() != null ? "F" : "-");
    }

    /**
     * Rerun (decision H11). Reads the source batch and the jobs' current definitions; without any change it shows a
     * short confirmation (POST below), otherwise it sends the administrator to the pre-filled launch form. A rerun with
     * changes always uses the form.
     */
    @GetMapping("/batches/{number}/rerun")
    String rerunPage(@PathVariable long number, @RequestParam(defaultValue = "all") String scope,
                     @RequestParam(required = false) Integer run, HttpServletRequest request, Model model,
                     HttpServletResponse response, RedirectAttributes flash) {
        model.addAttribute("active", "batches");
        RerunKind kind = rerunKind(scope);
        if (kind == null) {
            flash.addFlashAttribute("warning", "Unknown kind of rerun.");
            return seeOther(request, number);
        }
        if (kind == RerunKind.CHANGES) {
            return formRedirect(request, number, kind, run);
        }
        RerunService.RerunSelection selection;
        try {
            selection = reruns.select(number, kind, run);
            if (!reruns.currentDrift(selection).isEmpty()) {
                return formRedirect(request, number, kind, run);
            }
        } catch (GatewayException e) {
            if (e.code() == ErrorCode.VAULT_LOCKED) {
                throw e;
            }
            return refused(request, number, e.code() == ErrorCode.NOT_FOUND, HomeController.message(e)
                    .prefixed("Nothing was rerun: "), flash, response, model);
        } catch (BatchStoreUnavailableException e) {
            flash.addFlashAttribute("warning", "Nothing was rerun: " + e.getMessage());
            return seeOther(request, number);
        }
        // the choice of a POST that was sent back here (the failed runs changed meanwhile) is kept
        fillRerun(selection, request, model, model.getAttribute(KEPT_DELAY_ON) instanceof Boolean on
                ? new LaunchDelay(on, model.getAttribute(KEPT_DELAY_FIELD) instanceof String f ? f : null,
                LaunchDelay.defaults(store)) : null);
        return "rerun-confirm";
    }

    /**
     * Launches a rerun without changes (master password or an active launch confirmation window). For the failed runs
     * the form carries the source positions it showed ({@code rerunRun}): more runs of a running batch may have failed
     * since, and then nothing is launched and the confirmation is shown again with the current runs. The delay between
     * runs is the one chosen on the page ({@link LaunchDelay}), checked like on the launch form: after the confirmation
     * and the check that the form is current, before anything is launched; an invalid value shows the page again with
     * the choice kept, and nothing is launched. Every page shown again keeps the posted choice.
     */
    @PostMapping("/batches/{number}/rerun")
    String rerun(@PathVariable long number, @RequestParam(defaultValue = "all") String scope,
                 @RequestParam(required = false) Integer run,
                 @RequestParam(name = "rerunRun", required = false) List<Integer> shownRuns,
                 @RequestParam(required = false) String masterPassword,
                 HttpServletRequest request, HttpServletResponse response, Model model, RedirectAttributes flash) {
        long start = System.nanoTime();
        model.addAttribute("active", "batches");
        LaunchDelay delay = LaunchDelay.posted(request, LaunchDelay.defaults(store));
        Confirmation confirmedBy;
        try {
            // confirmed first: without the password nothing about the batch is looked at
            confirmedBy = confirmation.confirm(request, masterPassword, BatchJournal.RERUN, RERUN_PASSWORD_REQUIRED);
        } catch (FormRejected e) {
            RerunKind kind = rerunKind(scope);
            try {
                if (kind == null || kind == RerunKind.CHANGES) {
                    throw GatewayException.invalidArgument("scope", "Unknown kind of rerun.");
                }
                fillRerun(reruns.select(number, kind, run), request, model, delay);
            } catch (GatewayException | BatchStoreUnavailableException x) {
                model.addAttribute("number", number);
                model.addAttribute("selection", null);
            }
            e.apply(model, response, "rerun");
            return "rerun-confirm";
        }
        RerunKind kind = rerunKind(scope);
        if (kind == null || kind == RerunKind.CHANGES) {
            flash.addFlashAttribute("warning", "Unknown kind of rerun.");
            return seeOther(request, number);
        }
        OptionalLong launched;
        try {
            RerunService.RerunSelection selection = reruns.select(number, kind, run);
            if (kind == RerunKind.FAILED && !selection.positions().equals(shownRuns)) {
                journal.failure(BatchJournal.RERUN, "#" + number, ErrorCode.INVALID_ARGUMENT,
                        "The failed runs changed since the confirmation was shown.", start);
                flash.addFlashAttribute("warning", "The failed runs of batch #" + number + " changed meanwhile. Nothing "
                        + "was launched; check the runs and launch again.");
                flash.addFlashAttribute(KEPT_DELAY_ON, delay.on());
                if (delay.field() != null) {
                    flash.addFlashAttribute(KEPT_DELAY_FIELD, delay.field());
                }
                request.setAttribute(View.RESPONSE_STATUS_ATTRIBUTE, HttpStatus.SEE_OTHER);
                return "redirect:/batches/" + number + "/rerun?scope=" + kind.label();
            }
            Integer delaySeconds;
            try {
                delaySeconds = delay.chosen();
            } catch (GatewayException e) {
                fillRerun(selection, request, model, delay);
                new FormRejected(new UiError(LaunchDelay.FIELD, "Nothing was launched: " + e.getMessage()))
                        .apply(model, response, "rerun");
                return "rerun-confirm";
            }
            launched = reruns.rerunUnchanged(selection, new Actor.Ui(confirmedBy), delaySeconds);
        } catch (GatewayException e) {
            if (e.code() == ErrorCode.VAULT_LOCKED) {
                throw e;
            }
            journal.failure(BatchJournal.RERUN, "#" + number, e.code(), e.getMessage(), start);
            return refused(request, number, e.code() == ErrorCode.NOT_FOUND, HomeController.message(e)
                    .prefixed("Nothing was rerun: "), flash, response, model);
        } catch (BatchStoreUnavailableException e) {
            journal.failure(BatchJournal.RERUN, "#" + number, ErrorCode.UPSTREAM_ERROR, "Batch storage unavailable.",
                    start);
            flash.addFlashAttribute("warning", "Nothing was rerun: " + e.getMessage());
            return seeOther(request, number);
        }
        if (launched.isEmpty()) {
            flash.addFlashAttribute("warning", "The jobs changed in Jenkins meanwhile. Nothing was launched; review the "
                    + "changes and launch again.");
            return formRedirect(request, number, kind, run);
        }
        flash.addFlashAttribute("notice", "Batch #" + launched.getAsLong() + " was launched (rerun of #" + number + ").");
        return seeOther(request, launched.getAsLong());
    }

    /**
     * "Launch once" of a draft (master password or an active launch confirmation window). The stored values are
     * checked against the jobs' current definitions first; when one does not fit, nothing is launched and the
     * administrator gets the launch form pre-filled with them. The delay between runs is the one chosen on the page
     * ({@link LaunchDelay}; unticked: none, also when the agent saved the draft with one), checked like on the launch
     * form after the confirmation and before anything is read from Jenkins; an invalid value shows the page again with
     * the choice kept, and nothing is launched.
     */
    @PostMapping("/batches/{number}/launch")
    String launchDraft(@PathVariable long number, @RequestParam(required = false) String masterPassword,
                       HttpServletRequest request, HttpServletResponse response, Model model,
                       RedirectAttributes flash) {
        long start = System.nanoTime();
        model.addAttribute("active", "batches");
        model.addAttribute("number", number);
        LaunchDelay delay = LaunchDelay.posted(request, LaunchDelay.defaults(store));
        model.addAttribute("delay", delay);
        Confirmation confirmedBy;
        try {
            confirmedBy = confirmation.confirm(request, masterPassword, BatchJournal.LAUNCH, DRAFT_PASSWORD_REQUIRED);
        } catch (FormRejected e) {
            fillPage(number, request, model);
            e.apply(model, response, "draft");
            return "batch";
        }
        Integer delaySeconds;
        try {
            delaySeconds = delay.chosen();
        } catch (GatewayException e) {
            fillPage(number, request, model);
            new FormRejected(new UiError(LaunchDelay.FIELD, "Nothing was launched: " + e.getMessage()))
                    .apply(model, response, "draft");
            return "batch";
        }
        DraftService.Outcome outcome;
        try {
            outcome = drafts.launchOnce(number, new Actor.Ui(confirmedBy), delaySeconds);
        } catch (GatewayException e) {
            if (e.code() == ErrorCode.VAULT_LOCKED) {
                throw e;
            }
            journal.failure(BatchJournal.LAUNCH, "#" + number, e.code(), e.getMessage(), start);
            return refused(request, number, e.code() == ErrorCode.NOT_FOUND, HomeController.message(e)
                    .prefixed("Nothing was launched: "), flash, response, model);
        } catch (BatchStoreUnavailableException e) {
            journal.failure(BatchJournal.LAUNCH, "#" + number, ErrorCode.UPSTREAM_ERROR, "Batch storage unavailable.",
                    start);
            flash.addFlashAttribute("warning", "Nothing was launched: " + e.getMessage());
            return seeOther(request, number);
        } catch (DamagedRunException e) {
            journal.failure(BatchJournal.LAUNCH, "#" + number, ErrorCode.INVALID_ARGUMENT,
                    "Stored batch data failed the integrity check.", start);
            flash.addFlashAttribute("warning", "Nothing was launched: the stored data of the draft failed the "
                    + "integrity check.");
            return seeOther(request, number);
        }
        if (outcome instanceof DraftService.NeedsForm) {
            flash.addFlashAttribute("warning", "Nothing was launched: some stored values do not fit the jobs in Jenkins "
                    + "any more. Check them on the form.");
            request.setAttribute(View.RESPONSE_STATUS_ATTRIBUTE, HttpStatus.SEE_OTHER);
            return "redirect:/launch?draft=" + number;
        }
        flash.addFlashAttribute("notice", "Draft #" + number + " was launched.");
        return seeOther(request, number);
    }

    /**
     * Deletes a batch from the history (decision H10; the admin session is enough, the builds in Jenkins are not
     * touched). A batch whose runs are still tracked is refused.
     */
    @PostMapping("/batches/{number}/delete")
    String delete(@PathVariable long number, HttpServletRequest request, HttpServletResponse response, Model model,
                  RedirectAttributes flash) {
        long start = System.nanoTime();
        model.addAttribute("active", "batches");
        Optional<BatchRecord> batch;
        try {
            // a batch whose row is damaged is listed and can be deleted too (shown as damaged)
            batch = number > 0 ? store.authenticatedBatch(number).map(BatchStore.AuthenticatedBatch::batch)
                    : Optional.empty();
            if (batch.isEmpty()) {
                return refused(request, number, true, UiMessage.plain("There is no batch #" + number + "."), flash, response, model);
            }
            if (!store.deleteBatch(number)) {
                return refused(request, number, true, UiMessage.plain("There is no batch #" + number + "."), flash, response, model);
            }
        } catch (IllegalStateException e) {
            journal.failure(BatchJournal.DELETE, "#" + number, ErrorCode.INVALID_ARGUMENT, "The batch is still running.",
                    start);
            flash.addFlashAttribute("warning", "Batch #" + number + " is still running; stop it or wait until it has "
                    + "finished before deleting it.");
            return seeOther(request, number);
        } catch (BatchStoreUnavailableException e) {
            journal.failure(BatchJournal.DELETE, "#" + number, ErrorCode.UPSTREAM_ERROR, "Batch storage unavailable.",
                    start);
            flash.addFlashAttribute("warning", "Nothing was deleted: " + e.getMessage());
            return seeOther(request, number);
        }
        batchJournal.deleted(batch.get(), start);
        flash.addFlashAttribute("notice", "Batch #" + number + " was deleted from the history. Its builds in Jenkins "
                + "were not touched.");
        request.setAttribute(View.RESPONSE_STATUS_ATTRIBUTE, HttpStatus.SEE_OTHER);
        return "redirect:/batches";
    }

    /** Stops the batch (master password or an active launch confirmation window, decision H5). */
    @PostMapping("/batches/{number}/stop")
    String stop(@PathVariable long number, @RequestParam(required = false) String masterPassword,
                HttpServletRequest request, HttpServletResponse response, Model model, RedirectAttributes flash) {
        long start = System.nanoTime();
        model.addAttribute("active", "batches");
        model.addAttribute("number", number);
        Confirmation confirmedBy;
        try {
            // confirmed first: without the password nothing about the batch is looked at
            confirmedBy = confirmation.confirm(request, masterPassword, STOP_OPERATION, STOP_PASSWORD_REQUIRED);
        } catch (FormRejected e) {
            fillPage(number, request, model);
            e.apply(model, response, "stop");
            return "batch";
        }
        if (find(number).isEmpty()) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            fillPage(number, request, model);
            return "batch";
        }
        StopReport report;
        try {
            report = stops.stop(number, new Actor.Ui(confirmedBy));
        } catch (GatewayException e) {
            if (e.code() == ErrorCode.VAULT_LOCKED) {
                throw e;
            }
            journal.failure(STOP_OPERATION, "#" + number, e.code(), e.getMessage(), start);
            flash.addFlashAttribute("warning", "Nothing was stopped: " + e.getMessage());
            return seeOther(request, number);
        } catch (BatchStoreUnavailableException e) {
            journal.failure(STOP_OPERATION, "#" + number, ErrorCode.UPSTREAM_ERROR, "Batch storage unavailable.",
                    start);
            flash.addFlashAttribute("warning", "Nothing was stopped: " + e.getMessage());
            return seeOther(request, number);
        }
        flash.addFlashAttribute(report.damaged().isEmpty() ? "notice" : "warning", report.summary());
        return seeOther(request, number);
    }

    /** The log of one stage of a run of this batch, read from Jenkins (tail of at most one log chunk). */
    @GetMapping("/batches/{number}/runs/{position}/stage-log")
    String stageLog(@PathVariable long number, @PathVariable int position,
                    @RequestParam(defaultValue = "") String stage, Model model, HttpServletResponse response) {
        model.addAttribute("active", "batches");
        model.addAttribute("number", number);
        model.addAttribute("position", position);
        // one read: the run shown and the job of the request are the run as authenticated in it (decision H10); a
        // damaged run's stored job name is neither shown nor linked here
        Optional<BatchStore.AuthenticatedBatch> read = number > 0 ? store.authenticatedBatch(number) : Optional.empty();
        RunRecord run = read.flatMap(a -> a.run(position)).orElse(null);
        if (run == null) {
            boolean damaged = read.isPresent() && read.get().damagedPositions().contains(position);
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            model.addAttribute("logError", damaged ? DamagedRunException.MESSAGE + " Its log is not read from Jenkins."
                    : "There is no such run.");
            return "stage-log";
        }
        JobName job = run.job();
        model.addAttribute("batch", read.get().batch());
        model.addAttribute("run", run);
        model.addAttribute("links", JenkinsLinks.of(vault.view()));
        model.addAttribute("stageName", run.stages().stream().filter(s -> stage.equals(s.id()))
                .map(s -> s.name()).findFirst().orElse(null));
        if (run.build() == null) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            model.addAttribute("logError", "The run has no build in Jenkins.");
            return "stage-log";
        }
        try {
            PolicySnapshot snapshot = calls.snapshot();
            ConcurrencyGate g = gate.getIfAvailable();
            if (g == null) {
                throw GatewayException.vaultLocked();
            }
            try (ConcurrencyGate.Slot _ = g.acquire(false, snapshot.limits(), GATE_WAIT)) {
                StageLog log = port.stageLog(calls.forUi(snapshot), job, run.build(), stage,
                        snapshot.limits().logChunkBytes());
                model.addAttribute("log", log);
            }
        } catch (GatewayException e) {
            if (e.code() == ErrorCode.VAULT_LOCKED) {
                throw e;
            }
            response.setStatus(e.code() == ErrorCode.NOT_FOUND || e.code() == ErrorCode.INVALID_ARGUMENT
                    ? HttpServletResponse.SC_NOT_FOUND : HttpServletResponse.SC_BAD_GATEWAY);
            model.addAttribute("logError", logMessage(e));
        }
        return "stage-log";
    }

    // ================================================================================================ model

    private Optional<BatchRecord> find(long number) {
        return number > 0 ? store.batch(number) : Optional.empty();
    }

    /** {@code true} if the batch passes the integrity check (one {@link BatchStore#authenticatedBatch} read). */
    private boolean intact(long number) {
        return store.authenticatedBatch(number).map(BatchStore.AuthenticatedBatch::intact).orElse(false);
    }

    /** Fills the whole page; {@code false} if there is no such batch. */
    private boolean fillPage(long number, HttpServletRequest request, Model model) {
        Optional<BatchStore.AuthenticatedBatch> read = number > 0 ? store.authenticatedBatch(number) : Optional.empty();
        if (read.isEmpty()) {
            model.addAttribute("batch", null);
            return false;
        }
        BatchStore.AuthenticatedBatch a = read.get();
        BatchRecord b = a.batch();
        List<RunRecord> runs = fillGrid(a, model);
        model.addAttribute("launching", launcher.launching(number));
        boolean templateExists = b.templateId() != null && store.template(b.templateId()).isPresent();
        model.addAttribute("templateExists", templateExists);
        // a template that fails its own integrity check is not "deleted": it cannot be verified
        model.addAttribute("templateDamaged", !templateExists && b.templateId() != null
                && store.damagedTemplate(b.templateId()).isPresent());
        // fail closed (decision H10): the job names are stored in plain text and are authenticated only together with
        // the encrypted data, so a batch that fails the check is shown as damaged, never as visible to the agent, and
        // its job names are not offered for "Grant access" (the agent's own check refuses such a batch the same way)
        // the whole page comes from one read (the same check as the agent's): names, damage marks and values agree
        boolean intact = a.intact();
        model.addAttribute("damagedBatch", !intact);
        AgentAccess.BatchVisibility visibility = AgentAccess.batchVisibility(calls.snapshot().allowlist(), a.jobs());
        model.addAttribute("hiddenFromAgent", visibility instanceof AgentAccess.Hidden h ? h.jobs() : List.of());
        // A damaged batch offers only what the server would not refuse (rerun, download and "Save as template" refuse
        // it). Stop stays offered while a run that passes the check can still be cancelled or stopped: the stop acts
        // only on those runs and leaves the damaged ones alone.
        @SuppressWarnings("unchecked")
        Set<Integer> damagedRuns = (Set<Integer>) model.getAttribute("damagedRuns");
        boolean genuineActive = runs.stream().anyMatch(r -> !r.status().terminal()
                && !damagedRuns.contains(r.position()));
        model.addAttribute("stoppable", !b.isDraft() && b.finished() == null && (intact || genuineActive));
        model.addAttribute("downloadable", !b.isDraft() && intact);
        boolean rerunnable = Boolean.TRUE.equals(model.getAttribute("rerunnable"));
        // the header is not refreshed when a run of a running batch fails, so there the choice is always offered
        model.addAttribute("failedRuns", rerunnable && (b.finished() == null
                || runs.stream().anyMatch(r -> r.status().failed())));
        model.addAttribute("deletable", !a.headerIntact() || b.isDraft() || b.finished() != null);
        model.addAttribute("templateSavable", !b.isDraft() && b.finished() != null && intact);
        Long window = confirmation.minutesLeft(request).orElse(null);
        model.addAttribute("windowMinutes", window);
        // the navbar shows the same state: a password that was accepted in this request may just have opened it
        model.addAttribute("launchWindowMinutesLeft", window);
        if (b.isDraft()) {
            PolicySnapshot snapshot = calls.snapshot();
            List<String> noTrigger = new LinkedHashSet<>(a.jobs()).stream()
                    .filter(j -> !snapshot.allowlist().allows(j, Permission.TRIGGER)).map(JobName::fullName).toList();
            model.addAttribute("draftNoTrigger", noTrigger);
            // Launch once: the posted choice when the page is shown again (launchDraft puts it first), else ticked with
            // the agent's delay when the draft has one, else the threshold rule
            if (!(model.getAttribute("delay") instanceof LaunchDelay)) {
                model.addAttribute("delay", LaunchDelay.initial(runs.size(), LaunchDelay.defaults(store),
                        b.delaySeconds()));
            }
            model.addAttribute("agentDelay", b.delaySeconds());
        }
        return true;
    }

    /**
     * Fills the rerun confirmation. {@code delay} is the posted state of the delay control, or {@code null} for a page
     * that opens: then the threshold rule of {@link LaunchDelay#initial}, never the source batch's delay.
     */
    private void fillRerun(RerunService.RerunSelection selection, HttpServletRequest request, Model model,
                           LaunchDelay delay) {
        model.addAttribute("delay", delay != null ? delay
                : LaunchDelay.initial(selection.runs().size(), LaunchDelay.defaults(store), null));
        model.addAttribute("number", selection.source().number());
        model.addAttribute("selection", selection);
        model.addAttribute("kindLabel", selection.kind().label());
        model.addAttribute("runParam", selection.kind() == RerunKind.RUN ? selection.runs().getFirst().sourcePosition()
                : null);
        Long window = confirmation.minutesLeft(request).orElse(null);
        model.addAttribute("windowMinutes", window);
        // the navbar shows the same state: a password that was accepted in this request may just have opened it
        model.addAttribute("launchWindowMinutesLeft", window);
    }

    private static RerunKind rerunKind(String scope) {
        try {
            return RerunKind.ofLabel(scope == null ? "" : scope.strip().toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String formRedirect(HttpServletRequest request, long number, RerunKind kind, Integer run) {
        request.setAttribute(View.RESPONSE_STATUS_ATTRIBUTE, HttpStatus.SEE_OTHER);
        return "redirect:/launch?rerun=" + number + "&scope=" + kind.label() + (run == null ? "" : "&run=" + run);
    }

    /** A refused batch action: the batch page with a warning, or a 404 page when there is no such batch. */
    private String refused(HttpServletRequest request, long number, boolean missing, UiMessage warning,
                           RedirectAttributes flash, HttpServletResponse response, Model model) {
        if (missing) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            model.addAttribute("number", number);
            model.addAttribute("batch", null);
            return "batch";
        }
        flash.addFlashAttribute("warning", warning.value());
        return seeOther(request, number);
    }

    /**
     * The grid from one read: every valid row is shown (the administrator sees what is stored), the ones that do not
     * authenticate in this read are marked damaged and get no Jenkins links.
     */
    private List<RunRecord> fillGrid(BatchStore.AuthenticatedBatch a, Model model) {
        BatchRecord b = a.batch();
        List<RunRecord> runs = a.displayRows();
        Instant now = clock.instant();
        model.addAttribute("batch", b);
        model.addAttribute("grid", BatchGrid.of(runs, now));
        model.addAttribute("links", JenkinsLinks.of(vault.view()));
        model.addAttribute("badges", Badges.INSTANCE);
        model.addAttribute("batchDurationMs", b.started() == null ? null
                : Math.max(0, Duration.between(b.started(), b.finished() != null ? b.finished() : now).toMillis()));
        boolean polling = !b.isDraft() && b.finished() == null;
        model.addAttribute("polling", polling);
        model.addAttribute("headerState", headerState(b, launcher.launching(b.number())));
        model.addAttribute("pollSeconds", polling ? store.pollIntervalSeconds() : null);
        model.addAttribute("damagedRuns", a.damagedPositions());
        Map<Integer, RunDetails> details = new LinkedHashMap<>();
        for (RunRecord r : runs) {
            RunValues v = a.values().get(r.position());
            details.put(r.position(), v != null ? new RunDetails(shown(v.values()), null) : new RunDetails(Map.of(),
                    "The stored data of this run failed the integrity check; its values are not shown."));
        }
        model.addAttribute("details", details);
        model.addAttribute("rerunnable", !b.isDraft() && !runs.isEmpty() && a.intact());
        Optional<DelaySchedule.Estimate> estimate = DelaySchedule.estimate(b, runs, now);
        model.addAttribute("waiting", estimate.map(e -> DelayText.waiting(e, runs, now)).orElse(Map.of()));
        model.addAttribute("delayNote", estimate.map(e -> DelayText.note(e, now)).orElse(null));
        return runs;
    }

    private volatile io.jgw.web.api.JournalSecrets secrets;

    /** What keeps gateway secrets out of the values shown on the page (decision C29). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void secrets(io.jgw.web.api.JournalSecrets secrets) {
        this.secrets = secrets;
    }

    private Map<String, String> shown(Map<String, String> values) {
        io.jgw.web.api.JournalSecrets s = secrets;
        return s == null ? values : s.forDisplay(values);
    }

    /** Sets the clock of the grid (tests). */
    void clock(Clock clock) {
        this.clock = clock;
    }

    private static UiMessage logMessage(GatewayException e) {
        return switch (e.code()) {
            case NOT_FOUND -> UiMessage.plain("Jenkins no longer has this build or stage.");
            case INVALID_ARGUMENT -> UiMessage.plain("The build has no stage with this id.");
            case RATE_LIMITED -> UiMessage.plain("The gateway is busy (" + e.getMessage() + ") Try again in a moment.");
            case UPSTREAM_AUTH -> HomeController.credentialsRejected("");
            default -> UiMessage.plain("Could not read the stage log from Jenkins: " + e.getMessage());
        };
    }

    private static String seeOther(HttpServletRequest request, long number) {
        request.setAttribute(View.RESPONSE_STATUS_ATTRIBUTE, HttpStatus.SEE_OTHER);
        return "redirect:/batches/" + number;
    }

    /** CSS classes and symbols of statuses for the templates ({@code ${badges.run(r.status())}}). */
    public static final class Badges {

        static final Badges INSTANCE = new Badges();

        private Badges() {
        }

        /** Badge class of a run status. */
        public String run(RunStatus s) {
            return switch (s) {
                case SUCCESS -> "text-bg-success";
                case FAILURE, ERROR -> "text-bg-danger";
                case UNSTABLE, UNKNOWN -> "text-bg-warning";
                case RUNNING, QUEUED -> "text-bg-primary";
                default -> "text-bg-secondary";
            };
        }

        /** Badge class of a batch status. */
        public String batch(BatchStatus s) {
            return switch (s) {
                case SUCCESS -> "text-bg-success";
                case FAILED -> "text-bg-danger";
                case PARTIAL -> "text-bg-warning";
                case RUNNING -> "text-bg-primary";
                default -> "text-bg-secondary";
            };
        }

        /** Cell class of a stage status as Jenkins reports it. */
        public String stage(String status) {
            return "stage-cell stage-" + switch (status == null ? "" : status) {
                case "SUCCESS" -> "success";
                case "FAILED" -> "failed";
                case "UNSTABLE" -> "unstable";
                case "IN_PROGRESS" -> "running";
                case "ABORTED" -> "aborted";
                case "PAUSED_PENDING_INPUT" -> "paused";
                default -> "other";
            };
        }

        /** Symbol of a stage status. */
        public String symbol(String status) {
            return switch (status == null ? "" : status) {
                case "SUCCESS" -> "✓";
                case "FAILED" -> "✗";
                case "UNSTABLE" -> "!";
                case "IN_PROGRESS" -> "⏵";
                case "ABORTED" -> "■";
                case "PAUSED_PENDING_INPUT" -> "‖";
                case "NOT_EXECUTED" -> "·";
                default -> "?";
            };
        }

        /** The full name of a job (templates cannot call {@code JobName} methods on {@code null}). */
        public String job(JobName job) {
            return job == null ? "" : job.fullName();
        }
    }
}
