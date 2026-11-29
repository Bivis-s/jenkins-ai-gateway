package io.jgw.vault;

import java.time.Instant;
import java.util.Objects;

/**
 * Result of the last "Test connection" run from the admin UI. Not policy: recording it needs no master
 * password and does not change the vault revision.
 *
 * @param checkedAt when the check ran
 * @param ok        whether Jenkins accepted the credentials
 * @param message   short, safe status text (control characters removed, at most {@value #MAX_MESSAGE_LENGTH}
 *                  chars). Must not contain secrets; the vault additionally withholds a message that contains
 *                  the Jenkins or an agent token.
 */
public record ConnectionCheck(Instant checkedAt, boolean ok, String message) {

    public static final int MAX_MESSAGE_LENGTH = 300;

    public ConnectionCheck {
        Objects.requireNonNull(checkedAt, "checkedAt");
        message = sanitize(message);
    }

    private static String sanitize(String message) {
        if (message == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(message.length(), MAX_MESSAGE_LENGTH));
        message.codePoints().filter(cp -> !Character.isISOControl(cp))
                .forEach(cp -> {
                    if (sb.length() < MAX_MESSAGE_LENGTH) {
                        sb.appendCodePoint(cp);
                    }
                });
        return sb.length() > MAX_MESSAGE_LENGTH ? sb.substring(0, MAX_MESSAGE_LENGTH) : sb.toString();
    }
}
