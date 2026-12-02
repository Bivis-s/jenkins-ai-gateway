package io.jgw.jenkins;

import io.jgw.core.Limits;
import java.util.ArrayDeque;
import java.util.Locale;

/**
 * Memory-bounded collectors for the {@code logs.get} tail and grep modes and the range splitter. All of them keep
 * at most about {@code chunkBytes} of output (plus one line) regardless of the log size.
 */
final class ConsoleLog {

    private ConsoleLog() {
    }

    /** Cleans one raw line; {@code cut[0]} is set if the line had to be shortened. */
    static String outputLine(byte[] buf, int len, boolean overflowed, boolean[] cut) {
        String cleaned = LogText.clean(buf, 0, len);
        return outputLine(cleaned, overflowed, cut);
    }

    static String outputLine(String cleaned, boolean overflowed, boolean[] cut) {
        if (overflowed) {
            cut[0] = true;
            return Json.cut(cleaned, Limits.LOG_MAX_LINE_CHARS) + LogText.LINE_CUT_MARKER;
        }
        if (LogText.isLong(cleaned)) {
            cut[0] = true;
            return LogText.limitLine(cleaned);
        }
        return cleaned;
    }

    /** Keeps the last {@code maxLines} lines whose total UTF-8 size fits {@code chunkBytes}. */
    static final class TailCollector implements LogLineReader.LineSink {
        private final int maxLines;
        private final int chunkBytes;
        private record Kept(String text, int bytes, boolean cut) {
        }

        private final ArrayDeque<Kept> ring = new ArrayDeque<>();
        private long ringBytes;
        private long peakBytes;
        private int cutLines;
        private boolean droppedForSize;

        TailCollector(int maxLines, int chunkBytes) {
            this.maxLines = maxLines;
            this.chunkBytes = chunkBytes;
        }

        @Override
        public boolean line(byte[] buf, int len, boolean overflowed) {
            boolean[] cut = new boolean[1];
            String out = outputLine(buf, len, overflowed, cut);
            Kept k = new Kept(out, LogText.utf8Length(out) + 1, cut[0]);
            ring.addLast(k);
            ringBytes += k.bytes;
            cutLines += k.cut ? 1 : 0;
            peakBytes = Math.max(peakBytes, ringBytes);
            while (ring.size() > maxLines) {
                drop();
            }
            while (ringBytes > chunkBytes && ring.size() > 1) {
                drop();
                droppedForSize = true;
            }
            return true;
        }

        private void drop() {
            Kept k = ring.removeFirst();
            ringBytes -= k.bytes;
            cutLines -= k.cut ? 1 : 0;
        }

        int lineCount() {
            return ring.size();
        }

        boolean droppedForSize() {
            return droppedForSize;
        }

        /** {@code true} if a line that is part of the output was shortened. */
        boolean linesCut() {
            return cutLines > 0;
        }

        /** Peak retained bytes (for memory-bound tests). */
        long peakBytes() {
            return peakBytes;
        }

        String text() {
            StringBuilder sb = new StringBuilder((int) Math.min(Integer.MAX_VALUE, ringBytes));
            for (Kept l : ring) {
                sb.append(l.text).append('\n');
            }
            return sb.toString();
        }
    }

    /**
     * grep -n style output: {@code <n>:<line>} for matches, {@code <n>-<line>} for context lines and {@code --}
     * between non-adjacent groups. Stops after {@code maxMatches} matches (and their trailing context) or when the
     * output reaches {@code chunkBytes}.
     */
    static final class GrepCollector implements LogLineReader.LineSink {
        private record Numbered(long number, String text, boolean cut) {
        }

        private final String needle;
        private final boolean ignoreCase;
        private final int context;
        private final int maxMatches;
        private final int chunkBytes;
        private final ArrayDeque<Numbered> before = new ArrayDeque<>();
        private final StringBuilder out = new StringBuilder();
        private final boolean[] cut = new boolean[1];
        private long outBytes;
        private long lineNo;
        private long lastEmitted;
        private int afterRemaining;
        private int matches;
        private boolean outputFull;

        GrepCollector(String needle, boolean ignoreCase, int context, int maxMatches, int chunkBytes) {
            this.ignoreCase = ignoreCase;
            this.needle = ignoreCase ? needle.toLowerCase(Locale.ROOT) : needle;
            this.context = context;
            this.maxMatches = maxMatches;
            this.chunkBytes = chunkBytes;
        }

