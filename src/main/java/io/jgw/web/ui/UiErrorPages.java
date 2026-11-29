package io.jgw.web.ui;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.ModelAndView;

/**
 * HTML error pages for UI paths (everything outside {@code /api/**}), used by the container error dispatch
 * ({@code ApiErrorController}). Fixed, generic texts only: no exception message, stack trace or path echo.
 */
@Component
public class UiErrorPages {

    /** The page for a container error status on a UI path. */
    public ModelAndView page(int status) {
        HttpStatus s = HttpStatus.resolve(status);
        if (s == null || !s.isError()) {
            s = HttpStatus.INTERNAL_SERVER_ERROR;
        }
        String title;
        String message;
        switch (s) {
            case NOT_FOUND -> {
                title = "Not found";
                message = "This page does not exist.";
            }
            case FORBIDDEN -> {
                title = "Request refused";
                message = "The request was refused: the form has expired or was not sent from this gateway UI "
                        + "(missing or invalid CSRF token). Reload the page and try again.";
            }
            case METHOD_NOT_ALLOWED -> {
                title = "Method not allowed";
                message = "This request method is not supported here.";
            }
            case PAYLOAD_TOO_LARGE -> {
                title = "Request too large";
                message = "The submitted form is too large.";
            }
            default -> {
                if (s.is4xxClientError()) {
                    title = "Bad request";
                    message = "The request is malformed or not supported.";
                } else {
                    title = "Internal error";
                    message = "The gateway could not process this request.";
                }
            }
        }
        return UiExceptionHandler.page(s, title, message, "/");
    }
}
