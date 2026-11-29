package io.jgw.core;

import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/**
 * Reference to a build of a job: either a positive build number or one of the Jenkins permalink aliases
 * listed in {@link Alias}. Exactly one of {@link #number()} / {@link #alias()} is present.
 *
 * <p>Accepted textual forms ({@link #parse(String)}): a decimal number {@code 1..2147483647} without sign,
 * leading zeros, whitespace or exponent; or an alias name, case-sensitive ({@code lastBuild}, not
 * {@code lastbuild}). Anything else is {@link ErrorCode#INVALID_ARGUMENT}.
 */
public final class BuildRef {

    /** Jenkins permalinks accepted as build aliases. */
    public enum Alias {
        lastBuild, lastCompletedBuild, lastSuccessfulBuild, lastFailedBuild, lastStableBuild, lastUnsuccessfulBuild;

        /** Alias by its exact (case-sensitive) name. */
        public static Optional<Alias> byName(String name) {
            return Arrays.stream(values()).filter(a -> a.name().equals(name)).findFirst();
        }
    }

    private final int number;     // > 0 when numeric, 0 when alias
    private final Alias alias;     // null when numeric

    private BuildRef(int number, Alias alias) {
        this.number = number;
        this.alias = alias;
    }

    /** A numeric reference. */
    public static BuildRef ofNumber(long number) {
        return ofNumberForField(number, "build");
    }

    /** A numeric reference; errors are reported against {@code field}. */
    public static BuildRef ofNumberForField(long number, String field) {
        if (number < 1 || number > Integer.MAX_VALUE) {
            throw GatewayException.invalidArgument(field, "Build number must be between 1 and " + Integer.MAX_VALUE + ".");
        }
        return new BuildRef((int) number, null);
    }

    /** An alias reference. */
    public static BuildRef ofAlias(Alias alias) {
        return new BuildRef(0, Objects.requireNonNull(alias, "alias"));
    }

    /** Parses with error field {@code "build"}. */
    public static BuildRef parse(String raw) {
        return parse(raw, "build");
    }

    /**
     * Parses a build number or alias.
     *
     * @throws GatewayException {@link ErrorCode#INVALID_ARGUMENT} with the given field
     */
    public static BuildRef parse(String raw, String field) {
        if (raw == null || raw.isEmpty()) {
            throw GatewayException.invalidArgument(field, "Build must be a number or an alias such as lastBuild.");
        }
        Optional<Alias> alias = Alias.byName(raw);
        if (alias.isPresent()) {
            return ofAlias(alias.get());
        }
        if (raw.length() > 10 || raw.charAt(0) == '0') {
            throw invalid(field);
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < '0' || c > '9') {
                throw invalid(field);
            }
        }
        long n = Long.parseLong(raw);
        if (n > Integer.MAX_VALUE) {
            throw invalid(field);
        }
        return new BuildRef((int) n, null);
    }

    private static GatewayException invalid(String field) {
        return GatewayException.invalidArgument(field, "Build must be a positive number or one of: "
                + String.join(", ", Arrays.stream(Alias.values()).map(Enum::name).toList()) + ".");
    }

    public boolean isNumber() {
        return alias == null;
    }

    public boolean isAlias() {
        return alias != null;
    }

    /** The build number, if this is a numeric reference. */
    public Optional<Integer> number() {
        return alias == null ? Optional.of(number) : Optional.empty();
    }

    /** The alias, if this is an alias reference. */
    public Optional<Alias> alias() {
        return Optional.ofNullable(alias);
    }

    /**
     * The URL path segment for Jenkins ({@code 42} or {@code lastBuild}). Contains only {@code [0-9A-Za-z]}
     * and therefore needs no encoding.
     */
    public String pathSegment() {
        return alias == null ? Integer.toString(number) : alias.name();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof BuildRef other && number == other.number && alias == other.alias;
    }

    @Override
    public int hashCode() {
        return Objects.hash(number, alias);
    }

    /** Same as {@link #pathSegment()}. */
    @Override
    public String toString() {
        return pathSegment();
    }
}