        @Override
        public boolean line(byte[] buf, int len, boolean overflowed) {
            lineNo++;
            String cleaned = LogText.clean(buf, 0, len);
            boolean match = matches < maxMatches
                    && (ignoreCase ? cleaned.toLowerCase(Locale.ROOT) : cleaned).contains(needle);
            if (match) {
                Numbered firstBefore = before.peekFirst();
                long first = firstBefore != null ? firstBefore.number : lineNo;
                if (lastEmitted > 0 && first > lastEmitted + 1) {
                    emit("--");
                }
                for (Numbered b : before) {
                    emit(b.number + "-" + b.text);
                    cut[0] |= b.cut;
                }
                before.clear();
                emit(lineNo + ":" + outputLine(cleaned, overflowed, cut));
                lastEmitted = lineNo;
                matches++;
                afterRemaining = context;
            } else if (afterRemaining > 0) {
                emit(lineNo + "-" + outputLine(cleaned, overflowed, cut));
                lastEmitted = lineNo;
                afterRemaining--;
            } else if (context > 0) {
                boolean[] c = new boolean[1];
                before.addLast(new Numbered(lineNo, outputLine(cleaned, overflowed, c), c[0]));
                if (before.size() > context) {
                    before.removeFirst();
                }
            }
            if (outBytes >= chunkBytes) {
                outputFull = true;
                return false;
            }
            return !(matches >= maxMatches && afterRemaining == 0);
        }

        private void emit(String s) {
            out.append(s).append('\n');
            outBytes += LogText.utf8Length(s) + 1;
        }

        int matches() {
            return matches;
        }

        boolean outputFull() {
            return outputFull;
        }

        boolean linesCut() {
            return cut[0];
        }

        long outputBytes() {
            return outBytes;
        }

        String text() {
            return out.toString();
        }
    }

    /** Result of {@link #splitRange}. */
    record RangeText(String text, boolean linesCut) {
    }

    /** Cleans a raw progressiveText chunk (CRLF line ends); keeps a trailing newline if present. */
    static RangeText splitRange(byte[] buf, int len) {
        return splitRange(buf, 0, len);
    }

    /** {@link #splitRange(byte[], int)} of {@code buf[from..len)}. */
    static RangeText splitRange(byte[] buf, int from, int len) {
        StringBuilder sb = new StringBuilder(len - from);
        boolean[] cut = new boolean[1];
        int start = from;
        for (int i = from; i < len; i++) {
            if (buf[i] == '\n') {
                int end = i;
                if (end > start && buf[end - 1] == '\r') {
                    end--;
                }
                sb.append(outputLine(buf, start, end - start, cut)).append('\n');
                start = i + 1;
            }
        }
        if (start < len) {
            sb.append(outputLine(buf, start, len - start, cut));
        }
        return new RangeText(sb.toString(), cut[0]);
    }

    private static String outputLine(byte[] buf, int off, int len, boolean[] cut) {
        return outputLine(LogText.clean(buf, off, len), false, cut);
    }

    /** Bytes read beyond {@code maxBytes} in range mode so that a console note straddling the cut can be completed. */
    static final int RANGE_LOOKAHEAD = 16 * 1024;

    /**
     * Where to cut a chunk ({@code len} bytes available) that continues beyond {@code max}: after the last
     * {@code \n} within {@code max}; otherwise at {@code max} without splitting CRLF, a UTF-8 sequence or an escape
     * sequence. A hidden console note ({@code ESC[8mha:...ESC[0m}, often several hundred bytes) that straddles the
     * cut is consumed completely (it produces no output, so the output still fits {@code max}); another escape
     * sequence straddling the cut is left for the next chunk.
     */
    static int cutPoint(byte[] buf, int len, int max) {
        for (int i = max - 1; i >= 0; i--) {
            if (buf[i] == '\n') {
                return i + 1;
            }
        }
        int end = max;
        if (end > 0 && buf[end - 1] == '\r') {
            end--;
        }
        while (end > 0 && (buf[end] & 0xC0) == 0x80) {
            end--;
        }
        if (end == 0) {
            end = max;
        }
        for (int i = 0; i < end; i++) {
            if (buf[i] != 0x1B) {
                continue;
            }
            int seqEnd = escapeEnd(buf, i, len);
            if (seqEnd != -1 && seqEnd <= end) {
                i = seqEnd - 1;
                continue;
            }
            // the sequence starting at i straddles the cut
            if (seqEnd != -1 && isNote(buf, i, len)) {
                return seqEnd;
            }
            if (i > 0) {
                return i;
            }
            return seqEnd == -1 ? len : seqEnd;
        }
        return end;
    }

