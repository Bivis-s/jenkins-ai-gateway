package io.jgw.batch;

import static io.jgw.batch.BatchTestSupport.T0;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.core.ParamDefinition;
import io.jgw.core.ParamKind;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

/** {@link BatchStatus#derive}, the run state machine and the authenticated encryption of run data. */
class BatchStatusAndCryptoTest {

    private static BatchRecord batch(boolean started, boolean stopRequested) {
        return new BatchRecord(1, "b", "ui", null, BatchStatus.RUNNING, T0, started ? T0 : null, null,
                stopRequested ? T0 : null, null, null, null, null, null);
    }

    // ------------------------------------------------------------------ batch status

    @Test
    void deriveFollowsTheDocumentedOrder() {
        BatchRecord launched = batch(true, false);
        assertThat(BatchStatus.derive(batch(false, false), List.of(RunStatus.SUCCESS))).isEqualTo(BatchStatus.DRAFT);
        assertThat(BatchStatus.derive(batch(true, true), List.of(RunStatus.RUNNING))).isEqualTo(BatchStatus.ABORTED);
        assertThat(BatchStatus.derive(batch(true, true), List.of(RunStatus.SUCCESS))).isEqualTo(BatchStatus.ABORTED);
        for (RunStatus active : List.of(RunStatus.PENDING, RunStatus.QUEUED, RunStatus.RUNNING)) {
            assertThat(BatchStatus.derive(launched, List.of(RunStatus.SUCCESS, active, RunStatus.FAILURE)))
                    .isEqualTo(BatchStatus.RUNNING);
        }
        assertThat(BatchStatus.derive(launched, List.of(RunStatus.SUCCESS, RunStatus.SUCCESS)))
                .isEqualTo(BatchStatus.SUCCESS);
        assertThat(BatchStatus.derive(launched, List.of(RunStatus.SUCCESS, RunStatus.UNSTABLE)))
                .isEqualTo(BatchStatus.PARTIAL);
        assertThat(BatchStatus.derive(launched, List.of(RunStatus.SUCCESS, RunStatus.CANCELLED)))
                .isEqualTo(BatchStatus.PARTIAL);
        assertThat(BatchStatus.derive(launched, List.of(RunStatus.UNSTABLE, RunStatus.SKIPPED, RunStatus.UNKNOWN)))
                .isEqualTo(BatchStatus.FAILED);
        assertThat(BatchStatus.derive(launched, List.of())).isEqualTo(BatchStatus.FAILED);
    }

    @Test
    void everyTerminalCombinationOfTwoRunsHasADefinedStatus() {
        BatchRecord launched = batch(true, false);
        for (RunStatus a : RunStatus.values()) {
            for (RunStatus b : RunStatus.values()) {
                BatchStatus s = BatchStatus.derive(launched, List.of(a, b));
                if (!a.terminal() || !b.terminal()) {
                    assertThat(s).isEqualTo(BatchStatus.RUNNING);
                } else if (a == RunStatus.SUCCESS && b == RunStatus.SUCCESS) {
                    assertThat(s).isEqualTo(BatchStatus.SUCCESS);
                } else if (a == RunStatus.SUCCESS || b == RunStatus.SUCCESS) {
                    assertThat(s).isEqualTo(BatchStatus.PARTIAL);
                } else {
                    assertThat(s).as(a + "," + b).isEqualTo(BatchStatus.FAILED);
                }
            }
        }
    }

    // ------------------------------------------------------------------ run state machine

    @Test
    void runTransitionsAreExactlyTheDocumentedOnes() {
        Set<RunStatus> results = EnumSet.of(RunStatus.SUCCESS, RunStatus.UNSTABLE, RunStatus.FAILURE,
                RunStatus.ABORTED, RunStatus.NOT_BUILT);
        Map<RunStatus, Set<RunStatus>> allowed = Map.of(
                RunStatus.PENDING, EnumSet.of(RunStatus.CANCELLED, RunStatus.SKIPPED, RunStatus.ERROR, RunStatus.QUEUED,
                        RunStatus.UNKNOWN),
                RunStatus.QUEUED, union(results, EnumSet.of(RunStatus.RUNNING, RunStatus.CANCELLED, RunStatus.UNKNOWN,
                        RunStatus.ERROR)),
                RunStatus.RUNNING, union(results, EnumSet.of(RunStatus.UNKNOWN)));
        for (RunStatus from : RunStatus.values()) {
            for (RunStatus to : RunStatus.values()) {
                boolean expected = from == to || allowed.getOrDefault(from, Set.of()).contains(to);
                assertThat(from.canBecome(to)).as(from + " -> " + to).isEqualTo(expected);
            }
            assertThat(from.terminal()).isEqualTo(!allowed.containsKey(from));
            assertThat(from.isBuildResult()).isEqualTo(results.contains(from));
        }
    }

    private static Set<RunStatus> union(Set<RunStatus> a, Set<RunStatus> b) {
        Set<RunStatus> s = EnumSet.copyOf(a);
        s.addAll(b);
        return s;
    }

