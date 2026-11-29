package io.jgw.core;

/**
 * The three mutually exclusive modes of {@code logs.get}, derived from validated parameters by
 * {@link #from(ValidatedParams, Limits)}. Handlers switch over this sealed type instead of re-reading raw
 * parameters, so web, help and jenkins agree on the semantics.
 */
public sealed interface LogQuery {

    /** Default number of lines when no mode parameter is given. */
    int DEFAULT_TAIL_LINES = 200;
    /** Maximum {@code tailLines}. */
    int MAX_TAIL_LINES = 5000;
    /** Maximum {@code grep} substring length. */
    int MAX_GREP_LENGTH = 200;
    /** Maximum {@code context} lines around a match. */
    int MAX_CONTEXT = 10;
    /** Default and maximum {@code maxMatches}. */
    int DEFAULT_MAX_MATCHES = 100, MAX_MAX_MATCHES = 1000;

    /**
     * Last {@code lines} lines of the log. At most {@link Limits#logScanBytes()} bytes are read from the end
     * of the log and at most {@link Limits#logChunkBytes()} bytes are returned (oldest lines dropped first,
     * {@code X-Gateway-Truncated: true} when anything was cut).
     */
    record Tail(int lines) implements LogQuery {
    }

    /**
     * Bytes from offset {@code start}, at most {@code maxBytes} (already clamped to
     * {@link Limits#logChunkBytes()}). For following a running build: pass {@code X-Gateway-Log-Next-Start}
     * as the next {@code start}.
     */
    record Range(long start, int maxBytes) implements LogQuery {
    }

    /**
     * Lines containing the literal substring {@code text} (not a regex), with {@code context} lines around
     * each match, at most {@code maxMatches} matches, scanning at most {@link Limits#logScanBytes()} bytes.
     * Output lines are prefixed with their 1-based line number.
     */
    record Grep(String text, boolean ignoreCase, int context, int maxMatches) implements LogQuery {
    }

    /**
     * Builds the query from {@code logs.get} parameters already validated by {@link ParamValidator} (which
     * enforces mutual exclusion). {@code maxBytes} defaults to, and is clamped to, {@code limits.logChunkBytes()}.
     */
    static LogQuery from(ValidatedParams p, Limits limits) {
        if (p.isProvided("grep")) {
            return new Grep(p.string("grep").orElseThrow(), p.bool("ignoreCase"),
                    p.integer("context").orElse(0L).intValue(),
                    p.integer("maxMatches").orElse((long) DEFAULT_MAX_MATCHES).intValue());
        }
        if (p.isProvided("start")) {
            long requested = p.integer("maxBytes").orElse((long) limits.logChunkBytes());
            return new Range(p.integer("start").orElseThrow(), (int) Math.min(requested, limits.logChunkBytes()));
        }
        return new Tail(p.integer("tailLines").orElse((long) DEFAULT_TAIL_LINES).intValue());
    }
}
