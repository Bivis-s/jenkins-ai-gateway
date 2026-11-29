package io.jgw.history;

import java.util.Locale;
import java.util.Optional;

/** File formats of a journal export ({@link JournalQueryService#export}). */
public enum JournalExportFormat {
    /** RFC 4180 CSV (UTF-8, CRLF, header row) for spreadsheets; the details are one JSON text cell. */
    CSV("csv", "text/csv; charset=UTF-8"),
    /** JSON Lines: one JSON object per line, for scripts. */
    JSONL("jsonl", "application/x-ndjson; charset=UTF-8");

    private final String extension;
    private final String contentType;

    JournalExportFormat(String extension, String contentType) {
        this.extension = extension;
        this.contentType = contentType;
    }

    public String extension() {
        return extension;
    }

    public String contentType() {
        return contentType;
    }

    /** The format named by {@code text} ({@code csv} or {@code jsonl}, any case); empty for anything else. */
    public static Optional<JournalExportFormat> of(String text) {
        if (text == null) {
            return Optional.empty();
        }
        String t = text.strip().toLowerCase(Locale.ROOT);
        for (JournalExportFormat f : values()) {
            if (f.extension.equals(t)) {
                return Optional.of(f);
            }
        }
        return Optional.empty();
    }
}
