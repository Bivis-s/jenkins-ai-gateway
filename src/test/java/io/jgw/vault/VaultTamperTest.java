package io.jgw.vault;

import static io.jgw.vault.VaultTestSupport.PASSWORD;
import static io.jgw.vault.VaultTestSupport.newManager;
import static io.jgw.vault.VaultTestSupport.setUp;
import static io.jgw.vault.VaultTestSupport.vaultBytes;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.vault.VaultTestSupport.MutableClock;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Damaged or hostile vault files: always refused, never repaired or re-created. */
class VaultTamperTest {

    // offsets in the version-1 header
    static final int VERSION_OFFSET = 8;
    static final int KDF_ALG_OFFSET = 10;
    static final int MEMORY_OFFSET = 11;
    static final int ITERATIONS_OFFSET = 15;
    static final int PARALLELISM_OFFSET = 19;

    @TempDir
    Path dir;

    final MutableClock clock = new MutableClock();
    byte[] original;

    @BeforeEach
    void createVault() throws IOException {
        VaultManager m = setUp(dir, clock);
        VaultAdminService admin = new VaultAdminService(m);
        admin.updateJenkinsConnection(PASSWORD.toCharArray(), 0, new JenkinsConnectionUpdate("https://ci.example.com", "bot",
                VaultTestSupport.JENKINS_TOKEN.toCharArray(), null, false));
        m.close();
        original = vaultBytes(dir);
    }

    /** Writes {@code bytes} as the vault file and asserts the vault refuses to unlock and leaves the file alone. */
    private void assertRefused(byte[] bytes) throws IOException {
        Files.write(dir.resolve("vault.bin"), bytes);
        VaultManager m = newManager(dir, clock);
        try {
            if (m.status() == VaultStatus.LOCKED) {
                assertThatThrownBy(() -> m.unlock(PASSWORD.toCharArray()))
                        .isInstanceOfAny(VaultAuthenticationException.class, VaultStateException.class);
            }
            assertThat(m.status()).isIn(VaultStatus.LOCKED, VaultStatus.BLOCKED);
            assertThat(m.state()).isEqualTo(io.jgw.core.VaultState.LOCKED);
            assertThatThrownBy(() -> m.setup("x".toCharArray(), PASSWORD.toCharArray(), true))
                    .isInstanceOf(VaultStateException.class);
            assertThat(m.journalKey()).isEmpty();
        } finally {
            m.close();
        }
        assertThat(vaultBytes(dir)).as("vault file must not be rewritten").isEqualTo(bytes);
        assertThat(dir.resolve("setup-code")).doesNotExist();
    }

    @Test
    void oversizedVaultFileIsBlockedAsMalformedWithoutBeingReadIntoMemory() throws IOException {
        // A sparse-ish huge file: the vault refuses it from the size alone (never allocates it).
        try (var ch = java.nio.channels.FileChannel.open(dir.resolve("vault.bin"),
                java.nio.file.StandardOpenOption.WRITE)) {
            ch.write(ByteBuffer.wrap(new byte[] {1}), (long) VaultFile.MAX_FILE_BYTES + 4096);
        }
        long size = Files.size(dir.resolve("vault.bin"));
        assertThat(size).isGreaterThan(VaultFile.MAX_FILE_BYTES);
        VaultManager m = newManager(dir, clock);
        try {
            assertThat(m.status()).isEqualTo(VaultStatus.BLOCKED);
            assertThat(m.blockReason()).contains(BlockReason.MALFORMED_FILE);
            assertThatThrownBy(() -> m.unlock(PASSWORD.toCharArray())).isInstanceOf(VaultStateException.class);
        } finally {
            m.close();
        }
        assertThat(Files.size(dir.resolve("vault.bin"))).isEqualTo(size);
    }

    @Test
    void vaultFileAtTheFormatLimitIsStillReadAndJudgedByItsContent() throws IOException {
        byte[] padded = Arrays.copyOf(original, VaultFile.MAX_FILE_BYTES); // trailing bytes: malformed, not "too large"
        assertRefused(padded);
    }

    @Test
    void sanity_untouchedFileUnlocks() throws IOException {
        VaultManager m = newManager(dir, clock);
        try {
            m.unlock(PASSWORD.toCharArray());
            assertThat(m.status()).isEqualTo(VaultStatus.UNLOCKED);
        } finally {
            m.close();
        }
    }

    @Test
    void everySingleBitFlipAnywhereInTheFileIsRefused() throws IOException {
        for (int i = 0; i < original.length; i++) {
            byte[] tampered = original.clone();
            tampered[i] ^= 0x01;
            assertRefused(tampered);
        }
    }

