package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.batch.BatchJournal;
import io.jgw.core.JournalEntry;
import io.jgw.core.JournalRecorder;
import io.jgw.history.JournalImportance;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/**
 * The table of batch and journal events: each event has one fixed name, its importance for eviction at the size cap
 * (decision E11), and the sources that may write it. The UI sink accepts exactly these events from exactly these
 * sources and drops everything else, so a page view, a poll or a misnamed event never reaches the journal through it.
 * The behaviour of each event (one record per decision, its details) is tested where it is written; see
 * {@code docs/user-guide.md} for the table in prose.
 */
class JournalEventsAuditTest {

    /** One row of the table: name, important, sources that write it through the UI sink (empty = agent API only). */
    private record Event(String name, boolean important, Set<String> uiSinkSources) {
    }

    private static final String UI = JournalEntry.SOURCE_UI;
    private static final String GATEWAY = JournalEntry.SOURCE_GATEWAY;

    private static final List<Event> TABLE = List.of(
            new Event(BatchJournal.LAUNCH, true, Set.of(UI)),
            // a draft is saved only for the agent: its event is part of the batches.create record
            new Event(BatchJournal.DRAFT, true, Set.of()),
            new Event(BatchJournal.RERUN, true, Set.of(UI)),
            new Event(BatchJournal.STOP, true, Set.of(UI)),
            new Event(BatchJournal.FINISHED, false, Set.of(GATEWAY)),
            // the continued sends of a batch with a delay: written for whoever created the batch (decision H22)
            new Event(BatchJournal.RUN_SEND, true, Set.of(UI, GATEWAY, "agent:ci-agent")),
            new Event(BatchJournal.RESUME, true, Set.of(UI, GATEWAY, "agent:ci-agent")),
            new Event(BatchJournal.DOWNLOAD, false, Set.of(UI)),
            new Event(BatchJournal.DELETE, true, Set.of(UI)),
            new Event(BatchJournal.TEMPLATE_CREATE, false, Set.of(UI)),
            new Event(BatchJournal.TEMPLATE_DELETE, false, Set.of(UI)),
            new Event(BatchJournal.SETTINGS_DISPLAY, false, Set.of(UI)),
            new Event(HistoryController.EXPORT_OPERATION, false, Set.of(UI)));

    private static final List<String> SOURCES = List.of(UI, GATEWAY, JournalEntry.SOURCE_ANONYMOUS,
            "agent:ci-agent");

    private final List<JournalEntry> written = new CopyOnWriteArrayList<>();
    private final UiJournal journal = new UiJournal(
            new StaticListableBeanFactory(Map.of("recorder", (JournalRecorder) written::add))
                    .getBeanProvider(JournalRecorder.class));

    @Test
    void eventNamesAreFixed() {
        assertThat(TABLE).extracting(Event::name).containsExactly("batch.launch", "batch.draft", "batch.rerun",
                "batch.stop", "batch.finished", "batch.run.send", "batch.resume", "batch.download", "batch.delete", "template.create",
                "template.delete", "settings.display", "journal.export");
        assertThat(TABLE).extracting(Event::name).doesNotHaveDuplicates()
                .noneMatch(n -> n.startsWith(JournalImportance.ADMIN_PREFIX));
    }

    @Test
    void importanceFollowsTheTable() {
        for (Event e : TABLE) {
            assertThat(JournalImportance.isImportant(e.name())).as(e.name()).isEqualTo(e.important());
        }
        // the agent operations that create or change batches are important too; the launch window is an admin event
        assertThat(JournalImportance.isImportant("batches.create")).isTrue();
        assertThat(JournalImportance.isImportant("batches.rerun")).isTrue();
        assertThat(JournalImportance.isImportant("batches.stop")).isTrue();
        assertThat(JournalImportance.isImportant(AdminSessions.WINDOW_OPERATION)).isTrue();
        assertThat(JournalImportance.isImportant(JournalSettingsController.OPERATION)).isTrue();
    }

    @Test
    void theUiSinkWhitelistIsExactlyTheTable() {
        Map<String, Set<String>> expected = TABLE.stream()
                .filter(e -> !UiJournal.CONTINUED_EVENTS.contains(e.name()))
                .flatMap(e -> e.uiSinkSources().stream().map(s -> Map.entry(s, e.name())))
                .collect(Collectors.groupingBy(Map.Entry::getKey,
                        Collectors.mapping(Map.Entry::getValue, Collectors.toCollection(TreeSet::new))));
        Map<String, Set<String>> actual = UiJournal.BATCH_EVENTS.entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, en -> new TreeSet<>(en.getValue())));
        assertThat(actual).isEqualTo(expected);
        assertThat(UiJournal.CONTINUED_EVENTS).containsExactlyInAnyOrder(BatchJournal.RUN_SEND, BatchJournal.RESUME);
    }

    /** The continued sends take any agent source, never an anonymous or empty one. */
    @Test
    void continuedSendsAcceptOnlyTheCreatorsSources() {
        for (String op : List.of(BatchJournal.RUN_SEND, BatchJournal.RESUME)) {
            for (String source : List.of("agent:other", "agent:x")) {
                written.clear();
                journal.record(new JournalEntry(Instant.now(), null, source, op, null, null, null, 1, null, null, 7L));
                assertThat(written).as(op + " from " + source).hasSize(1);
            }
            for (String source : List.of("agent:", JournalEntry.SOURCE_ANONYMOUS, "Agent:x", "uix", "")) {
                written.clear();
                journal.record(new JournalEntry(Instant.now(), null, source, op, null, null, null, 1, null, null, 7L));
                assertThat(written).as(op + " from " + source).isEmpty();
            }
        }
    }

    @Test
    void theUiSinkWritesEachTableEventOnceAndOnlyFromItsSources() {
        for (Event e : TABLE) {
            for (String source : SOURCES) {
                written.clear();
                journal.record(new JournalEntry(Instant.now(), null, source, e.name(), null, null, null, 1, null,
                        null, 7L));
                boolean allowed = e.uiSinkSources().contains(source);
                assertThat(written).as(e.name() + " from " + source).hasSize(allowed ? 1 : 0);
            }
        }
    }

    @Test
    void theUiSinkDropsEverythingElse() {
        for (String op : List.of("admin.settings.display", "history.view", "batch.poll", "batch.page",
                "builds.trigger", "admin.unlock", "Batch.launch", "batch.launch ", "")) {
            for (String source : SOURCES) {
                journal.record(new JournalEntry(Instant.now(), null, source, op, null, null, null, 1, null, null,
                        null));
            }
        }
        journal.record(null);
        assertThat(written).isEmpty();
    }
}
