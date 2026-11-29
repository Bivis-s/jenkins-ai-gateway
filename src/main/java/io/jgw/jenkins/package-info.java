/**
 * Jenkins client ({@code java.net.http.HttpClient}, no third-party Jenkins libraries) and the implementations
 * of the catalog operations ({@code core.OperationHandler}, one bean per operation id), under AGENTS.md §2 invariants 5-10.
 *
 * <p><b>Boundary rules (enforced by {@code ArchitectureTest}):</b> depends on {@code io.jgw.core} only; never on
 * {@code vault}, {@code history} or {@code web}. Everything it needs (endpoint, allowlist, limits, matched rule,
 * leak detector, deadline, cancellation) arrives in {@code core.OperationContext}.
 */
package io.jgw.jenkins;
