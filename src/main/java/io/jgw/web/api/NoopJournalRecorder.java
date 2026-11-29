package io.jgw.web.api;

import io.jgw.core.JournalEntry;
import io.jgw.core.JournalRecorder;

/** Journal that drops every entry; used only until the {@code history} package provides the real recorder. */
public final class NoopJournalRecorder implements JournalRecorder {

    static final NoopJournalRecorder INSTANCE = new NoopJournalRecorder();

    @Override
    public void record(JournalEntry entry) {
        // intentionally empty
    }
}
