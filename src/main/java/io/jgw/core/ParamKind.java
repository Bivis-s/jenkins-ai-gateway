package io.jgw.core;

import java.util.Locale;

/** Type of a Jenkins job parameter as the gateway classifies it. */
public enum ParamKind {
    STRING, TEXT, BOOLEAN, CHOICE, PASSWORD, CREDENTIALS, FILE, OTHER;

    /** Whether the gateway can send a value of this type when it launches a build. */
    public boolean supported() {
        return switch (this) {
            case STRING, TEXT, BOOLEAN, CHOICE -> true;
            default -> false;
        };
    }

    /** The lower-case name shown to the agent and the administrator, e.g. {@code string}. */
    public String label() {
        return name().toLowerCase(Locale.ROOT);
    }

    /**
     * Inverse of {@link #label()}.
     *
     * @throws IllegalArgumentException for anything else
     */
    public static ParamKind ofLabel(String label) {
        for (ParamKind k : values()) {
            if (k.label().equals(label)) {
                return k;
            }
        }
        throw new IllegalArgumentException("unknown parameter type");
    }
}
