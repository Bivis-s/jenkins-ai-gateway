package io.jgw.history;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.JournalKeyProvider;
import io.jgw.core.JournalRecorder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

/** The real Spring wiring: data dir from {@code gateway.data-dir}, key provider optional, clean shutdown. */
class JournalSpringWiringTest {

    @TempDir
    Path dir;

    @Test
    void wiredWithKeyProviderAndClosedWithContext() {
        SqliteJournal journal;
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.getEnvironment().getPropertySources()
                    .addFirst(new MapPropertySource("test", Map.of("gateway.data-dir", dir.toString())));
            ctx.registerBean(JournalKeyProvider.class, () -> () -> Optional.of(JournalTestSupport.newKey()));
            ctx.register(SqliteJournal.class);
            ctx.refresh();
            JournalRecorder recorder = ctx.getBean(JournalRecorder.class);
            JournalQueryService query = ctx.getBean(JournalQueryService.class);
            assertThat(recorder).isSameAs(query);
            journal = (SqliteJournal) recorder;
            recorder.record(JournalTestSupport.entry(JournalTestSupport.NOW, "rq", "ui", "jobs.list", null, null,
                    null));
            assertThat(journal.flush(Duration.ofSeconds(30))).isTrue();
            assertThat(query.search(null, 10, 0).rows()).hasSize(1);
        }
        assertThat(journal.availability()).isEqualTo(JournalAvailability.UNAVAILABLE);
        assertThat(Files.exists(dir.resolve("journal.db"))).isTrue();
    }

    @Test
    void worksWithoutAnyKeyProvider() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.getEnvironment().getPropertySources()
                    .addFirst(new MapPropertySource("test", Map.of("gateway.data-dir", dir.toString())));
            ctx.register(SqliteJournal.class);
            ctx.refresh();
            SqliteJournal j = ctx.getBean(SqliteJournal.class);
            j.record(JournalTestSupport.trigger(JournalTestSupport.NOW, "rq", "job", Map.of("P", "v"), 1L));
            assertThat(j.flush(Duration.ofSeconds(30))).isTrue();
            assertThat(j.search(null, 10, 0).rows().getFirst().details())
                    .isEqualTo(JournalRow.DetailsState.NOT_STORED_VAULT_LOCKED);
        }
    }
}
