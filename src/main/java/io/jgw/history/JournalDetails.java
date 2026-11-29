package io.jgw.history;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Decrypted details of one journal row (trigger parameters and queue id, or the JSON document of a batch event), or
 * why they are not available. {@link #parameters()} is empty and {@link #queueId()} and {@link #document()}
 * {@code null} unless {@link #status()} is {@link Status#AVAILABLE}. {@link #toString()} never prints values.
 */
public record JournalDetails(Status status, Map<String, String> parameters, Long queueId, String document) {

    public enum Status {
        /** Decrypted and authenticated. */
        AVAILABLE,
        /** The row has no details. */
        NONE,
        /** The event had details but they were not stored because the vault was locked at the time. */
        NOT_STORED_VAULT_LOCKED,
        /** The vault is locked now; unlock it to see the details. */
        VAULT_LOCKED,
        /**
         * The details failed authentication (tampered or swapped blob, wrong key, unknown format, edited row).
         * Shown as "unreadable"; never an exception.
         */
        UNREADABLE,
        /**
         * The details are in the format of a pre-release build, which this version does not read (decision E21). Shown
         * as unavailable; not a failed authentication.
         */
        UNSUPPORTED_FORMAT,
        /** No row with that id. */
        NOT_FOUND,
        /** The journal itself is unavailable (see {@link JournalQueryService#availability()}). */
        JOURNAL_UNAVAILABLE
    }

    public JournalDetails {
        parameters = parameters == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(parameters));
    }

    /** Details without a document. */
    public JournalDetails(Status status, Map<String, String> parameters, Long queueId) {
        this(status, parameters, queueId, null);
    }

    static JournalDetails of(Status status) {
        return new JournalDetails(status, Map.of(), null, null);
    }

    public boolean available() {
        return status == Status.AVAILABLE;
    }

    /** The parameters (sorted by name) if {@link #available()}, otherwise empty. */
    public Optional<Map<String, String>> parametersIfAvailable() {
        return available() ? Optional.of(parameters) : Optional.empty();
    }

    @Override
    public String toString() {
        return "JournalDetails[" + status + ", " + parameters.size() + " parameters, queueId="
                + (queueId == null ? "none" : "set") + ", document=" + (document == null ? "none" : "set") + "]";
    }
}
