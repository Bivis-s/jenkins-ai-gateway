package io.jgw.web.api;

import io.jgw.core.OperationCatalog;
import io.jgw.core.OperationHandler;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The {@link OperationHandler} beans by operation id (exactly one per catalog id). A missing handler is not a
 * startup error (the {@code jenkins} package may not provide all of them yet): calls to that operation fail with
 * a safe {@code UPSTREAM_ERROR}. Two handlers for the same id, or a handler for an id that is not in the catalog,
 * are programming errors and fail the startup.
 */
public final class OperationHandlers {

    private static final Logger log = LoggerFactory.getLogger(OperationHandlers.class);

    private final Map<String, OperationHandler> byId;

    public OperationHandlers(List<OperationHandler> handlers) {
        Map<String, OperationHandler> map = new HashMap<>();
        for (OperationHandler h : handlers) {
            String id = h.operationId();
            if (OperationCatalog.find(id).isEmpty() || AgentSelfService.handles(id)) {
                throw new IllegalStateException("OperationHandler " + h.getClass().getName() + " implements unknown operation " + id);
            }
            OperationHandler previous = map.put(id, h);
            if (previous != null) {
                throw new IllegalStateException("Two OperationHandlers for " + id + ": " + previous.getClass().getName()
                        + " and " + h.getClass().getName());
            }
        }
        this.byId = Map.copyOf(map);
        List<String> missing = OperationCatalog.ids().stream()
                .filter(id -> !byId.containsKey(id) && !AgentSelfService.handles(id)).toList();
        if (!missing.isEmpty()) {
            log.warn("No OperationHandler for {}; these operations fail with UPSTREAM_ERROR", missing);
        }
    }

    public Optional<OperationHandler> find(String operationId) {
        return Optional.ofNullable(byId.get(operationId));
    }
}
