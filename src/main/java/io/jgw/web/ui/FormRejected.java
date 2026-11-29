package io.jgw.web.ui;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.ui.Model;

/**
 * A form submission the controller re-renders with {@link #error()}: missing or wrong master password (403),
 * invalid input (400). Nothing was changed.
 */
public final class FormRejected extends RuntimeException {

    private final transient UiError error;
    private final int status;

    public FormRejected(UiError error) {
        this(error, HttpServletResponse.SC_BAD_REQUEST);
    }

    public FormRejected(UiError error, int status) {
        super(error.message(), null, false, false);
        this.error = error;
        this.status = status;
    }

    public UiError error() {
        return error;
    }

    public int status() {
        return status;
    }

    /** Puts the error into the model as {@code error} (and {@code errorForm}) and sets the response status. */
    void apply(Model model, HttpServletResponse response, String form) {
        response.setStatus(status);
        model.addAttribute("error", error);
        model.addAttribute("errorForm", form);
    }
}
