package io.jgw.web.api;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import io.jgw.web.ui.UiErrorPages;
import java.io.IOException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.servlet.ModelAndView;

/**
 * Replaces Spring Boot's {@code BasicErrorController} for the container error dispatch ({@code /error}): every
 * error the servlet container or Spring produces outside {@link ApiPipeline} (servlet-level 404/405, malformed
 * requests, exceptions thrown by filters) is rendered as the standard error JSON
 * {@code {"requestId","code","message","field","hint"}} - no stack trace, no exception text, no path echo.
 *
 * <p>If the response is already committed (a streamed body failed half-way), nothing is written: the container
 * then aborts the connection, so a JSON error is never appended to a binary or text body.
 *
 * <p>Paths outside {@code /api/**} get a generic HTML error page from {@link UiErrorPages} when the admin UI is
 * present (in slim contexts without it they get the same JSON).
 */
@Controller
public class ApiErrorController implements ErrorController {

    private final ApiResponseWriter writer;
    private final ApiJournal journal;

    private final ObjectProvider<UiErrorPages> uiErrorPages;

    public ApiErrorController(ApiResponseWriter writer, ApiJournal journal, ObjectProvider<UiErrorPages> uiErrorPages) {
        this.writer = writer;
        this.journal = journal;
        this.uiErrorPages = uiErrorPages;
    }

    /** @return an HTML error page for UI paths, otherwise {@code null} (JSON already written) */
    @RequestMapping("${server.error.path:${error.path:/error}}")
    public ModelAndView error(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (response.isCommitted()) {
            return null;
        }
        Object statusAttr = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
        int status = statusAttr instanceof Integer i ? i : HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
        Object uri = request.getAttribute(RequestDispatcher.ERROR_REQUEST_URI);
        boolean apiPath = uri instanceof String s && (s.equals("/api") || s.startsWith("/api/"));
        UiErrorPages ui = uiErrorPages.getIfAvailable();
        if (!apiPath && uri != null && ui != null) {
            return ui.page(status);
        }
        GatewayException error = forStatus(status);
        ApiCall call = ApiCall.begin(request);
        if (apiPath) {
            String path = (String) uri;
            if (call.principal() != null) {
                journal.agent(call, new ApiJournal.Outcome(ApiRoutes.resolve(path).journalName(), null, null, error.code(),
                        error.getMessage(), null));
            } else {
                journal.anonymous(call, ApiRoutes.resolve(path).journalName(), error.code(), error.getMessage());
            }
        }
        writer.writeError(response, call.requestId(), error);
        return null;
    }

    /** Maps a container status to an agent API error code (generic messages only). */
    static GatewayException forStatus(int status) {
        return switch (status) {
            case 401 -> GatewayException.unauthorized();
            case 403 -> new GatewayException(ErrorCode.FORBIDDEN, null, null, null);
            case 404 -> new GatewayException(ErrorCode.NOT_FOUND, "Unknown route.", null,
                    "GET /api/v1/help lists the available routes.");
            case 405 -> ApiRefusal.methodNotAllowed(null, "this route");
            case 413 -> new GatewayException(ErrorCode.LIMIT_EXCEEDED, "The request is too large.", null, null);
            case 423 -> GatewayException.vaultLocked();
            case 429 -> new GatewayException(ErrorCode.RATE_LIMITED, null, null, null);
            case 504 -> new GatewayException(ErrorCode.TIMEOUT, null, null, null);
            default -> status >= 400 && status < 500
                    ? GatewayException.invalidArgument(null, "The request is malformed or not supported.")
                    : ApiResponseWriter.internalError();
        };
    }
}
