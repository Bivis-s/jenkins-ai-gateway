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
            more = moreData(r);
            if (textSize < from) {
                throw UpstreamException.of(UpstreamException.Kind.PROTOCOL, "The build log changed while it was being read; retry.");
            }
            // CRLF conversion can at most double the bytes; also bounded by the scan limit if the log grew meanwhile
            long maxRead = Math.min(2 * (textSize - from), 2 * limits.logScanBytes()) + 1024;
            res = LogLineReader.read(r.body(), maxRead, from > 0, s.newScanner(), collector);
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
        return textResult(s, text.toString(), mode, textSize, textSize, more, truncated, headers);
    }

    // ------------------------------------------------------------------------------------------- range

    private OperationResult range(JenkinsSession s, String base, LogQuery.Range q) {
        long start = q.start();
        int maxBytes = q.maxBytes();
        UpstreamResponse r = s.openOk(base + "?start=" + start, "text/plain", Jobs.BUILD_NOT_FOUND);
        long textSize;
        boolean more;
        byte[] buf;
        try {
            textSize = textSize(r);
            more = moreData(r);
            if (start >= textSize) {
                // nothing new; for start > size Jenkins would resend the whole log from 0: do not read it
                r.close();
                return textResult(s, "", "range", textSize, textSize, more, false, Map.of());
            }
            buf = readUpTo(r.body(), maxBytes + 1L + ConsoleLog.RANGE_LOOKAHEAD, s.newScanner());
        } catch (IOException e) {
            throw r.failure(e);
        } finally {
            r.close();
        }
        boolean cut = buf.length > maxBytes;
        int consumed = cut ? ConsoleLog.cutPoint(buf, buf.length, maxBytes) : buf.length;
        long next;
        if (cut) {
            long raw = consumed - ConsoleLog.crlfCount(buf, consumed);
            next = Math.min(textSize, start + Math.max(1, raw));
        } else {
            next = textSize;
        }
        ConsoleLog.RangeText rt = ConsoleLog.splitRange(buf, consumed);
        return textResult(s, rt.text(), "range", textSize, next, more || next < textSize, cut || rt.linesCut(), Map.of());
    }

    /** Reads at most {@code max} bytes, feeding the secret scanner. */
    private static byte[] readUpTo(InputStream in, long max, SecretLeakDetector.Scanner scanner) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(max, 64 * 1024));
        byte[] buf = new byte[16384];
        long total = 0;
        while (total < max) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, max - total));
            if (n == -1) {
                break;
            }
            if (scanner.feed(buf, 0, n)) {
                throw JenkinsSession.secretFound();
            }
            out.write(buf, 0, n);
            total += n;
        }
        return out.toByteArray();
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
        UpstreamResponse head = s.get("HEAD", base + "?start=0", "text/plain");
        try {
            if (head.status() == 404) {
                throw JenkinsSession.notFound(Jobs.BUILD_NOT_FOUND);
            }
            if (head.status() >= 200 && head.status() < 300 && head.header("X-Text-Size").isPresent()) {
                return textSize(head);
            }
        } finally {
            head.close();
        }
        UpstreamResponse get = s.openOk(base + "?start=0", "text/plain", Jobs.BUILD_NOT_FOUND);
        try {
            return textSize(get);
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
