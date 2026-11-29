package io.jgw.jenkins;

import io.jgw.core.SecretLeakDetector;
import java.io.IOException;
import java.io.InputStream;

/**
 * Streams a console log body line by line with bounded memory: a fixed read buffer plus one line buffer of
 * at most {@link #MAX_RAW_LINE_BYTES}; bytes of longer lines are dropped (the line is reported as overflowed
 * and later cut by {@link LogText#limitLine}). Every byte read is fed to the secret scanner, so a secret anywhere
 * in the scanned part of the log - including one straddling read chunks - stops processing.
 *
 * <p>Line terminators: {@code \n}, with a preceding {@code \r} removed (Jenkins' progressiveText sends CRLF).
 */
final class LogLineReader {

    /** Raw bytes kept per line; generous compared to the 4000-char output limit, to leave room for notes/ANSI. */
    static final int MAX_RAW_LINE_BYTES = 64 * 1024;
    private static final int READ_BUFFER = 64 * 1024;

    /** Receives lines; returns {@code false} to stop reading. */
    interface LineSink {
        boolean line(byte[] buf, int len, boolean overflowed);
    }

    /** Outcome of {@link #read}. */
    record Result(long bytesRead, boolean eof, boolean stoppedBySink, boolean stoppedByLimit, boolean secretFound,
                  int peakLineBufferBytes) {
    }

    private LogLineReader() {
    }

    /**
     * @param maxBytes          stop after reading this many bytes (the partial line at that point is discarded)
     * @param skipFirstLine     discard everything up to and including the first {@code \n} (used when reading
     *                          starts in the middle of the log)
     */
    static Result read(InputStream in, long maxBytes, boolean skipFirstLine, SecretLeakDetector.Scanner scanner,
                       LineSink sink) throws IOException {
        byte[] buf = new byte[READ_BUFFER];
        byte[] line = new byte[Math.min(8192, MAX_RAW_LINE_BYTES)];
        int lineLen = 0;
        boolean overflow = false;
        boolean skipping = skipFirstLine;
        long total = 0;
        int peak = line.length;
        while (true) {
            int want = (int) Math.min(buf.length, maxBytes - total);
            if (want <= 0) {
                return new Result(total, false, false, true, false, peak);
            }
            int n = in.read(buf, 0, want);
            if (n == -1) {
                break;
            }
            if (scanner.feed(buf, 0, n)) {
                return new Result(total + n, false, false, false, true, peak);
            }
            total += n;
            for (int i = 0; i < n; i++) {
                byte b = buf[i];
                if (b == '\n') {
                    if (skipping) {
                        skipping = false;
                    } else {
                        int len = lineLen;
                        if (len > 0 && line[len - 1] == '\r' && !overflow) {
                            len--;
                        }
                        if (!sink.line(line, len, overflow)) {
                            return new Result(total, false, true, false, false, peak);
                        }
                    }
                    lineLen = 0;
                    overflow = false;
                    continue;
                }
                if (skipping) {
                    continue;
                }
                if (lineLen < MAX_RAW_LINE_BYTES) {
                    if (lineLen == line.length) {
                        byte[] bigger = new byte[Math.min(line.length * 2, MAX_RAW_LINE_BYTES)];
                        System.arraycopy(line, 0, bigger, 0, lineLen);
                        line = bigger;
                        peak = Math.max(peak, line.length);
                    }
                    line[lineLen++] = b;
                } else {
                    overflow = true;
                }
            }
        }
        if (!skipping && (lineLen > 0 || overflow)) {
            int len = lineLen;
            if (len > 0 && line[len - 1] == '\r' && !overflow) {
                len--;
            }
            if (!sink.line(line, len, overflow)) {
                return new Result(total, true, true, false, false, peak);
            }
        }
        return new Result(total, true, false, false, false, peak);
    }
}
