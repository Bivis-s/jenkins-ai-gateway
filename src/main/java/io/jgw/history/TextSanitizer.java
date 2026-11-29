package io.jgw.history;

import java.util.regex.Pattern;

/**
 * Hardening of text before it is stored (and again when it is read back, since the file may have been edited):
 * control and invisible formatting characters are removed (line breaks and tabs become spaces), lone surrogates
 * are replaced, anything that looks like an agent token is redacted, and the result is cut to a maximum length.
 */
final class TextSanitizer {

    static final int MAX_REQUEST_ID = 100;
    static final int MAX_SOURCE = 200;
    static final int MAX_OPERATION = 100;
    static final int MAX_JOB = JournalFilter.MAX_VALUE_LENGTH;
    static final int MAX_BUILD = 100;
    static final int MAX_STATUS = 40;
    static final int MAX_ERROR = 1000;
    static final int MAX_PARAM_NAME = 256;
    static final int MAX_PARAM_VALUE = 4096;
    static final int MAX_PARAMS = 200;

    static final String REDACTED_TOKEN = "jgw_[REDACTED]";
    private static final Pattern AGENT_TOKEN = Pattern.compile("jgw_[A-Za-z0-9_-]{20,}");
    private static final char ELLIPSIS = '…';

    private TextSanitizer() {
    }

    /** Cleans and truncates {@code s} to at most {@code max} chars; {@code null} stays {@code null}. */
    static String clean(String s, int max) {
        return clean(s, max, false);
    }

    /** Like {@link #clean(String, int)}; with {@code keepLineBreaks} '\n' and '\t' survive (multi-line values). */
    static String clean(String s, int max, boolean keepLineBreaks) {
        if (s == null) {
            return null;
        }
        String stripped = stripInvisible(s, keepLineBreaks);
        String scrubbed = AGENT_TOKEN.matcher(stripped).replaceAll(REDACTED_TOKEN);
        return truncate(scrubbed, max);
    }

    private static String stripInvisible(String s, boolean keepLineBreaks) {
        StringBuilder sb = null;
        int n = s.length();
        for (int i = 0; i < n; ) {
            int cp = s.codePointAt(i);
            int len = Character.charCount(cp);
            String replacement = keepLineBreaks && (cp == '\n' || cp == '\t') ? null
                    : keepLineBreaks && cp == '\r' ? "" : replacementFor(cp);
            if (replacement != null && sb == null) {
                sb = new StringBuilder(n);
                sb.append(s, 0, i);
            }
            if (sb != null) {
                if (replacement != null) {
                    sb.append(replacement);
                } else {
                    sb.appendCodePoint(cp);
                }
            }
            i += len;
        }
        return sb == null ? s : sb.toString();
    }

    /** {@code null} = keep the code point. */
    private static String replacementFor(int cp) {
        if (cp == '\t' || cp == '\n' || cp == '\r' || cp == 0x2028 || cp == 0x2029 || cp == 0x85) {
            return " ";
        }
        return switch (Character.getType(cp)) {
            case Character.CONTROL, Character.FORMAT -> "";
            case Character.SURROGATE -> "�";
            default -> null;
        };
    }

    static String truncate(String s, int max) {
        if (s.length() <= max) {
            return s;
        }
        int cut = max - 1;
        if (cut > 0 && Character.isHighSurrogate(s.charAt(cut - 1))) {
            cut--;
        }
        return s.substring(0, Math.max(cut, 0)) + ELLIPSIS;
    }
}
