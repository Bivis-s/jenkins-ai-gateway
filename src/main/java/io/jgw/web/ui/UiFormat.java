package io.jgw.web.ui;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Locale;

/** Display helpers for templates ({@code ${fmt.time(x)}}). All times are shown in UTC. */
public final class UiFormat {

    static final UiFormat INSTANCE = new UiFormat(Clock.systemUTC());

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'")
            .withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter SHORT = DateTimeFormatter.ofPattern("d MMM HH:mm", Locale.ENGLISH)
            .withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter SHORT_WITH_YEAR = DateTimeFormatter
            .ofPattern("d MMM yyyy HH:mm", Locale.ENGLISH).withZone(ZoneOffset.UTC);

    private final Clock clock;

    /** {@code clock} decides the current year for {@link #shortTime}; tests pass a fixed one. */
    UiFormat(Clock clock) {
        this.clock = clock;
    }

    /** {@code 2026-11-17 10:15:00 UTC}, or a dash for {@code null}. */
    public String time(Instant instant) {
        return instant == null ? "-" : TIME.format(instant);
    }

    /**
     * {@code 17 Nov 10:15} in the current year (UTC), {@code 17 Nov 2025 10:15} otherwise, or a dash for {@code null}.
     * Use it with {@link #time} as the hover title and {@link #isoTime} as the {@code datetime} attribute.
     */
    public String shortTime(Instant instant) {
        if (instant == null) {
            return "-";
        }
        boolean thisYear = instant.atZone(ZoneOffset.UTC).getYear() == clock.instant().atZone(ZoneOffset.UTC).getYear();
        return (thisYear ? SHORT : SHORT_WITH_YEAR).format(instant);
    }

    /** {@code 2026-11-17T10:15:00Z} (whole seconds) for a {@code datetime} attribute, or {@code null} for {@code null}. */
    public String isoTime(Instant instant) {
        return instant == null ? null : DateTimeFormatter.ISO_INSTANT.format(instant.truncatedTo(ChronoUnit.SECONDS));
    }

    /** {@code 40s}, {@code 4m 10s}, {@code 1h 02m}, or a dash for {@code null} or a negative value. */
    public String duration(Long millis) {
        if (millis == null || millis < 0) {
            return "-";
        }
        long s = millis / 1000;
        if (s < 60) {
            return s + "s";
        }
        if (s < 3600) {
            return (s / 60) + "m " + two(s % 60) + "s";
        }
        return (s / 3600) + "h " + two((s % 3600) / 60) + "m";
    }

    private static String two(long n) {
        return n < 10 ? "0" + n : Long.toString(n);
    }

    /** {@code 2 GiB}, {@code 500 MiB}, {@code 1.5 MiB}, {@code 12 KiB} or {@code 100 bytes}; a dash for {@code null}. */
    public String bytes(Long bytes) {
        if (bytes == null || bytes < 0) {
            return "-";
        }
        String[] units = {"GiB", "MiB", "KiB"};
        long[] sizes = {1024L * 1024 * 1024, 1024L * 1024, 1024L};
        for (int i = 0; i < units.length; i++) {
            if (bytes >= sizes[i]) {
                long tenths = Math.round(bytes * 10.0 / sizes[i]);
                return (tenths % 10 == 0 ? Long.toString(tenths / 10) : (tenths / 10) + "." + (tenths % 10)) + " "
                        + units[i];
            }
        }
        return bytes + " bytes";
    }

    /** {@code 2026-11-17}, or a dash for {@code null}. */
    public String date(Instant instant) {
        return instant == null ? "-" : DATE.format(instant);
    }

    /**
     * Text with every character that cannot be seen, or that changes how its neighbours are shown, written out as
     * {@code <U+202E>}: control characters other than line feed and tab, format characters (direction overrides and
     * isolates, zero-width characters, the byte order mark), line and paragraph separators, lone surrogates and
     * unassigned or private-use characters. For values a person reviews before they are sent, such as the parameter
     * values of an agent's draft: what is shown must be what is sent.
     */
    public String visible(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder out = null;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            int n = Character.charCount(cp);
            if (hidden(cp)) {
                if (out == null) {
                    out = new StringBuilder(text.length() + 16).append(text, 0, i);
                }
                out.append("<U+").append(String.format(Locale.ROOT, "%04X", cp)).append('>');
            } else if (out != null) {
                out.appendCodePoint(cp);
            }
            i += n;
        }
        return out == null ? text : out.toString();
    }

    private static boolean hidden(int cp) {
        if (cp == '\n' || cp == '\t') {
            return false;
        }
        return switch (Character.getType(cp)) {
            case Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
                 Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED -> true;
            default -> false;
        };
    }

    /**
     * A {@link UiMessage} as it is, any other message as a plain one ({@code null} as an empty one), for
     * {@code fragments/layout :: message(m)}.
     */
    public UiMessage message(Object message) {
        return message == null ? UiMessage.plain("") : UiMessage.of(message);
    }
}
