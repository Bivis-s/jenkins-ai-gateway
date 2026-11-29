package io.jgw.web;

import io.jgw.core.VaultStateProvider;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /health}: the only route available without a token. Reports process and vault state
 * only, never configuration.
 */
@RestController
public class HealthController {

    private final VaultStateProvider vaultState;

    public HealthController(VaultStateProvider vaultState) {
        this.vaultState = vaultState;
    }

    @GetMapping(path = "/health", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, String> health() {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("status", "UP");
        body.put("vault", vaultState.state().wireName());
        return body;
    }
}
