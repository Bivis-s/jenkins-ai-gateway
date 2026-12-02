package io.jgw.jenkins;

import static io.jgw.jenkins.ConsoleFakes.ESC;
import static io.jgw.jenkins.ConsoleFakes.NOTE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.GatewayHeaders;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code logs.get} at the live end of a running build's log (decision D12): while Jenkins sends {@code X-More-Data}, the
 * bytes that may be the beginning of a secret the build is printing are held back in every mode, the follow sequence
 * neither skips nor repeats a byte, and a finished build's log is returned completely.
 */
class LogsLiveEndTest {

    private static final String BUILD = Fixtures.FREESTYLE_PATH + "/2";
    private static final String PROGRESSIVE = BUILD + "/logText/progressiveText";
    /** Every form the gateway's detector matches: the Jenkins token, the Basic credential, an agent token. */
    static final List<String> SECRETS = List.of(Harness.JENKINS_TOKEN,
            Base64.getEncoder().encodeToString(("gateway-test:" + Harness.JENKINS_TOKEN).getBytes(StandardCharsets.UTF_8)),
            Harness.AGENT_TOKEN);
    /** The text before the secret in the logs below. */
    private static final String SAFE = "line 1\nTOKEN=";

    private FakeJenkins jenkins;
    private Harness h;

