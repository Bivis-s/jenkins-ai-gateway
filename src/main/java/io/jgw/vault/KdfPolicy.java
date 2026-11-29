package io.jgw.vault;

import java.util.Objects;

/**
 * Argon2id parameters used for new vault headers ({@link #defaults}) and the inclusive bounds every stored
 * header must satisfy when read (decision E2). A file whose
 * parameters are outside the bounds is refused: too low would make brute force cheap, too high would let a
 * tampered file exhaust memory/CPU at unlock time.
 *
 * <p>Only {@link #PRODUCTION} is reachable from the Spring wiring; tests construct a cheap policy through the
 * package-private {@code VaultManager} constructor. Nothing configurable by the agent or by process
 * properties can lower the cost.
 */
record KdfPolicy(KdfParams defaults, KdfParams min, KdfParams max) {

    /** 64 MiB, 3 passes, 1 lane; bounds 19 MiB..1 GiB, 2..10 passes, 1..4 lanes. */
    static final KdfPolicy PRODUCTION = new KdfPolicy(
            new KdfParams(64 * 1024, 3, 1),
            new KdfParams(19 * 1024, 2, 1),
            new KdfParams(1024 * 1024, 10, 4));

    KdfPolicy {
        Objects.requireNonNull(defaults, "defaults");
        Objects.requireNonNull(min, "min");
        Objects.requireNonNull(max, "max");
        if (!accepts(defaults.memoryKiB(), defaults.iterations(), defaults.parallelism(), min, max)) {
            throw new IllegalArgumentException("default KDF parameters are outside the policy bounds");
        }
    }

    /** {@code true} if the (raw, possibly hostile) header values are within bounds. */
    boolean accepts(long memoryKiB, long iterations, long parallelism) {
        return accepts(memoryKiB, iterations, parallelism, min, max);
    }

    private static boolean accepts(long memoryKiB, long iterations, long parallelism, KdfParams min, KdfParams max) {
        return memoryKiB >= min.memoryKiB() && memoryKiB <= max.memoryKiB()
                && iterations >= min.iterations() && iterations <= max.iterations()
                && parallelism >= min.parallelism() && parallelism <= max.parallelism()
                && parallelism >= 1 && iterations >= 1
                && memoryKiB >= 8L * parallelism; // Argon2 minimum
    }
}
