package io.jgw.web.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

/**
 * The single dispatcher of the agent API: every method on every path under {@code /api} lands here and is
 * routed by {@link ApiRoutes} (built from the operation catalog), so unknown paths and wrong methods get the
 * standard JSON errors instead of Spring's defaults. All logic is in {@link ApiPipeline}.
 */
@Controller
public class ApiController {

    private final ApiPipeline pipeline;

    public ApiController(ApiPipeline pipeline) {
        this.pipeline = pipeline;
    }

    @RequestMapping(path = {"/api", "/api/**"}, method = {RequestMethod.GET, RequestMethod.HEAD, RequestMethod.POST,
            RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE, RequestMethod.OPTIONS, RequestMethod.TRACE})
    public void handle(HttpServletRequest request, HttpServletResponse response) throws IOException {
        pipeline.handle(request, response);
    }
}
