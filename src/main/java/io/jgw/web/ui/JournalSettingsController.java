package io.jgw.web.ui;

import io.jgw.core.GatewayException;
import io.jgw.core.GatewaySettings;
import io.jgw.core.JournalRetention;
import io.jgw.core.Limits;
import io.jgw.history.JournalQueryService;
import io.jgw.history.JournalUsage;
import io.jgw.vault.VaultAdminService;
import io.jgw.vault.VaultView;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Locale;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Settings, Journal (decision E18): how long journal records are kept (Forever by default, 1 year, 90 or 30 days) and
 * the size cap of the journal on disk (default 1 GiB, 100 MiB - 10 GiB). Both live in the vault and change only with
 * the master password and the form's revision, because a shorter retention or a smaller cap deletes audit records: a
 * stolen admin session must not be able to erase the audit trail.
 */
@Controller
public class JournalSettingsController {

    static final String OPERATION = "admin.settings.journal";
    static final long MIN_MIB = GatewaySettings.MIN_JOURNAL_MAX_BYTES / Limits.MIB;
    static final long MAX_MIB = GatewaySettings.MAX_JOURNAL_MAX_BYTES / Limits.MIB;
    static final long DEFAULT_MIB = GatewaySettings.DEFAULT_JOURNAL_MAX_BYTES / Limits.MIB;

    /** One choice of the retention select. */
    public record Choice(String value, String label) {
    }

    static final List<Choice> CHOICES = List.of(new Choice(JournalRetention.FOREVER.name(), "Forever (default)"),
            new Choice(JournalRetention.ONE_YEAR.name(), "1 year"), new Choice(JournalRetention.DAYS_90.name(), "90 days"),
            new Choice(JournalRetention.DAYS_30.name(), "30 days"));

    private final VaultAdminService vault;
    private final AdminActions actions;
    private final ObjectProvider<JournalQueryService> journal;

    public JournalSettingsController(VaultAdminService vault, AdminActions actions,
                                     ObjectProvider<JournalQueryService> journal) {
        this.vault = vault;
        this.actions = actions;
        this.journal = journal;
    }

    @GetMapping("/settings/journal")
    String page(Model model) {
        return view(model, null, null);
    }

    @PostMapping("/settings/journal")
    String save(@RequestParam(defaultValue = "") String journalRetention,
                @RequestParam(defaultValue = "") String journalMaxMiB, @RequestParam long revision,
                @RequestParam(defaultValue = "") String masterPassword, HttpServletResponse response, Model model,
                RedirectAttributes flash) {
        String subject;
        try {
            subject = retention(journalRetention).name() + ", " + maxBytes(journalMaxMiB) / Limits.MIB + " MiB";
        } catch (GatewayException invalid) {
            subject = null; // refused below; the journal gets no posted text
        }
        try {
            actions.policyChange(OPERATION, subject, masterPassword, pw -> vault.updateJournalSettings(pw, revision,
                    retention(journalRetention), maxBytes(journalMaxMiB)));
        } catch (FormRejected e) {
            e.apply(model, response, "journal");
            return view(model, journalRetention, journalMaxMiB);
        }
        JournalQueryService q = journal.getIfAvailable();
        if (q != null) {
            q.retentionSettingsChanged();
        }
        flash.addFlashAttribute("notice", "Journal retention saved.");
        return "redirect:/settings/journal";
    }

    /** The retention named by a form value. */
    static JournalRetention retention(String value) {
        String v = value == null ? "" : value.strip().toUpperCase(Locale.ROOT);
        for (JournalRetention r : JournalRetention.values()) {
            if (r.name().equals(v)) {
                return r;
            }
        }
        throw GatewayException.invalidArgument("journalRetention", "Choose how long journal records are kept.");
    }

    /** The size cap in bytes from a whole number of MiB within the bounds. */
    static long maxBytes(String mib) {
        String v = mib == null ? "" : mib.strip();
        long n;
        try {
            n = v.matches("[0-9]{1,6}") ? Long.parseLong(v) : -1;
        } catch (NumberFormatException e) {
            n = -1;
        }
        if (n < MIN_MIB || n > MAX_MIB) {
            throw GatewayException.invalidArgument("journalMaxMiB", "The journal size limit must be a whole number "
                    + "of MiB from " + MIN_MIB + " to " + MAX_MIB + ".");
        }
        return n * Limits.MIB;
    }

    private String view(Model model, String submittedRetention, String submittedMiB) {
        VaultView v = vault.view();
        GatewaySettings s = v.settings() == null ? GatewaySettings.defaults() : v.settings();
        model.addAttribute("active", "settings-journal");
        model.addAttribute("revision", v.revision());
        model.addAttribute("choices", CHOICES);
        model.addAttribute("retention", submittedRetention != null ? submittedRetention.strip()
                : s.journalRetention().name());
        model.addAttribute("maxMiB", submittedMiB != null ? submittedMiB.strip()
                : Long.toString(s.journalMaxBytes() / Limits.MIB));
        model.addAttribute("minMiB", MIN_MIB);
        model.addAttribute("maxAllowedMiB", MAX_MIB);
        model.addAttribute("defaultMiB", DEFAULT_MIB);
        model.addAttribute("warnPercent", JournalUsage.WARN_PERCENT);
        JournalQueryService q = journal.getIfAvailable();
        model.addAttribute("usage", q == null ? null : q.usage());
        return "settings-journal";
    }
}
