package io.jgw.batch;

/** How the administrator confirmed a launch from the admin UI (decision H5); stored and journaled as its label. */
public enum Confirmation {
    /** The master password was typed for this launch. */
    PASSWORD("password"),
    /** The launch confirmation window opened by an earlier password entry was active. */
    WINDOW("window");

    private final String label;

    Confirmation(String label) {
        this.label = label;
    }

    /** {@code password} or {@code window}. */
    public String label() {
        return label;
    }
}
