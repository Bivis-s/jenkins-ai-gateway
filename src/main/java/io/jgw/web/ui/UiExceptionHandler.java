package io.jgw.web.ui;

import io.jgw.batch.BatchStoreUnavailableException;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.vault.VaultAdminService;
import io.jgw.vault.VaultConflictException;
import io.jgw.vault.VaultStateException;
import io.jgw.vault.VaultStatus;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.ModelAndView;

/**
 * Maps vault outcomes that are not form errors (AGENTS.md §2 invariant 2): a stale {@code revision} is HTTP 409 with a
 * "configuration changed, reload" page; RATE_LIMITED is a 429 page; a locked vault ends the admin session and
 * redirects to the unlock (or setup) page. Messages are the vault's safe texts, rendered escaped; never a stack
 * trace.
 */
@ControllerAdvice(basePackageClasses = UiExceptionHandler.class)
public class UiExceptionHandler {

    private final VaultAdminService vault;
    private final AdminSessions sessions;

    public UiExceptionHandler(VaultAdminService vault, AdminSessions sessions) {
        this.vault = vault;
        this.sessions = sessions;
    }

    @ExceptionHandler(VaultConflictException.class)
    ModelAndView conflict(HttpServletRequest request) {
        return page(HttpStatus.CONFLICT, "The configuration changed",
                "The gateway configuration was changed after this form was loaded (for example in another browser "
                        + "tab). Nothing was saved. Reload the page and try again.", backLink(request));
    }

    @ExceptionHandler(VaultStateException.class)
    ModelAndView vaultState(HttpServletRequest request, HttpServletResponse response) {
        return toSignIn(request, response);
    }

    @ExceptionHandler(GatewayException.class)
    ModelAndView gateway(GatewayException e, HttpServletRequest request, HttpServletResponse response) {
        if (e.code() == ErrorCode.VAULT_LOCKED) {
            return toSignIn(request, response);
        }
        if (e.code() == ErrorCode.RATE_LIMITED) {
            return page(HttpStatus.TOO_MANY_REQUESTS, "Too many attempts", e.getMessage(), backLink(request));
        }
        return page(HttpStatus.BAD_REQUEST, "Request not possible", e.getMessage(), backLink(request));
    }

    @ExceptionHandler(BatchStoreUnavailableException.class)
    ModelAndView batchStore(BatchStoreUnavailableException e, HttpServletRequest request) {
        return page(HttpStatus.SERVICE_UNAVAILABLE, "Batch storage unavailable", e.getMessage(), backLink(request));
    }

    @ExceptionHandler({MissingServletRequestParameterException.class, MethodArgumentTypeMismatchException.class})
    ModelAndView badRequest(HttpServletRequest request) {
        return page(HttpStatus.BAD_REQUEST, "Bad request", "The form is incomplete or malformed. Reload the page and try again.",
                backLink(request));
    }

    /**
     * Signs out and goes to the unlock (or setup) page. An htmx request (e.g. a cart dock button) gets
     * {@code HX-Redirect} like in {@link UiAuthenticationEntryPoint}: a 302 would be followed by the browser and the
     * unlock page swapped into a fragment.
     */
    private ModelAndView toSignIn(HttpServletRequest request, HttpServletResponse response) {
        sessions.signOut(request);
        String target = vault.status() == VaultStatus.UNINITIALIZED ? "/setup" : "/unlock";
        if ("true".equals(request.getHeader("HX-Request"))) {
            response.setHeader("HX-Redirect", target);
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return new ModelAndView();
        }
        return new ModelAndView("redirect:" + target);
    }

    static ModelAndView page(HttpStatus status, String title, String message, String back) {
        ModelAndView mav = new ModelAndView("message");
        mav.setStatus(status);
        mav.addObject("status", status.value());
        mav.addObject("title", title);
        mav.addObject("message", message);
        mav.addObject("back", back);
        mav.addObject("fmt", UiFormat.INSTANCE);
        mav.addObject("adminSignedIn", UiModelAdvice.isAdmin(SecurityContextHolder.getContext().getAuthentication()));
        return mav;
    }

    /**
     * The screen the failed request belongs to: the longest known screen that is the path or a prefix of it, e.g.
     * {@code /agent/access} for {@code /agent/access/add}; {@code /} otherwise.
     */
    static String backLink(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String screen = "/";
        if (uri == null) {
            return screen;
        }
        for (String candidate : LocalRedirects.SCREENS) {
            if (candidate.length() > screen.length() && (uri.equals(candidate) || uri.startsWith(candidate + "/"))) {
                screen = candidate;
            }
        }
        return screen;
    }
}
