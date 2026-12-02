package io.jgw.jenkins;

import io.jgw.core.BuildRef;
import io.jgw.core.GatewayHeaders;
import io.jgw.core.JobName;
import io.jgw.core.Limits;
import io.jgw.core.LogQuery;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import io.jgw.core.SecretLeakDetector;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * {@code logs.get} over {@code logText/progressiveText}.
 *
 * <p>Jenkins facts this relies on (integration/jenkins/API-NOTES.md, re-verified): the body uses CRLF and keeps
 * hidden console notes; {@code X-Text-Size} is the raw offset at the end of the returned text;
 * {@code X-More-Data: true} only while the build runs; <b>a {@code start} beyond the end makes Jenkins return the
 * whole log from offset 0</b> (so that is never used to learn the size); {@code HEAD} returns {@code X-Text-Size}
 * cheaply even for a 100 MiB log.
 *
 * <ul>
 *   <li><b>tail</b> / <b>grep</b>: learn the size with {@code HEAD}, then stream from
 *       {@code max(0, size - logScanBytes)}; only a ring buffer of output lines (bounded by the chunk limit) and
 *       one line buffer are kept, so memory does not depend on the log size. In grep mode line numbers are
 *       relative to the scan start. Whenever the scan did not start at offset 0 (log larger than the scan window),
 *       {@code X-Gateway-Log-Scan-Start} names the window offset in both modes (the body never carries gateway
 *       notes); in grep mode {@code X-Gateway-Truncated} is then {@code true}; in tail mode
 *       {@code X-Gateway-Truncated} is {@code true} only if the window held fewer lines than requested.</li>
 *   <li><b>range</b>: at most {@code maxBytes + 1 + 16 KiB} bytes are buffered and scanned; the chunk is cut at the
 *       last complete line within {@code maxBytes} (or, for a longer line, never inside an escape sequence; a hidden
 *       console note straddling the cut is consumed whole, which keeps the output within {@code maxBytes}), and
 *       the next offset is computed. When the chunk is complete, {@code X-Text-Size} is the exact next offset;
 *       when it is cut, the raw offset is derived by subtracting the CR bytes Jenkins inserted (one per line). For
 *       logs that already contain CRLF this under-estimates the offset, so the next read repeats some text - it
 *       never skips text.</li>
 * </ul>
 * The whole scanned upstream text and the final output are checked for secrets before anything is returned.
 *
 * <p><b>Live end (decision D12).</b> While Jenkins sends {@code X-More-Data: true} (in the headers, so before the body
 * is read) the build is still writing its log and the end of the body may cut a secret the build is printing. Then
 * the bytes that {@link io.jgw.core.SecretLeakDetector#holdBack} names at the end of what was read (at most the length
 * of the longest secret minus one; only those after the last line feed among them) are scanned but not returned, in
 * every mode. Range mode returns the text before them and points {@code X-Gateway-Log-Next-Start} at the first
 * held-back byte, counted back from {@code X-Text-Size} (the held-back bytes hold no line feed, so the count is exact
 * for UTF-8 logs and otherwise falls short, which repeats a few bytes and never skips any); tail and grep leave them
 * out and point {@code X-Gateway-Log-Next-Start} there too. A finished build's log is never held back. A build that
 * finishes between Jenkins' answer and the read is still treated as running (holding back more than needed is safe).
 */
@Component
public class LogsGetHandler extends JenkinsOperationHandler {

    /** Byte offset where a windowed tail/grep scan started (set in both modes whenever it is not 0). */
    static final String LOG_SCAN_START = GatewayHeaders.PREFIX + "Log-Scan-Start";

    public LogsGetHandler(JenkinsClientFactory clients) {
        super("logs.get", clients);
    }

    @Override
    OperationResult run(OperationRequest request, OperationContext context, JenkinsSession s) {
        JobName job = request.job().orElseThrow();
        BuildRef ref = request.build().orElse(BuildRef.ofAlias(BuildRef.Alias.lastBuild));
        LogQuery query = LogQuery.from(request.params(), context.limits());
        Jobs.ResolvedBuild rb = Jobs.resolve(s, job, ref, null);
        String base = Jobs.buildPath(job, rb.number()) + "/logText/progressiveText";
        return switch (query) {
            case LogQuery.Range r -> range(s, base, r);
            case LogQuery.Tail t -> windowed(s, base, "tail", new ConsoleLog.TailCollector(t.lines(), context.limits().logChunkBytes()), t.lines());
            case LogQuery.Grep g -> windowed(s, base, "grep",
                    new ConsoleLog.GrepCollector(g.text(), g.ignoreCase(), g.context(), g.maxMatches(), context.limits().logChunkBytes()), 0);
        };
    }

