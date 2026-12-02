package io.jgw.web.api;

import io.jgw.core.ErrorCode;
import io.jgw.core.JournalEntry;
import io.jgw.core.JournalRecorder;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Writes one {@link JournalEntry} per agent API call: successes and every refusal. Never throws: a
 * failing {@link JournalRecorder} is logged (without entry contents) and the request continues.
 *
 * <h2>Flood bounds</h2>
 * Nobody - not even an authenticated agent - may flood the journal with rows that push older audit rows out of
 * retention. Calls are counted in fixed one-minute windows per <i>flood key</i>; within a window the first calls are
 * written individually, further ones are only counted and written as <b>one summary entry</b> (with the count) at
 * the next call of the same key after the window ended:
 * <ul>
 *   <li>unauthenticated refusals (missing/invalid token, firewall rejections, calls while the vault is locked):
 *       {@value #ANONYMOUS_PER_WINDOW} per minute, summary operation {@value #SUMMARY_OPERATION} - the same bound
 *       as the failed-token limiter;</li>
 *   <li>per agent token, refusals: {@value #AGENT_REFUSALS_PER_WINDOW} per minute;</li>
 *   <li>per agent token, successful calls (reads, help, status): {@value #AGENT_SUCCESSES_PER_WINDOW} per minute;
 *       both with summary operation {@value #AGENT_SUMMARY_OPERATION};</li>
 *   <li><b>never bounded</b>: {@link Outcome#important() important} outcomes - every {@code builds.trigger} /
 *       {@code builds.stop} that passed the allowlist check (whatever happened next) and every response withheld by
 *       the secret scanner. They are always journaled individually and never summarised.</li>
 * </ul>
 * Per-token state is in memory and bounded to {@value #MAX_TRACKED_KEYS} keys (the least recently used key is
 * flushed as a summary when evicted). Retention of journal rows is the journal's own business ({@code history}).
 */
public final class ApiJournal {

    static final int ANONYMOUS_PER_WINDOW = FailedAuthLimiter.MAX_FAILURES;
    static final int AGENT_REFUSALS_PER_WINDOW = 60;
    static final int AGENT_SUCCESSES_PER_WINDOW = 120;
    static final String SUMMARY_OPERATION = "api.unauthenticated-summary";
    static final String AGENT_SUMMARY_OPERATION = "api.agent-summary";
    static final int MAX_TRACKED_KEYS = 256;
    /** Raw (unvalidated) job values of early refusals are cut to this length. */
    static final int MAX_RAW_JOB_CHARS = 128;
    private static final Logger log = LoggerFactory.getLogger(ApiJournal.class);
    private static final long WINDOW_MS = Duration.ofMinutes(1).toMillis();
    private static final int MAX_JOB_CHARS = 1024;

    private final Supplier<JournalRecorder> recorder;
    private final LongSupplier clockMillis;
    private final Window anonymousWindow = new Window(JournalEntry.SOURCE_ANONYMOUS, SUMMARY_OPERATION,
            ANONYMOUS_PER_WINDOW, "unauthenticated API calls were refused");
    private final Map<String, Window> agentWindows = new LinkedHashMap<>(16, 0.75f, true);

    public ApiJournal(Supplier<JournalRecorder> recorder) {
        this(recorder, System::currentTimeMillis);
    }

    ApiJournal(Supplier<JournalRecorder> recorder, LongSupplier clockMillis) {
        this.recorder = recorder;
        this.clockMillis = clockMillis;
    }

    /**
     * Outcome of one call.
     *
     * @param important {@code true} for outcomes that are always journaled individually (see the class doc)
     * @param batch     number of the batch the call worked on, or {@code null}
     */
    public record Outcome(String operation, String job, String build, ErrorCode status, String error,
                          JournalEntry.Sensitive sensitive, boolean important, Long batch) {

        public Outcome(String operation, String job, String build, ErrorCode status, String error,
                       JournalEntry.Sensitive sensitive, boolean important) {
            this(operation, job, build, status, error, sensitive, important, null);
        }

        public Outcome(String operation, String job, String build, ErrorCode status, String error,
                       JournalEntry.Sensitive sensitive) {
            this(operation, job, build, status, error, sensitive, false);
        }
    }

    /** Fixed-window counter of one flood key. Guarded by the {@link ApiJournal} monitor. */
    private static final class Window {
        final String source;
        final String operation;
        final int max;
        final String what;
        long start = Long.MIN_VALUE;
        int written;
        long suppressed;
        ErrorCode lastStatus;

        Window(String source, String operation, int max, String what) {
            this.source = source;
            this.operation = operation;
            this.max = max;
            this.what = what;
        }

        /** Starts a new window if the current one ended; returns the summary of the ended window, or {@code null}. */
        JournalEntry roll(long now) {
            JournalEntry summary = null;
            if (start == Long.MIN_VALUE || now - start >= WINDOW_MS) {
                summary = flush(now);
                start = now;
                written = 0;
            }
            return summary;
        }

        JournalEntry flush(long now) {
            if (suppressed == 0) {
                return null;
            }
            JournalEntry summary = new JournalEntry(Instant.ofEpochMilli(now), null, source, operation, null, null,
                    lastStatus, 0, suppressed + " further " + what + " and were not journaled individually (more than "
                    + max + " per minute).", null);
            suppressed = 0;
            lastStatus = null;
            return summary;
        }

        /** {@code true} if this call may be written individually; otherwise it is only counted. */
        boolean admit(ErrorCode status) {
            if (written < max) {
                written++;
                return true;
            }
            suppressed++;
            lastStatus = status;
            return false;
        }
    }

    /**
     * Journals a call of an authenticated agent (success or refusal), subject to the per-token flood bounds unless
     * the outcome is {@link Outcome#important() important}. At most once per call.
     */
    public void agent(ApiCall call, Outcome outcome) {
        if (!call.markJournaled()) {
            return;
        }
        String source = call.principal() == null ? JournalEntry.SOURCE_ANONYMOUS : JournalEntry.agentSource(call.principal());
        JournalEntry entry = new JournalEntry(call.startedAt(), call.requestId(), source, outcome.operation(),
                bound(outcome.job()), outcome.build(), outcome.status(), call.elapsedMillis(), outcome.error(),
                outcome.sensitive(), outcome.batch());
        if (outcome.important() || call.principal() == null) {
            write(entry);
            return;
        }
        boolean refusal = outcome.status() != null;
        String key = call.principal().tokenId() + (refusal ? "|refused" : "|ok");
        List<JournalEntry> summaries = new ArrayList<>(2);
        boolean writeThis;
        long now = clockMillis.getAsLong();
        synchronized (this) {
            Window w = agentWindows.get(key);
            if (w == null) {
                w = refusal
                        ? new Window(source, AGENT_SUMMARY_OPERATION, AGENT_REFUSALS_PER_WINDOW,
                                "calls of this agent token were refused")
                        : new Window(source, AGENT_SUMMARY_OPERATION, AGENT_SUCCESSES_PER_WINDOW,
                                "calls of this agent token succeeded");
                agentWindows.put(key, w);
                evictIfNeeded(now, summaries);
            }
            add(summaries, w.roll(now));
            writeThis = w.admit(outcome.status());
        }
        summaries.forEach(this::write);
        if (writeThis) {
            write(entry);
        }
    }

    /** Journals a refusal of a call without a valid token, subject to the flood bound. At most once per call. */
    public void anonymous(ApiCall call, String operation, ErrorCode status, String error) {
        if (!call.markJournaled()) {
            return;
        }
        JournalEntry summary;
        boolean writeThis;
        long now = clockMillis.getAsLong();
        synchronized (this) {
            summary = anonymousWindow.roll(now);
            writeThis = anonymousWindow.admit(status);
        }
        if (summary != null) {
            write(summary);
        }
        if (writeThis) {
            write(new JournalEntry(call.startedAt(), call.requestId(), JournalEntry.SOURCE_ANONYMOUS, operation, null,
                    null, status, call.elapsedMillis(), error, null));
        }
    }

    /** Clears every flood window (tests). */
    public synchronized void reset() {
        anonymousWindow.start = Long.MIN_VALUE;
        anonymousWindow.written = 0;
        anonymousWindow.suppressed = 0;
        agentWindows.clear();
    }

    private void evictIfNeeded(long now, List<JournalEntry> summaries) {
        Iterator<Map.Entry<String, Window>> it = agentWindows.entrySet().iterator();
        while (agentWindows.size() > MAX_TRACKED_KEYS && it.hasNext()) {
            add(summaries, it.next().getValue().flush(now));
            it.remove();
        }
    }

    private static void add(List<JournalEntry> list, JournalEntry e) {
        if (e != null) {
            list.add(e);
        }
    }

    /** Sets what removes gateway secrets from an entry before it is written (decision C29); none by default. */
    public ApiJournal redactWith(java.util.function.UnaryOperator<JournalEntry> redaction) {
        this.redaction = java.util.Objects.requireNonNull(redaction, "redaction");
        return this;
    }

    private volatile java.util.function.UnaryOperator<JournalEntry> redaction = java.util.function.UnaryOperator.identity();

    private void write(JournalEntry entry) {
        try {
            recorder.get().record(redaction.apply(entry));
        } catch (RuntimeException e) {
            // Never log the entry (it may hold trigger parameters) or the exception message.
            log.warn("Journal write failed for request {} ({})", entry.requestId(), e.getClass().getName());
        }
    }

    private static String bound(String job) {
        return job == null || job.length() <= MAX_JOB_CHARS ? job : job.substring(0, MAX_JOB_CHARS);
    }

    /** Cuts a raw, unvalidated job value of an early refusal to {@value #MAX_RAW_JOB_CHARS} characters. */
    static String boundRaw(String job) {
        return job == null || job.length() <= MAX_RAW_JOB_CHARS ? job : job.substring(0, MAX_RAW_JOB_CHARS);
    }
}
