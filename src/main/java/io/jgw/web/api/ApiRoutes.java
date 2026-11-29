package io.jgw.web.api;

import io.jgw.core.OperationCatalog;
import io.jgw.core.OperationDescriptor;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Route table of the agent API, built once from {@link OperationCatalog} (the single source of routes) plus the
 * three always-available routes. Matching is done on the <b>raw</b> request path (not decoded, case-sensitive,
 * no trailing slash, no path parameters), so encoded or otherwise disguised variants of a route never match.
 */
public final class ApiRoutes {

    public static final String HELP = OperationCatalog.API_PREFIX + "/help";
    public static final String HELP_DETAIL_PREFIX = HELP + "/";
    public static final String STATUS = OperationCatalog.API_PREFIX + "/status";

    /** Journal operation names of the routes that are not catalog operations. */
    public static final String JOURNAL_HELP = "help";
    public static final String JOURNAL_HELP_DETAIL = "help.operation";
    public static final String JOURNAL_STATUS = "status";
    public static final String JOURNAL_UNKNOWN = "unknown";

    /** A resolved route. */
    public sealed interface Route {
        /** Operation name used in the journal. */
        String journalName();
    }

    /** A catalog operation. */
    public record OperationRoute(OperationDescriptor descriptor) implements Route {
        @Override
        public String journalName() {
            return descriptor.id();
        }
    }

    /** {@code GET /api/v1/help}. */
    public record HelpIndexRoute() implements Route {
        @Override
        public String journalName() {
            return JOURNAL_HELP;
        }
    }

    /** {@code GET /api/v1/help/{id}}; {@code descriptor} is empty for an unknown id. */
    public record HelpDetailRoute(Optional<OperationDescriptor> descriptor) implements Route {
        @Override
        public String journalName() {
            return JOURNAL_HELP_DETAIL;
        }
    }

    /** {@code GET /api/v1/status}. */
    public record StatusRoute() implements Route {
        @Override
        public String journalName() {
            return JOURNAL_STATUS;
        }
    }

    /** Anything else under {@code /api}. */
    public record UnknownRoute() implements Route {
        @Override
        public String journalName() {
            return JOURNAL_UNKNOWN;
        }
    }

    private static final Map<String, OperationDescriptor> BY_PATH;

    static {
        Map<String, OperationDescriptor> byPath = new LinkedHashMap<>();
        for (OperationDescriptor d : OperationCatalog.all()) {
            // Paths are unique in the catalog (each path has exactly one method), so a path alone identifies the
            // operation and a wrong method can be reported as 405 instead of 404.
            if (byPath.put(d.fullPath(), d) != null) {
                throw new IllegalStateException("Two operations share the path " + d.fullPath());
            }
        }
        BY_PATH = Map.copyOf(byPath);
    }

    private ApiRoutes() {
    }

    /**
     * Resolves a raw request path (request URI without context path and query, exactly as received).
     */
    public static Route resolve(String rawPath) {
        if (rawPath == null) {
            return new UnknownRoute();
        }
        OperationDescriptor d = BY_PATH.get(rawPath);
        if (d != null) {
            return new OperationRoute(d);
        }
        if (rawPath.equals(HELP)) {
            return new HelpIndexRoute();
        }
        if (rawPath.equals(STATUS)) {
            return new StatusRoute();
        }
        if (rawPath.startsWith(HELP_DETAIL_PREFIX)) {
            String id = rawPath.substring(HELP_DETAIL_PREFIX.length());
            return new HelpDetailRoute(OperationCatalog.find(id));
        }
        return new UnknownRoute();
    }
}