    // ------------------------------------------------------------------------------------------- tail / grep

    private OperationResult windowed(JenkinsSession s, String base, String mode, LogLineReader.LineSink collector, int tailLines) {
        Limits limits = s.limits();
        long size = logSize(s, base);
        long from = Math.max(0, size - limits.logScanBytes());
        UpstreamResponse r = s.openOk(base + "?start=" + from, "text/plain", Jobs.BUILD_NOT_FOUND);
        long textSize;
        boolean more;
        LogLineReader.Result res;
        try {
            textSize = textSize(r);
            more = moreData(r); // from the headers: decided before any byte of the body is read (D12)
            if (textSize < from) {
                throw UpstreamException.of(UpstreamException.Kind.PROTOCOL, "The build log changed while it was being read; retry.");
            }
            // CRLF conversion can at most double the bytes; also bounded by the scan limit if the log grew meanwhile
            long maxRead = Math.min(2 * (textSize - from), 2 * limits.logScanBytes()) + 1024;
            res = LogLineReader.read(r.body(), maxRead, from > 0, s.newScanner(), collector, more ? s.liveEnd() : null);
        } catch (IOException e) {
            throw r.failure(e);
        } finally {
            r.close();
        }
        if (res.secretFound()) {
            throw JenkinsSession.secretFound();
        }
        boolean truncated = res.stoppedByLimit();
        StringBuilder text = new StringBuilder();
        Map<String, String> headers = new LinkedHashMap<>();
        if (from > 0) {
            headers.put(LOG_SCAN_START, Long.toString(from)); // the log is larger than the scan window
        }
        if (collector instanceof ConsoleLog.TailCollector tail) {
            truncated |= tail.droppedForSize() || tail.linesCut() || (from > 0 && tail.lineCount() < tailLines);
            text.append(tail.text());
        } else if (collector instanceof ConsoleLog.GrepCollector grep) {
            // No gateway note in the body (it could be imitated by the build): the window offset is in
            // X-Gateway-Log-Scan-Start and X-Gateway-Truncated is true.
            truncated |= grep.outputFull() || grep.linesCut() || res.stoppedBySink() || from > 0;
            text.append(grep.text());
            headers.put(GatewayHeaders.LOG_MATCHES, Integer.toString(grep.matches()));
        }
        return textResult(s, text.toString(), mode, textSize, windowedNext(s, textSize, more, res), more, truncated,
                headers);
    }

    /**
     * {@code X-Gateway-Log-Next-Start} of tail and grep: the end of the log, or of a running build's log the first byte
     * that was held back, so that a range read from there neither skips that text nor returns the rest of a secret
     * whose beginning was held back. When the body was not read to its end (grep stopped early) the held-back part is
     * unknown and the hold-back length itself is used: a cut secret has at most that many bytes before the end.
     */
    private static long windowedNext(JenkinsSession s, long textSize, boolean live, LogLineReader.Result res) {
        if (!live) {
            return textSize;
        }
        long held = res.eof() ? res.heldBack() : s.holdBackBytes();
        return Math.max(0, textSize - held);
    }

    // ------------------------------------------------------------------------------------------- range

