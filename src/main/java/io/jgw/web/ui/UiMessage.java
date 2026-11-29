package io.jgw.web.ui;

import java.io.Serial;
import java.io.Serializable;
import java.util.Objects;

/**
 * A plain-text UI message with at most one linked part (AGENTS.md section 8): {@code link} is the cause, a part of
 * {@code text}, and {@code href} the local page and anchor that resolves it. The link is a separate structured value,
 * never HTML: templates render it with {@code fragments/layout :: message(m)} as text, link and text ({@code th:text},
 * {@code th:href}). {@code href} is always a constant of the gateway's own UI, never taken from Jenkins or a request.
 * Serializable because it can travel as a flash attribute.
 *
 * @param text the whole message as plain text (also {@link #toString()})
 * @param link the linked part of {@code text}, or {@code null} for a message without a link
 * @param href the local target of the link ({@code /path#id}), {@code null} exactly when {@code link} is
 */
public record UiMessage(String text, String link, String href) implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    public UiMessage {
        Objects.requireNonNull(text, "text");
        if ((link == null) != (href == null)) {
            throw new IllegalArgumentException("link and href come together");
        }
        if (link != null && (link.isEmpty() || !text.contains(link))) {
            throw new IllegalArgumentException("the link must be a part of the text");
        }
        if (href != null && (!href.startsWith("/") || href.startsWith("//"))) {
            throw new IllegalArgumentException("only a local page can be linked");
        }
    }

    /** A message without a link. */
    static UiMessage plain(String text) {
        return new UiMessage(text, null, null);
    }

    /** A message whose part {@code link} links to {@code href}. */
    static UiMessage linked(String text, String link, String href) {
        return new UiMessage(text, link, href);
    }

    /** {@code text} itself for a message, a plain message of its text for anything else ({@code null} stays null). */
    static UiMessage of(Object message) {
        return message == null ? null : message instanceof UiMessage m ? m : plain(message.toString());
    }

    /** The same message with {@code prefix} in front of its text, e.g. "Not added: ". */
    UiMessage prefixed(String prefix) {
        return new UiMessage(prefix + text, link, href);
    }

    /**
     * The value for a model or flash attribute: the plain text when there is no link (as every other message), the
     * message itself otherwise; {@code fragments/layout :: message(m)} renders both.
     */
    Object value() {
        return link == null ? text : this;
    }

    /** The text before the link (all of it without a link). */
    public String before() {
        return link == null ? text : text.substring(0, text.indexOf(link));
    }

    /** The text after the link (empty without a link). */
    public String after() {
        return link == null ? "" : text.substring(text.indexOf(link) + link.length());
    }

    @Override
    public String toString() {
        return text;
    }
}
