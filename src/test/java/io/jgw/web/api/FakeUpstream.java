package io.jgw.web.api;

import io.jgw.core.OperationCatalog;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationDescriptor;
import io.jgw.core.OperationHandler;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import io.jgw.core.RiskClass;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

/**
 * Programmable stand-in for Jenkins: one counting {@link OperationHandler} per catalog id. A handler call stands
 * for "the gateway contacted upstream", so refusal tests assert {@link #totalCalls()} stays 0.
 */
public final class FakeUpstream {

    public static final FakeUpstream INSTANCE = new FakeUpstream();

    public record Call(OperationRequest request, OperationContext context) {
    }

    private final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();
    private final Map<String, BiFunction<OperationRequest, OperationContext, OperationResult>> behaviors = new ConcurrentHashMap<>();
    public final List<Call> received = new CopyOnWriteArrayList<>();

    private FakeUpstream() {
        reset();
    }

    public void reset() {
        calls.clear();
        behaviors.clear();
        received.clear();
        for (String id : OperationCatalog.handlerOperationIds()) {
            calls.put(id, new AtomicInteger());
        }
    }

    public void behave(String id, BiFunction<OperationRequest, OperationContext, OperationResult> behavior) {
        behaviors.put(id, behavior);
    }

    public int calls(String id) {
        return calls.get(id).get();
    }

    public int totalCalls() {
        return calls.values().stream().mapToInt(AtomicInteger::get).sum();
    }

    OperationResult execute(String id, OperationRequest request, OperationContext context) {
        calls.get(id).incrementAndGet();
        received.add(new Call(request, context));
        BiFunction<OperationRequest, OperationContext, OperationResult> b = behaviors.get(id);
        if (b != null) {
            return b.apply(request, context);
        }
        OperationDescriptor d = OperationCatalog.get(id);
        if (d.riskClass() == RiskClass.MUTATE) {
            context.mutations().markSent(); // the default stand-in "sends" its POST, like a successful handler
        }
        return switch (d.responseKind()) {
            case JSON -> OperationResult.JsonResult.of(Map.of("operation", id));
            case TEXT -> new OperationResult.StreamResult("text/plain", Map.of("X-Gateway-Log-Size", "9"), null, 9,
                    out -> out.write("log line\n".getBytes(StandardCharsets.UTF_8)));
            case BINARY -> new OperationResult.StreamResult("application/octet-stream", Map.of(), "app.jar", 3,
                    out -> out.write(new byte[]{1, 2, 3}));
            case ARCHIVE -> new OperationResult.StreamResult("application/zip", Map.of(), "batch.zip", 4,
                    out -> out.write(new byte[]{'P', 'K', 5, 6}));
        };
    }

    /** The handler bean for one id. */
    public static final class FakeHandler implements OperationHandler {
        private final String id;

        public FakeHandler(String id) {
            this.id = id;
        }

        @Override
        public String operationId() {
            return id;
        }

        @Override
        public OperationResult execute(OperationRequest request, OperationContext context) {
            return INSTANCE.execute(id, request, context);
        }
    }
}
