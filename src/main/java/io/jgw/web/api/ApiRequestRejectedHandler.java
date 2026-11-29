package io.jgw.web.api;

import io.jgw.core.GatewayException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.security.web.firewall.RequestRejectedException;
import org.springframework.security.web.firewall.RequestRejectedHandler;

/**
 * Renders Spring Security firewall rejections ({@code StrictHttpFirewall}: encoded slashes or dots, {@code ;},
 * {@code //}, backslashes, non-printable characters, unusual methods, ...) as {@code 400 INVALID_ARGUMENT} error
 * JSON instead of a container error page ({@code /api/**} and {@code /health}); admin UI paths get a fixed HTML
 * page instead. API paths are journaled (anonymous, flood-bounded).
 * Picked up automatically by Spring Security as the application's {@link RequestRejectedHandler}.
 */
public final class ApiRequestRejectedHandler implements RequestRejectedHandler {

    private final ApiResponseWriter writer;
    private final ApiJournal journal;

    public ApiRequestRejectedHandler(ApiResponseWriter writer, ApiJournal journal) {
        this.writer = writer;
        this.journal = journal;
    }

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response, RequestRejectedException rejected)
            throws IOException {
        ApiCall call = ApiCall.begin(request);
        // The rejection message may echo the hostile path: never show or journal it.
        GatewayException error = GatewayException.invalidArgument("path",
                "The request path or method is not allowed (encoded or ambiguous characters).");
        String uri = request.getRequestURI();
        boolean api = uri != null && (uri.equals("/api") || uri.startsWith("/api/") || uri.startsWith("/api;"));
        if (api) {
            journal.anonymous(call, ApiRoutes.JOURNAL_UNKNOWN, error.code(), error.getMessage());
        } else if (uri != null && !uri.isEmpty() && !uri.startsWith("/health")) {
            writeHtml(response);
            return;
        }
        writer.writeError(response, call.requestId(), error);
    }

    /** Admin UI paths: a fixed HTML page (no request data echoed). Security headers are already set. */
    private static void writeHtml(HttpServletResponse response) throws IOException {
        response.resetBuffer();
        response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
        response.setContentType("text/html;charset=UTF-8");
        byte[] body = ("<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"utf-8\"><title>Bad request</title></head>"
                + "<body><h1>Bad request</h1><p>The request path or method is not allowed (encoded or ambiguous "
                + "characters).</p><p><a href=\"/\">Back to the gateway</a></p></body></html>")
                .getBytes(StandardCharsets.UTF_8);
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
        response.flushBuffer();
    }
}
