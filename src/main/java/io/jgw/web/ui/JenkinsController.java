package io.jgw.web.ui;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.JenkinsEndpointProvider;
import io.jgw.jenkins.JenkinsConnectionTester;
import io.jgw.vault.ConnectionCheck;
import io.jgw.vault.JenkinsConnectionUpdate;
import io.jgw.vault.VaultAdminService;
import io.jgw.vault.VaultView;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Jenkins connection screen (first Settings tab): connection settings (policy change, master password + revision) and "Test connection".
 *
 * <p>"Test connection" tests the values <b>in the form</b>, before they are saved (decision E16). It is not a policy
 * change: no master password, nothing written; the stored token is used only when the token field is empty and the
 * form keeps the saved origin and CA ({@link VaultAdminService#candidateEndpoint}). Saving runs the same test itself
 * and refuses to save when it fails, so a connection that does not work is never stored; after a successful save the
 * administrator is sent to the home screen. Both kinds of test share one global rate limit (decision E12).
 *
 * <p>The browser URL (decision H3) is a separate policy change: the Jenkins address used only for links in the admin
 * UI. The gateway never sends a request to it.
 *
 * <p>The API token is write-only: the page only shows whether it is set and when it was updated; the token input is
 * always rendered empty.
 */
@Controller
public class JenkinsController {

    /** Submitted, non-secret form values (re-rendered after an error; the token is never among them). */
    public record JenkinsForm(String url, String username, String caPem, boolean allowPlainHttp) {
    }

    /**
     * "Test connection" needs only an admin session (no master password) yet sends authenticated requests to
     * Jenkins, so it is rate-limited globally (decision E12). The test that runs on save counts as well.
     */
    static final int MAX_TESTS_PER_MINUTE = 6;

    final SlidingWindowLimiter testLimiter = new SlidingWindowLimiter(MAX_TESTS_PER_MINUTE, Duration.ofMinutes(1),
            Clock.systemUTC());
    private final VaultAdminService vault;
    private final AdminActions actions;
    private final UiJournal journal;
    private final ObjectProvider<JenkinsEndpointProvider> endpoints;
    private final ObjectProvider<JenkinsConnectionTester> tester;

    public JenkinsController(VaultAdminService vault, AdminActions actions, UiJournal journal,
                             ObjectProvider<JenkinsEndpointProvider> endpoints,
                             ObjectProvider<JenkinsConnectionTester> tester) {
        this.vault = vault;
        this.actions = actions;
        this.journal = journal;
        this.endpoints = endpoints;
        this.tester = tester;
    }

    @GetMapping("/settings/jenkins")
    String page(Model model) {
        VaultView.JenkinsView j = vault.view().jenkins();
        return view(model, new JenkinsForm(j.url(), j.username(), j.caPem(), j.allowPlainHttp()));
    }

    @PostMapping("/settings/jenkins")
    String save(@RequestParam(defaultValue = "") String url, @RequestParam(defaultValue = "") String username,
                @RequestParam(defaultValue = "") String apiToken, @RequestParam(defaultValue = "") String caPem,
                @RequestParam(defaultValue = "false") boolean allowPlainHttp, @RequestParam long revision,
                @RequestParam(defaultValue = "") String masterPassword, HttpServletResponse response, Model model,
                RedirectAttributes flash) {
        JenkinsForm form = new JenkinsForm(url, username, caPem, allowPlainHttp);
        char[] token = apiToken.isEmpty() ? null : apiToken.toCharArray();
        JenkinsConnectionTester.Result[] tested = new JenkinsConnectionTester.Result[1];
        try {
            JenkinsConnectionUpdate update = new JenkinsConnectionUpdate(url.strip(), username.strip(), token,
                    caPem.isBlank() ? null : caPem, allowPlainHttp);
            actions.policyChange("admin.jenkins.update", null, masterPassword, pw -> {
                // Password and revision first, so no request leaves the gateway for a form that cannot be saved.
                vault.verifyPolicyChange(pw, revision);
                JenkinsConnectionTester.Result result = testCandidate(update, "admin.jenkins.save-test");
                if (!result.ok()) {
                    throw new FormRejected(new UiError("connection", "Connection test failed, nothing was saved: "
                            + result.message()), HttpServletResponse.SC_BAD_REQUEST);
                }
                tested[0] = result;
                return vault.updateJenkinsConnection(pw, revision, update);
            });
        } catch (FormRejected e) {
            e.apply(model, response, "jenkins");
            return view(model, form);
        } finally {
            if (token != null) {
                Arrays.fill(token, '\0');
            }
        }
        JenkinsConnectionTester.Result result = tested[0];
        recordForSaved(result);
        flash.addFlashAttribute("notice", "Jenkins connection tested and saved. " + result.message()
                + (result.jenkinsVersion() == null ? "" : " Jenkins " + result.jenkinsVersion() + "."));
        return "redirect:/";
    }

    /** Sets or clears the browser URL (master password + revision). */
    @PostMapping("/settings/jenkins/browser-url")
    String browserUrl(@RequestParam(defaultValue = "") String browserUrl, @RequestParam long revision,
                      @RequestParam(defaultValue = "") String masterPassword, HttpServletResponse response, Model model,
                      RedirectAttributes flash) {
        try {
            actions.policyChange("admin.jenkins.browser-url", null, masterPassword,
                    pw -> vault.updateBrowserUrl(pw, revision, browserUrl));
        } catch (FormRejected e) {
            e.apply(model, response, "browser-url");
            model.addAttribute("browserUrlValue", browserUrl);
            VaultView.JenkinsView j = vault.view().jenkins();
            return view(model, new JenkinsForm(j.url(), j.username(), j.caPem(), j.allowPlainHttp()));
        }
        flash.addFlashAttribute("notice", browserUrl.isBlank()
                ? "Browser URL cleared: links to Jenkins use the connection URL."
                : "Browser URL saved: links to Jenkins use it.");
        return "redirect:/settings/jenkins";
    }

    /**
     * Tests the values of the form without saving them. Works as a plain form post (the page is re-rendered with the
     * result; the token field comes back empty) and with HTMX ({@code hx-select} picks the status box, so the form
     * and the typed token stay as they are).
     */
    @PostMapping("/settings/jenkins/test")
    String test(@RequestParam(defaultValue = "") String url, @RequestParam(defaultValue = "") String username,
                @RequestParam(defaultValue = "") String apiToken, @RequestParam(defaultValue = "") String caPem,
                @RequestParam(defaultValue = "false") boolean allowPlainHttp, HttpServletResponse response,
                Model model) {
        JenkinsForm form = new JenkinsForm(url, username, caPem, allowPlainHttp);
        char[] token = apiToken.isEmpty() ? null : apiToken.toCharArray();
        try {
            JenkinsConnectionUpdate update = new JenkinsConnectionUpdate(url.strip(), username.strip(), token,
                    caPem.isBlank() ? null : caPem, allowPlainHttp);
            JenkinsConnectionTester.Result result = testCandidate(update, "admin.jenkins.test");
            String message = result.message()
                    + (result.jenkinsVersion() == null ? "" : " Jenkins " + result.jenkinsVersion() + ".");
            if (result.ok()) {
                if (matchesSaved(update)) {
                    recordForSaved(result);
                }
                model.addAttribute("testNotice", "Connection test succeeded. " + message);
            } else {
                model.addAttribute("testError", "Connection test failed. " + message);
            }
        } catch (FormRejected e) {
            model.addAttribute("testError", e.error().message());
        } finally {
            if (token != null) {
                Arrays.fill(token, '\0');
            }
        }
        return view(model, form);
    }

    /**
     * Runs the connection test against the candidate endpoint built from {@code update}. Invalid input, a missing
     * tester and the rate limit become {@link FormRejected}; upstream failures are a failed {@link
     * JenkinsConnectionTester.Result}. Journals the outcome.
     */
    private JenkinsConnectionTester.Result testCandidate(JenkinsConnectionUpdate update, String operation) {
        long start = System.nanoTime();
        JenkinsConnectionTester t = tester.getIfAvailable();
        if (t == null) {
            throw new FormRejected(new UiError("connection", "The connection test is not available in this build."));
        }
        JenkinsEndpoint candidate;
        try {
            candidate = vault.candidateEndpoint(update);
        } catch (GatewayException e) {
            if (e.code() != ErrorCode.INVALID_ARGUMENT) {
                throw e; // VAULT_LOCKED: the UI exception handler sends the administrator to the unlock page
            }
            throw new FormRejected(new UiError(e.field(), e.getMessage()));
        }
        try {
            if (!testLimiter.tryAcquire()) {
                throw new FormRejected(new UiError("connection", "Too many connection tests: at most "
                        + MAX_TESTS_PER_MINUTE + " per minute. Wait a minute and try again."),
                        HttpServletResponse.SC_BAD_REQUEST);
            }
            JenkinsConnectionTester.Result result = t.test(candidate, vault.view().limits());
            if (result.ok()) {
                journal.success(operation, null, start);
            } else {
                journal.failure(operation, null, ErrorCode.UPSTREAM_ERROR, result.message(), start);
            }
            return result;
        } finally {
            candidate.destroy();
        }
    }

    /** {@code true} if the form equals the saved settings and keeps the stored token. */
    private boolean matchesSaved(JenkinsConnectionUpdate update) {
        VaultView.JenkinsView j = vault.view().jenkins();
        if (!j.configured() || (update.newApiToken() != null && update.newApiToken().length > 0)) {
            return false;
        }
        String savedUrl = stripSlash(j.url());
        return savedUrl.equals(stripSlash(update.url())) && j.username().equals(update.username())
                && Objects.equals(blankToNull(j.caPem()), blankToNull(update.caPem()))
                && j.allowPlainHttp() == update.allowPlainHttp();
    }

    /** Stores the result as the last check of the saved settings (shown on this page and the home screen). */
    private void recordForSaved(JenkinsConnectionTester.Result result) {
        JenkinsEndpointProvider provider = endpoints.getIfAvailable();
        if (provider == null) {
            return;
        }
        try {
            String message = result.message() + (result.jenkinsVersion() == null ? "" : " Jenkins " + result.jenkinsVersion() + ".");
            vault.recordConnectionCheck(provider.current(), new ConnectionCheck(Instant.now(), result.ok(), message));
        } catch (GatewayException e) {
            // not configured or locked meanwhile: the check is simply not recorded
        }
    }

    private static String stripSlash(String s) {
        String t = s == null ? "" : s.strip();
        while (t.endsWith("/")) {
            t = t.substring(0, t.length() - 1);
        }
        return t;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private String view(Model model, JenkinsForm form) {
        VaultView view = vault.view();
        model.addAttribute("revision", view.revision());
        model.addAttribute("jenkins", view.jenkins());
        model.addAttribute("form", form);
        model.addAttribute("browserUrl", view.browserUrl());
        if (!model.containsAttribute("browserUrlValue")) {
            model.addAttribute("browserUrlValue", view.browserUrl() == null ? "" : view.browserUrl());
        }
        model.addAttribute("active", "jenkins");
        return "jenkins";
    }
}