    @BeforeEach
    void setUp() throws Exception {
        jenkins = Fixtures.freestyle(FakeJenkins.http());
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

    private static int bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    private static long next(Harness.Streamed s) {
        return Long.parseLong(s.header(GatewayHeaders.LOG_NEXT_START));
    }

    /**
     * Serves {@code versions} of a growing log, one per GET (the last one again after that); HEAD answers like the next
     * GET. Every version but the last is served as running ({@code X-More-Data: true}), the last as finished.
     */
    private static FakeJenkins.Handler growing(List<String> versions) {
        return growingBytes(versions.stream().map(v -> v.getBytes(StandardCharsets.UTF_8)).toList());
    }

    private static FakeJenkins.Handler growingBytes(List<byte[]> versions) {
        AtomicInteger gets = new AtomicInteger();
        return ex -> {
            boolean head = ex.getRequestMethod().equals("HEAD");
            int i = Math.min(head ? gets.get() : gets.getAndIncrement(), versions.size() - 1);
            ConsoleFakes.fixed(versions.get(i), i < versions.size() - 1).handle(ex);
        };
    }

    // ------------------------------------------------------------------ every cut position, every mode

    @Test
    void noByteOfASecretCutByTheLiveEndIsReturnedInAnyMode() {
        for (String secret : SECRETS) {
            for (int k = 1; k < secret.length(); k++) {
                String raw = SAFE + secret.substring(0, k);
                ConsoleFakes.register(jenkins, BUILD, ConsoleFakes.fixed(raw, true));
                String what = secret.substring(0, 6) + "... cut after " + k;

                Harness.Streamed range = h.stream("logs.get", q("start", 0));
                assertThat(SAFE).as(what).startsWith(range.text());
                assertThat(next(range)).as(what).isLessThanOrEqualTo(bytes(SAFE));
                assertThat(range.header(GatewayHeaders.LOG_MORE)).isEqualTo("true");
                assertThat(range.header(GatewayHeaders.LOG_SIZE)).isEqualTo(Integer.toString(bytes(raw)));

                Harness.Streamed small = h.stream("logs.get", q("start", 0, "maxBytes", 9));
                assertThat(SAFE).as(what).startsWith(small.text());

                Harness.Streamed tail = h.stream("logs.get", q("tailLines", 5));
                assertThat(SAFE).as(what).startsWith(tail.text().replaceAll("\n$", ""));
                assertThat(next(tail)).as(what).isLessThanOrEqualTo(bytes(SAFE));

                Harness.Streamed grep = h.stream("logs.get", q("grep", "TOKEN"));
                assertThat(grep.text()).as(what).matches("(2:T?O?K?E?N?=?\\n)?");
                assertThat(next(grep)).as(what).isLessThanOrEqualTo(bytes(SAFE));
            }
        }
    }

    @Test
    void theCompleteSecretIsTheStandardWithheldAnswer() {
        for (String secret : SECRETS) {
            ConsoleFakes.register(jenkins, BUILD, ConsoleFakes.fixed(SAFE + secret, true));
            for (Map<String, Object> params : List.of(q("start", 0), q("tailLines", 5), q("grep", "TOKEN"))) {
                GatewayException e = h.fail("logs.get", params);
                assertWithheld(e);
            }
        }
    }

    private static void assertWithheld(GatewayException e) {
        assertThat(e.code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
        assertThat(e.secretWithheld()).isTrue();
        assertThat(e.getMessage()).isEqualTo(GatewayException.UNEXPECTED_UPSTREAM_MESSAGE);
        assertThat(e.hint()).isNull();
    }

    // ------------------------------------------------------------------ a range read that starts inside a secret (D13)

    @Test
    void aRangeReadThatStartsInsideASecretReturnsNoPartOfIt() {
        String after = "\nnext line\n";
        for (String secret : SECRETS) {
            for (boolean running : new boolean[] {false, true}) {
                String raw = SAFE + secret + after;
                ConsoleFakes.register(jenkins, BUILD, ConsoleFakes.fixed(raw, running));
                for (int k = 1; k < secret.length(); k++) {
                    // the read alone would return the secret without its first k bytes
                    GatewayException e = h.fail("logs.get", q("start", bytes(SAFE) + k));
                    assertWithheld(e);
                    assertWithheld(h.fail("logs.get", q("start", bytes(SAFE) + k, "maxBytes", 5)));
                }
            }
        }
    }

    @Test
    void aRangeReadThatStartsInsideASecretIsWithheldAlsoAfterManyShortLines() {
        // every line feed before the secret is two bytes in what Jenkins sends: the scan around the start must still
        // reach the end of the secret
        String before = "\n".repeat(3 * h.detectorHoldBack());
        for (String secret : SECRETS) {
            String raw = before + secret + "\nnext line\n";
            ConsoleFakes.register(jenkins, BUILD, ConsoleFakes.fixed(raw, false));
            for (int k = 1; k < secret.length(); k++) {
                assertWithheld(h.fail("logs.get", q("start", bytes(before) + k)));
            }
        }
    }

    // ------------------------------------------------------------------ a range read that starts inside a note (D15)

    @Test
    void aRangeReadThatStartsInsideAConsoleNoteReturnsNoneOfItsPayload() {
        String payload = "AAAAlx+LCAAAAAAAAP9b85aBtbiIQTGjNKU4P08vOT+vOD8nVc83PyU1x6OyILUoJzMv2y+/JJUBAhiZGBgqihhk0NSjKDWzXb3RdlLBUSYGJk8GtpzUvPSSDB8G5tKinBIGIZ+sxLJE/ZzEvHT94JKizLx0a6BxUmjGOUNodHsLgAzeEgYZ/eT83ILSktQi/eKSosTcbP2SstRi3YqcnIySkgIAh2Ur6cAAAAA=";
        String note = ESC + "[8mha:////4" + payload + ESC + "[0m";
        String before = "first line\nsecond ";
        String after = "[Pipeline] stage\nlast line\n";
        String raw = before + note + after;
        ConsoleFakes.register(jenkins, BUILD, ConsoleFakes.fixed(raw, false));
        // from the start and from the head of the note: the note is removed as before
        assertThat(h.stream("logs.get", q("start", 0)).text()).isEqualTo(before + after);
        int head = bytes(before);
        assertThat(h.stream("logs.get", q("start", head)).text()).isEqualTo(after);
        // from every byte inside the note: none of its payload, the text after it complete, the offsets unchanged
        for (int k = 1; k < bytes(note); k++) {
            Harness.Streamed s = h.stream("logs.get", q("start", head + k));
            assertThat(s.text()).as("start " + k + " bytes into the note").isEqualTo(after);
            assertThat(next(s)).isEqualTo(bytes(raw));
        }
        Harness.Streamed small = h.stream("logs.get", q("start", head + 20, "maxBytes", 10));
        assertThat(small.text()).isEmpty();
        assertThat(next(small)).isGreaterThan(head + 20L);
        // just after the note, and in plain text that only looks like the end of one: nothing is left out
        assertThat(h.stream("logs.get", q("start", head + bytes(note))).text()).isEqualTo(after);
        String plain = "first line\nsecond PASSED" + ESC + "[0m rest of the line\n";
        ConsoleFakes.register(jenkins, BUILD, ConsoleFakes.fixed(plain, false));
        assertThat(h.stream("logs.get", q("start", bytes("first line\nsecond PA"))).text()).isEqualTo("SSED rest of the line\n");
    }

    @Test
    void aRangeReadThatStartsAfterASecretIsNotRefused() {
        String after = "\nnext line\nlast line\n";
        for (String secret : SECRETS) {
            String raw = SAFE + secret + after;
            ConsoleFakes.register(jenkins, BUILD, ConsoleFakes.fixed(raw, false));
            // the first byte after the secret: the text before the start is scanned, but the secret ends there
            assertWithheld(h.fail("logs.get", q("start", bytes(SAFE) + bytes(secret) - 1)));
            int clear = bytes(SAFE) + bytes(secret) + h.detectorHoldBack() + 1;
            String padded = raw + "x".repeat(2 * h.detectorHoldBack()) + "\nend\n";
            ConsoleFakes.register(jenkins, BUILD, ConsoleFakes.fixed(padded, false));
            Harness.Streamed range = h.stream("logs.get", q("start", clear));
            assertThat(padded.substring(clear)).isEqualTo(range.text());
            assertThat(next(range)).isEqualTo(bytes(padded));
        }
    }

    @Test
    void aRangeReadFromTheStartAndAnEmptyOneAskJenkinsOnlyOnce() {
        String raw = "line 1\nline 2\n";
        ConsoleFakes.register(jenkins, BUILD, ConsoleFakes.fixed(raw, false));
        jenkins.clearRequests();
        assertThat(h.stream("logs.get", q("start", 0)).text()).isEqualTo(raw);
        assertThat(h.stream("logs.get", q("start", bytes(raw))).text()).isEmpty();
        assertThat(jenkins.requests().stream().filter(r -> r.path().endsWith("/progressiveText")).count()).isEqualTo(2);
    }

    @Test
    void followingALogWithBytesThatCannotBeDecodedSkipsNothing() {
        java.io.ByteArrayOutputStream raw = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < 40; i++) {
            raw.writeBytes(("line-" + i + " ").getBytes(StandardCharsets.UTF_8));
            for (int k = 0; k < 30; k++) {
                raw.write(0xFF);
            }
            raw.write('\n');
        }
        byte[] bytes = raw.toByteArray();
        ConsoleFakes.register(jenkins, BUILD, ex -> {
            int start = (int) ConsoleFakes.start(ex);
            byte[] rest = java.util.Arrays.copyOfRange(bytes, start > bytes.length ? 0 : start, bytes.length);
            byte[] body = new String(rest, StandardCharsets.UTF_8).replace("\n", "\r\n").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/plain;charset=utf-8");
            ex.getResponseHeaders().set("X-Text-Size", Integer.toString(bytes.length));
            if (ex.getRequestMethod().equals("HEAD") || body.length == 0) {
                ex.sendResponseHeaders(200, -1);
                return;
            }
            ex.sendResponseHeaders(200, body.length);
            try (java.io.OutputStream out = ex.getResponseBody()) {
                out.write(body);
            }
        });
        StringBuilder all = new StringBuilder();
        long at = 0;
        for (int calls = 0; calls < 500; calls++) {
            Harness.Streamed s = h.stream("logs.get", q("start", at, "maxBytes", 200));
            all.append(s.text());
            long next = next(s);
            if (s.header(GatewayHeaders.LOG_MORE).equals("false")) {
                break;
            }
            assertThat(next).as("progress").isGreaterThan(at);
            at = next;
        }
        for (int i = 0; i < 40; i++) {
            assertThat(all.toString()).as("line " + i).contains("line-" + i + " ");
        }
    }

    @Test
    void aFinishedLogIsReturnedCompletelyEvenIfItEndsLikeTheStartOfASecret() {
        String raw = SAFE + Harness.JENKINS_TOKEN.substring(0, 20);
        ConsoleFakes.register(jenkins, BUILD, ConsoleFakes.fixed(raw, false));
        Harness.Streamed range = h.stream("logs.get", q("start", 0));
        assertThat(range.text()).isEqualTo(raw);
        assertThat(next(range)).isEqualTo(bytes(raw));
        assertThat(range.header(GatewayHeaders.LOG_MORE)).isEqualTo("false");
        Harness.Streamed tail = h.stream("logs.get", q());
        assertThat(tail.text()).isEqualTo(raw + "\n");
        assertThat(next(tail)).isEqualTo(bytes(raw));
        assertThat(h.stream("logs.get", q("grep", "TOKEN")).text()).isEqualTo("2:" + raw.substring(7) + "\n");
    }

    @Test
    void aRunningLogShorterThanTheHoldBackReturnsNothingYet() {
        ConsoleFakes.register(jenkins, BUILD, ConsoleFakes.fixed("tick", true));
        Harness.Streamed range = h.stream("logs.get", q("start", 0));
        assertThat(range.text()).isEmpty();
        assertThat(next(range)).isZero();
        assertThat(range.header(GatewayHeaders.LOG_MORE)).isEqualTo("true");
        assertThat(range.header(GatewayHeaders.TRUNCATED)).isEqualTo("false");
        Harness.Streamed tail = h.stream("logs.get", q());
        assertThat(tail.text()).isEmpty();
        assertThat(next(tail)).isZero();
        assertThat(tail.header(GatewayHeaders.LOG_MORE)).isEqualTo("true");
    }

    @Test
    void onlyTheUnfinishedLastLineIsHeldBack() {
        ConsoleFakes.register(jenkins, BUILD, ConsoleFakes.fixed("tick 1/60\ntick 2/60\ntick", true));
        Harness.Streamed range = h.stream("logs.get", q("start", 0));
        assertThat(range.text()).isEqualTo("tick 1/60\ntick 2/60\n");
        assertThat(next(range)).isEqualTo(20);
        Harness.Streamed tail = h.stream("logs.get", q());
        assertThat(tail.text()).isEqualTo("tick 1/60\ntick 2/60\n");
        assertThat(next(tail)).isEqualTo(20);
        // a longer unfinished line: only its last bytes are held back, never inside a character or an escape sequence
        byte[] line = ("x".repeat(100) + "\u00e4\u65e5" + ESC + "[32m" + "y".repeat(100)).getBytes(StandardCharsets.UTF_8);
        String clean = new String(line, StandardCharsets.UTF_8).replace(ESC + "[32m", "");
        int hold = h.detectorHoldBack();
        for (int cut = hold; cut <= line.length; cut++) {
            byte[] part = java.util.Arrays.copyOf(line, cut);
            ConsoleFakes.register(jenkins, BUILD, ConsoleFakes.fixed(part, true));
            Harness.Streamed s = h.stream("logs.get", q("start", 0));
            assertThat(s.text()).as("cut " + cut).doesNotContain("\ufffd").doesNotContain("[3");
            assertThat(clean).as("cut " + cut).startsWith(s.text());
            assertThat(cut - next(s)).as("held back at cut " + cut).isBetween((long) hold, hold + 5L);
        }
    }

    // ------------------------------------------------------------------ follow

    /** A log with lines, partial lines, UTF-8, colours and a console note, and its versions while it is written. */
    private static List<byte[]> versionsOf(String fin, int step) {
        byte[] all = fin.getBytes(StandardCharsets.UTF_8);
        List<byte[]> versions = new ArrayList<>();
        for (int cut = 0; cut < all.length; cut += step) {
            versions.add(java.util.Arrays.copyOf(all, cut)); // may end inside a character or an escape sequence
        }
        versions.add(all); // still running: the whole text, not yet finished
        versions.add(all); // finished
        return versions;
    }

    private static final String RICH = "Started by user " + NOTE + "admin\n"
            + ESC + "[32mGREEN" + ESC + "[0m ok\n"
            + "Gr\u00fc\u00dfe \u65e5\u672c\u8a9e and an emoji \uD83D\uDE00 here\n"
            + "progress: ..........".repeat(5) + "\n"
            + "tick 1/3\ntick 2/3\ntick 3/3\n"
            + "y".repeat(300) + "\n"
            + "Finished: SUCCESS";

    @Test
    void followingARunningBuildReturnsEveryByteExactlyOnce() {
        ConsoleFakes.register(jenkins, BUILD, ConsoleFakes.fixed(RICH, false));
        String expected = h.stream("logs.get", q("start", 0)).text();
        for (int step : new int[] {1, 7, 61, 200}) {
            for (int maxBytes : new int[] {9, 64, 65_536}) {
                List<byte[]> versions = versionsOf(RICH, step);
                ConsoleFakes.register(jenkins, BUILD, growingBytes(versions));
                StringBuilder all = new StringBuilder();
                long start = 0;
                int calls = 0;
                while (true) {
                    Harness.Streamed s = h.stream("logs.get", q("start", start, "maxBytes", maxBytes));
                    all.append(s.text());
                    long next = next(s);
                    assertThat(next).isGreaterThanOrEqualTo(start);
                    start = next;
                    if (s.header(GatewayHeaders.LOG_MORE).equals("false")) {
                        break;
                    }
                    assertThat(++calls).as("follow must end").isLessThan(versions.size() + 2 * bytes(RICH));
                }
                assertThat(start).isEqualTo(bytes(RICH));
                assertThat(all.toString()).as("step %d, maxBytes %d", step, maxBytes).isEqualTo(expected);
            }
        }
    }

    @Test
    void followingABuildThatPrintsASecretNeverReturnsAPartOfIt() {
        for (String secret : SECRETS) {
            List<String> versions = new ArrayList<>(List.of("start\n", "start\nTOKEN"));
            for (int k = 1; k < secret.length(); k += 5) {
                versions.add("start\nTOKEN=" + secret.substring(0, k));
            }
            versions.add("start\nTOKEN=" + secret + "\nmore\n");
            versions.add("start\nTOKEN=" + secret + "\nmore\nFinished\n");
            ConsoleFakes.register(jenkins, BUILD, growing(versions));
            StringBuilder all = new StringBuilder();
            long start = 0;
            GatewayException withheld = null;
            for (int i = 0; i < versions.size() + 2 && withheld == null; i++) {
                long from = start;
                Harness.Streamed[] got = new Harness.Streamed[1];
                Throwable t = catchThrowable(() -> got[0] = h.stream("logs.get", q("start", from)));
                if (t instanceof GatewayException g) {
                    withheld = g;
                } else if (t != null) {
                    throw new AssertionError(t);
                } else {
                    all.append(got[0].text());
                    assertThat(got[0].header(GatewayHeaders.LOG_MORE)).isEqualTo("true");
                    start = next(got[0]);
                }
                assertThat("start\nTOKEN=").as(secret.substring(0, 6) + "...").startsWith(all.toString());
            }
            assertThat(withheld).as("the complete secret is withheld").isNotNull();
            assertWithheld(withheld);
        }
    }

    @Test
    void theRestComesWhenTheBuildHasFinished() {
        ConsoleFakes.register(jenkins, BUILD, growing(List.of("abc\nlast line", "abc\nlast line")));
        Harness.Streamed running = h.stream("logs.get", q("start", 0));
        assertThat(running.text()).isEqualTo("abc\n");
        assertThat(next(running)).isEqualTo(4);
        assertThat(running.header(GatewayHeaders.LOG_MORE)).isEqualTo("true");
        Harness.Streamed finished = h.stream("logs.get", q("start", 4));
        assertThat(finished.text()).isEqualTo("last line");
        assertThat(next(finished)).isEqualTo(13);
        assertThat(finished.header(GatewayHeaders.LOG_MORE)).isEqualTo("false");
    }

    @Test
    void tailThenFollowFromItsNextStart() {
        ConsoleFakes.register(jenkins, BUILD, growing(List.of("a\nb\npartial line", "a\nb\npartial line done\n")));
        Harness.Streamed tail = h.stream("logs.get", q("tailLines", 1));
        assertThat(tail.text()).isEqualTo("b\n");
        assertThat(next(tail)).isEqualTo(4);
        Harness.Streamed rest = h.stream("logs.get", q("start", next(tail)));
        assertThat(rest.text()).isEqualTo("partial line done\n");
        assertThat(rest.header(GatewayHeaders.LOG_MORE)).isEqualTo("false");
    }

    @Test
    void aGrepThatStopsEarlyPointsBeforeAnyCutSecret() {
        String raw = "ERROR one\n" + "x\n".repeat(200) + "TOKEN=" + Harness.JENKINS_TOKEN.substring(0, 30);
        ConsoleFakes.register(jenkins, BUILD, ConsoleFakes.fixed(raw, true));
        Harness.Streamed grep = h.stream("logs.get", q("grep", "ERROR", "maxMatches", 1));
        assertThat(grep.text()).isEqualTo("1:ERROR one\n");
        assertThat(next(grep)).isEqualTo(bytes(raw) - h.detectorHoldBack());
        assertThat(grep.header(GatewayHeaders.LOG_MORE)).isEqualTo("true");
    }

    @Test
    void aSecretStraddlingReadChunksOfARunningLogIsStillFound() {
        String token = Harness.JENKINS_TOKEN;
        String raw = "a".repeat(30_000) + token + "\nend\n";
        int split = 30_000 + token.length() / 2;
        jenkins.on("GET", PROGRESSIVE, ex -> {
            byte[] all = ConsoleFakes.crlf(raw.getBytes(StandardCharsets.UTF_8), 0);
            ex.getResponseHeaders().set("X-Text-Size", Integer.toString(bytes(raw)));
            ex.getResponseHeaders().set("X-More-Data", "true");
            ex.sendResponseHeaders(200, 0);
            OutputStream out = ex.getResponseBody();
            out.write(all, 0, split);
            out.flush();
            Thread.sleep(200);
            out.write(all, split, all.length - split);
            out.close();
        });
        jenkins.on("HEAD", PROGRESSIVE, ConsoleFakes.fixed(raw, true));
        assertWithheld(h.fail("logs.get", q()));
        assertWithheld(h.fail("logs.get", q("start", 0)));
    }
}
