package io.jgw.web.ui;

import io.jgw.batch.BatchJournal;
import io.jgw.batch.BatchStore;
import io.jgw.batch.DisplayChange;
import io.jgw.batch.BatchStoreUnavailableException;
import io.jgw.batch.JobBrowser;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JobName;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Settings, Job display: which Jenkins jobs and folders the home screen shows, and the folder it opens at. These
 * settings live in the batch store, not in the vault: they change nothing about agent access, so saving them needs
 * only the admin session (CSRF-protected form), like signing out (decision H2). Saving is journaled.
 */
@Controller
public class DisplaySettingsController {

    /** Most items one save may carry. */
    static final int MAX_ITEMS_PER_SAVE = 5000;
    /** Journal operation of a save (one record per save) and of removing one setting. */
    static final String OPERATION = BatchJournal.SETTINGS_DISPLAY;
    /** {@code all} value of the Show all button. */
    static final String ALL_SHOW = "show";
    /** {@code all} value of the Hide all button. */
    static final String ALL_HIDE = "hide";

    private final JobBrowser browser;
    private final BatchStore store;
    private final UiJournal journal;
    private final BatchJournal batchJournal;

    public DisplaySettingsController(JobBrowser browser, BatchStore store, UiJournal journal,
                                     BatchJournal batchJournal) {
        this.browser = browser;
        this.store = store;
        this.journal = journal;
        this.batchJournal = batchJournal;
    }

    @GetMapping("/settings/display")
    String page(@RequestParam(required = false) String folder, @RequestParam(required = false) String q, Model model) {
        model.addAttribute("active", "settings-display");
        fill(folder, q, model);
        return "settings-display";
    }

    /** The tree alone (HTMX). */
    @GetMapping("/settings/display/tree")
    String tree(@RequestParam(required = false) String folder, @RequestParam(required = false) String q, Model model) {
        fill(folder, q, model);
        return "fragments/display-tree :: tree";
    }

    /**
     * Saves the "Show" ticks of the listed items ({@code item}: every listed full name, {@code shown}: the ticked
     * ones) and, when {@code home} is sent, the home folder ({@code ""} = the Jenkins root; "Set as home" sends only
     * {@code home}). {@code all} ({@code show} or {@code hide}, the Show all / Hide all buttons) applies to every listed
     * item instead of the ticks. Each save is one {@code settings.display} journal record.
     */
    @PostMapping("/settings/display/save")
    String save(@RequestParam(name = "item", required = false) List<String> items,
                @RequestParam(name = "shown", required = false) List<String> shown,
                @RequestParam(required = false) String home, @RequestParam(required = false) String all,
                @RequestParam(required = false) String folder, @RequestParam(required = false) String q,
                RedirectAttributes flash) {
        long start = System.nanoTime();
        List<String> listed = items == null ? List.of() : items;
        Set<String> ticked = new HashSet<>(shown == null ? List.of() : shown);
        try {
            if (listed.size() > MAX_ITEMS_PER_SAVE) {
                throw GatewayException.invalidArgument("item", "Too many items in one save (at most "
                        + MAX_ITEMS_PER_SAVE + ").");
            }
            Boolean every = all == null ? null : switch (all) {
                case ALL_SHOW -> true;
                case ALL_HIDE -> false;
                default -> throw GatewayException.invalidArgument("all", "Unknown action.");
            };
            Map<String, Boolean> shownByItem = new LinkedHashMap<>();
            for (String item : listed) {
                shownByItem.put(item, every != null ? every : ticked.contains(item));
            }
            Optional<String> newHome = Optional.ofNullable(home).map(String::strip);
            newHome.filter(h -> !h.isEmpty()).ifPresent(h -> JobName.parse(h, "home"));
            DisplayChange change = browser.saveDisplay(shownByItem, newHome);
            batchJournal.displaySaved(change, start);
            flash.addFlashAttribute("notice", every != null ? (every ? "Every listed item is shown."
                    : "Every listed item is hidden.") : newHome.isPresent() && listed.isEmpty()
                    ? (newHome.get().isEmpty() ? "The home screen opens at the Jenkins root."
                    : "The home screen opens at " + JobName.parse(newHome.get()).fullName() + ".")
                    : "Job display settings saved.");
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
        return "redirect:" + displayUrl(folder, q);
    }

    /** Removes the setting of a name that no longer exists in Jenkins. */
    @PostMapping("/settings/display/forget")
    String forget(@RequestParam(defaultValue = "") String name, RedirectAttributes flash) {
        long start = System.nanoTime();
        try {
            String fullName = JobName.parse(name, "name").fullName();
            boolean removed = browser.forgetDisplay(fullName);
            batchJournal.displaySaved(DisplayChange.removal(fullName), start);
            flash.addFlashAttribute("notice", removed ? "Setting of " + fullName + " removed."
                    : "There was no setting for " + fullName + ".");
        } catch (GatewayException e) {
            flash.addFlashAttribute("warning", "Nothing was removed: " + e.getMessage());
        } catch (BatchStoreUnavailableException e) {
            flash.addFlashAttribute("warning", "Nothing was removed: " + e.getMessage());
        }
        return "redirect:/settings/display";
    }

    private void fill(String folder, String q, Model model) {
        model.addAttribute("query", q == null ? "" : q.strip());
        model.addAttribute("storeNotice", store.unavailableMessage());
        try {
            Optional<JobName> f = folder == null || folder.isBlank() ? Optional.empty()
                    : Optional.of(JobName.parse(folder, "folder"));
            model.addAttribute("tree", browser.displayTree(f, q));
        } catch (GatewayException e) {
            model.addAttribute("treeError", HomeController.message(e));
        } catch (BatchStoreUnavailableException e) {
            model.addAttribute("treeError", e.getMessage());
        }
    }

    /** The Job display URL with the same folder and search (values encoded). */
    static String displayUrl(String folder, String q) {
        UriComponentsBuilder b = UriComponentsBuilder.fromPath("/settings/display");
        if (folder != null && !folder.isBlank()) {
            b.queryParam("folder", folder.strip());
        }
        if (q != null && !q.isBlank()) {
            b.queryParam("q", q.strip());
        }
        return b.encode().build().toUriString();
    }
}
