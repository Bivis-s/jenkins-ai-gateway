package io.jgw.jenkins;

import io.jgw.core.Limits;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * Cleaning of console log lines for the agent ({@code logs.get}):
 * <ol>
 *   <li>Jenkins hidden console notes {@code ESC[8mha:<base64>ESC[0m} are removed first (they are serialized
 *       Java objects: noise, often hundreds of bytes);</li>
 *   <li>then ANSI escape sequences (CSI, OSC and two-character escapes);</li>
 *   <li>then every remaining control character except TAB (this also drops stray {@code \r} and C1 controls),
 *       every Unicode format character (bidi overrides/isolates, zero-width characters, BOM, tag characters); line
 *       and paragraph separators become a space and lone surrogates U+FFFD - the same hardening as
 *       {@code JobName};</li>
 *   <li>lines longer than {@link Limits#LOG_MAX_LINE_CHARS} characters are cut and get {@link #LINE_CUT_MARKER}.</li>
 * </ol>
 * The body stays untrusted Jenkins output: the gateway puts its own metadata only into {@code X-Gateway-*}
 * headers, never into the body (the line-cut marker is the one fixed exception and can be imitated by a build, so
 * {@code X-Gateway-Truncated} is the authoritative signal).
 * Line splitting and CRLF normalisation happen in {@link LogLineReader}.
 */
final class LogText {

    /** Appended to lines cut at {@link Limits#LOG_MAX_LINE_CHARS} characters. */
    static final String LINE_CUT_MARKER = " [...line truncated by gateway]";

    private static final Pattern CONSOLE_NOTE = Pattern.compile("\u001B\\[8mha:[^\u001B]*\u001B\\[0m");
    private static final Pattern ANSI = Pattern.compile(
            "\u001B(?:\\[[0-?]*[ -/]*[@-~]|\\][^\u0007\u001B]*(?:\u0007|\u001B\\\\)?|[@-Z\\\\-_])");

    private LogText() {
    }

    /** Decodes (UTF-8, malformed input replaced) and cleans one raw line without its line terminator. */
    static String clean(byte[] buf, int off, int len) {
        return clean(new String(buf, off, len, StandardCharsets.UTF_8));
    }

    /** Cleans one line of text (no line terminator expected). */
    static String clean(String s) {
        return clean(s, false);
    }

    /**
     * Cleans a multi-line text from Jenkins JSON (test failure messages and stack traces): like {@link #clean(String)},
     * but {@code \n} survives ({@code \r} is dropped).
     */
    static String cleanMultiline(String s) {
        return s == null ? null : clean(s, true);
    }

    private static String clean(String s, boolean keepNewlines) {
        if (s.indexOf('\u001B') >= 0) {
            s = CONSOLE_NOTE.matcher(s).replaceAll("");
            s = ANSI.matcher(s).replaceAll("");
        }
        int i = 0;
        int n = s.length();
        while (i < n && !needsCleaning(s.charAt(i), keepNewlines)) {
            i++;
        }
        if (i == n) {
            return s;
        }
        StringBuilder sb = new StringBuilder(n);
        sb.append(s, 0, i);
        while (i < n) {
            int cp = s.codePointAt(i);
            int len = Character.charCount(cp);
            i += len;
            if (keepNewlines && cp == '\n') {
                sb.append('\n');
            } else if (cp == 0x2028 || cp == 0x2029) {
                sb.append(' '); // line/paragraph separators would split a line for the reader
            } else if (Character.getType(cp) == Character.SURROGATE) {
                sb.append('�'); // lone surrogate (a pair was consumed as one code point above)
            } else if (!(cp < 0x10000 && isControl((char) cp)) && Character.getType(cp) != Character.FORMAT) {
                sb.appendCodePoint(cp);
            }
        }
        return sb.toString();
    }

    /**
     * Fast-path test: {@code true} for anything that is removed or replaced - C0/C1 controls except TAB, Unicode
     * format characters (bidi overrides and isolates, zero-width characters, BOM, ...), line/paragraph separators
     * and surrogates (pairs are re-checked as code points: supplementary format characters such as tag characters
     * are removed too).
     */
    private static boolean needsCleaning(char c, boolean keepNewlines) {
        if (c < 0x80) {
            return isControl(c) && !(keepNewlines && c == '\n');
        }
        return c <= 0x9F || c == 0x2028 || c == 0x2029 || Character.isSurrogate(c)
                || Character.getType(c) == Character.FORMAT;
    }

    private static boolean isControl(char c) {
        return (c < 0x20 && c != '\t') || (c >= 0x7F && c <= 0x9F);
    }

    /** {@code true} if the line exceeds {@link Limits#LOG_MAX_LINE_CHARS}. */
    static boolean isLong(String line) {
        return line.length() > Limits.LOG_MAX_LINE_CHARS;
    }

    /** Cuts the line at {@link Limits#LOG_MAX_LINE_CHARS} characters and appends the marker if needed. */
    static String limitLine(String line) {
        if (!isLong(line)) {
            return line;
        }
        return Json.cut(line, Limits.LOG_MAX_LINE_CHARS) + LINE_CUT_MARKER;
    }

    /** Exact UTF-8 length of a string. */
    static int utf8Length(CharSequence s) {
        int count = 0;
        for (int i = 0, n = s.length(); i < n; i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                count++;
            } else if (c < 0x800) {
                count += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < n && Character.isLowSurrogate(s.charAt(i + 1))) {
                count += 4;
                i++;
            } else {
                count += 3;
            }
        }
        return count;
    }

    /**
     * UTF-8 bytes of {@code text}, cut to at most {@code maxBytes} on a character boundary.
     *
     * @param cut set to {@code true} in {@code cut[0]} if anything was removed
     */
    static byte[] utf8Capped(String text, int maxBytes, boolean[] cut) {
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        if (b.length <= maxBytes) {
            return b;
        }
        cut[0] = true;
        int end = maxBytes;
        while (end > 0 && (b[end] & 0xC0) == 0x80) {
            end--; // do not split a multi-byte character
        }
        byte[] out = new byte[end];
        System.arraycopy(b, 0, out, 0, end);
        return out;
    }
}
