package io.jgw.jenkins;

import static io.jgw.jenkins.ConsoleFakes.ESC;
import static io.jgw.jenkins.ConsoleFakes.NOTE;
import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayHeaders;
import io.jgw.core.Limits;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** logs.get: tail, range and grep modes, cleaning, limits and memory bounds (criterion 12). */
class LogsTest {

    private static final String BUILD = Fixtures.FREESTYLE_PATH + "/2";
    private static final String LONG = "LONGLINE:" + "x".repeat(6000) + ":END";
    private static final String LOG = String.join("\n",
            "Started by user " + NOTE + "admin",
            ESC + "[32mGREEN: compilation ok" + ESC + "[0m " + ESC + "[1;31mBOLD RED: not an error" + ESC + "[0m",
            LONG,
            "line 4",
            "ERROR: assertion failed: expected 42 but got 41",
            "line 6",
            "line 7",
            "line 8",
            "Error: second failure",
            "Finished: FAILURE") + "\n";
    private static final List<String> CLEAN = List.of(
            "Started by user admin",
            "GREEN: compilation ok BOLD RED: not an error",
            LONG.substring(0, Limits.LOG_MAX_LINE_CHARS) + LogText.LINE_CUT_MARKER,
            "line 4",
            "ERROR: assertion failed: expected 42 but got 41",
            "line 6", "line 7", "line 8",
            "Error: second failure",
            "Finished: FAILURE");

    private FakeJenkins jenkins;
    private Harness h;

    @BeforeEach
    void setUp() throws Exception {
        jenkins = Fixtures.freestyle(FakeJenkins.http());
        ConsoleFakes.register(jenkins, BUILD, ConsoleFakes.fixed(LOG, false));
        h = new Harness(jenkins.baseUrl());
    }

    @AfterEach
    void tearDown() {
        h.close();
        jenkins.close();
    }

