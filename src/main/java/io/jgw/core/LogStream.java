package io.jgw.core;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;

/**
 * An open console log ({@code consoleText}). The caller must close it. The body is scanned for gateway secrets while it
 * is read: a read that completes a secret fails with {@link SecretFound} (bytes returned by earlier reads may hold the
 * beginning of it, so a caller that must not pass on any part of a secret scans the whole log before passing on any
 * byte).
 *
 * @param body the log bytes
 * @param live {@code true} if Jenkins said, before the log was opened, that it is still writing it (a running build): the
 *             end of the body may cut a secret the build is printing, so the caller holds back
 *             {@link SecretLeakDetector#holdBackBytes()} bytes at its end (decision D12). A build that finishes after
 *             the check is still reported as live (holding back too much is safe, too little is not).
 */
public record LogStream(InputStream body, boolean live) implements Closeable {

    public LogStream {
        Objects.requireNonNull(body, "body");
    }

    @Override
    public void close() throws IOException {
        body.close();
    }

    /** The log contains a gateway secret (the Jenkins token or an agent token); the stream is closed. */
    public static final class SecretFound extends IOException {
        public SecretFound() {
            super(GatewayException.SECRET_WITHHELD_JOURNAL_TEXT);
        }
    }
}
