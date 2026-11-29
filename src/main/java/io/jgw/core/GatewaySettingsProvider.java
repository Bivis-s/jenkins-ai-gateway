package io.jgw.core;

import java.util.Optional;

/** Port: the current {@link GatewaySettings} from the vault; empty while the vault is locked or uninitialized. */
public interface GatewaySettingsProvider {

    Optional<GatewaySettings> current();
}
