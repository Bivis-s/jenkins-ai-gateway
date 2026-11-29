package io.jgw.web.security;

import io.jgw.core.GatewayHeaders;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.apache.catalina.Container;
import org.apache.catalina.Host;
import org.apache.catalina.Pipeline;
import org.apache.catalina.Valve;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.core.StandardHost;
import org.apache.catalina.valves.ErrorReportValve;
import org.springframework.boot.tomcat.ConfigurableTomcatWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.core.Ordered;

/**
 * Replaces Tomcat's HTML error report with the gateway error JSON for errors Tomcat produces itself, before
 * any filter or servlet runs: an encoded slash or backslash in the path ({@code %2F}, {@code %5C}), a raw
 * backslash, oversized headers, an unparsable request line, TRACE. These responses also get the security
 * headers (the Host filter never ran for them). The body is a fixed text: no request data, stack trace or server
 * information is echoed.
 */
public final class JsonErrorReportValve extends ErrorReportValve {

    public JsonErrorReportValve() {
        setShowReport(false);
        setShowServerInfo(false);
    }

    @Override
    protected void report(Request request, Response response, Throwable throwable) {
        int status = response.getStatus();
        if (status < 400 || response.getContentWritten() > 0 || !response.setErrorReported()) {
            return;
        }
        String code;
        String message;
        if (status == 413 || status == 431) {
            code = "LIMIT_EXCEEDED";
            message = "The request is too large.";
        } else if (status >= 500) {
            code = "UPSTREAM_ERROR";
            message = "Internal gateway error.";
        } else {
            code = "INVALID_ARGUMENT";
            message = "The request is malformed or not allowed (encoded or ambiguous characters, oversized headers).";
        }
        String requestId = UUID.randomUUID().toString();
        String body = "{\"requestId\":\"" + requestId + "\",\"code\":\"" + code + "\",\"message\":\"" + message
                + "\",\"field\":null,\"hint\":\"Check the request against GET /api/v1/help.\"}";
        try {
            SecurityHeaders.apply(response);
            response.setHeader(GatewayHeaders.REQUEST_ID, requestId);
            response.setContentType("application/json");
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            response.setContentLength(bytes.length);
            response.getOutputStream().write(bytes);
        } catch (IOException | IllegalStateException e) {
            // nothing more can be done for this response
        }
    }

    /**
     * Installs the valve on the host, replacing Tomcat's/Spring Boot's {@link ErrorReportValve}. Runs after Spring
     * Boot's own Tomcat customizer (lowest precedence).
     */
    public static final class Installer implements WebServerFactoryCustomizer<ConfigurableTomcatWebServerFactory>, Ordered {

        @Override
        public void customize(ConfigurableTomcatWebServerFactory factory) {
            factory.addContextCustomizers(context -> {
                Container parent = context.getParent();
                if (!(parent instanceof Host host)) {
                    return;
                }
                if (host instanceof StandardHost standardHost) {
                    standardHost.setErrorReportValveClass(JsonErrorReportValve.class.getName());
                }
                Pipeline pipeline = host.getPipeline();
                for (Valve valve : pipeline.getValves()) {
                    if (valve instanceof ErrorReportValve && !(valve instanceof JsonErrorReportValve)) {
                        pipeline.removeValve(valve);
                    }
                }
                for (Valve valve : pipeline.getValves()) {
                    if (valve instanceof JsonErrorReportValve) {
                        return;
                    }
                }
                pipeline.addValve(new JsonErrorReportValve());
            });
        }

        @Override
        public int getOrder() {
            return Ordered.LOWEST_PRECEDENCE;
        }
    }
}
