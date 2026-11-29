package io.jgw.web.api;

import io.jgw.core.AgentPrincipal;
import io.jgw.core.AgentTokenVerifier;
import io.jgw.core.GatewayException;
import io.jgw.core.GatewayHeaders;
import io.jgw.core.VaultState;
import io.jgw.core.VaultStateProvider;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Steps 1 and 2 of the request pipeline (AGENTS.md §2, order of checks), run by the API security filter before anything else touches
 * the request (step 0, the Host check, already ran in {@code HostFilter}):
 *
 * <ol>
 *   <li><b>Vault unlocked</b>, else {@code 423 VAULT_LOCKED} - checked before the token, because tokens cannot be
 *       verified while the vault is locked. This is not a token oracle: the answer is the same for every request
 *       (with or without a token) and reveals only the vault state, which {@code /health} shows anyway.</li>
 *   <li><b>Agent token</b> only from a single {@code Authorization: Bearer <token>} header (never query or
 *       cookie). Unknown/expired/revoked/malformed/missing -> {@code 401 UNAUTHORIZED}; while the
 *       {@link FailedAuthLimiter} is tripped -> {@code 429 RATE_LIMITED} without consulting the verifier.</li>
 * </ol>
 * Refusals are written as error JSON and journaled (anonymous source, flood-bounded). On success the
 * {@link ApiCall} on the request carries the {@link AgentPrincipal}.
 */
public final class ApiAuthenticator {

    private static final Logger log = LoggerFactory.getLogger(ApiAuthenticator.class);
    private static final Pattern BEARER = Pattern.compile("(?i:bearer) +([^\\s]{1,512}) *");

    private final Supplier<VaultStateProvider> vaultState;
    private final Supplier<AgentTokenVerifier> verifier;
    private final FailedAuthLimiter limiter;
    private final ApiJournal journal;
    private final ApiResponseWriter writer;

    public ApiAuthenticator(Supplier<VaultStateProvider> vaultState, Supplier<AgentTokenVerifier> verifier,
                            FailedAuthLimiter limiter, ApiJournal journal, ApiResponseWriter writer) {
        this.vaultState = vaultState;
        this.verifier = verifier;
        this.limiter = limiter;
        this.journal = journal;
        this.writer = writer;
    }

    /**
     * Authenticates the request or writes the refusal.
     *
     * @return the agent, or empty when a refusal response has been written (processing must stop)
     */
    public Optional<AgentPrincipal> authenticate(HttpServletRequest request, HttpServletResponse response) throws IOException {
        ApiCall call = ApiCall.begin(request);
        response.setHeader(GatewayHeaders.REQUEST_ID, call.requestId());
        String operation = ApiRoutes.resolve(rawPath(request)).journalName();
        try {
            // Step 1: vault unlocked.
            VaultStateProvider states = vaultState.get();
            VaultState state = states == null ? VaultState.UNINITIALIZED : states.state();
            if (state == VaultState.UNINITIALIZED) {
                throw GatewayException.vaultUninitialized();
            }
            if (state != VaultState.UNLOCKED) {
                throw GatewayException.vaultLocked();
            }

            // Step 2: agent token.
            String token = bearerToken(request);
            if (limiter.isTripped() && (token == null || !limiter.isKnownValid(token))) {
                limiter.recordFailure();
                throw ApiRefusal.rateLimited("Too many failed token checks; try again later.",
                        "Send the correct 'Authorization: Bearer $JENKINS_GATEWAY_TOKEN' header and retry after "
                                + "the Retry-After seconds.", limiter.retryAfterSeconds());
            }
            AgentTokenVerifier v = verifier.get();
            if (v == null) {
                throw GatewayException.vaultUninitialized();
            }
            Optional<AgentPrincipal> principal = token == null ? Optional.empty() : v.verify(token);
            if (principal.isEmpty()) {
                limiter.recordFailure();
                throw GatewayException.unauthorized();
            }
            limiter.rememberValid(token);
            call.authenticated(principal.get());
            return principal;
        } catch (GatewayException e) {
            refuse(call, response, operation, e);
            return Optional.empty();
        } catch (RuntimeException e) {
            log.warn("Agent authentication failed unexpectedly for request {} ({})", call.requestId(), e.getClass().getName());
            refuse(call, response, operation, ApiResponseWriter.internalError());
            return Optional.empty();
        }
    }

    private void refuse(ApiCall call, HttpServletResponse response, String operation, GatewayException e) throws IOException {
        journal.anonymous(call, operation, e.code(), e.getMessage());
        writer.writeError(response, call.requestId(), e);
    }

    /** The token from exactly one {@code Authorization: Bearer} header, or {@code null}. */
    static String bearerToken(HttpServletRequest request) {
        List<String> values = Collections.list(request.getHeaders("Authorization"));
        if (values.size() != 1) {
            return null;
        }
        Matcher m = BEARER.matcher(values.getFirst());
        return m.matches() ? m.group(1) : null;
    }

    /** Raw request path (undecoded), without the context path. */
    public static String rawPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String ctx = request.getContextPath();
        return ctx != null && !ctx.isEmpty() && uri.startsWith(ctx) ? uri.substring(ctx.length()) : uri;
    }
}
