package io.jgw.web.ui;

import io.jgw.batch.JobBrowser;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JobName;
import io.jgw.core.RiskClass;
import io.jgw.history.JournalAvailability;
import io.jgw.history.JournalQueryService;
import io.jgw.vault.VaultAdminService;
import io.jgw.vault.VaultView;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Home screen: the Jenkins jobs, one folder level at a time, with name search and "View as agent" (decision H2), plus
 * a compact status strip (vault, Jenkins connection, operations, tokens, journal). Read-only: it only reads Jenkins
 * through {@link JobBrowser} and never changes the policy.
 *
 * <p>{@code folder}: absent = the home folder of the Job display settings, empty = the Jenkins root, otherwise a
 * folder full name. When Jenkins is not configured or cannot be read, the page shows a message instead of the list;
 * only a locked vault leaves the page (to the unlock page).
 */
@Controller
public class HomeController {

    private final VaultAdminService vault;
    private final ObjectProvider<JournalQueryService> journal;
    private final JobBrowser browser;

    public HomeController(VaultAdminService vault, ObjectProvider<JournalQueryService> journal, JobBrowser browser) {
        this.vault = vault;
        this.journal = journal;
        this.browser = browser;
    }

    @GetMapping("/")
    String home(@RequestParam(required = false) String folder, @RequestParam(defaultValue = "false") boolean asAgent,
                @RequestParam(required = false) String q, Model model) {
        VaultView view = vault.view();
        model.addAttribute("view", view);
        model.addAttribute("enabledRead", view.operations().stream()
                .filter(o -> o.enabled() && o.riskClass() == RiskClass.READ).count());
        model.addAttribute("totalRead", view.operations().stream().filter(o -> o.riskClass() == RiskClass.READ).count());
        model.addAttribute("enabledMutate", view.operations().stream()
                .filter(o -> o.enabled() && o.riskClass() == RiskClass.MUTATE).map(VaultView.OperationView::id).toList());
        model.addAttribute("activeTokens", view.agentTokens().stream().filter(t -> !t.expired()).count());
        JournalQueryService jq = journal.getIfAvailable();
        model.addAttribute("journalAvailable", jq != null && jq.availability() == JournalAvailability.AVAILABLE);
        model.addAttribute("active", "home");
        fill(view, folder, asAgent, q, model);
        return "home";
    }

    /** The job list alone (HTMX); the browser address bar gets the matching home screen URL. */
    @GetMapping("/browse")
    String browse(@RequestParam(required = false) String folder, @RequestParam(defaultValue = "false") boolean asAgent,
                  @RequestParam(required = false) String q, Model model, HttpServletResponse response) {
        fill(vault.view(), folder, asAgent, q, model);
        response.setHeader("HX-Push-Url", homeUrl(folder, asAgent, q));
        return "fragments/browse :: list";
    }

    /** The home screen URL with the same parameters (all values encoded). */
    static String homeUrl(String folder, boolean asAgent, String q) {
        UriComponentsBuilder b = UriComponentsBuilder.fromPath("/");
        if (folder != null) {
            b.queryParam("folder", folder);
        }
        if (asAgent) {
            b.queryParam("asAgent", "true");
        }
        if (q != null && !q.isBlank()) {
            b.queryParam("q", q.strip());
        }
        return b.encode().build().toUriString();
    }

    private void fill(VaultView view, String folder, boolean asAgent, String q, Model model) {
        model.addAttribute("asAgent", asAgent);
        model.addAttribute("links", JenkinsLinks.of(view));
        model.addAttribute("query", q == null ? "" : q.strip());
        model.addAttribute("jenkinsConfigured", view.jenkins().configured());
        if (!view.jenkins().configured()) {
            model.addAttribute("browseError", "Jenkins is not configured yet.");
            return;
        }
        try {
            if (q != null && !q.isBlank()) {
                model.addAttribute("search", browser.search(q, asAgent));
                return;
            }
            JobBrowser.FolderView fv = folder == null ? browser.folder(Optional.empty(), asAgent)
                    : folder.isBlank() ? browser.root(asAgent)
                    : browser.folder(Optional.of(JobName.parse(folder, "folder")), asAgent);
            model.addAttribute("browse", fv);
        } catch (GatewayException e) {
            boolean folderRequested = folder != null && !folder.isBlank();
            model.addAttribute("browseError", folderRequested || e.code() != ErrorCode.NOT_FOUND ? message(e)
                    : UiMessage.plain("Could not read the job list from Jenkins: " + e.getMessage()));
        }
    }

    /** The cause of an {@code UPSTREAM_AUTH} refusal, linked to {@link #JENKINS_SETTINGS} (AGENTS.md section 8). */
    static final String CREDENTIALS_REJECTED = "Jenkins rejected the gateway's credentials";
    /** The Jenkins connection settings (URL, user name, API token) on Settings → Jenkins connection. */
    static final String JENKINS_SETTINGS = "/settings/jenkins#jenkins-settings";

    /**
     * "Jenkins rejected the gateway's credentials." after {@code prefix}, the cause linked to the Jenkins connection
     * settings that resolve it.
     */
    static UiMessage credentialsRejected(String prefix) {
        return UiMessage.linked(prefix + CREDENTIALS_REJECTED + ".", CREDENTIALS_REJECTED, JENKINS_SETTINGS);
    }

    /** A safe message for a failed read; a locked vault is re-thrown (the exception handler signs out). */
    static UiMessage message(GatewayException e) {
        return switch (e.code()) {
            case VAULT_LOCKED -> throw e;
            case NOT_FOUND -> UiMessage.plain(
                    "That folder does not exist in Jenkins (or the gateway's Jenkins user cannot see it).");
            case INVALID_ARGUMENT -> UiMessage.plain(e.getMessage());
            case RATE_LIMITED -> UiMessage.plain("The gateway is busy (" + e.getMessage() + ") Try again in a moment.");
            case UPSTREAM_AUTH -> credentialsRejected("Could not read the job list from Jenkins: ");
            default -> UiMessage.plain("Could not read the job list from Jenkins: " + e.getMessage());
        };
    }
}