    @Test
    void rerunKindLabels() {
        for (RerunKind k : RerunKind.values()) {
            assertThat(RerunKind.ofLabel(k.label())).isEqualTo(k);
            assertThat(k.label()).isEqualTo(k.label().toLowerCase(java.util.Locale.ROOT));
        }
        assertThatThrownBy(() -> RerunKind.ofLabel("bogus")).isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------ encryption

    private static final SecretKey KEY = BatchTestSupport.testKey(1);
    private static final byte[] ID = new byte[BatchDatabase.BATCH_ID_BYTES];
    private static final byte[] OTHER_ID = java.util.Arrays.copyOf(new byte[] {1}, BatchDatabase.BATCH_ID_BYTES);

    @Test
    void ciphertextIsBoundToKindBatchBatchIdPositionAndJob() throws GeneralSecurityException {
        byte[] plain = "{\"A\":\"1\"}".getBytes(StandardCharsets.UTF_8);
        byte[] blob = BatchCrypto.encrypt(KEY, BatchCrypto.Kind.VALUES, 5, ID, 2, "team/app", plain);
        assertThat(blob[0]).isEqualTo((byte) 1);
        assertThat(BatchCrypto.decrypt(KEY, BatchCrypto.Kind.VALUES, 5, ID, 2, "team/app", blob)).isEqualTo(plain);
        assertThat(BatchCrypto.encrypt(KEY, BatchCrypto.Kind.VALUES, 5, ID, 2, "team/app", plain))
                .as("a fresh nonce per blob").isNotEqualTo(blob);

        assertThatThrownBy(() -> BatchCrypto.decrypt(KEY, BatchCrypto.Kind.DEFINITIONS, 5, ID, 2, "team/app", blob))
                .isInstanceOf(GeneralSecurityException.class);
        assertThatThrownBy(() -> BatchCrypto.decrypt(KEY, BatchCrypto.Kind.VALUES, 6, ID, 2, "team/app", blob))
                .isInstanceOf(GeneralSecurityException.class);
        assertThatThrownBy(() -> BatchCrypto.decrypt(KEY, BatchCrypto.Kind.VALUES, 5, OTHER_ID, 2, "team/app", blob))
                .as("an earlier batch with the same number").isInstanceOf(GeneralSecurityException.class);
        assertThatThrownBy(() -> BatchCrypto.decrypt(KEY, BatchCrypto.Kind.VALUES, 5, ID, 3, "team/app", blob))
                .isInstanceOf(GeneralSecurityException.class);
        assertThatThrownBy(() -> BatchCrypto.decrypt(KEY, BatchCrypto.Kind.VALUES, 5, ID, 2, "team/ap", blob))
                .isInstanceOf(GeneralSecurityException.class);
        assertThatThrownBy(() -> BatchCrypto.decrypt(BatchTestSupport.testKey(2), BatchCrypto.Kind.VALUES, 5, ID, 2,
                "team/app", blob)).isInstanceOf(GeneralSecurityException.class);

        byte[] flipped = blob.clone();
        flipped[flipped.length - 1] ^= 1;
        assertThatThrownBy(() -> BatchCrypto.decrypt(KEY, BatchCrypto.Kind.VALUES, 5, ID, 2, "team/app", flipped))
                .isInstanceOf(GeneralSecurityException.class);
        byte[] version = blob.clone();
        version[0] = 2;
        assertThatThrownBy(() -> BatchCrypto.decrypt(KEY, BatchCrypto.Kind.VALUES, 5, ID, 2, "team/app", version))
                .isInstanceOf(GeneralSecurityException.class);
        for (byte[] bad : List.of(new byte[0], new byte[28], java.util.Arrays.copyOf(blob, 20))) {
            assertThatThrownBy(() -> BatchCrypto.decrypt(KEY, BatchCrypto.Kind.VALUES, 5, ID, 2, "team/app", bad))
                    .isInstanceOf(GeneralSecurityException.class);
        }
        assertThatThrownBy(() -> BatchCrypto.decrypt(KEY, BatchCrypto.Kind.VALUES, 5, ID, 2, "team/app", null))
                .isInstanceOf(GeneralSecurityException.class);
    }

    @Test
    void theAadIsUnambiguous() {
        byte[] a = BatchCrypto.aad(BatchCrypto.Kind.VALUES, 1, ID, 2, "team/app");
        assertThat(new String(a, 0, 16, StandardCharsets.UTF_8)).isEqualTo("jgw/batch-run/v2");
        assertThat(a).isNotEqualTo(BatchCrypto.aad(BatchCrypto.Kind.VALUES, 1, OTHER_ID, 2, "team/app"));
        assertThat(a).isNotEqualTo(BatchCrypto.aad(BatchCrypto.Kind.VALUES, 1, ID, 2, "team/app/"));
        assertThat(a).isNotEqualTo(BatchCrypto.aad(BatchCrypto.Kind.VALUES, 2, ID, 1, "team/app"));
        assertThat(a).isNotEqualTo(BatchCrypto.aad(BatchCrypto.Kind.DEFINITIONS, 1, ID, 2, "team/app"));
    }

    @Test
    void rowSealsAreBoundToPurposeContentAndKey() throws Exception {
        byte[] content = "row".getBytes(StandardCharsets.UTF_8);
        byte[] seal = BatchCrypto.seal(KEY, BatchCrypto.HEADER_PURPOSE, content);
        assertThat(BatchCrypto.verifySeal(KEY, BatchCrypto.HEADER_PURPOSE, content, seal)).isTrue();
        assertThat(BatchCrypto.verifySeal(KEY, BatchCrypto.RUN_STATE_PURPOSE, content, seal)).isFalse();
        assertThat(BatchCrypto.verifySeal(KEY, BatchCrypto.HEADER_PURPOSE, "rox".getBytes(StandardCharsets.UTF_8), seal))
                .isFalse();
        assertThat(BatchCrypto.verifySeal(BatchTestSupport.testKey(2), BatchCrypto.HEADER_PURPOSE, content, seal))
                .isFalse();
        byte[] flipped = seal.clone();
        flipped[flipped.length - 1] ^= 1;
        for (byte[] bad : java.util.Arrays.asList(flipped, new byte[0], null,
                BatchCrypto.encrypt(KEY, BatchCrypto.Kind.VALUES, 1, ID, 1, "a", content))) {
            assertThat(BatchCrypto.verifySeal(KEY, BatchCrypto.HEADER_PURPOSE, content, bad)).isFalse();
        }
        assertThat(BatchCrypto.verifySeal(null, BatchCrypto.HEADER_PURPOSE, content, seal)).isFalse();

        // a stored value with another type is other content: 5 (integer) is not '5' (text) or 5.0 (real)
        java.util.List<byte[]> encoded = new java.util.ArrayList<>();
        for (Object v : java.util.Arrays.asList(5, 5L, "5", 5.0d, new byte[] {5}, null)) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            try (java.io.DataOutputStream out = new java.io.DataOutputStream(bos)) {
                BatchCrypto.column(out, v);
            }
            encoded.add(bos.toByteArray());
        }
        assertThat(encoded.get(0)).as("an integer is an integer, whatever its Java type").isEqualTo(encoded.get(1));
        for (int i = 1; i < encoded.size(); i++) {
            for (int j = i + 1; j < encoded.size(); j++) {
                assertThat(encoded.get(i)).isNotEqualTo(encoded.get(j));
            }
        }
        assertThatThrownBy(() -> BatchCrypto.column(new java.io.DataOutputStream(new java.io.ByteArrayOutputStream()),
                new Object())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void onlyA256BitAesKeyIsAccepted() {
        byte[] plain = "{}".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> BatchCrypto.encrypt(new SecretKeySpec(new byte[16], "AES"), BatchCrypto.Kind.VALUES,
                1, ID, 1, "a", plain)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> BatchCrypto.encrypt(new SecretKeySpec(new byte[32], "HmacSHA256"),
                BatchCrypto.Kind.VALUES, 1, ID, 1, "a", plain)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> BatchCrypto.encrypt(null, BatchCrypto.Kind.VALUES, 1, ID, 1, "a", plain))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void valuesAndDefinitionsDocumentsAreStrict() {
        Map<String, String> v = BatchCrypto.decodeValues(BatchCrypto.encodeValues(Map.of("B", "2", "A", "")));
        assertThat(v).containsExactly(Map.entry("A", ""), Map.entry("B", "2"));
        for (String bad : List.of("[]", "\"x\"", "{\"A\":1}", "{\"A\":null}", "{\"\":\"x\"}", "{\"A\":{}}")) {
            assertThatThrownBy(() -> BatchCrypto.decodeValues(bad.getBytes(StandardCharsets.UTF_8)))
                    .as(bad).isInstanceOf(RuntimeException.class);
        }

        List<ParamDefinition> defs = List.of(
                new ParamDefinition("ENV", ParamKind.CHOICE, "dev", List.of("dev", "prod"), "Target"),
                new ParamDefinition("FLAG", ParamKind.BOOLEAN, "false", null, null));
        assertThat(BatchCrypto.decodeDefinitions(BatchCrypto.encodeDefinitions(defs))).isEqualTo(defs);
        for (String bad : List.of("{}", "[{\"name\":\"A\",\"type\":\"string\",\"extra\":1}]",
                "[{\"name\":\"A\",\"type\":\"bogus\"}]",
                "[{\"name\":\"A\",\"type\":\"string\"},{\"name\":\"A\",\"type\":\"string\"}]")) {
            assertThatThrownBy(() -> BatchCrypto.decodeDefinitions(bad.getBytes(StandardCharsets.UTF_8)))
                    .as(bad).isInstanceOf(RuntimeException.class);
        }
    }

    @Test
    void textIsCleanedOfControlAndFormatCharacters() {
        assertThat(BatchText.clean("a\u0000b‮c d\né", 100)).isEqualTo("abcdé");
        assertThat(BatchText.clean("x".repeat(10), 4)).isEqualTo("xxxx");
        assertThat(BatchText.clean(null, 4)).isNull();
        assertThat(BatchText.clean("a\uD800b", 10)).isEqualTo("ab");
    }
}
