package io.jgw.web.ui;

/**
 * A form error shown on the page. {@code message} is safe text (from the vault or the UI itself), rendered
 * escaped. {@code field} names the offending input (form field or vault field name), or {@code null}. {@code text} is
 * the same message, with its one link when it has one (AGENTS.md section 8); the page-level alert renders it.
 */
public record UiError(String field, String message, UiMessage text) {

    public UiError {
        if (text != null && !text.text().equals(message)) {
            throw new IllegalArgumentException("text must be the message");
        }
    }

    public UiError(String field, String message) {
        this(field, message, message == null ? null : UiMessage.plain(message));
    }

    /** An error whose message can carry a link. */
    UiError(String field, UiMessage text) {
        this(field, text.text(), text);
    }

    /** {@code true} if this error belongs to the given field (used by templates to mark inputs invalid). */
    public boolean is(String name) {
        return field != null && field.equals(name);
    }
}
