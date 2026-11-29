package io.jgw.core;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;

/**
 * An open artifact download. The caller must close it.
 *
 * @param contentLength length announced by Jenkins, or {@code -1} if unknown
 * @param body          the content
 */
public record ArtifactStream(long contentLength, InputStream body) implements Closeable {

    public ArtifactStream {
        Objects.requireNonNull(body, "body");
    }

    @Override
    public void close() throws IOException {
        body.close();
    }
}
