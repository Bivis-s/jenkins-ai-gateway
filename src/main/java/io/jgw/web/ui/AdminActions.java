package io.jgw.web.ui;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.vault.AttemptStatus;
import io.jgw.vault.VaultAdminService;
import io.jgw.vault.VaultAuthenticationException;
import io.jgw.vault.VaultConflictException;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Arrays;
import org.springframework.stereotype.Component;

/**
 * Runs one master-password-protected policy change against {@link VaultAdminService} and journals it. The
 * vault itself re-verifies the password and the revision; this class only converts the password to a
 * {@code char[]} (wiped afterwards), journals the outcome without secrets and maps form-level failures:
 *
 * <ul>
 *   <li>missing password (vault not called), wrong password, {@code INVALID_ARGUMENT}: {@link FormRejected} -
 *       the controller re-renders the form with the error;</li>
 *   <li>{@link VaultConflictException} (stale {@code revision}), {@code RATE_LIMITED}, {@code VAULT_LOCKED}:
 *       re-thrown and mapped by {@link UiExceptionHandler} (409 page, 429 page, redirect to unlock).</li>
 * </ul>
 */
@Component
public class AdminActions {

    /** A vault call that takes the master password. */
    @FunctionalInterface
    public interface PasswordAction<T> {
        T apply(char[] masterPassword);
    }

    private final VaultAdminService vault;
    private final UiJournal journal;

    public AdminActions(VaultAdminService vault, UiJournal journal) {
        this.vault = vault;
        this.journal = journal;
    }

    /**
     * @param operation      journal operation name, e.g. {@code admin.rule.add}
     * @param subject        non-secret subject (operation id, rule pattern, token name) or {@code null}
     * @param masterPassword the master password from the same form
     */
    public <T> T policyChange(String operation, String subject, String masterPassword, PasswordAction<T> action) {
        long start = System.nanoTime();
        if (masterPassword == null || masterPassword.isEmpty()) {
            throw new FormRejected(new UiError("masterPassword", "Enter the master password to confirm this change."));
        }
        char[] password = masterPassword.toCharArray();
        try {
            T result = action.apply(password);
            journal.success(operation, subject, start);
            return result;
        } catch (VaultAuthenticationException e) {
            journal.failure(operation, subject, ErrorCode.UNAUTHORIZED, e.getMessage(), start);
            throw new FormRejected(new UiError("masterPassword", e.getMessage() + " " + attemptsText(vault.reentryAttemptStatus())),
                    HttpServletResponse.SC_FORBIDDEN);
        } catch (VaultConflictException e) {
            journal.failure(operation, subject, ErrorCode.INVALID_ARGUMENT,
                    "Stale form: the configuration was changed meanwhile.", start);
            throw e;
        } catch (GatewayException e) {
            if (e.code() == ErrorCode.INVALID_ARGUMENT) {
                journal.failure(operation, subject, e.code(),
                        "Invalid input" + (e.field() == null ? "." : " (" + e.field() + ")."), start);
                throw new FormRejected(new UiError(e.field(), e.getMessage()));
            }
            journal.failure(operation, subject, e.code(), e.getMessage(), start);
            throw e;
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    /** "Attempts in the last minute: 3 of 10." plus the wait time when the limit is reached. */
    static String attemptsText(AttemptStatus s) {
        String text = "Password attempts in the last minute: " + s.attemptsInWindow() + " of " + s.maxAttempts() + ".";
        if (s.limited()) {
            text += " Further attempts are blocked for " + Math.max(1, s.retryAfter().toSeconds()) + " s.";
        }
        return text;
    }
}
