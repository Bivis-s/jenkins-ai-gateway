package io.jgw.web.ui;

import io.jgw.batch.Confirmation;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewaySettings;
import io.jgw.vault.VaultAdminService;
import io.jgw.vault.VaultAuthenticationException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Confirmation of launches in the admin UI (decision H5): the master password, or an active launch confirmation
 * window of the same admin session ({@link AdminSessions}). A correct password opens the window for
 * {@link GatewaySettings#launchConfirmWindowMinutes()} minutes (0: no window, the password is needed every time).
 * Only routes that launch or stop builds use this; changes of the policy, the vault settings, tokens and the password
 * always need the password ({@link AdminActions}).
 */
@Component
public class LaunchConfirmation {

    static final String PASSWORD_REQUIRED = "Enter the master password to confirm the launch.";

    private final VaultAdminService vault;
    private final AdminSessions sessions;
    private final UiJournal journal;

    public LaunchConfirmation(VaultAdminService vault, AdminSessions sessions, UiJournal journal) {
        this.vault = vault;
        this.sessions = sessions;
        this.journal = journal;
    }

    /**
     * Confirms a launch.
     *
     * @param masterPassword the password typed in the form, or empty
     * @param operation      journal operation of the action (for a wrong password)
     * @return {@link Confirmation#WINDOW} when no password was typed and the window is active; otherwise
     *         {@link Confirmation#PASSWORD} after the vault accepted the password
     * @throws FormRejected  400 when no password was typed and no window is active, 403 for a wrong password
     */
    public Confirmation confirm(HttpServletRequest request, String masterPassword, String operation) {
        return confirm(request, masterPassword, operation, PASSWORD_REQUIRED);
    }

    /** {@link #confirm(HttpServletRequest, String, String)} with the text shown when no password was typed. */
    public Confirmation confirm(HttpServletRequest request, String masterPassword, String operation,
                                String passwordRequired) {
        long start = System.nanoTime();
        HttpSession session = request.getSession(false);
        if (masterPassword == null || masterPassword.isEmpty()) {
            if (sessions.launchWindowLeft(session).isPresent()) {
                return Confirmation.WINDOW;
            }
            throw new FormRejected(new UiError("masterPassword", passwordRequired));
        }
        char[] password = masterPassword.toCharArray();
        try {
            vault.verifyMasterPassword(password);
        } catch (VaultAuthenticationException e) {
            journal.failure(operation, null, ErrorCode.UNAUTHORIZED, e.getMessage(), start);
            throw new FormRejected(new UiError("masterPassword", e.getMessage() + " "
                    + AdminActions.attemptsText(vault.reentryAttemptStatus())), HttpServletResponse.SC_FORBIDDEN);
        } finally {
            Arrays.fill(password, '\0');
        }
        int minutes = windowMinutes();
        if (minutes > 0 && sessions.openLaunchWindow(session, Duration.ofMinutes(minutes))) {
            String until = sessions.launchWindowLeft(session)
                    .map(left -> ", until " + DateTimeFormatter.ISO_INSTANT.format(
                            Instant.now().plus(left).truncatedTo(ChronoUnit.SECONDS))).orElse("");
            journal.success(AdminSessions.WINDOW_OPERATION, "opened for " + minutes + " min" + until, start);
        }
        return Confirmation.PASSWORD;
    }

    /** Whole minutes left in the window of this request's session (rounded up), or empty. */
    public Optional<Long> minutesLeft(HttpServletRequest request) {
        return sessions.launchWindowLeft(request.getSession(false))
                .map(d -> (d.toMillis() + 59_999) / 60_000);
    }

    private int windowMinutes() {
        try {
            GatewaySettings s = vault.view().settings();
            return s == null ? 0 : s.launchConfirmWindowMinutes();
        } catch (RuntimeException e) {
            return 0; // no settings readable: no window (fail closed)
        }
    }
}
