package io.jgw.web.ui;

import io.jgw.batch.BatchJournal;
import io.jgw.core.ErrorCode;
import io.jgw.core.JournalEntry;
import io.jgw.core.JournalRecorder;
import io.jgw.web.api.NoopJournalRecorder;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Journals admin UI events with source {@link JournalEntry#SOURCE_UI}. Operation names start with
 * {@code admin.} (e.g. {@code admin.unlock}, {@code admin.operation.enable}). The non-secret subject of an event
 * (operation id, rule pattern, token name) is stored in the {@code job} column, which the History screen shows as
 * "Job / subject". Never pass passwords, setup codes, agent tokens or the Jenkins token here. Never throws.
 *
 * <h2>Batch events</h2>
 * Batch events of the admin UI, the job display settings ({@code settings.display}) and journal exports
 * ({@code journal.export}) keep their own names ({@code batch.launch}, ...; decision H4) and come through
 * {@link #record(JournalEntry)} as complete entries built by the {@code batch} package: only the operation names in
 * {@link #BATCH_EVENTS} are accepted, with source {@code ui} (or {@code gateway} for {@code batch.finished}); the
 * records of the continued sends of a batch with a delay ({@link #CONTINUED_EVENTS}, decision H22) carry the source of
 * whoever created the batch: {@code ui}, {@code agent:<token name>} or {@code gateway}. Anything else is dropped and
 * logged. The values of a launch go only into the encrypted details.
 *
 * <h2>Unauthenticated flood bound</h2>
 * Failures on the public setup/unlock pages ({@link #anonymousFailure}) can be produced by any local process
 * without limit (for example RATE_LIMITED refusals). They are written individually only up to
 * {@value #ANONYMOUS_PER_WINDOW} per minute; further ones in that minute are counted and written as one summary
 * entry (operation {@value #SUMMARY_OPERATION}) with the next anonymous failure after the minute ends - the same
 * approach as the agent API's journal for unauthenticated calls. Events of a signed-in administrator are always
 * written individually.
 */
@Component
public class UiJournal implements BatchJournal.Sink {

    /** Operation names of batch events the admin UI may write, by source. */
    static final Map<String, Set<String>> BATCH_EVENTS = Map.of(
            JournalEntry.SOURCE_UI, Set.of("batch.launch", "batch.rerun", "batch.stop", "batch.delete",
                    "batch.download", "template.create", "template.delete", "settings.display", "journal.export"),
            JournalEntry.SOURCE_GATEWAY, Set.of("batch.finished"));

    /**
     * Records of the continued sends of a batch with a delay: written by the gateway on behalf of the batch's creator,
     * accepted with source {@code ui}, {@code gateway} or {@code agent:<token name>}.
     */
    static final Set<String> CONTINUED_EVENTS = Set.of(BatchJournal.RUN_SEND, BatchJournal.RESUME);

    static final int ANONYMOUS_PER_WINDOW = 20;
    static final String SUMMARY_OPERATION = "admin.unauthenticated-summary";
    private static final long WINDOW_MS = Duration.ofMinutes(1).toMillis();
    private static final Logger log = LoggerFactory.getLogger(UiJournal.class);

    private final ObjectProvider<JournalRecorder> recorders;
    private final LongSupplier clockMillis;
    private volatile JournalRecorder resolved;

    // guarded by this
    private long windowStart = Long.MIN_VALUE;
    private int writtenInWindow;
    private long suppressed;
    private ErrorCode suppressedLastStatus;

    @Autowired
    public UiJournal(ObjectProvider<JournalRecorder> recorders) {
        this(recorders, System::currentTimeMillis);
    }

    UiJournal(ObjectProvider<JournalRecorder> recorders, LongSupplier clockMillis) {
        this.recorders = recorders;
        this.clockMillis = clockMillis;
    }

    /** Success of an event that started at {@code startNanos} ({@link System#nanoTime()}). */
    public void success(String operation, String subject, long startNanos) {
        write(operation, subject, null, null, startNanos);
    }

    /**
     * Success of an event that happened at {@code time} without a request (the end of a launch confirmation window on
     * its timer, noticed later).
     */
    public void successAt(String operation, String subject, Instant time) {
        recordEntry(new JournalEntry(time, null, JournalEntry.SOURCE_UI, operation, subject, null, null, 0, null,
                null));
    }

    /** Failure with a safe, secret-free error text. */
    public void failure(String operation, String subject, ErrorCode status, String error, long startNanos) {
        write(operation, subject, status, error, startNanos);
    }

    /** Failure on a public (setup/unlock) page, subject to the flood bound described above. */
    public void anonymousFailure(String operation, ErrorCode status, String error, long startNanos) {
        JournalEntry summary = null;
        boolean writeThis;
        long now = clockMillis.getAsLong();
        synchronized (this) {
            if (windowStart == Long.MIN_VALUE || now - windowStart >= WINDOW_MS) {
                if (suppressed > 0) {
                    summary = new JournalEntry(Instant.ofEpochMilli(now), null, JournalEntry.SOURCE_UI,
                            SUMMARY_OPERATION, null, null, suppressedLastStatus, 0,
                            suppressed + " further failed setup, unlock or sign-in attempts were not journaled "
                                    + "individually (more than " + ANONYMOUS_PER_WINDOW + " per minute).", null);
                    suppressed = 0;
                }
                windowStart = now;
                writtenInWindow = 0;
            }
            writeThis = writtenInWindow < ANONYMOUS_PER_WINDOW;
            if (writeThis) {
                writtenInWindow++;
            } else {
                suppressed++;
                suppressedLastStatus = status;
            }
        }
        if (summary != null) {
            recordEntry(summary);
        }
        if (writeThis) {
            write(operation, null, status, error, startNanos);
        }
    }

    /** Writes a complete batch event (see the class comment); other entries are dropped. Never throws. */
    @Override
    public void record(JournalEntry entry) {
        if (entry == null || !BATCH_EVENTS.getOrDefault(entry.source(), Set.of()).contains(entry.operation())
                && !(CONTINUED_EVENTS.contains(entry.operation()) && continuedSource(entry.source()))) {
            log.warn("A batch journal record with an unexpected operation or source was dropped.");
            return;
        }
        recordEntry(entry);
    }

    private static boolean continuedSource(String source) {
        return JournalEntry.SOURCE_UI.equals(source) || JournalEntry.SOURCE_GATEWAY.equals(source)
                || source != null && source.startsWith(io.jgw.batch.BatchStore.AGENT_SOURCE_PREFIX)
                && source.length() > io.jgw.batch.BatchStore.AGENT_SOURCE_PREFIX.length();
    }

    private void write(String operation, String subject, ErrorCode status, String error, long startNanos) {
        long durationMs = Math.max(0, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
        recordEntry(new JournalEntry(Instant.now(), null, JournalEntry.SOURCE_UI, operation, subject, null, status,
                durationMs, error, null));
    }

    private volatile io.jgw.web.api.JournalSecrets secrets;

    /** What removes gateway secrets from an entry before it is written (decision C29). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void secrets(io.jgw.web.api.JournalSecrets secrets) {
        this.secrets = secrets;
    }

    private void recordEntry(JournalEntry entry) {
        try {
            io.jgw.web.api.JournalSecrets s = secrets;
            recorder().record(s == null ? entry : s.redact(entry));
        } catch (RuntimeException e) {
            log.warn("Could not journal an admin UI event ({})", e.getClass().getSimpleName());
        }
    }

    private JournalRecorder recorder() {
        JournalRecorder r = resolved;
        if (r == null) {
            r = recorders.orderedStream().filter(x -> !(x instanceof NoopJournalRecorder)).findFirst()
                    .orElse(null);
            if (r == null) {
                return entry -> { };
            }
            resolved = r;
        }
        return r;
    }

    /** Clears the flood window (tests). */
    synchronized void resetAnonymousWindow() {
        windowStart = Long.MIN_VALUE;
        writtenInWindow = 0;
        suppressed = 0;
    }
}
