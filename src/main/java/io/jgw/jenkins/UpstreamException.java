package io.jgw.jenkins;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;

/**
 * A {@link GatewayException} raised by the Jenkins client, carrying the internal failure {@link Kind} so that
 * callers can make decisions that depend on <i>where</i> the call failed (e.g. {@code builds.trigger} must
 * report outcome "unknown" when the POST may already have reached Jenkins) and the connection tester can
 * produce a precise but safe message. Messages never contain the Jenkins URL, credentials or response bodies.
 */
final class UpstreamException extends GatewayException {

    /** Internal classification of a failed upstream call. */
    enum Kind {
        /** TCP connection could not be established (nothing was sent). */
        CONNECT,
        /** Connect timeout (nothing was sent). */
        CONNECT_TIMEOUT,
        /** TLS handshake failed: untrusted certificate, host name mismatch, protocol error (nothing was sent). */
        TLS,
        /** No response in time after the request was (possibly) sent. */
        TIMEOUT,
        /** I/O failure after the request was (possibly) sent. */
        IO,
        /** Redirect to another origin, too many redirects, or a malformed Location. */
        REDIRECT,
        /** 401 / 403: Jenkins rejected the stored credentials. */
        AUTH,
        /** 404. */
        NOT_FOUND,
        /** Any other unexpected HTTP status. */
        STATUS,
        /** Response larger than the gateway accepts. */
        TOO_LARGE,
        /** A gateway secret was found in the response. */
        SECRET,
        /** Malformed / unexpected response content. */
        PROTOCOL,
        /** Configuration problem on the gateway side (e.g. invalid CA PEM, plain http not allowed). */
        CONFIG
    }

    private final Kind kind;
    private final int status;

    UpstreamException(Kind kind, ErrorCode code, String message, String hint, int status, Throwable cause) {
        // A secret hit is agent-visibly identical to a generic upstream failure (no oracle text); only the journal
        // (administrator) gets the distinct text.
        super(code, kind == Kind.SECRET ? UNEXPECTED_UPSTREAM_MESSAGE : message, null, kind == Kind.SECRET ? null : hint,
                cause, kind == Kind.SECRET ? SECRET_WITHHELD_JOURNAL_TEXT : null, kind == Kind.SECRET);
        this.kind = kind;
        this.status = status;
    }

    Kind kind() {
        return kind;
    }

    /** Upstream HTTP status, or 0 if no response was received. */
    int status() {
        return status;
    }

    /** {@code true} when the request may have reached Jenkins (timeout or I/O failure after sending). */
    boolean maybeSent() {
        return kind == Kind.TIMEOUT || kind == Kind.IO;
    }

    static UpstreamException of(Kind kind, String message) {
        return of(kind, message, 0, null);
    }

    static UpstreamException of(Kind kind, String message, int status, Throwable cause) {
        ErrorCode code = switch (kind) {
            case AUTH -> ErrorCode.UPSTREAM_AUTH;
            case NOT_FOUND -> ErrorCode.NOT_FOUND;
            case TIMEOUT, CONNECT_TIMEOUT -> ErrorCode.TIMEOUT;
            default -> ErrorCode.UPSTREAM_ERROR;
        };
        String hint = switch (kind) {
            case AUTH -> "Jenkins rejected the gateway's stored credentials. Ask the administrator to check the Jenkins "
                    + "user and API token in the gateway UI.";
            case CONNECT, CONNECT_TIMEOUT, TLS, CONFIG -> "The gateway cannot reach Jenkins. Ask the administrator to use "
                    + "'Test connection' under Settings > Jenkins connection in the gateway UI.";
            case TIMEOUT -> "Retry later or narrow the request.";
            default -> null;
        };
        return new UpstreamException(kind, code, message, hint, status, cause);
    }
}
