package io.jgw.web.api;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.GatewayHeaders;
import io.jgw.core.OperationResult;
import io.jgw.web.help.AgentHelp;
import io.jgw.web.security.SecurityHeaders;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Writes agent API responses: the JSON success envelope, the JSON error object, Markdown help and
 * the headers of streamed results. Every response carries {@link GatewayHeaders#REQUEST_ID} and the security
 * headers. Error bodies never contain stack traces, exception text, Jenkins URLs or credentials: only the
 * {@link GatewayException} message/hint, which are safe by contract.
 *
 * <p>Uses its own {@link JsonMapper} (not a Spring bean, so Boot's application-wide mapper is untouched).
 */
public final class ApiResponseWriter {

    /** Content type of JSON responses. */
    public static final String JSON = "application/json";

    private static final Pattern HEADER_NAME = Pattern.compile("X-Gateway-[A-Za-z0-9-]{1,64}");
    private static final int MAX_HEADER_VALUE = 1024;

    private final JsonMapper mapper = JsonMapper.builder().build();

    /** Serializes a value to a JSON tree (used to inspect handler results, e.g. the trigger queue id). */
    public JsonNode toTree(Object value) {
        return mapper.valueToTree(value);
    }

    /** JSON envelope {@code {"requestId","result","truncated","pagination"}}; serialized fully before writing. */
    public void writeJson(HttpServletResponse response, String requestId, OperationResult.JsonResult result) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requestId", requestId);
        body.put("result", result.result());
        body.put("truncated", result.truncated());
        body.put("pagination", result.pagination());
        write(response, requestId, HttpServletResponse.SC_OK, JSON, mapper.writeValueAsBytes(body), Map.of());
    }

    /** Markdown body ({@link AgentHelp#MEDIA_TYPE}). */
    public void writeMarkdown(HttpServletResponse response, String requestId, String markdown) throws IOException {
        write(response, requestId, HttpServletResponse.SC_OK, AgentHelp.MEDIA_TYPE,
                markdown.getBytes(StandardCharsets.UTF_8), Map.of());
    }

    /**
     * Error JSON {@code {"requestId","code","message","field","hint"}} with the code's HTTP status (or the
     * {@link ApiRefusal} status/headers).
     *
     * @return {@code false} if the response was already committed and nothing could be written
     */
    public boolean writeError(HttpServletResponse response, String requestId, GatewayException error) throws IOException {
        if (response.isCommitted()) {
            return false;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requestId", requestId);
        body.put("code", error.code().name());
        body.put("message", error.getMessage());
        body.put("field", error.field());
        body.put("hint", error.hint());
        Map<String, String> extra = error instanceof ApiRefusal r ? r.headers() : Map.of();
        write(response, requestId, error.httpStatus(), JSON, mapper.writeValueAsBytes(body), extra);
        return true;
    }

    /** Generic internal error, without any detail of the cause. */
    public static GatewayException internalError() {
        return new GatewayException(ErrorCode.UPSTREAM_ERROR, "Internal gateway error.", null,
                "Retry later. If it persists, ask the administrator to check the gateway logs.");
    }

    /**
     * Resets the (uncommitted) response and sets status, content type, the request id and security headers for a
     * streamed result. The body is written by the caller.
     */
    public void startStream(HttpServletResponse response, String requestId, String contentType, long contentLength,
                            Map<String, String> gatewayHeaders) {
        prepare(response, requestId, HttpServletResponse.SC_OK, contentType);
        gatewayHeaders.forEach((name, value) -> {
            if (HEADER_NAME.matcher(name).matches() && !name.equalsIgnoreCase(GatewayHeaders.REQUEST_ID)) {
                response.setHeader(name, headerValue(value));
            }
        });
        if (contentLength >= 0) {
            response.setContentLengthLong(contentLength);
        }
    }

    private void write(HttpServletResponse response, String requestId, int status, String contentType, byte[] body,
                       Map<String, String> extraHeaders) throws IOException {
        prepare(response, requestId, status, contentType);
        extraHeaders.forEach(response::setHeader);
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
        response.flushBuffer();
    }

    private static void prepare(HttpServletResponse response, String requestId, int status, String contentType) {
        response.reset();
        SecurityHeaders.apply(response);
        response.setHeader(GatewayHeaders.REQUEST_ID, requestId);
        response.setStatus(status);
        response.setContentType(contentType);
        if (contentType.startsWith(JSON)) {
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        }
    }

    /** Header value without control characters, bounded length. */
    static String headerValue(String value) {
        StringBuilder sb = new StringBuilder(Math.min(value.length(), MAX_HEADER_VALUE));
        for (int i = 0; i < value.length() && sb.length() < MAX_HEADER_VALUE; i++) {
            char c = value.charAt(i);
            sb.append(c >= 0x20 && c < 0x7F ? c : '_');
        }
        return sb.toString();
    }
}
