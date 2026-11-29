package io.jgw.web.ui;

import io.jgw.batch.BatchStore;
import io.jgw.batch.BatchStoreUnavailableException;
import io.jgw.batch.DelayDefaults;
import io.jgw.batch.NewBatch;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Settings, Batches: how often the gateway asks Jenkins about unfinished batches and how often a batch page refreshes
 * its grid (3-30 seconds, decision H8), and the launch form's defaults for the delay between runs (from how many runs
 * it is ticked, and the delay prefilled then). The values live in the batch store, not in the vault: they change
 * nothing about agent access (the delay defaults are only defaults of the launch form and a recommendation shown to the
 * agent, never enforced), so saving them needs only the admin session (CSRF-protected form), like the job display
 * settings. The form is saved as a whole: an invalid value saves nothing. Saving is journaled.
 */
@Controller
public class BatchSettingsController {

    static final String OPERATION = "admin.settings.batches";

    private final BatchStore store;
    private final UiJournal journal;

    public BatchSettingsController(BatchStore store, UiJournal journal) {
        this.store = store;
        this.journal = journal;
    }

    @GetMapping("/settings/batches")
    String page(Model model) {
        model.addAttribute("active", "settings");
        model.addAttribute("storeNotice", store.unavailableMessage());
        model.addAttribute("min", BatchStore.MIN_POLL_INTERVAL_SECONDS);
        model.addAttribute("max", BatchStore.MAX_POLL_INTERVAL_SECONDS);
        model.addAttribute("minThreshold", DelayDefaults.MIN_THRESHOLD_RUNS);
        model.addAttribute("maxThreshold", DelayDefaults.MAX_THRESHOLD_RUNS);
        model.addAttribute("minDelay", NewBatch.MIN_DELAY_SECONDS);
        model.addAttribute("maxDelay", NewBatch.MAX_DELAY_SECONDS);
        int current = BatchStore.DEFAULT_POLL_INTERVAL_SECONDS;
        DelayDefaults delays = DelayDefaults.DEFAULT;
        try {
            current = store.pollIntervalSeconds();
            delays = store.delayDefaults();
        } catch (BatchStoreUnavailableException e) {
            // the notice explains it; the defaults are shown
        }
        model.addAttribute("pollIntervalSeconds", current);
        model.addAttribute("delayThresholdRuns", delays.thresholdRuns());
        model.addAttribute("defaultDelaySeconds", delays.delaySeconds());
        return "settings-batches";
    }

    /**
     * A missing {@code delayThresholdRuns} and {@code defaultDelaySeconds} (a form of an older page) keep the stored
     * delay defaults; an empty or invalid one saves nothing.
     */
    @PostMapping("/settings/batches")
    String save(@RequestParam(defaultValue = "") String pollIntervalSeconds,
                @RequestParam(required = false) String delayThresholdRuns,
                @RequestParam(required = false) String defaultDelaySeconds, RedirectAttributes flash) {
        long start = System.nanoTime();
        try {
            int seconds = wholeNumber(pollIntervalSeconds, "pollIntervalSeconds", "Enter a whole number of seconds "
                    + "from " + BatchStore.MIN_POLL_INTERVAL_SECONDS + " to " + BatchStore.MAX_POLL_INTERVAL_SECONDS + ".");
            DelayDefaults delays = null;
            if (delayThresholdRuns != null || defaultDelaySeconds != null) {
                int threshold = wholeNumber(delayThresholdRuns, "delayThresholdRuns", "Enter a whole number of runs "
                        + "from " + DelayDefaults.MIN_THRESHOLD_RUNS + " to " + DelayDefaults.MAX_THRESHOLD_RUNS
                        + " for the delay default.");
                int delay = wholeNumber(defaultDelaySeconds, "defaultDelaySeconds", "Enter a whole number of seconds "
                        + "from " + NewBatch.MIN_DELAY_SECONDS + " to " + NewBatch.MAX_DELAY_SECONDS
                        + " for the default delay.");
                delays = new DelayDefaults(threshold, delay);
            }
            store.saveBatchSettings(seconds, delays);
            String detail = seconds + " s" + (delays == null ? ""
                    : ", delay " + delays.delaySeconds() + " s from " + delays.thresholdRuns() + " runs");
            journal.success(OPERATION, detail, start);
            flash.addFlashAttribute("notice", "Batches are now checked every " + seconds + " seconds."
                    + (delays == null ? "" : " A launch form with " + delays.thresholdRuns() + " or more runs proposes "
                    + "a delay of " + delays.delaySeconds() + " seconds between runs."));
        } catch (GatewayException e) {
            if (e.code() == ErrorCode.VAULT_LOCKED) {
                throw e;
            }
            journal.failure(OPERATION, null, e.code(), "Invalid input.", start);
            flash.addFlashAttribute("warning", "Nothing was saved: " + e.getMessage());
        } catch (BatchStoreUnavailableException e) {
            journal.failure(OPERATION, null, ErrorCode.UPSTREAM_ERROR, "Batch storage unavailable.", start);
            flash.addFlashAttribute("warning", "Nothing was saved: " + e.getMessage());
        }
        return "redirect:/settings/batches";
    }

    private static int wholeNumber(String raw, String field, String message) {
        try {
            return Integer.parseInt(raw == null ? "" : raw.strip());
        } catch (NumberFormatException e) {
            throw GatewayException.invalidArgument(field, message);
        }
    }
}
