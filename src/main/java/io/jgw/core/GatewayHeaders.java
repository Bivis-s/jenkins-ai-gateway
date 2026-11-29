package io.jgw.core;

/**
 * Names of gateway response headers. Jenkins response headers are never forwarded; streamed
 * responses carry metadata only in these {@code X-Gateway-*} headers.
 */
public final class GatewayHeaders {

    /** Common prefix; {@link OperationResult.StreamResult} accepts only headers starting with it. */
    public static final String PREFIX = "X-Gateway-";

    /** Request id of every API response (JSON responses also carry it in the body). */
    public static final String REQUEST_ID = "X-Gateway-Request-Id";
    /** {@code true}/{@code false}: the body was cut by a limit. */
    public static final String TRUNCATED = "X-Gateway-Truncated";
    /** Total size in bytes of the console log known to Jenkins at the time of the call. */
    public static final String LOG_SIZE = "X-Gateway-Log-Size";
    /** Byte offset to pass as {@code start} in the next {@code logs.get} call to continue reading. */
    public static final String LOG_NEXT_START = "X-Gateway-Log-Next-Start";
    /** {@code true} while the build is still running and more log output may appear. */
    public static final String LOG_MORE = "X-Gateway-Log-More";
    /** Mode actually used by {@code logs.get}: {@code tail}, {@code range} or {@code grep}. */
    public static final String LOG_MODE = "X-Gateway-Log-Mode";
    /** {@code grep} mode: number of matching lines returned. */
    public static final String LOG_MATCHES = "X-Gateway-Log-Matches";
    /** {@code artifacts.download}: size in bytes announced by Jenkins, if known. */
    public static final String ARTIFACT_SIZE = "X-Gateway-Artifact-Size";

    /** {@code stages.log}: id of the stage whose log is returned. */
    public static final String STAGE_ID = "X-Gateway-Stage-Id";
    /**
     * {@code stages.log}: name of the returned stage, percent-encoded UTF-8 (RFC 3986 unreserved characters stay as
     * they are), because header values must be ASCII. Untrusted text from Jenkins.
     */
    public static final String STAGE_NAME = "X-Gateway-Stage-Name";
    /** {@code stages.log}: status of the returned stage, as in {@code stages.list}. */
    public static final String STAGE_STATUS = "X-Gateway-Stage-Status";

    private GatewayHeaders() {
    }
}
