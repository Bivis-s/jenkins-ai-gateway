package io.jgw.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.core.Allowlist;
import io.jgw.core.GatewaySettings;
import io.jgw.core.Limits;
import io.jgw.core.OperationCatalog;
import io.jgw.core.PolicySnapshot;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Operation ids are stored in the vault ({@code enabledOperations}). An id that is no longer in the catalog makes
 * the stored payload invalid, so the vault becomes BLOCKED and is never repaired automatically (AGENTS.md §1).
 * This test pins the ids: removing or renaming one needs a vault migration in the same change,
 * and adding one needs a deliberate update here (new operations start disabled).
 */
class OperationIdStabilityTest {

    static final List<String> PINNED_IDS = List.of("jobs.list", "jobs.get", "jobs.resolve", "builds.list", "builds.get",
            "builds.trigger", "builds.stop", "queue.get", "logs.get", "artifacts.list", "artifacts.download",
            "tests.get", "stages.list", "stages.log", "me.get", "me.journal", "batches.params", "batches.create",
            "batches.list", "batches.get", "batches.rerun", "batches.stop", "batches.download", "templates.list");

    @Test
    void operationIdsAreExactlyThePinnedOnes() {
        assertThat(OperationCatalog.ids())
                .as("Removing or renaming an operation id bricks every vault that has it enabled: add a vault "
                        + "migration first. Adding an id: update this list (the new operation must start disabled).")
                .containsExactlyInAnyOrderElementsOf(PINNED_IDS);
    }

    @Test
    void aStoredIdThatLeftTheCatalogMakesThePayloadInvalid() {
        VaultContents valid = new VaultContents(new PolicySnapshot(1, Set.of("jobs.list"), Allowlist.empty(),
                Limits.defaults()), null, List.of(), new byte[VaultCrypto.KEY_BYTES], new byte[VaultCrypto.KEY_BYTES],
                GatewaySettings.defaults());
        byte[] json = PayloadCodec.encode(valid);
        assertThat(PayloadCodec.decode(json).policy().enabledOperations()).containsExactly("jobs.list");

        // the same payload as written by a build whose catalog still had an id this build does not know
        byte[] renamed = new String(json, StandardCharsets.UTF_8).replace("\"jobs.list\"", "\"jobs.enumerate\"")
                .getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> PayloadCodec.decode(renamed)).isInstanceOf(RuntimeException.class);
    }
}