    private OperationResult range(JenkinsSession s, String base, LogQuery.Range q) {
        long start = q.start();
        int maxBytes = q.maxBytes();
        UpstreamResponse r = s.openOk(base + "?start=" + start, "text/plain", Jobs.BUILD_NOT_FOUND);
        long textSize;
        boolean more;
        Read read;
        try {
            textSize = textSize(r);
            more = moreData(r); // from the headers: decided before any byte of the body is read (D12)
            if (start >= textSize) {
                // nothing new; for start > size Jenkins would resend the whole log from 0: do not read it
                r.close();
                return textResult(s, "", "range", textSize, textSize, more, false, Map.of());
            }
            read = readUpTo(r.body(), maxBytes + 1L + ConsoleLog.RANGE_LOOKAHEAD, s.newScanner());
        } catch (IOException e) {
            throw r.failure(e);
        } finally {
            r.close();
        }
        byte[] buf = read.bytes();
        int len = buf.length;
        // the text before the start: scanned around the start (D13), and it tells whether the read begins inside a
        // hidden console note, whose rest is not text (D15)
        int noteRest = start > 0 ? lookBehind(s, base, start, buf) : 0;
        // Everything read may be returned only when it is the rest of a finished build's log. Otherwise the text may
        // continue after the last byte read (a running build, or a body longer than the read), and a secret cut there
        // must not be returned in part: the hold-back at the end is scanned but not returned (D12).
        boolean complete = read.eof() && !more;
        int usable = complete ? len : len - s.holdBack(buf, 0, len);
        boolean cut = usable > maxBytes;
        int consumed;
        if (cut) {
            consumed = ConsoleLog.cutPoint(buf, usable, maxBytes);
            if (more) {
                // an escape sequence or console note that is not complete before the held-back part comes whole later
                consumed = Math.min(consumed, ConsoleLog.liveEnd(buf, usable));
            }
        } else if (usable < len) {
            consumed = ConsoleLog.liveEnd(buf, usable);
        } else {
            consumed = len;
        }
        long next;
        if (consumed == len && read.eof()) {
            next = textSize;
        } else if (!cut && read.eof()) {
            // held back at the live end: X-Text-Size is the offset of the end of the body, and the held-back bytes hold
            // no line feed (no inserted CR), so counting them back is exact; it can only fall short (repeat, never
            // skip) when Jenkins re-encoded them into more bytes
            next = Math.max(start, textSize - (len - consumed));
        } else {
            // bytes of the log file behind the returned bytes, never more: one inserted CR for every line, and a
            // replacement character may stand for a single byte Jenkins could not decode (D3: repeat, never skip)
            long raw = consumed - ConsoleLog.crlfCount(buf, consumed) - 2L * ConsoleLog.replacementCount(buf, consumed);
            next = Math.min(textSize, start + (consumed == 0 ? 0 : Math.max(1, raw)));
            if (read.eof()) {
                // never beyond the first held-back byte, whatever the estimate above says
                next = Math.max(start, Math.min(next, textSize - (len - usable)));
            }
        }
        ConsoleLog.RangeText rt = ConsoleLog.splitRange(buf, Math.min(noteRest, consumed), consumed);
        return textResult(s, rt.text(), "range", textSize, next, more || next < textSize, cut || rt.linesCut(), Map.of());
    }

    /** How far before {@code start} a range read looks for the head of a console note it may begin inside of. */
    static final int NOTE_LOOK_BEHIND = 4096;

    /**
     * Reads the text before a range read's {@code start} once more, without returning any of it, for two checks.
     *
     * <p><b>Secrets (decision D13).</b> The caller chooses {@code start}; a read that begins inside a secret would
     * otherwise return the rest of it, and the scan of that read alone never sees the whole secret. A secret that lies
     * across {@code start} begins at most {@link JenkinsSession#holdBackBytes()} bytes before it and ends at most as
     * many after it, so that part is fed to a scanner of its own. Jenkins sends at most three bytes for each byte of
     * the log (CRLF for LF, U+FFFD for a byte it cannot decode), which the lengths below allow for.
     *
     * <p><b>Console notes (decision D15).</b> A hidden console note ({@code ESC[8mha:...ESC[0m}) is removed from the
     * text only when its head is seen. If the head lies before {@code start}, the read begins with the rest of the
     * note's encoded payload. The text before {@code start} shows that: a note head that is not closed there.
     *
     * @param main the bytes of the read itself (from {@code start})
     * @return how many bytes at the start of {@code main} are the rest of a console note (0 if none, or if it cannot
     *         be told)
     */
    private static int lookBehind(JenkinsSession s, String base, long start, byte[] main) {
        int held = s.holdBackBytes();
        long from = Math.max(0, start - Math.max(held, NOTE_LOOK_BEHIND));
        int before = (int) (start - from);
        UpstreamResponse r = s.openOk(base + "?start=" + from, "text/plain", Jobs.BUILD_NOT_FOUND);
        byte[] body;
        try {
            if (textSize(r) <= from) {
                // the log is shorter than when the size was read (it never shrinks): do not read a resent log
                throw UpstreamException.of(UpstreamException.Kind.PROTOCOL, "The build log changed while it was being read; retry.");
            }
            body = readUpTo(r.body(), 3L * before + 3L * held + 16 + ConsoleLog.MATCH_BYTES, null).bytes();
        } catch (IOException e) {
            throw r.failure(e);
        } finally {
            r.close();
        }
        // where the read itself begins in this text: at least `before` bytes in, more for every expanded byte
        int at = ConsoleLog.firstIndexOf(body, main, before, 3 * before + 1);
        // scanned from the byte that stands for start - hold-back, or an earlier one; when the point is not found, from
        // the first byte that can stand for it (more text than needed, never less)
        int scanFrom = at >= 0 ? ConsoleLog.backBy(body, at, held) : Math.max(0, before - held);
        if (held > 0 && s.newScanner().feed(body, scanFrom, body.length - scanFrom)) {
            throw JenkinsSession.secretFound();
        }
        if (at < 0 || !ConsoleLog.endsInsideNote(body, at)) {
            return 0;
        }
        // the end of the note, from the text read here when it is in it (the read itself may begin inside that end)
        int end = ConsoleLog.noteEndAfter(body, at);
        int rest = end >= 0 ? Math.min(main.length, end - at) : ConsoleLog.noteRest(main);
        // only what can be the rest of a note is left out, whatever the text before the start seemed to say
        return ConsoleLog.canBeNoteRest(main, rest) ? rest : 0;
    }

