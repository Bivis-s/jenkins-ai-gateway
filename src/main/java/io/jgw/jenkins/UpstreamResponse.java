package io.jgw.jenkins;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpResponse;
import java.util.Optional;

/**
 * An open upstream response whose body has not been consumed yet. The body stream is guarded: once the
 * exchange was aborted (deadline, cancellation, explicit {@link #close()}), every read fails with
 * {@link IOException} instead of silently reporting end-of-stream, so a cut transfer can never be mistaken
 * for a complete one. Jenkins response headers are only read through {@link #header(String)} by the gateway
 * itself and are never forwarded.
 */
final class UpstreamResponse implements AutoCloseable {

    private final HttpResponse<InputStream> response;
    private final JenkinsSession.Exchange exchange;
    private final InputStream body;

    UpstreamResponse(HttpResponse<InputStream> response, JenkinsSession.Exchange exchange) {
        this.response = response;
        this.exchange = exchange;
        this.body = new GuardedStream(response.body(), exchange);
    }

    int status() {
        return response.statusCode();
    }

    Optional<String> header(String name) {
        return response.headers().firstValue(name);
    }

    /** {@code Content-Length} if announced, else -1. */
    long contentLength() {
        return response.headers().firstValueAsLong("Content-Length").orElse(-1L);
    }

    /** The body stream. Reading after an abort throws {@link IOException}. */
    InputStream body() {
        return body;
    }

    /**
     * Reads the whole body, failing with {@link UpstreamException.Kind#TOO_LARGE} beyond {@code maxBytes}.
     */
    byte[] readAll(long maxBytes) {
        long announced = contentLength();
        if (announced > maxBytes) {
            close();
            throw UpstreamException.of(UpstreamException.Kind.TOO_LARGE, "The Jenkins response is too large for the gateway.");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(announced > 0 ? (int) announced : 8192);
        byte[] buf = new byte[16384];
        try {
            int n;
            long total = 0;
            while ((n = body.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    close();
                    throw UpstreamException.of(UpstreamException.Kind.TOO_LARGE, "The Jenkins response is too large for the gateway.");
                }
                out.write(buf, 0, n);
            }
        } catch (IOException e) {
            close();
            throw exchange.failure(e);
        }
        return out.toByteArray();
    }

    /** Maps an I/O failure while reading this body (timeout, cancellation, connection loss) to a safe exception. */
    io.jgw.core.GatewayException failure(IOException e) {
        io.jgw.core.GatewayException mapped = exchange.failure(e);
        close();
        return mapped;
    }

    /** Reads at most {@code maxBytes} of the body (for error inspection), then closes the response. */
    byte[] readPrefixAndClose(int maxBytes) {
        try {
            return body.readNBytes(maxBytes);
        } catch (IOException e) {
            return new byte[0];
        } finally {
            close();
        }
    }

    /** Releases the response; an unread body aborts the underlying connection. Idempotent. */
    @Override
    public void close() {
        exchange.release();
    }

    /** Fails reads after an abort, including a silent EOF caused by the abort. */
    private static final class GuardedStream extends InputStream {
        private final InputStream in;
        private final JenkinsSession.Exchange exchange;

        GuardedStream(InputStream in, JenkinsSession.Exchange exchange) {
            this.in = in;
            this.exchange = exchange;
        }

        @Override
        public int read() throws IOException {
            exchange.ensureNotAborted();
            int b = in.read();
            exchange.ensureNotAborted();
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            exchange.ensureNotAborted();
            int n;
            try {
                n = in.read(b, off, len);
            } catch (IOException e) {
                exchange.ensureNotAborted();
                throw e;
            }
            exchange.ensureNotAborted();
            return n;
        }

        @Override
        public void close() throws IOException {
            exchange.release();
        }
    }
}
