package io.jgw.web.api;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A {@link GatewayException} raised by the web layer that needs extra response headers ({@code Allow},
 * {@code Retry-After}) or, for a wrong HTTP method, the HTTP status {@code 405} instead of the code's status.
 * The JSON body is the normal error JSON.
 */
public final class ApiRefusal extends GatewayException {

    private final int status;
    private final Map<String, String> headers;

    private ApiRefusal(ErrorCode code, int status, String message, String field, String hint, Map<String, String> headers) {
        super(code, message, field, hint);
        this.status = status;
        this.headers = Map.copyOf(headers);
    }

    /**
     * Wrong HTTP method for an existing route: HTTP 405 with {@code Allow}, code {@link ErrorCode#INVALID_ARGUMENT}
     * (field {@code method}). The error code set has no own code for this case.
     */
    public static ApiRefusal methodNotAllowed(String allowed, String route) {
        if (allowed == null) {
            return new ApiRefusal(ErrorCode.INVALID_ARGUMENT, 405, "HTTP method not allowed for " + route + ".",
                    "method", "Use the method documented in GET /api/v1/help.", Map.of());
        }
        return new ApiRefusal(ErrorCode.INVALID_ARGUMENT, 405,
                "Method not allowed for " + route + "; use " + allowed + ".", "method",
                "Send " + allowed + " " + route + ". See GET /api/v1/help.", Map.of("Allow", allowed));
    }

    /** {@link ErrorCode#RATE_LIMITED} with a {@code Retry-After} header (seconds, at least 1). */
    public static ApiRefusal rateLimited(String message, String hint, long retryAfterSeconds) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Retry-After", Long.toString(Math.max(1, retryAfterSeconds)));
        return new ApiRefusal(ErrorCode.RATE_LIMITED, ErrorCode.RATE_LIMITED.httpStatus(), message, null, hint, h);
    }

    @Override
    public int httpStatus() {
        return status;
    }

    /** Extra response headers. */
    public Map<String, String> headers() {
        return headers;
    }
}
