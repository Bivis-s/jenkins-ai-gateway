/**
 * Batch launches: the separate store {@code <data>/batches.db} (batches, runs, templates, cart, job display
 * settings), its encryption of run parameter values, and the batch domain model.
 *
 * <p><b>Boundary rules (enforced by {@code ArchitectureTest}):</b> depends only on {@code io.jgw.core} (plus
 * libraries); never on {@code vault}, {@code jenkins}, {@code history} or {@code web}. The encryption key comes from
 * the vault through {@code core.BatchKeyProvider}.
 *
 * <p><b>Never a source of policy.</b> Nothing stored here grants the agent anything (AGENTS.md §2 invariant 3):
 * job names and templates are plain text that is checked against the vault's allowlist on every use; parameter
 * values are AES-GCM encrypted and bound to their batch, position and job, so an edited row fails authentication.
 * A damaged, foreign or newer file is never repaired or re-created: all batch features are switched off and the
 * file is left untouched (decision H10).
 */
package io.jgw.batch;
