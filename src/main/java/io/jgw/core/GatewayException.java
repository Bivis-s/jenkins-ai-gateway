package io.jgw.core;

import java.util.Objects;

/**
 * The single exception type that maps to the agent-facing error JSON
 * {@code {"requestId", "code", "message", "field", "hint"}}.
 *
 * <p><b>Safety contract.</b> {@link #getMessage()} and {@link #hint()} are shown to the agent verbatim.
 * They must never contain the Jenkins URL, user name, any token, upstream response bodies or stack
 * traces. Pass upstream/low-level exceptions only as {@code cause}; the web layer never renders the cause
 * and must not log it at a level that could include secrets.
 */
public class GatewayException extends RuntimeException {

    /**
     * Agent-visible message of an unexpected upstream failure. A response withheld because it contained a gateway
     * secret uses exactly the same text (and no hint), so the agent cannot tell the two apart (see
     * {@link #secretWithheld()}).
     */
    public static final String UNEXPECTED_UPSTREAM_MESSAGE = "Unexpected response from Jenkins.";
    /** Journal text (administrator only) of a response withheld by the secret scanner. */
    public static final String SECRET_WITHHELD_JOURNAL_TEXT = "Secret detected in the upstream response; response withheld.";

    private final ErrorCode code;
    private final String field;
    private final String hint;
    private final String journalMessage;
    private final boolean secretWithheld;

    /**
     * @param code    error code, required
     * @param message safe English message for the agent; {@code null} uses {@link ErrorCode#defaultMessage()}
     * @param field   name of the offending request field, or {@code null}
     * @param hint    what the agent should do next, or {@code null}
     */
    public GatewayException(ErrorCode code, String message, String field, String hint) {
        this(code, message, field, hint, null);
    }

    /** Same as {@link #GatewayException(ErrorCode, String, String, String)} with an internal cause (never shown). */
    public GatewayException(ErrorCode code, String message, String field, String hint, Throwable cause) {
        this(code, message, field, hint, cause, null, false);
    }

    /**
     * Full constructor.
     *
     * @param journalMessage safe text for the journal (administrator only) when it must differ from the agent-facing
     *                       message, or {@code null} to journal the message
     * @param secretWithheld {@code true} if an upstream response was withheld because it contained a gateway secret
     */
    protected GatewayException(ErrorCode code, String message, String field, String hint, Throwable cause,
                               String journalMessage, boolean secretWithheld) {
        super(message == null ? Objects.requireNonNull(code, "code").defaultMessage() : message, cause);
        this.code = Objects.requireNonNull(code, "code");
        this.field = field;
        this.hint = hint;
        this.journalMessage = journalMessage;
        this.secretWithheld = secretWithheld;
    }

    public ErrorCode code() {
        return code;
    }

    /** HTTP status for the response, derived from {@link #code()}. */
    public int httpStatus() {
        return code.httpStatus();
    }

    /** Offending request field (for {@link ErrorCode#INVALID_ARGUMENT}), or {@code null}. */
    public String field() {
        return field;
    }

    /** Next-step advice for the agent, or {@code null}. */
    public String hint() {
        return hint;
    }

    /** Safe text for the journal: a distinct administrator-only text if one was given, else {@link #getMessage()}. */
    public String journalMessage() {
        return journalMessage == null ? getMessage() : journalMessage;
    }

    /**
     * {@code true} if this failure withheld an upstream response because it contained a gateway secret. The agent
     * sees the generic {@link #UNEXPECTED_UPSTREAM_MESSAGE} without a hint; the journal records
     * {@link #SECRET_WITHHELD_JOURNAL_TEXT}; the web layer counts such hits per agent token.
     */
    public boolean secretWithheld() {
        return secretWithheld;
    }

    // ---------------------------------------------------------------- factories for common cases

    public static GatewayException invalidArgument(String field, String message) {
        return new GatewayException(ErrorCode.INVALID_ARGUMENT, message, field,
                "Check GET /api/v1/help/{id} for the parameter schema of this operation.");
    }

    public static GatewayException vaultLocked() {
        return new GatewayException(ErrorCode.VAULT_LOCKED, "The gateway vault is locked.", null,
                "Ask the administrator to unlock the gateway in its web UI, then retry.");
    }

    public static GatewayException vaultUninitialized() {
        return new GatewayException(ErrorCode.VAULT_LOCKED, "The gateway is not set up yet.", null,
                "Ask the administrator to complete the initial setup in the gateway web UI.");
    }

    public static GatewayException unauthorized() {
        return new GatewayException(ErrorCode.UNAUTHORIZED, "Missing or invalid agent token.", null,
                "Send 'Authorization: Bearer $JENKINS_GATEWAY_TOKEN'. If it is set, the token may be revoked "
                        + "or expired; ask the administrator for a new one.");
    }

    public static GatewayException operationDisabled(String operationId) {
        return new GatewayException(ErrorCode.FORBIDDEN,
                "Operation '" + operationId + "' is disabled by the administrator.", null,
                "Ask the administrator to enable '" + operationId + "' in the gateway UI (Agent -> Operations).");
    }

    /**
     * Job outside the allowlist or without the needed right. The message deliberately does not
     * distinguish "does not exist" from "not allowed".
     */
    public static GatewayException jobForbidden(String field, Permission permission) {
        String right = switch (permission) {
            case READ -> "read";
            case TRIGGER -> "trigger";
            case STOP -> "stop";
        };
        return new GatewayException(ErrorCode.FORBIDDEN,
                "The job is not in the gateway allowlist or lacks the '" + right + "' right.", field,
                "Use GET /api/v1/jobs to see allowed jobs, or ask the administrator to grant '" + right
                        + "' for this job (Agent -> Job access screen).");
    }

    /** Generic {@code UPSTREAM_ERROR} for an unexpected upstream failure (no hint); the cause is never shown. */
    public static GatewayException unexpectedUpstream(Throwable cause) {
        return new GatewayException(ErrorCode.UPSTREAM_ERROR, UNEXPECTED_UPSTREAM_MESSAGE, null, null, cause);
    }

    /**
     * An upstream response (or a text derived from it) contained a gateway secret and was withheld. Code and
     * agent-visible text are identical to {@link #unexpectedUpstream}; only the journal text differs.
     */
    public static GatewayException secretInResponse() {
        return new GatewayException(ErrorCode.UPSTREAM_ERROR, UNEXPECTED_UPSTREAM_MESSAGE, null, null, null,
                SECRET_WITHHELD_JOURNAL_TEXT, true);
    }

    /**
     * Copy of {@code e} with a different journal text (administrator only); agent-visible fields unchanged. Used for
     * facts the agent must not see in that form but the administrator must (e.g. "POST possibly sent").
     */
    public static GatewayException withJournalMessage(GatewayException e, String hint, String journalMessage) {
        return new GatewayException(e.code(), e.getMessage(), e.field(), hint, e, journalMessage, e.secretWithheld());
    }

    public static GatewayException jenkinsNotConfigured() {
        return new GatewayException(ErrorCode.UPSTREAM_ERROR, "The Jenkins connection is not configured.", null,
                "Ask the administrator to configure Jenkins in the gateway UI (Settings > Jenkins connection).");
    }
}
