/**
 * Encrypted vault (AES-256-GCM, Argon2id via Bouncy Castle) and the lock lifecycle.
 *
 * <p><b>Boundary rules (enforced by {@code ArchitectureTest}):</b> depends only on {@code io.jgw.core} (plus
 * JDK, Spring and Bouncy Castle); never on {@code jenkins}, {@code history} or {@code web}. Implements the
 * {@code core} ports {@code PolicyProvider}, {@code JenkinsEndpointProvider}, {@code AgentTokenVerifier},
 * {@code SecretLeakDetector}, {@code JournalKeyProvider}, {@code VaultStateProvider}, and notifies every
 * {@code VaultLockListener} bean on lock/unlock. The vault is the only source of policy: nothing read from
 * SQLite or configuration files may widen rights.
 */
package io.jgw.vault;
