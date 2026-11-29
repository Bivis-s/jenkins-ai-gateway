package io.jgw.core;

/**
 * Administrator settings stored in the vault next to the policy and changed only with the master password. They
 * grant the agent nothing; they live in the vault so that a stolen admin session cannot change them (for example
 * shorten the journal retention to erase the audit trail).
 *
 * @param journalRetention           how long journal entries are kept (default {@link JournalRetention#FOREVER})
 * @param journalMaxBytes            journal size cap on disk (default 1 GiB, 100 MiB..10 GiB)
 * @param launchConfirmWindowMinutes how long one master password entry confirms further batch launches, reruns
 *                                   and stops in the admin UI (default 10, 0..30; 0 = the password every time)
 */
public record GatewaySettings(JournalRetention journalRetention, long journalMaxBytes, int launchConfirmWindowMinutes) {

    public static final long DEFAULT_JOURNAL_MAX_BYTES = Limits.GIB, MIN_JOURNAL_MAX_BYTES = 100L * Limits.MIB,
            MAX_JOURNAL_MAX_BYTES = 10 * Limits.GIB;
    public static final int DEFAULT_LAUNCH_CONFIRM_WINDOW_MINUTES = 10, MIN_LAUNCH_CONFIRM_WINDOW_MINUTES = 0,
            MAX_LAUNCH_CONFIRM_WINDOW_MINUTES = 30;

    /**
     * @throws GatewayException {@link ErrorCode#INVALID_ARGUMENT}, field = component name, if missing or out of bounds
     */
    public GatewaySettings {
        if (journalRetention == null) {
            throw GatewayException.invalidArgument("journalRetention", "journalRetention is required.");
        }
        check("journalMaxBytes", journalMaxBytes, MIN_JOURNAL_MAX_BYTES, MAX_JOURNAL_MAX_BYTES);
        check("launchConfirmWindowMinutes", launchConfirmWindowMinutes, MIN_LAUNCH_CONFIRM_WINDOW_MINUTES,
                MAX_LAUNCH_CONFIRM_WINDOW_MINUTES);
    }

    public static GatewaySettings defaults() {
        return new GatewaySettings(JournalRetention.FOREVER, DEFAULT_JOURNAL_MAX_BYTES,
                DEFAULT_LAUNCH_CONFIRM_WINDOW_MINUTES);
    }

    public GatewaySettings withLaunchConfirmWindowMinutes(int minutes) {
        return new GatewaySettings(journalRetention, journalMaxBytes, minutes);
    }

    /** These settings with another journal retention and size cap (bounds checked). */
    public GatewaySettings withJournal(JournalRetention retention, long maxBytes) {
        return new GatewaySettings(retention, maxBytes, launchConfirmWindowMinutes);
    }

    private static void check(String field, long value, long min, long max) {
        if (value < min || value > max) {
            throw GatewayException.invalidArgument(field, field + " must be between " + min + " and " + max + ".");
        }
    }
}