    /**
     * End of the text that may be passed on when everything from {@code limit} on is held back at the live end of a
     * running build's log (decision D12): at most {@code limit}, moved back so that the text does not end inside an
     * escape sequence (also not inside the head {@code ESC[8mha:} of a console note, whose first part looks like a
     * complete colour sequence), a CRLF pair or a UTF-8 sequence. The bytes after the returned end come again in a
     * later read, so nothing is lost.
     */
    static int liveEnd(byte[] buf, int limit) {
        int end = limit;
        for (int i = 0; i < end; i++) {
            if (buf[i] != 0x1B) {
                continue;
            }
            int seqEnd = isNotePrefix(buf, i, end) ? -1 : escapeEnd(buf, i, end);
            if (seqEnd == -1) {
                end = i; // the sequence is not complete before the limit: hold it back too
                break;
            }
            i = seqEnd - 1;
        }
        if (end > 0 && buf[end - 1] == '\r') {
            end--;
        }
        return utf8Boundary(buf, end);
    }

    /** {@code true} if {@code buf[i..len)} is a proper prefix of a console note head {@code ESC[8mha:}. */
    private static boolean isNotePrefix(byte[] buf, int i, int len) {
        byte[] head = {0x1B, '[', '8', 'm', 'h', 'a', ':'};
        if (len - i >= head.length) {
            return false;
        }
        for (int k = 0; i + k < len; k++) {
            if (buf[i + k] != head[k]) {
                return false;
            }
        }
        return true;
    }

    /** {@code end}, or the start of a UTF-8 sequence that {@code buf[0..end)} ends inside of. */
    static int utf8Boundary(byte[] buf, int end) {
        int i = end - 1;
        int continuation = 0;
        while (i >= 0 && continuation < 3 && (buf[i] & 0xC0) == 0x80) {
            i--;
            continuation++;
        }
        if (i < 0) {
            return end;
        }
        int lead = buf[i] & 0xFF;
        int need = lead >= 0xF0 ? 4 : lead >= 0xE0 ? 3 : lead >= 0xC0 ? 2 : 1;
        return lead >= 0xC0 && i + need > end ? i : end;
    }

    private static boolean isNote(byte[] buf, int i, int len) {
        byte[] head = {0x1B, '[', '8', 'm', 'h', 'a', ':'};
        if (i + head.length > len) {
            return false;
        }
        for (int k = 0; k < head.length; k++) {
            if (buf[i + k] != head[k]) {
                return false;
            }
        }
        return true;
    }

    /** Index just after the escape sequence starting at {@code i}, or -1 if it does not end within {@code len}. */
    static int escapeEnd(byte[] buf, int i, int len) {
        if (i + 1 >= len) {
            return -1;
        }
        if (isNote(buf, i, len)) {
            for (int j = i + 7; j + 3 < len; j++) {
                if (buf[j] == 0x1B && buf[j + 1] == '[' && buf[j + 2] == '0' && buf[j + 3] == 'm') {
                    return j + 4;
                }
            }
            return -1;
        }
        byte b = buf[i + 1];
        if (b == '[') {
            for (int j = i + 2; j < len; j++) {
                if (buf[j] >= 0x40 && buf[j] <= 0x7E) {
                    return j + 1;
                }
            }
            return -1;
        }
        if (b == ']') {
            for (int j = i + 2; j < len; j++) {
                if (buf[j] == 0x07) {
                    return j + 1;
                }
                if (buf[j] == 0x1B && j + 1 < len && buf[j + 1] == '\\') {
                    return j + 2;
                }
            }
            return -1;
        }
        return i + 2;
    }

    /** Number of {@code \r\n} pairs in {@code buf[0..len)}: bytes Jenkins inserted when converting LF to CRLF. */
    static int crlfCount(byte[] buf, int len) {
        int c = 0;
        for (int i = 1; i < len; i++) {
            if (buf[i] == '\n' && buf[i - 1] == '\r') {
                c++;
            }
        }
        return c;
    }

    private static final byte[] NOTE_HEAD = {0x1B, '[', '8', 'm', 'h', 'a', ':'};
    private static final byte[] NOTE_END = {0x1B, '[', '0', 'm'};

