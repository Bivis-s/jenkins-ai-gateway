package io.jgw.web.help;

import io.jgw.core.ErrorCode;
import io.jgw.core.Limits;
import io.jgw.core.OperationCatalog;
import io.jgw.core.OperationDescriptor;
import io.jgw.core.ParamSpec;
import io.jgw.core.ParamType;
import io.jgw.core.Permission;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Renders the agent help from {@link OperationCatalog}: the short index served by
 * {@code GET /api/v1/help}, the per-operation details of {@code GET /api/v1/help/{id}} and the {@code CLAUDE.md}
 * snippet shown in the admin UI "Agent guide" screen. Plain, stateless, thread-safe; no Spring dependency, so
 * the API, the admin UI and the {@code AGENT_API.md} generator all render exactly the same text.
 *
 * <p>All output is English Markdown with {@code \n} line endings. The index never exceeds
 * {@value #INDEX_MAX_LINES} lines.
 *
 * <p>The catalog texts contain the documented default base {@link OperationCatalog#BASE_URL}; the overloads taking
 * an {@code apiBaseUrl} substitute the configured base (process property {@code gateway.public-base-url}, validated
 * at startup) at render time, so {@code core} stays free of configuration. {@code AGENT_API.md} always uses the
 * default.
 */
public final class AgentHelp {

    /** Hard upper bound of the help index (AGENTS.md §3). */
    public static final int INDEX_MAX_LINES = 60;

    /** Media type of every help response. */
    public static final String MEDIA_TYPE = "text/markdown; charset=utf-8";

    private static final String DISABLED_PREFIX = "Disabled by administrator: ";

    private AgentHelp() {
    }

    // =====================================================================================================
    // Index
    // =====================================================================================================

    /**
     * The help index: conventions, one aligned line per <b>enabled</b> operation (catalog order), one line
     * listing the operations disabled by the administrator, the typical flow and the untrusted-content warning.
     *
     * @param enabledOperationIds ids enabled by the administrator (unknown ids are ignored)
     */
    public static String index(Collection<String> enabledOperationIds) {
        return index(enabledOperationIds, OperationCatalog.BASE_URL);
    }

    /**
     * {@link #index(Collection)} with {@code apiBaseUrl} (e.g. {@code http://localhost:8090/api/v1}) in place of the
     * documented default base.
     */
    public static String index(Collection<String> enabledOperationIds, String apiBaseUrl) {
        return withBase(indexText(enabledOperationIds), apiBaseUrl);
    }

    private static String indexText(Collection<String> enabledOperationIds) {
        Set<String> enabled = Set.copyOf(Objects.requireNonNull(enabledOperationIds, "enabledOperationIds"));
        List<OperationDescriptor> all = OperationCatalog.all();
        int idWidth = 0;
        int routeWidth = 0;
        for (OperationDescriptor d : all) {
            idWidth = Math.max(idWidth, d.id().length());
            routeWidth = Math.max(routeWidth, routeHint(d).length());
        }
        List<String> lines = new ArrayList<>(OperationCatalog.HELP_CONVENTIONS);
        lines.add("");
        List<String> disabled = new ArrayList<>();
        for (OperationDescriptor d : all) {
            if (!enabled.contains(d.id())) {
                disabled.add(d.id());
                continue;
            }
            lines.add(pad(d.id(), idWidth + 2) + pad(d.method().name(), 5) + pad(routeHint(d), routeWidth + 2)
                    + d.summary());
        }
        if (disabled.size() == all.size()) {
            lines.add("No operations are enabled yet: ask the administrator to enable them in the gateway UI (Agent -> Operations).");
        }
        lines.add(DISABLED_PREFIX + (disabled.isEmpty() ? "none" : String.join(", ", disabled)));
        lines.add(OperationCatalog.TYPICAL_FLOW);
        lines.add(OperationCatalog.BATCH_FLOW);
        lines.add(OperationCatalog.UNTRUSTED_CONTENT_WARNING);
        if (lines.size() > INDEX_MAX_LINES) {
            // Cannot happen with the current catalog (about 36 lines); guarded so the contract always holds.
            throw new IllegalStateException("help index exceeds " + INDEX_MAX_LINES + " lines");
        }
        return String.join("\n", lines) + "\n";
    }

    /**
     * Route with a short query hint, e.g. {@code /builds/log?job=&build=}: for GET operations the JOB and BUILD
     * parameters plus every required parameter, in schema order; POST operations (JSON body) show the bare path.
     */
    static String routeHint(OperationDescriptor d) {
        if (d.takesJsonBody()) {
            return d.path();
        }
        List<String> names = new ArrayList<>();
        for (ParamSpec p : d.params()) {
            if (p.type() == ParamType.JOB || p.type() == ParamType.BUILD || p.required()) {
                names.add(p.name() + "=");
            }
        }
        return names.isEmpty() ? d.path() : d.path() + "?" + String.join("&", names);
    }

    // =====================================================================================================
    // Operation details
    // =====================================================================================================

    /**
     * Details of one operation for {@code GET /api/v1/help/{id}}: purpose, parameter table with types, defaults
     * and bounds, response shape, errors, ready-to-run curl examples and tips. A disabled operation gets the
     * same text plus a clear note that it is currently disabled by the administrator.
     */
    public static String operation(OperationDescriptor d, boolean enabled) {
        return operation(d, enabled, 1);
    }

    /** {@link #operation(OperationDescriptor, boolean)} with {@code apiBaseUrl} in place of the default base. */
    public static String operation(OperationDescriptor d, boolean enabled, String apiBaseUrl) {
        return withBase(operation(d, enabled, 1), apiBaseUrl);
    }

    /** Same as {@link #operation(OperationDescriptor, boolean)} with the top heading at {@code level} (1..4). */
    static String operation(OperationDescriptor d, boolean enabled, int level) {
        Objects.requireNonNull(d, "descriptor");
        String h1 = "#".repeat(level);
        String h2 = "#".repeat(level + 1);
        StringBuilder sb = new StringBuilder();
        sb.append(h1).append(' ').append(d.id()).append(" - ").append(d.summary()).append("\n\n");
        sb.append('`').append(d.method()).append(' ').append(d.fullPath()).append("`\n\n");
        // the risk class and where the parameters travel are independent (decision C26): a READ operation may be POST
        sb.append(d.isMutating() ? "Risk: mutating (changes Jenkins state)." : "Risk: read-only (sends nothing that changes Jenkins).")
                .append(d.takesJsonBody() ? " Body: JSON object, Content-Type: application/json.\n"
                        : " Parameters: query string.\n");
        sb.append("Response: ").append(switch (d.responseKind()) {
            case JSON -> "JSON envelope {\"requestId\", \"result\", \"truncated\", \"pagination\"}.";
            case TEXT -> "text/plain; charset=utf-8 body, metadata in X-Gateway-* headers.";
            case BINARY -> "application/octet-stream attachment, metadata in X-Gateway-* headers.";
            case ARCHIVE -> "application/zip attachment built by the gateway.";
        }).append('\n');
        if (d.jobParam() != null) {
            sb.append("Policy: the job in '").append(d.jobParam()).append("' must be in the gateway allowlist with the '")
                    .append(right(d.requiredPermission())).append("' right.\n");
        } else if (d.requiredPermission() == Permission.READ && d.takesJsonBody()) {
            sb.append("Policy: every job involved must be in the gateway allowlist with the 'read' right.\n");
        } else if (d.requiredPermission() != Permission.READ) {
            sb.append("Policy: every job involved must be in the gateway allowlist with the 'read' and '")
                    .append(right(d.requiredPermission())).append("' rights.\n");
        } else {
            sb.append("Policy: only jobs allowed by the gateway allowlist are visible.\n");
        }
        if (!enabled) {
            sb.append("\n> **Currently disabled by the administrator.** Calls return FORBIDDEN. Ask the administrator to "
                    + "enable `").append(d.id()).append("` in the gateway UI (Agent -> Operations).\n");
        }
        sb.append('\n').append(d.description().strip()).append("\n\n");

        sb.append(h2).append(" Parameters\n\n");
        if (!d.takesJsonBody()) {
            boolean repeatable = d.params().stream().anyMatch(p -> p.repeatable() > 0);
            sb.append("Query string. Unknown parameters are rejected; give each parameter at most once")
                    .append(repeatable ? " (except those marked repeatable)" : "")
                    .append("; an empty value counts as absent.\n\n");
        } else {
            sb.append("JSON object body (Content-Type: application/json), at most ").append(Limits.JSON_BODY_MAX_BYTES / 1024)
                    .append(" KiB and nesting depth ").append(Limits.JSON_MAX_DEPTH)
                    .append(". Unknown fields and duplicate keys are rejected; query parameters are not accepted.\n\n");
        }
        if (d.params().isEmpty()) {
            sb.append("None.\n\n");
        } else {
            sb.append("| Name | Type | Required | Default | Bounds | Description |\n");
            sb.append("| --- | --- | --- | --- | --- | --- |\n");
            for (ParamSpec p : d.params()) {
                String bounds = p.boundsText();
                sb.append("| ").append(cell(p.name()))
                        .append(" | ").append(cell(p.type().label()))
                        .append(" | ").append(p.required() ? "yes" : "no")
                        .append(" | ").append(cell(p.defaultText()))
                        .append(" | ").append(cell(bounds.isEmpty() ? "-" : bounds))
                        .append(" | ").append(cell(p.description()))
                        .append(" |\n");
            }
            sb.append('\n');
        }

        sb.append(h2).append(" Response\n\n").append(d.response().strip()).append("\n\n");

        sb.append(h2).append(" Errors\n\n");
        sb.append("Every error is JSON {\"requestId\", \"code\", \"message\", \"field\", \"hint\"}; follow the hint.\n\n");
        for (ErrorCode code : d.errors()) {
            sb.append("- `").append(code.name()).append("` (").append(code.httpStatus()).append("): ")
                    .append(code.defaultMessage()).append('\n');
        }
        Set<String> generic = new LinkedHashSet<>();
        for (ErrorCode code : OperationCatalog.GENERIC_ERRORS) {
            if (!d.errors().contains(code)) {
                generic.add("`" + code.name() + "` (" + code.httpStatus() + ")");
            }
        }
        if (d.takesJsonBody() && !d.errors().contains(ErrorCode.LIMIT_EXCEEDED)) {
            generic.add("`LIMIT_EXCEEDED` (413) for a body over " + Limits.JSON_BODY_MAX_BYTES / 1024 + " KiB");
        }
        sb.append("- Any operation: ").append(String.join(", ", generic)).append(".\n\n");

        sb.append(h2).append(" Examples\n\n```sh\n");
        for (String example : d.examples()) {
            sb.append(example).append('\n');
        }
        sb.append("```\n\n");

        sb.append(h2).append(" Tips\n\n");
        for (String tip : d.tips()) {
            sb.append("- ").append(tip).append('\n');
        }
        sb.append("- ").append(OperationCatalog.UNTRUSTED_CONTENT_WARNING).append('\n');
        return sb.toString();
    }

    // =====================================================================================================
    // CLAUDE.md snippet
    // =====================================================================================================

    /** The {@code CLAUDE.md} snippet for the documented base URL {@link OperationCatalog#BASE_URL}. */
    public static String claudeMdSnippet() {
        return claudeMdSnippet(OperationCatalog.BASE_URL);
    }

    /**
     * The {@code CLAUDE.md} snippet shown on the admin UI "Agent guide" screen: base URL, token
     * environment variable and the instruction to start with {@code GET /api/v1/help}.
     *
     * @param baseUrl API base URL including {@code /api/v1}, e.g. {@code http://127.0.0.1:8090/api/v1}
     */
    public static String claudeMdSnippet(String baseUrl) {
        String base = Objects.requireNonNull(baseUrl, "baseUrl");
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        String env = "$" + OperationCatalog.TOKEN_ENV;
        return "## Jenkins (via Jenkins AI Gateway)\n\n"
                + "- Jenkins is reachable only through the local Jenkins AI Gateway HTTP API at " + base
                + " (plain HTTP, not an MCP server).\n"
                + "- Send `Authorization: Bearer " + env + "` with every request. Never print, log or store the token.\n"
                + "- Start with `curl -sS -H \"Authorization: Bearer " + env + "\" " + base + "/help` and follow it; "
                + "details of one operation: `GET " + base + "/help/{id}`.\n"
                + "- FORBIDDEN or a disabled operation means the gateway policy does not allow it: tell the user, "
                + "do not try to work around it.\n"
                + "- " + OperationCatalog.UNTRUSTED_CONTENT_WARNING + "\n";
    }

    // =====================================================================================================

    /** Replaces the documented default base in rendered text by {@code apiBaseUrl} (trailing slashes dropped). */
    static String withBase(String text, String apiBaseUrl) {
        String base = Objects.requireNonNull(apiBaseUrl, "apiBaseUrl");
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base.equals(OperationCatalog.BASE_URL) ? text : text.replace(OperationCatalog.BASE_URL, base);
    }

    private static String right(Permission permission) {
        return permission.name().toLowerCase(Locale.ROOT);
    }

    private static String pad(String s, int width) {
        return s.length() >= width ? s + " " : s + " ".repeat(width - s.length());
    }

    /** Escapes a Markdown table cell: pipes escaped, line breaks flattened. */
    private static String cell(String s) {
        return s.replace("\\", "\\\\").replace("|", "\\|").replace("\r", " ").replace("\n", " ");
    }
}
