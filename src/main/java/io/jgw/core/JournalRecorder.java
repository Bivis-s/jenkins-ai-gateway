package io.jgw.core;

/**
 * Port: writes journal records. Implemented by {@code history} (SQLite); called by {@code web} for every agent
 * request (success or denial) and admin event.
 *
 * <p>Contract: must not throw and must not block the request noticeably (implementations may buffer and
 * write asynchronously). Failures are logged without record contents. Retention (the administrator's setting in
 * {@link GatewaySettings}) is the implementation's job.
 */
public interface JournalRecorder {

    void record(JournalEntry entry);
}
