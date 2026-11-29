package io.jgw.core;

/**
 * Executes one catalog operation against Jenkins. Implemented in {@code jenkins}, exactly one Spring bean per
 * {@link OperationCatalog} id; {@code web} dispatches to it by {@link #operationId()}.
 *
 * <h2>What the caller ({@code web}) has already done before {@link #execute}</h2>
 * Steps 1-5 and 7 of the order of checks (AGENTS.md §2), in order, without contacting Jenkins: Host check, vault unlocked, agent token
 * valid, operation enabled, parameters validated by {@link ParamValidator} (including cross-checks), and -
 * when {@link OperationDescriptor#jobParam()} is set - the job checked with
 * {@link Allowlist#require(JobName, Permission, String)} for {@link OperationDescriptor#requiredPermission()}
 * (the matched rule is in {@link OperationContext#matchedRule()}), rate and concurrency limits acquired.
 *
 * <h2>What the handler must do</h2>
 * <ul>
 *   <li>Operations without {@code jobParam} ({@code jobs.list}, {@code jobs.resolve}, {@code queue.get})
 *       enforce visibility themselves with {@link OperationContext#allowlist()} and must never reveal hidden
 *       items.</li>
 *   <li>{@code builds.trigger}: the trigger checks (job definition, parameter types/choices, matched rule's
 *       {@link AllowRule#parameterConstraints()} on effective values) before the POST; never retry the POST.</li>
 *   <li>Talk only to {@link OperationContext#endpoint()}'s origin; build paths with
 *       {@link JobName#toJenkinsPath()} / {@link BuildRef#pathSegment()} / {@link JenkinsEndpoint#uri(String)}.</li>
 *   <li>Scan every text/JSON upstream body with {@link OperationContext#leakDetector()}; on a hit throw
 *       {@link ErrorCode#UPSTREAM_ERROR}.</li>
 *   <li>Respect {@link OperationContext#deadline()} ({@link ErrorCode#TIMEOUT}) and
 *       {@link OperationContext#cancellation()}.</li>
 *   <li>Build JSON results only from explicitly listed fields (no pass-through of Jenkins JSON or headers).</li>
 *   <li>Throw only {@link GatewayException} with safe messages; never include the Jenkins URL or credentials.</li>
 * </ul>
 */
public interface OperationHandler {

    /** The {@link OperationDescriptor#id()} this handler implements. */
    String operationId();

    /**
     * Executes the operation. For {@link OperationResult.StreamResult} all checks that can fail with a JSON
     * error (not found, {@link ErrorCode#LIMIT_EXCEEDED} for a known oversize artifact, secret detected in a
     * log chunk, ...) must happen <b>before</b> returning; the body writer only transfers data.
     *
     * @throws GatewayException on any failure
     */
    OperationResult execute(OperationRequest request, OperationContext context);
}
