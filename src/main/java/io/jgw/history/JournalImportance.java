package io.jgw.history;

import java.util.Set;
import java.util.stream.Collectors;

/**
 * The single definition of an <i>important</i> journal record: one of mutating or administrative significance,
 * identified by its operation id string only ({@code history} does not depend on policy types). Important records
 * get reserved queue capacity (they are not dropped when ordinary records fill the queue) and are evicted by the
 * size cap only after every ordinary record is gone (decisions E7, E18). Age-based retention treats all
 * records alike.
 *
 * <p>Important: {@code builds.trigger}, {@code builds.stop}, the batch operations of the agent API and the batch
 * events of the admin UI ({@code batch.*}, including the continued sends of a batch with a delay, {@code batch.run.send}
 * and {@code batch.resume}), and every operation starting with {@code admin.} (admin UI events,
 * including failed unlock attempts and their flood summaries). Everything else - reads, refusals of read
 * operations, help, status - is ordinary.
 */
public final class JournalImportance {

    /** Operations that change Jenkins or batches (agent API and admin UI). */
    public static final Set<String> IMPORTANT_OPERATIONS = Set.of("builds.trigger", "builds.stop",
            "batches.create", "batches.rerun", "batches.stop",
            "batch.launch", "batch.draft", "batch.rerun", "batch.stop", "batch.delete",
            "batch.run.send", "batch.resume");
    /** Prefix of admin UI events. */
    public static final String ADMIN_PREFIX = "admin.";

    /**
     * The same predicate as {@link #isImportant} as an SQL expression over the {@code operation} column (exact,
     * case-sensitive comparison; built from the constants above, never from input).
     */
    static final String SQL_IS_IMPORTANT = "(operation IN ("
            + IMPORTANT_OPERATIONS.stream().sorted().map(o -> "'" + o + "'").collect(Collectors.joining(","))
            + ") OR substr(operation, 1, " + ADMIN_PREFIX.length() + ") = '" + ADMIN_PREFIX + "')";

    private JournalImportance() {
    }

    /** {@code true} for an operation of mutating or administrative significance. {@code null} is ordinary. */
    public static boolean isImportant(String operation) {
        return operation != null && (IMPORTANT_OPERATIONS.contains(operation) || operation.startsWith(ADMIN_PREFIX));
    }
}
