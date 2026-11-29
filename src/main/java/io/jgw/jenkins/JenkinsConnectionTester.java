package io.jgw.jenkins;

import io.jgw.core.CancellationToken;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.Limits;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * "Test connection" for the admin UI (Jenkins screen): one authenticated {@code GET /whoAmI/api/json}
 * through exactly the same client as the operations (same TLS, redirect and origin rules). The result message is
 * safe to show: it never contains the URL, the user name, the token or response content.
 */
@Component
public class JenkinsConnectionTester {

    /**
     * @param ok             {@code true} if Jenkins accepted the credentials
     * @param jenkinsVersion version from the {@code X-Jenkins} header, if present and well-formed
     * @param message        safe, human-readable explanation
     */
    public record Result(boolean ok, String jenkinsVersion, String message) {
    }

    private static final Pattern VERSION = Pattern.compile("[0-9A-Za-z._-]{1,40}");

    private final JenkinsClientFactory clients;

    public JenkinsConnectionTester(JenkinsClientFactory clients) {
        this.clients = clients;
    }

    /** Tests the endpoint within {@link Limits#operationTimeout()} (at most 30 s). Never throws for upstream problems. */
    public Result test(JenkinsEndpoint endpoint, Limits limits) {
        Duration budget = limits.operationTimeout().compareTo(Duration.ofSeconds(30)) > 0 ? Duration.ofSeconds(30) : limits.operationTimeout();
        try {
            JenkinsSession s = clients.session(endpoint, limits, Instant.now().plus(budget), new CancellationToken(), null);
            Optional<JenkinsSession.JsonWithHeader> r = s.getJsonWithHeader(
                    "/whoAmI/api/json" + Json.tree("name,authenticated,anonymous"), "X-Jenkins");
            if (r.isEmpty()) {
                return new Result(false, null, "The URL does not point to a Jenkins instance (whoAmI not found). Check the base URL and context path.");
            }
            JsonNode n = r.get().json();
            String version = r.get().header();
            if (version != null && !VERSION.matcher(version).matches()) {
                version = null;
            }
            if (!Json.bool(n, "authenticated") || Json.bool(n, "anonymous")) {
                return new Result(false, version, "Jenkins answered, but the request was not authenticated. Check the user name and API token.");
            }
            return new Result(true, version, "Connected; Jenkins accepted the credentials.");
        } catch (UpstreamException e) {
            return new Result(false, null, switch (e.kind()) {
                case TLS -> "TLS verification failed: the Jenkins certificate is not trusted or does not match the host name. "
                        + "If Jenkins uses an internal CA, paste that CA certificate (PEM).";
                case CONNECT -> "Cannot connect to Jenkins: host unknown, unreachable or connection refused.";
                case CONNECT_TIMEOUT -> "Connecting to Jenkins timed out.";
                case TIMEOUT -> "Jenkins did not answer in time.";
                case AUTH -> "Jenkins rejected the user name or API token (HTTP " + e.status() + ").";
                case REDIRECT -> "Jenkins answered with a redirect (the gateway follows none for API calls and never to a "
                        + "different origin). Check scheme, host, port and context path.";
                case CONFIG -> e.getMessage();
                case STATUS -> "Jenkins answered with HTTP " + e.status() + ".";
                case PROTOCOL, TOO_LARGE -> "The server's answer does not look like Jenkins.";
                default -> "The connection to Jenkins failed.";
            });
        } catch (GatewayException e) {
            return new Result(false, null, e.code() == ErrorCode.TIMEOUT ? "Jenkins did not answer in time." : "The connection test failed.");
        }
    }
}
