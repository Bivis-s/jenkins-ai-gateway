package io.jgw.vault;

import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.JenkinsEndpointProvider;
import org.springframework.stereotype.Component;

/**
 * {@link JenkinsEndpointProvider} backed by the vault. The only way the Jenkins API token leaves the vault
 * (inside the {@link JenkinsEndpoint}, which is destroyed when the vault locks).
 */
@Component
public class VaultJenkinsEndpointProvider implements JenkinsEndpointProvider {

    private final VaultManager vault;

    public VaultJenkinsEndpointProvider(VaultManager vault) {
        this.vault = vault;
    }

    @Override
    public JenkinsEndpoint current() {
        return vault.endpoint();
    }
}
