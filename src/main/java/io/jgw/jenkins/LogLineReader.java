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
 * <p>Of a log that is still being written (a running build, decision D12) the last
 * {@link SecretLeakDetector#holdBackBytes()} bytes read are scanned but given to the sink only once more bytes follow
 * them; at the end of the body the bytes that {@link SecretLeakDetector#holdBack} names are not given to the sink at
 * all, and the last, unfinished line ends where {@link ConsoleLog#liveEnd} allows.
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

    /**
     * Outcome of {@link #read}.
     *
     * @param heldBack bytes at the end of the body that were read and scanned but are not part of any line given to the
     *                 sink (only when the body was read to its end and a hold-back applied; otherwise 0)
     */
    record Result(long bytesRead, boolean eof, boolean stoppedBySink, boolean stoppedByLimit, boolean secretFound,
                  int peakLineBufferBytes, long heldBack) {
    }

    private LogLineReader() {
    }

    /** Splits bytes into lines for the sink. */
    private static final class Splitter {
        private final LineSink sink;
        private byte[] line = new byte[Math.min(8192, MAX_RAW_LINE_BYTES)];
        private int lineLen;
        private boolean overflow;
        private boolean skipping;
        private int peak = line.length;

        Splitter(LineSink sink, boolean skipFirstLine) {
            this.sink = sink;
            this.skipping = skipFirstLine;
        }

        /** @return {@code false} if the sink asked to stop */
        boolean accept(byte[] buf, int off, int len) {
            for (int i = off; i < off + len; i++) {
                byte b = buf[i];
                if (b == '\n') {
                    if (skipping) {
                        skipping = false;
                    } else {
                        int n = lineLen;
                        if (n > 0 && line[n - 1] == '\r' && !overflow) {
                            n--;
                        }
                        if (!sink.line(line, n, overflow)) {
                            return false;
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
            return true;
        }

        /**
         * Gives the last, unterminated line to the sink. With {@code live}, it ends where {@link ConsoleLog#liveEnd}
         * allows (not inside an escape sequence, a CRLF pair or a UTF-8 sequence).
         *
         * @return the bytes of that line that were held back
         */
        int finish(boolean live, boolean[] sinkStopped) {
            if (skipping || (lineLen == 0 && !overflow)) {
                return 0;
            }
            int n = lineLen;
            int held = 0;
            if (live && !overflow) {
                n = ConsoleLog.liveEnd(line, lineLen);
                held = lineLen - n;
                if (n == 0) {
                    return held;
                }
            } else if (n > 0 && line[n - 1] == '\r' && !overflow) {
                n--;
            }
            sinkStopped[0] = !sink.line(line, n, overflow);
            return held;
        }
    }

    /**
     * @param maxBytes          stop after reading this many bytes (the partial line at that point is discarded)
     * @param skipFirstLine     discard everything up to and including the first {@code \n} (used when reading
     *                          starts in the middle of the log)
     * @param liveEnd           {@code null} for the log of a finished build; for a log that may still be written, the
     *                          detector whose hold-back applies at its end
     */
    static Result read(InputStream in, long maxBytes, boolean skipFirstLine, SecretLeakDetector.Scanner scanner,
                       LineSink sink, SecretLeakDetector liveEnd) throws IOException {
        byte[] buf = new byte[READ_BUFFER];
        int delay = liveEnd == null ? 0 : liveEnd.holdBackBytes();
        byte[] pending = new byte[delay]; // the last bytes read, not yet given to the splitter
        int pendingLen = 0;
        Splitter split = new Splitter(sink, skipFirstLine);
        long total = 0;
        while (true) {
            int want = (int) Math.min(buf.length, maxBytes - total);
            if (want <= 0) {
                return new Result(total, false, false, true, false, split.peak, 0);
            }
            int n = in.read(buf, 0, want);
            if (n == -1) {
                break;
            }
            if (scanner.feed(buf, 0, n)) {
                return new Result(total + n, false, false, false, true, split.peak, 0);
            }
            total += n;
            // bytes beyond the last `delay` ones go to the splitter, oldest first
            int release = pendingLen + n - delay;
            if (release <= 0) {
                System.arraycopy(buf, 0, pending, pendingLen, n);
                pendingLen += n;
                continue;
            }
            int fromPending = Math.min(release, pendingLen);
            int fromBuf = release - fromPending;
            if (!split.accept(pending, 0, fromPending) || !split.accept(buf, 0, fromBuf)) {
                return new Result(total, false, true, false, false, split.peak, 0);
            }
            System.arraycopy(pending, fromPending, pending, 0, pendingLen - fromPending);
            pendingLen -= fromPending;
            System.arraycopy(buf, fromBuf, pending, pendingLen, n - fromBuf);
            pendingLen += n - fromBuf;
        }
        long held = 0;
        if (liveEnd != null) {
            int cut = liveEnd.holdBack(pending, 0, pendingLen);
            if (!split.accept(pending, 0, pendingLen - cut)) {
                return new Result(total, true, true, false, false, split.peak, 0);
            }
            held = cut;
        }
        boolean[] stopped = new boolean[1];
        held += split.finish(liveEnd != null, stopped);
        return new Result(total, true, stopped[0], false, false, split.peak, held);
    }
}
