package io.jgw.web.ui;

import io.jgw.batch.BatchStore;
import io.jgw.batch.DelayedSending;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.vault.BlockReason;
import io.jgw.vault.VaultAdminService;
import io.jgw.vault.VaultAuthenticationException;
import io.jgw.vault.VaultManager;
import io.jgw.vault.VaultStateException;
import io.jgw.vault.VaultStatus;
import io.jgw.web.GatewayProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.util.Arrays;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Setup, unlock (= admin sign-in), lock and sign-out. An admin session is created only here,
 * and only after the vault accepted the master password.
 */
@Controller
public class AuthController {

    static final String SETUP_CODE_COMMAND = "docker compose exec jenkins-gateway cat /data/setup-code";

    private final VaultAdminService vault;
    private final AdminSessions sessions;
    private final UiJournal journal;
    private final GatewayProperties properties;
    private final ObjectProvider<BatchStore> store;

    public AuthController(VaultAdminService vault, AdminSessions sessions, UiJournal journal,
                          GatewayProperties properties, ObjectProvider<BatchStore> store) {
        this.vault = vault;
        this.sessions = sessions;
        this.journal = journal;
        this.properties = properties;
        this.store = store;
    }

    /**
     * The address of the page identity notes (decision G2): the allowed {@code Host} this request was accepted for,
     * never a forwarded header.
     */
    @ModelAttribute("pageAddress")
    PageAddress pageAddress(HttpServletRequest request) {
        return PageAddress.of(request, properties);
    }

    // ============================================================================================ setup

    @GetMapping("/setup")
    String setupPage(Model model) {
        if (vault.status() != VaultStatus.UNINITIALIZED) {
            return "redirect:/unlock";
        }
        return setupView(model);
    }

    @PostMapping("/setup")
    String setup(@RequestParam(defaultValue = "") String setupCode,
                 @RequestParam(defaultValue = "") String masterPassword,
                 @RequestParam(defaultValue = "") String confirmPassword,
                 @RequestParam(defaultValue = "false") boolean dockerConfirmed,
                 HttpServletRequest request, HttpServletResponse response, Model model, RedirectAttributes flash) {
        if (vault.status() != VaultStatus.UNINITIALIZED) {
            return "redirect:/unlock";
        }
        model.addAttribute("dockerConfirmed", dockerConfirmed);
        if (!masterPassword.equals(confirmPassword)) {
            new FormRejected(new UiError("confirmPassword", "The two passwords do not match.")).apply(model, response, "setup");
            return setupView(model);
        }
        long start = System.nanoTime();
        char[] code = setupCode.strip().toCharArray();
        char[] password = masterPassword.toCharArray();
        try {
            vault.setup(code, password, dockerConfirmed);
        } catch (VaultAuthenticationException e) {
            journal.anonymousFailure("admin.setup", ErrorCode.UNAUTHORIZED, e.getMessage(), start);
            new FormRejected(new UiError("setupCode", e.getMessage() + " " + AdminActions.attemptsText(vault.signInAttemptStatus())),
                    HttpServletResponse.SC_FORBIDDEN).apply(model, response, "setup");
            return setupView(model);
        } catch (GatewayException e) {
            journal.anonymousFailure("admin.setup", e.code(), safeSetupError(e), start);
            int status = e.code() == ErrorCode.RATE_LIMITED ? 429 : 400;
            new FormRejected(new UiError(e.field(), e.getMessage()), status).apply(model, response, "setup");
            return setupView(model);
        } catch (VaultStateException e) {
            return "redirect:/unlock";
        } finally {
            Arrays.fill(code, '\0');
            Arrays.fill(password, '\0');
        }
        journal.success("admin.setup", null, start);
        sessions.signIn(request, response);
        flash.addFlashAttribute("notice", "Setup complete. The vault is unlocked; every operation is disabled until you "
                + "enable it. Next: configure Jenkins.");
        return "redirect:/settings/jenkins";
    }

    private String setupView(Model model) {
        model.addAttribute("setupCodeFile", vault.setupCodeFile().toString());
        model.addAttribute("setupCodeCommand", SETUP_CODE_COMMAND);
        model.addAttribute("minPasswordLength", VaultManager.MIN_MASTER_PASSWORD_LENGTH);
        return "setup";
    }

    private static String safeSetupError(GatewayException e) {
        return e.code() == ErrorCode.INVALID_ARGUMENT
                ? "Invalid input" + (e.field() == null ? "." : " (" + e.field() + ").") : e.getMessage();
    }

    // ============================================================================================ unlock

    @GetMapping("/unlock")
    String unlockPage(@RequestParam(required = false) String next, Model model) {
        VaultStatus status = vault.status();
        if (status == VaultStatus.UNINITIALIZED) {
            return "redirect:/setup";
        }
        if (status == VaultStatus.UNLOCKED
                && UiModelAdvice.isAdmin(SecurityContextHolder.getContext().getAuthentication())) {
            return "redirect:" + LocalRedirects.safe(next);
        }
        return unlockView(model, next);
    }

