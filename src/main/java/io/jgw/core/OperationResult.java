package io.jgw.core;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Successful result of an {@link OperationHandler}. */
public sealed interface OperationResult {

    /**
     * JSON result, rendered by {@code web} as {@code {"requestId", "result", "truncated", "pagination"}}.
     *
     * @param result     plain data built from explicitly listed fields only: {@code Map}/{@code List}/records/
     *                   strings/numbers/booleans/{@code null}; never raw Jenkins JSON
     * @param truncated  {@code true} if anything was cut by a limit
     * @param pagination pagination block, or {@code null} for non-list results
     */
    record JsonResult(Object result, boolean truncated, Pagination pagination) implements OperationResult {

        public static JsonResult of(Object result) {
            return new JsonResult(result, false, null);
        }
    }

    /**
     * Streamed body ({@code logs.get}, {@code stages.log}: {@code text/plain; charset=utf-8};
     * {@code artifacts.download}, {@code logs.download}: {@code application/octet-stream}).
     *
     * @param contentType     response content type
     * @param gatewayHeaders  metadata headers; every name must start with {@value GatewayHeaders#PREFIX}
     * @param attachmentName  file name for {@code Content-Disposition: attachment}, or {@code null} (web sanitizes it)
     * @param contentLength   exact body length if known in advance, else {@code -1}
     * @param body            writes the body; may throw {@link IOException} (the web layer then aborts the
     *                        connection, since a JSON error can no longer be sent)
     */
    record StreamResult(String contentType, Map<String, String> gatewayHeaders, String attachmentName,
                        long contentLength, BodyWriter body) implements OperationResult {

        public StreamResult {
            Objects.requireNonNull(contentType, "contentType");
            Objects.requireNonNull(body, "body");
            Map<String, String> copy = new LinkedHashMap<>();
            if (gatewayHeaders != null) {
                gatewayHeaders.forEach((k, v) -> {
                    if (!k.startsWith(GatewayHeaders.PREFIX)) {
                        throw new IllegalArgumentException("Only " + GatewayHeaders.PREFIX + "* headers are allowed: " + k);
                    }
                    copy.put(k, Objects.requireNonNull(v, k));
                });
            }
            gatewayHeaders = Collections.unmodifiableMap(copy);
        }
    }

    /** Writes a streamed body. Must honour cancellation by failing with {@link IOException}. */
    @FunctionalInterface
    interface BodyWriter {
        void writeTo(OutputStream out) throws IOException;
    }
}
