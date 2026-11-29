package io.jgw.vault;

import io.jgw.core.VaultLockListener;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Shared helpers: cheap Argon2 policy (test-only hook), mutable clock, recording listener. */
final class VaultTestSupport {

    /** Cheap Argon2id for tests: 64 KiB, t=1, p=1; bounds 32..4096 KiB, t 1..4, p 1..2. */
    static final KdfPolicy TEST_KDF = new KdfPolicy(new KdfParams(64, 1, 1), new KdfParams(32, 1, 1),
            new KdfParams(4096, 4, 2));

    static final String PASSWORD = "correct horse battery";
    static final String OTHER_PASSWORD = "another long password";
    static final String JENKINS_TOKEN = "11aa22bb33cc44dd55ee66ff77Jenkins";

    private VaultTestSupport() {
    }

    static final class MutableClock extends Clock {
        private volatile Instant now = Instant.parse("2026-11-17T10:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }
    }

    static final class RecordingListener implements VaultLockListener {
        final List<String> events = new CopyOnWriteArrayList<>();
        volatile Runnable onLockProbe;

        @Override
        public void onLock() {
            events.add("lock");
            if (onLockProbe != null) {
                onLockProbe.run();
            }
        }

        @Override
        public void onUnlock() {
            events.add("unlock");
        }
    }

    static VaultManager newManager(Path dir, MutableClock clock, VaultLockListener... listeners) {
        List<VaultLockListener> ls = new ArrayList<>(List.of(listeners));
        return new VaultManager(dir, TEST_KDF, clock, () -> ls);
    }

    static char[] readSetupCode(Path dir) throws IOException {
        return Files.readString(dir.resolve(DataDirectory.SETUP_CODE_FILE), StandardCharsets.US_ASCII).strip().toCharArray();
    }

    /** Creates, sets up and returns an unlocked manager. */
    static VaultManager setUp(Path dir, MutableClock clock, VaultLockListener... listeners) throws IOException {
        VaultManager m = newManager(dir, clock, listeners);
        m.setup(readSetupCode(dir), PASSWORD.toCharArray(), true);
        return m;
    }

    static byte[] vaultBytes(Path dir) throws IOException {
        return Files.readAllBytes(dir.resolve(DataDirectory.VAULT_FILE));
    }

    static boolean contains(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    static boolean containsText(byte[] haystack, String text) {
        return contains(haystack, text.getBytes(StandardCharsets.UTF_8))
                || contains(haystack, text.getBytes(StandardCharsets.UTF_16LE))
                || contains(haystack, text.getBytes(StandardCharsets.UTF_16BE))
                || contains(haystack, java.util.Base64.getEncoder().encode(text.getBytes(StandardCharsets.UTF_8)));
    }
}
