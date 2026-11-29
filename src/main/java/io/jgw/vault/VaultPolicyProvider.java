package io.jgw.vault;

import io.jgw.core.PolicyProvider;
import io.jgw.core.PolicySnapshot;
import org.springframework.stereotype.Component;

/**
 * {@link PolicyProvider} backed by the vault: always the latest committed snapshot; VAULT_LOCKED when locked,
 * blocked or uninitialized. (A separate bean because {@code PolicyProvider.current()} and
 * {@code JenkinsEndpointProvider.current()} cannot share one class.)
 */
@Component
public class VaultPolicyProvider implements PolicyProvider {

    private final VaultManager vault;

    public VaultPolicyProvider(VaultManager vault) {
        this.vault = vault;
    }

    @Override
    public PolicySnapshot current() {
        return vault.policy();
    }
}