    /**
     * {@code true} if position {@code end} of {@code buf} lies inside a console note: the last note head that begins
     * before it (it may reach beyond it) is not closed before it.
     */
    static boolean endsInsideNote(byte[] buf, int end) {
        int head = lastIndexOf(buf, NOTE_HEAD, Math.min(buf.length, end + NOTE_HEAD.length - 1));
        return head >= 0 && indexOf(buf, NOTE_END, head + NOTE_HEAD.length, end) < 0;
    }

    /**
     * Index just after the end of the console note that position {@code at} of {@code buf} lies inside of (see
     * {@link #endsInsideNote}), or -1 if the note does not end within {@code buf}.
     */
    static int noteEndAfter(byte[] buf, int at) {
        int head = lastIndexOf(buf, NOTE_HEAD, Math.min(buf.length, at + NOTE_HEAD.length - 1));
        int end = head < 0 ? -1 : indexOf(buf, NOTE_END, head + NOTE_HEAD.length, buf.length);
        return end < 0 ? -1 : end + NOTE_END.length;
    }

    /**
     * Length of the rest of a console note that {@code buf} begins inside of: up to and including the note's end, or
     * all of {@code buf} when the end is not in it.
     */
    static int noteRest(byte[] buf) {
        int end = indexOf(buf, NOTE_END, 0, buf.length);
        return end < 0 ? buf.length : end + NOTE_END.length;
    }

    /** How many bytes of a read are compared to find where it begins in the text read before it. */
    static final int MATCH_BYTES = 512;

    /**
     * First index in {@code text[from..to)} at which {@code key} begins: its first {@link #MATCH_BYTES} bytes, or as
     * many as {@code text} holds from there (at least 8: fewer say too little). -1 if there is none. A read begins
     * where its bytes begin in the text before it; an earlier place with the same bytes can only be chosen when the
     * log repeats itself over that length.
     */
    static int firstIndexOf(byte[] text, byte[] key, int from, int to) {
        int n = Math.min(key.length, MATCH_BYTES);
        for (int i = Math.max(0, from); i < to && i < text.length; i++) {
            int m = Math.min(n, text.length - i);
            if (m >= 8 && matches(text, i, key, m)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * The index in {@code body} that lies {@code count} bytes of the log file before index {@code at}, or an earlier
     * one, never a later one: a carriage return before a line feed and the last two bytes of a U+FFFD are taken as
     * added by Jenkins (CRLF for LF, U+FFFD for a byte it could not decode) and not counted.
     */
    static int backBy(byte[] body, int at, int count) {
        int i = at;
        int left = count;
        while (i > 0 && left > 0) {
            i--;
            if (body[i] == '\r' && i + 1 < body.length && body[i + 1] == '\n') {
                continue;
            }
            if (i >= 2 && body[i] == (byte) 0xBD && body[i - 1] == (byte) 0xBF && body[i - 2] == (byte) 0xEF) {
                i -= 2;
            }
            left--;
        }
        return i;
    }

    /**
     * {@code true} if {@code buf[0..n)} can be the rest of a console note: only characters of its encoded data and of
     * its head and end markers, so that ordinary text is never taken for one.
     */
    static boolean canBeNoteRest(byte[] buf, int n) {
        for (int i = 0; i < n; i++) {
            int b = buf[i];
            boolean ok = (b >= 'A' && b <= 'Z') || (b >= 'a' && b <= 'z') || (b >= '0' && b <= '9')
                    || b == '+' || b == '/' || b == '=' || b == 0x1B || b == '[' || b == ':';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static boolean matches(byte[] text, int at, byte[] key, int n) {
        for (int k = 0; k < n; k++) {
            if (text[at + k] != key[k]) {
                return false;
            }
        }
        return true;
    }

    private static int indexOf(byte[] buf, byte[] key, int from, int to) {
        for (int i = from; i + key.length <= to; i++) {
            if (matches(buf, i, key, key.length)) {
                return i;
            }
        }
        return -1;
    }

    private static int lastIndexOf(byte[] buf, byte[] key, int to) {
        for (int i = to - key.length; i >= 0; i--) {
            if (matches(buf, i, key, key.length)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Number of U+FFFD characters (EF BF BD) in {@code buf[0..len)}. Jenkins decodes the log file and writes one for
     * every byte it cannot decode, so three bytes of the body may stand for a single byte of the file.
     */
    static int replacementCount(byte[] buf, int len) {
        int c = 0;
        for (int i = 2; i < len; i++) {
            if (buf[i] == (byte) 0xBD && buf[i - 1] == (byte) 0xBF && buf[i - 2] == (byte) 0xEF) {
                c++;
                i += 2;
            }
        }
        return c;
    }
}