    /** Bytes read and whether the body ended within them. */
    private record Read(byte[] bytes, boolean eof) {
    }

    /** Reads at most {@code max} bytes, feeding the secret scanner (none: the caller scans what it needs). */
    private static Read readUpTo(InputStream in, long max, SecretLeakDetector.Scanner scanner) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(max, 64 * 1024));
        byte[] buf = new byte[16384];
        long total = 0;
        boolean eof = false;
        while (total < max) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, max - total));
            if (n == -1) {
                eof = true;
                break;
            }
            if (scanner != null && scanner.feed(buf, 0, n)) {
                throw JenkinsSession.secretFound();
            }
            out.write(buf, 0, n);
            total += n;
        }
        return new Read(out.toByteArray(), eof);
    }

    // ------------------------------------------------------------------------------------------- common

    private static OperationResult textResult(JenkinsSession s, String text, String mode, long size, long nextStart,
                                              boolean more, boolean truncated, Map<String, String> extra) {
        boolean[] capped = new boolean[1];
        byte[] body = LogText.utf8Capped(text, s.limits().logChunkBytes(), capped);
        s.requireNoSecret(body, 0, body.length);
        Map<String, String> h = new LinkedHashMap<>();
        h.put(GatewayHeaders.LOG_MODE, mode);
        h.put(GatewayHeaders.LOG_SIZE, Long.toString(size));
        h.put(GatewayHeaders.LOG_NEXT_START, Long.toString(nextStart));
        h.put(GatewayHeaders.LOG_MORE, Boolean.toString(more));
        h.put(GatewayHeaders.TRUNCATED, Boolean.toString(truncated || capped[0]));
        h.putAll(extra);
        return new OperationResult.StreamResult("text/plain; charset=utf-8", h, null, body.length, out -> out.write(body));
    }

    /** Learns the current log size cheaply with HEAD (falls back to a GET whose body is not read). */
    static long logSize(JenkinsSession s, String base) {
        return logState(s, base).size();
    }

    /**
     * Size of a build's log and whether Jenkins still writes it, from the headers of {@code progressiveText}.
     *
     * @param size {@code X-Text-Size}
     * @param live {@code X-More-Data: true}
     */
    record LogState(long size, boolean live) {
    }

    /**
     * Asks Jenkins with {@code HEAD} on {@code progressiveText} (no body; falls back to a GET whose body is not read
     * when the HEAD answer lacks {@code X-Text-Size}) for the size of the log and whether the build still writes it.
     * 404 is {@code NOT_FOUND}.
     */
    static LogState logState(JenkinsSession s, String base) {
        UpstreamResponse head = s.get("HEAD", base + "?start=0", "text/plain");
        try {
            if (head.status() == 404) {
                throw JenkinsSession.notFound(Jobs.BUILD_NOT_FOUND);
            }
            if (head.status() >= 200 && head.status() < 300 && head.header("X-Text-Size").isPresent()) {
                return new LogState(textSize(head), moreData(head));
            }
        } finally {
            head.close();
        }
        UpstreamResponse get = s.openOk(base + "?start=0", "text/plain", Jobs.BUILD_NOT_FOUND);
        try {
            return new LogState(textSize(get), moreData(get));
        } finally {
            get.close(); // aborts the transfer of the body
        }
    }

    static long textSize(UpstreamResponse r) {
        String v = r.header("X-Text-Size").orElse(null);
        if (v != null && v.matches("[0-9]{1,18}")) {
            return Long.parseLong(v);
        }
        throw UpstreamException.of(UpstreamException.Kind.PROTOCOL, "Jenkins returned an unexpected log response.");
    }

    static boolean moreData(UpstreamResponse r) {
        return r.header("X-More-Data").map(v -> v.trim().equalsIgnoreCase("true")).orElse(false);
    }
}
