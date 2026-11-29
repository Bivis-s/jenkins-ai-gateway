package io.jgw.vault;

/**
 * Argon2id cost parameters as stored in the vault file header.
 *
 * @param memoryKiB   memory cost in KiB
 * @param iterations  time cost (passes)
 * @param parallelism lanes
 */
record KdfParams(int memoryKiB, int iterations, int parallelism) {
}
