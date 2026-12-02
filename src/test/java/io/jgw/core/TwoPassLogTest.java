package io.jgw.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The two reads of a complete log shared by the batch archive and logs.download (decisions D9, D11, D12). */
class TwoPassLogTest {

    private static final String SECRET = "jenkins-api-token-0123456789abcdef";
    private static final SecretLeakDetector LEAKS = new SecretScanner(List.of(SECRET.toCharArray()), List.of());

    private static InputStream in(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void countReadsTheWholeLogAndPassesNothingOn() throws IOException {
        TwoPassLog.Count c = TwoPassLog.count(in("a".repeat(10_000)), LEAKS.newScanner(), 10_000, 0, new byte[1024]);
        assertThat(c).isEqualTo(new TwoPassLog.Count(TwoPassLog.Outcome.COMPLETE, 10_000, 0));
        assertThat(TwoPassLog.count(in(""), LEAKS.newScanner(), 0, 0, new byte[16]).outcome())
                .isEqualTo(TwoPassLog.Outcome.COMPLETE);
    }

    @Test
    void countStopsAboveTheMaximum() throws IOException {
        TwoPassLog.Count c = TwoPassLog.count(in("a".repeat(10_001)), LEAKS.newScanner(), 10_000, 0, new byte[1024]);
        assertThat(c.outcome()).isEqualTo(TwoPassLog.Outcome.TOO_LARGE);
        assertThat(c.bytes()).isGreaterThan(10_000);
    }

    @Test
    void countFindsASecretAcrossBufferBoundaries() throws IOException {
        for (int offset = 0; offset < 40; offset++) {
            String log = "x".repeat(1000 + offset) + SECRET + "y".repeat(500);
            TwoPassLog.Count c = TwoPassLog.count(in(log), LEAKS.newScanner(), Long.MAX_VALUE, 0, new byte[16]);
            assertThat(c.outcome()).as("offset " + offset).isEqualTo(TwoPassLog.Outcome.SECRET);
        }
    }

    @Test
    void aSecretReportedByTheStreamItselfCountsAsASecret() throws IOException {
        InputStream failing = new FilterInputStream(in("abc")) {
            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                throw new LogStream.SecretFound();
            }
        };
        assertThat(TwoPassLog.count(failing, LEAKS.newScanner(), 100, 0, new byte[8]).outcome())
                .isEqualTo(TwoPassLog.Outcome.SECRET);
    }

    @Test
    void copyWritesExactlyTheCountedBytes() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long copied = TwoPassLog.copy(in("0123456789-grown-later"), 10, LEAKS.newScanner(), out, new byte[3]);
        assertThat(copied).isEqualTo(10);
        assertThat(out.toString(StandardCharsets.UTF_8)).isEqualTo("0123456789");
        ByteArrayOutputStream shorter = new ByteArrayOutputStream();
        assertThat(TwoPassLog.copy(in("01234"), 10, LEAKS.newScanner(), shorter, new byte[3])).isEqualTo(5);
    }

    @Test
    void copyFailsOnASecretWithoutWritingTheChunkThatCompletedIt() {
        String log = "a".repeat(64) + SECRET + "b".repeat(64);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThatThrownBy(() -> TwoPassLog.copy(in(log), log.length(), LEAKS.newScanner(), out, new byte[64]))
                .isInstanceOf(LogStream.SecretFound.class);
        assertThat(out.toString(StandardCharsets.UTF_8)).doesNotContain(SECRET).hasSize(64);
    }

    // ------------------------------------------------------------------ live end (D12)

    @Test
    void ofALogStillBeingWrittenTheHeldBackBytesAreScannedButNotCounted() throws IOException {
        int h = LEAKS.holdBackBytes();
        TwoPassLog.Count c = TwoPassLog.count(in("a".repeat(1000)), LEAKS.newScanner(), 10_000, h, new byte[64]);
        assertThat(c).isEqualTo(new TwoPassLog.Count(TwoPassLog.Outcome.COMPLETE, 1000 - h, h));
        // a log shorter than the hold-back passes nothing on yet
        TwoPassLog.Count tiny = TwoPassLog.count(in("abc"), LEAKS.newScanner(), 10_000, h, new byte[64]);
        assertThat(tiny).isEqualTo(new TwoPassLog.Count(TwoPassLog.Outcome.COMPLETE, 0, 3));
        // the held-back bytes are still scanned
        assertThat(TwoPassLog.count(in("a".repeat(1000) + SECRET), LEAKS.newScanner(), 10_000, h, new byte[64])
                .outcome()).isEqualTo(TwoPassLog.Outcome.SECRET);
        // and still count towards the size limit
        assertThat(TwoPassLog.count(in("a".repeat(10_001)), LEAKS.newScanner(), 10_000, h, new byte[64]).outcome())
                .isEqualTo(TwoPassLog.Outcome.TOO_LARGE);
        assertThatThrownBy(() -> TwoPassLog.count(in("a"), LEAKS.newScanner(), 10, -1, new byte[8]))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void noByteOfASecretCutByTheLiveEndIsCopiedWhereverTheCutIs() throws IOException {
        int h = LEAKS.holdBackBytes();
        String before = "line 1\nsecret follows: ";
        for (int k = 1; k < SECRET.length(); k++) {
            String first = before + SECRET.substring(0, k);
            String second = before + SECRET + " and more output\n"; // grown and complete in the second read
            TwoPassLog.Count c = TwoPassLog.count(in(first), LEAKS.newScanner(), Long.MAX_VALUE, h, new byte[7]);
            assertThat(c.outcome()).as("cut after %d", k).isEqualTo(TwoPassLog.Outcome.COMPLETE);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            long copied = TwoPassLog.copy(in(second), c.bytes(), LEAKS.newScanner(), out, new byte[5]);
            assertThat(copied).isEqualTo(c.bytes());
            assertThat(before).as("cut after %d", k).startsWith(out.toString(StandardCharsets.UTF_8));
        }
    }
}