    @Test
    void payloadTamperingWithCorrectPasswordBlocksAsIntegrityFailure() throws IOException {
        byte[] tampered = original.clone();
        tampered[tampered.length - 1] ^= (byte) 0x80; // last byte of the GCM tag
        Files.write(dir.resolve("vault.bin"), tampered);
        VaultManager m = newManager(dir, clock);
        try {
            assertThat(m.status()).isEqualTo(VaultStatus.LOCKED);
            assertThatThrownBy(() -> m.unlock(PASSWORD.toCharArray()))
                    .isInstanceOfSatisfying(VaultStateException.class,
                            e -> assertThat(e.blockReason()).contains(BlockReason.INTEGRITY_FAILURE));
            assertThat(m.status()).isEqualTo(VaultStatus.BLOCKED);
            assertThatThrownBy(() -> m.unlock(PASSWORD.toCharArray())).isInstanceOf(VaultStateException.class);
        } finally {
            m.close();
        }
    }

    @Test
    void unknownFormatVersionBlocks() throws IOException {
        byte[] tampered = original.clone();
        tampered[VERSION_OFFSET + 1] = 2;
        assertBlockedAtStartup(tampered, BlockReason.UNSUPPORTED_FORMAT_VERSION);
    }

    @Test
    void badMagicTruncationTrailingDataAndUnknownKdfBlock() throws IOException {
        byte[] magic = original.clone();
        magic[0] = 'X';
        assertBlockedAtStartup(magic, BlockReason.MALFORMED_FILE);
        assertBlockedAtStartup(Arrays.copyOf(original, original.length - 1), BlockReason.MALFORMED_FILE);
        assertBlockedAtStartup(Arrays.copyOf(original, original.length + 1), BlockReason.MALFORMED_FILE);
        assertBlockedAtStartup(Arrays.copyOf(original, 20), BlockReason.MALFORMED_FILE);
        assertBlockedAtStartup(new byte[0], BlockReason.MALFORMED_FILE);
        byte[] alg = original.clone();
        alg[KDF_ALG_OFFSET] = 2;
        assertBlockedAtStartup(alg, BlockReason.MALFORMED_FILE);
    }

    @ParameterizedTest(name = "memory={0} iterations={1} parallelism={2}")
    @CsvSource({
            "16, 1, 1",          // memory below min (32)
            "8192, 1, 1",        // memory above max (4096)
            "-1, 1, 1",          // u32 0xFFFFFFFF
            "64, 0, 1",          // iterations below min
            "64, 5, 1",          // iterations above max
            "64, 1, 0",          // parallelism below min
            "64, 1, 3",          // parallelism above max
    })
    void kdfParamsOutOfBoundsAreRejected(int memory, int iterations, int parallelism) throws IOException {
        byte[] tampered = original.clone();
        ByteBuffer.wrap(tampered).putInt(MEMORY_OFFSET, memory).putInt(ITERATIONS_OFFSET, iterations)
                .put(PARALLELISM_OFFSET, (byte) parallelism);
        assertBlockedAtStartup(tampered, BlockReason.KDF_PARAMS_OUT_OF_BOUNDS);
    }

    @Test
    void inBoundsButModifiedKdfParamsLookLikeWrongPasswordAndNeverUnlock() throws IOException {
        byte[] tampered = original.clone();
        ByteBuffer.wrap(tampered).putInt(MEMORY_OFFSET, 128).putInt(ITERATIONS_OFFSET, 2);
        assertRefused(tampered);
    }

    @Test
    void productionKdfBoundsRejectWeakAndHugeParameters() {
        KdfPolicy p = KdfPolicy.PRODUCTION;
        KdfParams d = p.defaults();
        assertThat(p.accepts(d.memoryKiB(), d.iterations(), d.parallelism())).isTrue();
        assertThat(d.memoryKiB()).isEqualTo(64 * 1024);
        assertThat(p.accepts(1024, 3, 1)).isFalse();
        assertThat(p.accepts(19 * 1024 - 1, 3, 1)).isFalse();
        assertThat(p.accepts(19 * 1024, 2, 1)).isTrue();
        assertThat(p.accepts(1024 * 1024, 10, 4)).isTrue();
        assertThat(p.accepts(1024 * 1024 + 1, 3, 1)).isFalse();
        assertThat(p.accepts(64 * 1024, 1, 1)).isFalse();
        assertThat(p.accepts(64 * 1024, 11, 1)).isFalse();
        assertThat(p.accepts(64 * 1024, 3, 5)).isFalse();
        assertThat(p.accepts(64 * 1024, 3, 0)).isFalse();
        assertThat(p.accepts(4L * 1024 * 1024 * 1024, 3, 1)).isFalse();
    }

    private void assertBlockedAtStartup(byte[] bytes, BlockReason reason) throws IOException {
        Files.write(dir.resolve("vault.bin"), bytes);
        VaultManager m = newManager(dir, clock);
        try {
            assertThat(m.status()).isEqualTo(VaultStatus.BLOCKED);
            assertThat(m.blockReason()).contains(reason);
            assertThatThrownBy(() -> m.unlock(PASSWORD.toCharArray())).isInstanceOf(VaultStateException.class);
            assertThatThrownBy(() -> m.setup("x".toCharArray(), PASSWORD.toCharArray(), true))
                    .isInstanceOf(VaultStateException.class);
        } finally {
            m.close();
        }
        assertThat(vaultBytes(dir)).isEqualTo(bytes);
    }
}