    @PostMapping("/unlock")
    String unlock(@RequestParam(defaultValue = "") String masterPassword, @RequestParam(required = false) String next,
                  HttpServletRequest request, HttpServletResponse response, Model model) {
        VaultStatus before = vault.status();
        if (before == VaultStatus.UNINITIALIZED) {
            return "redirect:/setup";
        }
        if (before == VaultStatus.BLOCKED) {
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            return unlockView(model, next);
        }
        String operation = before == VaultStatus.UNLOCKED ? "admin.signin" : "admin.unlock";
        if (masterPassword.isEmpty()) {
            new FormRejected(new UiError("masterPassword", "Enter the master password.")).apply(model, response, "unlock");
            return unlockView(model, next);
        }
        long start = System.nanoTime();
        char[] password = masterPassword.toCharArray();
        try {
            vault.unlock(password);
        } catch (VaultAuthenticationException e) {
            journal.anonymousFailure(operation, ErrorCode.UNAUTHORIZED, e.getMessage(), start);
            new FormRejected(new UiError("masterPassword", e.getMessage() + " " + AdminActions.attemptsText(vault.signInAttemptStatus())),
                    HttpServletResponse.SC_FORBIDDEN).apply(model, response, "unlock");
            return unlockView(model, next);
        } catch (GatewayException e) {
            journal.anonymousFailure(operation, e.code(), e.getMessage(), start);
            new FormRejected(new UiError("masterPassword", e.getMessage()),
                    e.code() == ErrorCode.RATE_LIMITED ? 429 : 400).apply(model, response, "unlock");
            return unlockView(model, next);
        } catch (VaultStateException e) {
            journal.anonymousFailure(operation, ErrorCode.VAULT_LOCKED, e.getMessage(), start);
            if (e.status() == VaultStatus.LOCKED) {
                // still locked: say why
                new FormRejected(new UiError("masterPassword", e.getMessage()),
                        HttpServletResponse.SC_SERVICE_UNAVAILABLE).apply(model, response, "unlock");
            } else {
                response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            }
            return unlockView(model, next);
        } finally {
            Arrays.fill(password, '\0');
        }
        journal.success(operation, null, start);
        sessions.signIn(request, response);
        return "redirect:" + LocalRedirects.safe(next);
    }

    private String unlockView(Model model, String next) {
        VaultStatus status = vault.status();
        model.addAttribute("vaultStatus", status.name());
        model.addAttribute("blocked", status == VaultStatus.BLOCKED);
        model.addAttribute("blockReason", vault.blockReason().map(AuthController::describe).orElse(null));
        model.addAttribute("vaultUnlocked", status == VaultStatus.UNLOCKED);
        model.addAttribute("next", LocalRedirects.isAllowed(next) ? next : null);
        return "unlock";
    }

    static String describe(BlockReason reason) {
        return switch (reason) {
            case VAULT_FILE_MISSING -> "The vault was initialized, but the vault file is missing.";
            case UNSUPPORTED_FORMAT_VERSION -> "The vault file has a format this gateway does not read (for example, "
                    + "it was written by a pre-release build).";
            case MALFORMED_FILE -> "The vault file is malformed.";
            case KDF_PARAMS_OUT_OF_BOUNDS -> "The key-derivation parameters stored in the vault file are out of bounds.";
            case INTEGRITY_FAILURE -> "The vault content failed its integrity check (it was modified or damaged).";
            case UNREADABLE -> "The vault file cannot be read.";
        };
    }

    // ============================================================================================ lock / sign out

    /**
     * Locks the vault: every agent call is refused, running ones are cancelled, every admin session ends. One immediate
     * action, never a confirmation. The batches with a delay that the lock pauses are counted just before it (the store
     * cannot be read once locked) and handed to the unlock page as a flash attribute ({@code pausedBatches}): it is
     * kept only for this browser, so a visitor of the unlock page without it learns nothing about the batches.
     */
    @PostMapping("/lock")
    String lock(HttpServletRequest request, RedirectAttributes flash) {
        long start = System.nanoTime();
        int paused = pausedByLock();
        vault.lock();
        sessions.signOut(request);
        journal.success("admin.lock", null, start);
        if (paused > 0) {
            flash.addFlashAttribute("pausedBatches", paused);
        }
        return "redirect:/unlock?locked";
    }

    /** The batches with a delay that are still being sent ({@link DelayedSending}); 0 when the store cannot be read. */
    private int pausedByLock() {
        BatchStore s = store.getIfAvailable();
        if (s == null) {
            return 0;
        }
        try {
            return DelayedSending.count(s, Instant.now());
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /** Ends this admin session only; the vault stays unlocked and the agent keeps working. */
    @PostMapping("/logout")
    String signOut(HttpServletRequest request) {
        long start = System.nanoTime();
        sessions.signOut(request);
        journal.success("admin.signout", null, start);
        return "redirect:/unlock?signedOut";
    }
}
