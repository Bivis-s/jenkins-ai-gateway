package io.jgw.core;

/**
 * Machine-readable error codes of the agent API (docs/reference.md) with their fixed HTTP status.
 *
 * <p>The set and the status mapping are part of the public agent contract: do not add, remove or
 * remap codes without an explicit decision of the maintainer (AGENTS.md §1).
 */
public enum ErrorCode {
    /** The vault is locked or not initialized; no agent operation can run. */
    VAULT_LOCKED(423, "The gateway vault is locked or not initialized."),
    /** The bearer token is missing, malformed, unknown, revoked or expired. */
    UNAUTHORIZED(401, "Missing or invalid agent token."),
    /** The operation is disabled, or the job is outside the allowlist or lacks the needed right. */
    FORBIDDEN(403, "Not allowed by the gateway policy."),
    /** The request does not match the parameter schema; {@code field} names the offending field. */
    INVALID_ARGUMENT(400, "Invalid request parameters."),
    /** Jenkins does not know the job, build, artifact or queue item (reported only after the allowlist check). */
    NOT_FOUND(404, "Not found."),
    /**
     * The request names more than one object (e.g. two pipeline stages with the same name); the hint lists the
     * candidates. Added by decision C19.
     */
    AMBIGUOUS(409, "The request matches more than one object."),
    /**
     * A batch rerun found that the job definitions changed since the batch ran; the hint lists the changes.
     * Added by decision C21.
     */
    PARAMETERS_CHANGED(409, "The job definitions changed since the batch ran."),
    /** Unsupported parameter type, no Pipeline Stage View plugin (wfapi), no test report, etc. */
    UNSUPPORTED_OBJECT(422, "The requested object is not supported."),
    /** A size limit was exceeded. */
    LIMIT_EXCEEDED(413, "A size limit was exceeded."),
    /** A rate or concurrency limit was exceeded. */
    RATE_LIMITED(429, "A rate or concurrency limit was exceeded."),
    /** Jenkins rejected the stored credentials; only the administrator can fix this. */
    UPSTREAM_AUTH(502, "Jenkins rejected the gateway credentials."),
    /** Any other Jenkins failure, a forbidden redirect, or a secret detected in an upstream response. */
    UPSTREAM_ERROR(502, "Jenkins request failed."),
    /** The operation timeout expired. */
    TIMEOUT(504, "The operation timed out.");

    private final int httpStatus;
    private final String defaultMessage;

    ErrorCode(int httpStatus, String defaultMessage) {
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
    }

    /** HTTP status code that must be used for this error. */
    public int httpStatus() {
        return httpStatus;
    }

    /** Generic, safe English message used when no more specific message is given. */
    public String defaultMessage() {
        return defaultMessage;
    }
}
