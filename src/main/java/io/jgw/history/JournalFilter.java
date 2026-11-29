package io.jgw.history;

import java.time.Instant;

/**
 * Search filter for {@link JournalQueryService#search}. Every field is optional ({@code null} or blank = no
 * filter). All values are bound as SQL parameters; LIKE wildcards in {@link #job} are matched literally.
 *
 * @param operation exact operation id (e.g. {@code builds.trigger})
 * @param job       job name; how it matches is given by {@link #jobMatch}
 * @param jobMatch  {@link JobMatch#CONTAINS} when {@code null}
 * @param status    exact status text: {@code OK} or an error code name (e.g. {@code FORBIDDEN})
 * @param source    exact source ({@code ui}, {@code anonymous}, {@code agent:<token name>})
 * @param from      inclusive lower bound of the event time
 * @param to        exclusive upper bound of the event time
 * @param batch     exact batch number of batch events
 */
public record JournalFilter(String operation, String job, JobMatch jobMatch, String status, String source,
                            Instant from, Instant to, Long batch) {

    /** Longest accepted filter value (longer values are cut; a stored job name is at most this long). */
    static final int MAX_VALUE_LENGTH = 5200;

    /** How {@link #job} is compared. PREFIX/CONTAINS ignore case for ASCII letters; EXACT is case-sensitive. */
    public enum JobMatch { EXACT, PREFIX, CONTAINS }

    public JournalFilter {
        operation = norm(operation);
        job = norm(job);
        status = norm(status);
        source = norm(source);
        jobMatch = jobMatch == null ? JobMatch.CONTAINS : jobMatch;
        batch = batch == null || batch <= 0 ? null : batch;
    }

    /** A filter without a batch number. */
    public JournalFilter(String operation, String job, JobMatch jobMatch, String status, String source,
                         Instant from, Instant to) {
        this(operation, job, jobMatch, status, source, from, to, null);
    }

    /** No filtering. */
    public static JournalFilter all() {
        return new JournalFilter(null, null, null, null, null, null, null, null);
    }

    public JournalFilter withOperation(String v) {
        return new JournalFilter(v, job, jobMatch, status, source, from, to, batch);
    }

    public JournalFilter withJob(String v, JobMatch match) {
        return new JournalFilter(operation, v, match, status, source, from, to, batch);
    }

    public JournalFilter withStatus(String v) {
        return new JournalFilter(operation, job, jobMatch, v, source, from, to, batch);
    }

    public JournalFilter withSource(String v) {
        return new JournalFilter(operation, job, jobMatch, status, v, from, to, batch);
    }

    public JournalFilter withTimeRange(Instant fromInclusive, Instant toExclusive) {
        return new JournalFilter(operation, job, jobMatch, status, source, fromInclusive, toExclusive, batch);
    }

    public JournalFilter withBatch(Long v) {
        return new JournalFilter(operation, job, jobMatch, status, source, from, to, v);
    }

    private static String norm(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        return s.length() > MAX_VALUE_LENGTH ? s.substring(0, MAX_VALUE_LENGTH) : s;
    }
}
