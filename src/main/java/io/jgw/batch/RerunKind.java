package io.jgw.batch;

import java.util.Locale;

/** How a batch was created from an earlier one: every run, the failed runs, one run, or every run with changes. */
public enum RerunKind {
    ALL, FAILED, RUN, CHANGES;

    /** Stored text, e.g. {@code failed}. */
    public String label() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** @throws IllegalArgumentException for anything but a {@link #label()} */
    public static RerunKind ofLabel(String label) {
        for (RerunKind k : values()) {
            if (k.label().equals(label)) {
                return k;
            }
        }
        throw new IllegalArgumentException("unknown rerun kind");
    }
}
