package io.jgw.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Objects;

/**
 * The two reads of a complete console log that is passed on raw (decisions D9 and D11): the batch archive
 * ({@code io.jgw.batch.ArchiveService}) and {@code logs.download} ({@code io.jgw.jenkins.LogsDownloadHandler}) use the
 * same two steps, each on its own fresh read of the same {@code consoleText}.
 *
 * <ol>
 *   <li>{@link #count}: reads the log only to scan it for gateway secrets (the Jenkins token, agent tokens) and to
 *       count its bytes; nothing is passed on. It stops at the first secret or as soon as more than {@code maxBytes}
 *       were read. Of a log that is still being written (a running build, decision D12) the last
 *       {@link SecretLeakDetector#holdBackBytes()} bytes are scanned but not counted: a secret that the build was
 *       writing at that moment may end there, cut, so they are never passed on.</li>
 *   <li>{@link #copy}: reads the log again and copies exactly the counted bytes (a running build's log may have grown
 *       in between; the new text is not included), scanning them again; a secret now (the log changed between the
 *       reads) fails with {@link LogStream.SecretFound} and the caller aborts the transfer.</li>
 * </ol>
 * Memory stays bounded by the caller's buffer: the log is never held in memory or written to a temporary file (the
 * root file system is read-only and nothing from Jenkins is stored). The streams are neither closed nor wrapped.
 */
public final class TwoPassLog {

    private TwoPassLog() {
    }

    /** Result of the first read. */
    public enum Outcome {
        /** The whole log was read: {@link Count#bytes()} is its length. */
        COMPLETE,
        /** A gateway secret was found; nothing of the log may be passed on. */
        SECRET,
        /** The log is larger than the allowed number of bytes; reading stopped there. */
        TOO_LARGE
    }

    /**
     * @param outcome  what the first read found
     * @param bytes    bytes that may be passed on: those read up to the end less {@code heldBack}
     *                 ({@link Outcome#COMPLETE}), those read up to the chunk that made it too large
     *                 ({@link Outcome#TOO_LARGE}, then more than the maximum), or those before the chunk with the secret
     * @param heldBack bytes read at the end of a log that is still being written and not counted in {@code bytes}
     *                 ({@link Outcome#COMPLETE} only; otherwise 0)
     */
    public record Count(Outcome outcome, long bytes, long heldBack) {
        public Count {
            Objects.requireNonNull(outcome, "outcome");
            if (bytes < 0 || heldBack < 0) {
                throw new IllegalArgumentException("negative count");
            }
        }
    }

    /**
     * First read: scans {@code in} with {@code scanner} and counts its bytes. A {@link LogStream.SecretFound} raised by
     * {@code in} itself (a stream that scans while it is read) also counts as a secret.
     *
     * @param maxBytes the largest log that may be passed on; a longer one (bytes read, held-back ones included) is
     *                 {@link Outcome#TOO_LARGE}
     * @param holdBack 0 for the log of a finished build; for a log that may still be written, the detector's
     *                 {@link SecretLeakDetector#holdBackBytes()}: that many bytes at its end are scanned but not counted
     * @param buf      the read buffer (not retained)
     * @throws IOException when reading fails for another reason
     */
    public static Count count(InputStream in, SecretLeakDetector.Scanner scanner, long maxBytes, int holdBack,
                              byte[] buf) throws IOException {
        if (holdBack < 0) {
            throw new IllegalArgumentException("holdBack must not be negative");
        }
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(scanner, "scanner");
        long counted = 0;
        try {
            int n;
            while ((n = in.read(buf)) != -1) {
                if (scanner.feed(buf, 0, n)) {
                    return new Count(Outcome.SECRET, counted, 0);
                }
                counted += n;
                if (counted > maxBytes) {
                    return new Count(Outcome.TOO_LARGE, counted, 0);
                }
            }
        } catch (LogStream.SecretFound e) {
            return new Count(Outcome.SECRET, counted, 0);
        }
        long held = Math.min(counted, holdBack);
        return new Count(Outcome.COMPLETE, counted - held, held);
    }

    /**
     * Second read: copies at most {@code counted} bytes of {@code in} to {@code out}, scanning them with
     * {@code scanner} before each chunk is written.
     *
     * @return the bytes copied: {@code counted}, or fewer when {@code in} ended earlier (the caller decides whether a
     *         shorter log is acceptable)
     * @throws LogStream.SecretFound when the scanner (or {@code in}) finds a gateway secret; the chunk that completed
     *                               it was not written, earlier chunks were
     * @throws IOException           when reading or writing fails
     */
    public static long copy(InputStream in, long counted, SecretLeakDetector.Scanner scanner, OutputStream out,
                            byte[] buf) throws IOException {
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(scanner, "scanner");
        Objects.requireNonNull(out, "out");
        long copied = 0;
        int n;
        while (copied < counted && (n = in.read(buf, 0, (int) Math.min(buf.length, counted - copied))) != -1) {
            if (scanner.feed(buf, 0, n)) {
                throw new LogStream.SecretFound();
            }
            out.write(buf, 0, n);
            copied += n;
        }
        return copied;
    }
}
