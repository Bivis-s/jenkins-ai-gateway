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
 */
public record LogStream(InputStream body) implements Closeable {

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
