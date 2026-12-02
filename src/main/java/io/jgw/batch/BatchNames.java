package io.jgw.batch;

import io.jgw.core.JobName;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/** Batch names: the default name and the cleaning of a typed name. */
public final class BatchNames {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    private BatchNames() {
    }

    /**
     * {@code payments_main+2_2026-03-14T10:22:05}: the first job with {@code /} replaced by {@code _}, {@code +n} for
     * the other runs, and the time of {@code now} (the caller passes it in UTC). Cut to {@link BatchStore#MAX_NAME_LENGTH} characters.
     */
    public static String defaultName(List<JobName> jobs, ZonedDateTime now) {
        if (jobs.isEmpty()) {
            throw new IllegalArgumentException("a batch has at least one run");
        }
        String suffix = (jobs.size() > 1 ? "+" + (jobs.size() - 1) : "") + "_" + now.format(STAMP);
        String first = jobs.getFirst().fullName().replace('/', '_');
        return clean(first, BatchStore.MAX_NAME_LENGTH - suffix.length()) + suffix;
    }

    /**
     * {@code Release set_2026-03-14T10:22:05}: the name of the template a batch is launched from and the time of
     * {@code now} (the caller passes it in UTC). Cut to {@link BatchStore#MAX_NAME_LENGTH} characters.
     */
    public static String templateDefaultName(String templateName, ZonedDateTime now) {
        String suffix = "_" + now.format(STAMP);
        String name = clean(templateName == null ? "" : templateName, BatchStore.MAX_NAME_LENGTH - suffix.length());
        return (name.isEmpty() ? "template" : name) + suffix;
    }

    /** A typed name: control and format characters removed, trimmed, cut to the maximum length; may be empty. */
    public static String clean(String name) {
        return clean(name, BatchStore.MAX_NAME_LENGTH);
    }

    private static String clean(String name, int max) {
        String s = BatchText.clean(name, Math.max(1, max));
        return s == null ? "" : s.strip();
    }
}
