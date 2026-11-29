package io.jgw.vault;

import java.util.Objects;

/**
 * A wrong setup code or master password. Every such failure was counted by the attempt limiter. The message
 * is safe to show and to journal; it never contains the presented secret.
 */
public class VaultAuthenticationException extends RuntimeException {

    /** What was wrong (for the journal: "failed unlock attempt", etc.). */
    public enum Reason {
        WRONG_MASTER_PASSWORD,
        WRONG_SETUP_CODE
    }

    private final Reason reason;

    public VaultAuthenticationException(Reason reason) {
        super(switch (Objects.requireNonNull(reason, "reason")) {
            case WRONG_MASTER_PASSWORD -> "Wrong master password.";
            case WRONG_SETUP_CODE -> "Wrong setup code.";
        });
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
