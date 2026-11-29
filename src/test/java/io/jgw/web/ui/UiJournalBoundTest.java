package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.ErrorCode;
import io.jgw.core.JournalEntry;
import io.jgw.core.JournalRecorder;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/** Flood bound of unauthenticated setup/unlock failures in the journal (decision E11). */
class UiJournalBoundTest {

    private final List<JournalEntry> written = new CopyOnWriteArrayList<>();
    private final AtomicLong now = new AtomicLong(1_000_000);
    private final UiJournal journal = new UiJournal(
            new StaticListableBeanFactory(Map.of("recorder", (JournalRecorder) written::add))
                    .getBeanProvider(JournalRecorder.class), now::get);

    @Test
    void atMostTwentyAnonymousFailuresPerMinuteThenOneSummary() {
        for (int i = 0; i < 500; i++) {
            journal.anonymousFailure("admin.unlock", ErrorCode.UNAUTHORIZED, "Wrong master password.", System.nanoTime());
        }
        assertThat(written).hasSize(UiJournal.ANONYMOUS_PER_WINDOW)
                .allMatch(e -> e.operation().equals("admin.unlock") && e.source().equals(JournalEntry.SOURCE_UI));

        // still within the minute: nothing more
        now.addAndGet(59_000);
        journal.anonymousFailure("admin.setup", ErrorCode.RATE_LIMITED, "Too many attempts.", System.nanoTime());
        assertThat(written).hasSize(UiJournal.ANONYMOUS_PER_WINDOW);

        // next window: the summary of the 481 suppressed failures, then the new failure itself
        now.addAndGet(1_000);
        journal.anonymousFailure("admin.unlock", ErrorCode.UNAUTHORIZED, "Wrong master password.", System.nanoTime());
        assertThat(written).hasSize(UiJournal.ANONYMOUS_PER_WINDOW + 2);
        JournalEntry summary = written.get(UiJournal.ANONYMOUS_PER_WINDOW);
        assertThat(summary.operation()).isEqualTo(UiJournal.SUMMARY_OPERATION);
        assertThat(summary.error()).startsWith("481 further failed setup, unlock or sign-in attempts");
        assertThat(summary.status()).isEqualTo(ErrorCode.RATE_LIMITED);
        assertThat(written.get(UiJournal.ANONYMOUS_PER_WINDOW + 1).operation()).isEqualTo("admin.unlock");

        // a quiet window produces no summary
        now.addAndGet(120_000);
        journal.anonymousFailure("admin.unlock", ErrorCode.UNAUTHORIZED, "Wrong master password.", System.nanoTime());
        assertThat(written).hasSize(UiJournal.ANONYMOUS_PER_WINDOW + 3);
        assertThat(written).filteredOn(e -> e.operation().equals(UiJournal.SUMMARY_OPERATION)).hasSize(1);
    }

    @Test
    void eventsOfTheSignedInAdministratorAreNeverBounded() {
        for (int i = 0; i < 200; i++) {
            journal.anonymousFailure("admin.unlock", ErrorCode.UNAUTHORIZED, "Wrong master password.", System.nanoTime());
        }
        for (int i = 0; i < 100; i++) {
            journal.failure("admin.rule.delete", "x/**", ErrorCode.UNAUTHORIZED, "Wrong master password.", System.nanoTime());
            journal.success("admin.rule.add", "x/**", System.nanoTime());
        }
        assertThat(written).hasSize(UiJournal.ANONYMOUS_PER_WINDOW + 200);
    }

    @Test
    void aFailingRecorderNeverBreaksTheCaller() {
        UiJournal broken = new UiJournal(new StaticListableBeanFactory(Map.of("recorder", (JournalRecorder) e -> {
            throw new IllegalStateException("disk full");
        })).getBeanProvider(JournalRecorder.class), now::get);
        broken.anonymousFailure("admin.unlock", ErrorCode.UNAUTHORIZED, "x", System.nanoTime());
        broken.success("admin.lock", null, System.nanoTime());
    }
}
