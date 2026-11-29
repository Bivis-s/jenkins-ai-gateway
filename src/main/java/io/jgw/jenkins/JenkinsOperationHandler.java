package io.jgw.jenkins;

import io.jgw.core.GatewayException;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationHandler;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import java.util.Objects;

/**
 * Common frame of the 14 operation handlers: opens a {@link JenkinsSession}, runs the operation, scans the
 * final JSON result for secrets (in addition to the scan of every upstream body, this also covers text that
 * only became visible after JSON unescaping), and converts unexpected runtime failures into a safe
 * {@code UPSTREAM_ERROR} (the cause is kept but never shown).
 */
abstract class JenkinsOperationHandler implements OperationHandler {

    protected final JenkinsClientFactory clients;
    private final String operationId;

    JenkinsOperationHandler(String operationId, JenkinsClientFactory clients) {
        this.operationId = Objects.requireNonNull(operationId);
        this.clients = Objects.requireNonNull(clients);
    }

    @Override
    public final String operationId() {
        return operationId;
    }

    @Override
    public final OperationResult execute(OperationRequest request, OperationContext context) {
        if (!operationId.equals(request.operation().id())) {
            throw new IllegalArgumentException("handler " + operationId + " called for " + request.operation().id());
        }
        context.checkActive();
        try {
            JenkinsSession session = clients.session(context);
            OperationResult result = run(request, context, session);
            if (result instanceof OperationResult.JsonResult json) {
                byte[] serialized = Json.toBytes(json.result());
                session.requireNoSecret(serialized, 0, serialized.length);
            }
            return result;
        } catch (GatewayException e) {
            throw e;
        } catch (RuntimeException e) {
            throw GatewayException.unexpectedUpstream(e);
        }
    }

    /** Runs the operation; called after the vault/policy/parameter checks of the web layer. */
    abstract OperationResult run(OperationRequest request, OperationContext context, JenkinsSession session);
}
