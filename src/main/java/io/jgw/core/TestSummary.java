package io.jgw.core;

/** Test result counts of a build (Jenkins {@code totalCount}, {@code failCount}, {@code skipCount}). */
public record TestSummary(int total, int failed, int skipped) {

    public TestSummary {
        if (total < 0 || failed < 0 || skipped < 0) {
            throw new IllegalArgumentException("test counts must not be negative");
        }
    }
}
