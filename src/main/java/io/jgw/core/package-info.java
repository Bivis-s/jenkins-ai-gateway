/**
 * Contracts shared by all packages: the operation catalog (single source of truth for routes, validation, UI
 * toggles and agent help), the policy model (allowlist, limits, snapshot), value objects ({@link io.jgw.core.JobName},
 * {@link io.jgw.core.BuildRef}), errors, and the ports other packages implement or consume.
 *
 * <p><b>Boundary rules (enforced by {@code ArchitectureTest}):</b> plain Java only. {@code core} depends on no
 * other {@code io.jgw} package and on no Spring, servlet or Jackson classes. Everything here is immutable or
 * thread-safe unless stated otherwise.
 *
 * <p>Who implements which port:
 * <ul>
 *   <li>{@code vault}: {@link io.jgw.core.PolicyProvider}, {@link io.jgw.core.JenkinsEndpointProvider},
 *       {@link io.jgw.core.AgentTokenVerifier}, {@link io.jgw.core.AgentTokenStatus},
 *       {@link io.jgw.core.SecretLeakDetector},
 *       {@link io.jgw.core.JournalKeyProvider}, {@link io.jgw.core.VaultStateProvider}; it calls every
 *       {@link io.jgw.core.VaultLockListener}.</li>
 *   <li>{@code jenkins}: one {@link io.jgw.core.OperationHandler} per catalog operation, and
 *       {@link io.jgw.core.JenkinsPort} for the admin UI and the batch services.</li>
 *   <li>{@code history}: {@link io.jgw.core.JournalRecorder}.</li>
 *   <li>{@code web}: consumes all of them; owns request ids, deadlines, rate/concurrency limits (also offered to
 *       other work as {@link io.jgw.core.ConcurrencyGate}) and the in-flight {@link io.jgw.core.CancellationToken}
 *       registry.</li>
 * </ul>
 */
package io.jgw.core;