    private static Map<String, Object> q(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("job", "demo/freestyle-params");
        m.put("build", "2");
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    @Test
    void defaultTailIsCleaned() {
        Harness.Streamed s = h.stream("logs.get", q());
        assertThat(s.text()).isEqualTo(String.join("\n", CLEAN) + "\n");
        assertThat(s.text()).doesNotContain(ESC).doesNotContain("\r").doesNotContain("ha:////");
        int size = LOG.getBytes(StandardCharsets.UTF_8).length;
        assertThat(s.header(GatewayHeaders.LOG_MODE)).isEqualTo("tail");
        assertThat(s.header(GatewayHeaders.LOG_SIZE)).isEqualTo(Integer.toString(size));
        assertThat(s.header(GatewayHeaders.LOG_NEXT_START)).isEqualTo(Integer.toString(size));
        assertThat(s.header(GatewayHeaders.LOG_MORE)).isEqualTo("false");
        assertThat(s.header(GatewayHeaders.TRUNCATED)).isEqualTo("true"); // the long line was cut
        assertThat(s.result().contentType()).isEqualTo("text/plain; charset=utf-8");
        assertThat(s.result().gatewayHeaders().keySet()).allMatch(k -> k.startsWith("X-Gateway-"));
        // size was learned with HEAD, then read from 0 (log smaller than the scan limit)
        assertThat(jenkins.requests()).filteredOn(r -> r.path().endsWith("progressiveText"))
                .extracting(r -> r.method() + " " + r.query()).containsExactly("HEAD start=0", "GET start=0");
    }

    @Test
    void tailLines() {
        Harness.Streamed s = h.stream("logs.get", q("tailLines", 2));
        assertThat(s.text()).isEqualTo("Error: second failure\nFinished: FAILURE\n");
        assertThat(s.header(GatewayHeaders.TRUNCATED)).isEqualTo("false");
        assertThat(s.header(LogsGetHandler.LOG_SCAN_START)).as("whole log scanned").isNull();
    }

    @Test
    void grepWithContextAndLineNumbers() {
        Harness.Streamed s = h.stream("logs.get", q("grep", "error", "ignoreCase", true, "context", 1));
        assertThat(s.text()).isEqualTo("""
                1-Started by user admin
                2:GREEN: compilation ok BOLD RED: not an error
                3-%s
                4-line 4
                5:ERROR: assertion failed: expected 42 but got 41
                6-line 6
                --
                8-line 8
                9:Error: second failure
                10-Finished: FAILURE
                """.formatted(CLEAN.get(2)));
        assertThat(s.header(GatewayHeaders.LOG_MATCHES)).isEqualTo("3");
        assertThat(s.header(GatewayHeaders.LOG_MODE)).isEqualTo("grep");
    }

    @Test
    void grepIsLiteralCaseSensitiveAndStopsAtMaxMatches() {
        Harness.Streamed s = h.stream("logs.get", q("grep", "ERROR", "maxMatches", 1));
        assertThat(s.text()).isEqualTo("5:ERROR: assertion failed: expected 42 but got 41\n");
        assertThat(s.header(GatewayHeaders.LOG_MATCHES)).isEqualTo("1");
        assertThat(s.header(GatewayHeaders.TRUNCATED)).isEqualTo("true");
        Harness.Streamed none = h.stream("logs.get", q("grep", "e.r"));
        assertThat(none.text()).isEmpty();
        assertThat(none.header(GatewayHeaders.LOG_MATCHES)).isEqualTo("0");
    }

    @Test
    void rangeFollowingReassemblesTheLogExactly() {
        int size = LOG.getBytes(StandardCharsets.UTF_8).length;
        StringBuilder all = new StringBuilder();
        long start = 0;
        int calls = 0;
        while (true) {
            Harness.Streamed s = h.stream("logs.get", q("start", start, "maxBytes", 1000));
            assertThat(s.body().length).isLessThanOrEqualTo(1000);
            all.append(s.text());
            long next = Long.parseLong(s.header(GatewayHeaders.LOG_NEXT_START));
            assertThat(next).isGreaterThan(start);
            start = next;
            calls++;
            if (next == size) {
                assertThat(s.header(GatewayHeaders.LOG_MORE)).isEqualTo("false");
                break;
            }
            assertThat(s.header(GatewayHeaders.LOG_MORE)).isEqualTo("true");
            assertThat(s.header(GatewayHeaders.TRUNCATED)).isEqualTo("true");
        }
        assertThat(calls).isGreaterThan(6);
        // every line arrives exactly once; the 6013-char line arrives in pieces (no line > maxBytes per call)
        List<String> expected = new ArrayList<>(CLEAN);
        expected.set(2, LONG);
        assertThat(all.toString()).isEqualTo(String.join("\n", expected) + "\n");
    }

    @Test
    void rangeWithTinyChunksNeverSplitsConsoleNotesOrEscapes() {
        int size = LOG.getBytes(StandardCharsets.UTF_8).length;
        StringBuilder all = new StringBuilder();
        long start = 0;
        for (int i = 0; i < 10_000 && start < size; i++) {
            Harness.Streamed s = h.stream("logs.get", q("start", start, "maxBytes", 7));
            assertThat(s.body().length).isLessThanOrEqualTo(7);
            all.append(s.text());
            long next = Long.parseLong(s.header(GatewayHeaders.LOG_NEXT_START));
            assertThat(next).isGreaterThan(start);
            start = next;
        }
        assertThat(start).isEqualTo(size);
        List<String> expected = new ArrayList<>(CLEAN);
        expected.set(2, LONG);
        assertThat(all.toString()).isEqualTo(String.join("\n", expected) + "\n");
    }

    @Test
    void rangeBeyondEndReturnsNothingAndDoesNotReadTheWholeLog() {
        int size = LOG.getBytes(StandardCharsets.UTF_8).length;
        Harness.Streamed s = h.stream("logs.get", q("start", size + 1000L));
        assertThat(s.text()).isEmpty();
        assertThat(s.header(GatewayHeaders.LOG_NEXT_START)).isEqualTo(Integer.toString(size));
        Harness.Streamed atEnd = h.stream("logs.get", q("start", size));
        assertThat(atEnd.text()).isEmpty();
    }

    @Test
    void runningBuildReportsMore() {
        ConsoleFakes.register(jenkins, BUILD, ConsoleFakes.fixed("tick 1/60\ntick 2/60\n", true));
        Harness.Streamed s = h.stream("logs.get", q("start", 0));
        assertThat(s.text()).isEqualTo("tick 1/60\ntick 2/60\n");
        assertThat(s.header(GatewayHeaders.LOG_MORE)).isEqualTo("true");
        assertThat(s.header(GatewayHeaders.LOG_NEXT_START)).isEqualTo("20");
    }

    @Test
    void secretInLogIsWithheldInEveryMode() {
        ConsoleFakes.register(jenkins, BUILD, ConsoleFakes.fixed("ok\nTOKEN=" + Harness.JENKINS_TOKEN + "\nmore\n", false));
        assertThat(h.fail("logs.get", q()).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
        assertThat(h.fail("logs.get", q("start", 0)).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
        assertThat(h.fail("logs.get", q("grep", "ok")).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
        ConsoleFakes.register(jenkins, BUILD, ConsoleFakes.fixed("agent " + Harness.AGENT_TOKEN + "\n", false));
        assertThat(h.fail("logs.get", q()).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
    }

    @Test
    void secretStraddlingChunksIsDetected() {
        String token = Harness.JENKINS_TOKEN;
        String raw = "a".repeat(30_000) + token + "\nend\n";
        int split = 30_000 + token.length() / 2;
        jenkins.on("GET", BUILD + "/logText/progressiveText", ex -> {
            byte[] all = raw.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("X-Text-Size", Integer.toString(all.length));
            ex.sendResponseHeaders(200, 0);
            OutputStream out = ex.getResponseBody();
            out.write(all, 0, split);
            out.flush();
            Thread.sleep(200);
            out.write(all, split, all.length - split);
            out.close();
        });
        jenkins.on("HEAD", BUILD + "/logText/progressiveText", ConsoleFakes.fixed(raw, false));
        assertThat(h.fail("logs.get", q()).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
        assertThat(h.fail("logs.get", q("start", 0)).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
    }

    @Test
    void secretAssembledByStrippingAnsiIsDetected() {
        String t = Harness.JENKINS_TOKEN;
        String sneaky = t.substring(0, 10) + ESC + "[0m" + t.substring(10);
        ConsoleFakes.register(jenkins, BUILD, ConsoleFakes.fixed("x " + sneaky + "\n", false));
        assertThat(h.fail("logs.get", q()).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
        assertThat(h.fail("logs.get", q("start", 0)).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
    }

    @Test
    void unknownBuildIsNotFound() {
        assertThat(h.fail("logs.get", Map.of("job", "demo/freestyle-params", "build", "99")).code()).isEqualTo(ErrorCode.NOT_FOUND);
    }

    // ------------------------------------------------------------------------------------------- 100 MiB

    private static final long BIG_LINES = 100L * Limits.MIB / 100; // 1,048,576 lines, 104,857,600 bytes

    @Test
    void hundredMebibyteLogTailReadsOnlyTheScanWindow() {
        ConsoleFakes.register(jenkins, BUILD, ConsoleFakes.synthetic(BIG_LINES));
        long t0 = System.nanoTime();
        Harness.Streamed s = h.stream("logs.get", q("tailLines", 5000));
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(30));
        long size = BIG_LINES * 100;
        assertThat(s.header(GatewayHeaders.LOG_SIZE)).isEqualTo(Long.toString(size));
        assertThat(s.body().length).isLessThanOrEqualTo(Limits.DEFAULT_LOG_CHUNK_BYTES);
        assertThat(s.header(GatewayHeaders.TRUNCATED)).isEqualTo("true"); // 5000 x 100 bytes > 64 KiB chunk
        assertThat(s.header(LogsGetHandler.LOG_SCAN_START)).as("tail on a log larger than the scan window says so")
                .isEqualTo(Long.toString(size - Limits.DEFAULT_LOG_SCAN_BYTES));
        assertThat(s.text()).endsWith(String.format("%09d BIG-LOG DONE", BIG_LINES) + ".".repeat(99 - 22) + "\n");
        List<FakeJenkins.Recorded> gets = jenkins.requests("GET").stream().filter(r -> r.path().endsWith("progressiveText")).toList();
        assertThat(gets).hasSize(1);
        long start = Long.parseLong(gets.getFirst().query().replace("start=", ""));
        assertThat(start).isEqualTo(size - Limits.DEFAULT_LOG_SCAN_BYTES);
    }

    @Test
    void hundredMebibyteLogGrepWithinDefaultScanLimitFlagsTruncation() {
        ConsoleFakes.register(jenkins, BUILD, ConsoleFakes.synthetic(BIG_LINES));
        Harness.Streamed s = h.stream("logs.get", q("grep", "NEEDLE"));
        assertThat(s.header(GatewayHeaders.TRUNCATED)).isEqualTo("true");
        assertThat(s.header(GatewayHeaders.LOG_MATCHES)).isEqualTo("0");
        assertThat(s.text()).as("no gateway note inside the untrusted body; truncation is only in the headers").isEmpty();
        assertThat(s.header(LogsGetHandler.LOG_SCAN_START)).isEqualTo(Long.toString(BIG_LINES * 100 - Limits.DEFAULT_LOG_SCAN_BYTES));
    }

    @Test
    void hundredMebibyteLogGrepWithMaximumScanLimitFindsTheNeedle() {
        h.limits = Harness.limits(60, Limits.DEFAULT_LOG_CHUNK_BYTES, Limits.MAX_LOG_SCAN_BYTES, Limits.DEFAULT_ARTIFACT_MAX_BYTES);
        ConsoleFakes.register(jenkins, BUILD, ConsoleFakes.synthetic(BIG_LINES));
        Harness.Streamed s = h.stream("logs.get", q("grep", "NEEDLE", "context", 1));
        long n = BIG_LINES / 2;
        assertThat(s.text()).isEqualTo((n - 1) + "-" + new String(ConsoleFakes.line(n - 1, BIG_LINES)) + "\n"
                + n + ":" + new String(ConsoleFakes.line(n, BIG_LINES)) + "\n"
                + (n + 1) + "-" + new String(ConsoleFakes.line(n + 1, BIG_LINES)) + "\n");
        assertThat(s.header(GatewayHeaders.TRUNCATED)).isEqualTo("false");
        assertThat(URLDecoder.decode(jenkins.requests("GET").getLast().query(), StandardCharsets.UTF_8)).isEqualTo("start=0");
    }

    @Test
    void collectorsAreMemoryBoundedOnAHundredMebibyteStream() throws Exception {
        // a 100 MiB log without any newline in its first half, then 100-byte lines
        long half = 50L * Limits.MIB;
        InputStream in = new InputStream() {
            long pos;
            final long total = 100L * Limits.MIB;

            @Override
            public int read() {
                throw new UnsupportedOperationException();
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (pos >= total) {
                    return -1;
                }
                int n = (int) Math.min(len, total - pos);
                for (int i = 0; i < n; i++) {
                    long p = pos + i;
                    b[off + i] = p < half ? (byte) 'x' : ((p - half) % 100 == 99 ? (byte) '\n' : (byte) 'y');
                }
                pos += n;
                return n;
            }
        };
        ConsoleLog.TailCollector tail = new ConsoleLog.TailCollector(LogQueryLimits.MAX_TAIL, Limits.DEFAULT_LOG_CHUNK_BYTES);
        LogLineReader.Result res = LogLineReader.read(in, Long.MAX_VALUE, false, Harness.detector().newScanner(), tail, null);
        assertThat(res.eof()).isTrue();
        assertThat(res.peakLineBufferBytes()).isLessThanOrEqualTo(LogLineReader.MAX_RAW_LINE_BYTES);
        assertThat(tail.peakBytes()).isLessThanOrEqualTo(Limits.DEFAULT_LOG_CHUNK_BYTES + Limits.LOG_MAX_LINE_CHARS * 3L + 64);
        assertThat(tail.text().length()).isLessThanOrEqualTo(Limits.DEFAULT_LOG_CHUNK_BYTES);

        ConsoleLog.GrepCollector grep = new ConsoleLog.GrepCollector("x", false, 10, 1000, Limits.DEFAULT_LOG_CHUNK_BYTES);
        LogLineReader.read(new ByteArrayInputStream(("x".repeat(10_000_000) + "\n").repeat(3).getBytes()), Long.MAX_VALUE,
                false, Harness.detector().newScanner(), grep, null);
        assertThat(grep.text()).contains(LogText.LINE_CUT_MARKER);
        assertThat(grep.outputBytes()).isLessThanOrEqualTo(Limits.DEFAULT_LOG_CHUNK_BYTES + 3L * (Limits.LOG_MAX_LINE_CHARS + 64));
    }

    /** Local alias to keep the test readable. */
    private static final class LogQueryLimits {
        static final int MAX_TAIL = io.jgw.core.LogQuery.MAX_TAIL_LINES;
    }
}
