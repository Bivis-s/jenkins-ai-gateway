package io.jgw.core;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Schema of one operation parameter. Part of the single operation catalog (AGENTS.md §3): routes, validation,
 * UI and agent help are all derived from these specs.
 *
 * @param name          wire name (query parameter or JSON field), case-sensitive
 * @param type          wire type, see {@link ParamType}
 * @param required      the parameter must be present (an empty query value counts as absent)
 * @param defaultValue  value used when absent, already in the Java type of {@link ParamType}
 *                      ({@code Long}, {@code Boolean}, {@code String}, {@link BuildRef}, {@code Map});
 *                      {@code null} = no default (the parameter is simply absent)
 * @param min           inclusive lower bound for {@link ParamType#INT}, or {@code null}
 * @param max           inclusive upper bound for {@link ParamType#INT}, or {@code null}
 * @param maxLength     maximum length in chars for STRING/JOB, or max entries for OBJECT; {@code null} = type default
 * @param allowedValues closed set of accepted values for STRING (case-sensitive); empty = any
 * @param pattern       regular expression a STRING value must fully match, or {@code null}
 * @param description   one or two English sentences for the agent help, including clamping/limit notes
 * @param repeatable    {@code 0} for a parameter given at most once; otherwise the maximum number of times a GET
 *                      query may repeat it (STRING, INT and JOB only); the values are read with
 *                      {@link ValidatedParams#list(String)}
 */
public record ParamSpec(String name, ParamType type, boolean required, Object defaultValue, Long min, Long max,
                        Integer maxLength, List<String> allowedValues, String pattern, String description,
                        int repeatable) {

    /** A parameter that may be given at most once. */
    public ParamSpec(String name, ParamType type, boolean required, Object defaultValue, Long min, Long max,
                     Integer maxLength, List<String> allowedValues, String pattern, String description) {
        this(name, type, required, defaultValue, min, max, maxLength, allowedValues, pattern, description, 0);
    }

    public ParamSpec {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(description, "description");
        allowedValues = allowedValues == null ? List.of() : List.copyOf(allowedValues);
        if (repeatable < 0) {
            throw new IllegalArgumentException(name + ": repeatable must not be negative");
        }
        if (repeatable > 0 && type != ParamType.STRING && type != ParamType.INT && type != ParamType.JOB) {
            throw new IllegalArgumentException(name + ": only STRING, INT and JOB parameters can be repeatable");
        }
        if (repeatable > 0 && defaultValue != null) {
            throw new IllegalArgumentException(name + ": a repeatable parameter cannot have a default");
        }
        if (required && defaultValue != null) {
            throw new IllegalArgumentException(name + ": a required parameter cannot have a default");
        }
        if ((min != null || max != null) && type != ParamType.INT) {
            throw new IllegalArgumentException(name + ": min/max only apply to INT");
        }
        if ((!allowedValues.isEmpty() || pattern != null) && type != ParamType.STRING) {
            throw new IllegalArgumentException(name + ": allowedValues/pattern only apply to STRING");
        }
        if (pattern != null) {
            Pattern.compile(pattern);
        }
        if (defaultValue != null) {
            Class<?> expected = switch (type) {
                case STRING -> String.class;
                case INT -> Long.class;
                case BOOL -> Boolean.class;
                case OBJECT -> Map.class;
                case JOB -> JobName.class;
                case BUILD -> BuildRef.class;
                case RUN_LIST -> List.class;
            };
            if (!expected.isInstance(defaultValue)) {
                throw new IllegalArgumentException(name + ": default must be a " + expected.getSimpleName());
            }
        }
    }

    /** Starts a builder for an optional parameter. */
    public static Builder builder(String name, ParamType type) {
        return new Builder(name, type);
    }

    /** Default value rendered for the help ({@code "-"} when there is none). */
    public String defaultText() {
        if (defaultValue == null) {
            return "-";
        }
        if (defaultValue instanceof Map<?, ?> m) {
            return m.isEmpty() ? "{}" : m.toString();
        }
        return defaultValue.toString();
    }

    /** Human-readable bounds for the help, e.g. {@code 0..90}, {@code max 200 chars}, {@code one of: a, b}; empty if none. */
    public String boundsText() {
        StringBuilder sb = new StringBuilder();
        if (min != null || max != null) {
            sb.append(min == null ? "" : min).append("..").append(max == null ? "" : max);
        }
        if (maxLength != null) {
            if (!sb.isEmpty()) {
                sb.append(", ");
            }
            sb.append(switch (type) {
                case OBJECT -> "max " + maxLength + " entries";
                case RUN_LIST -> "max " + maxLength + " runs";
                default -> "max " + maxLength + " chars";
            });
        }
        if (!allowedValues.isEmpty()) {
            if (!sb.isEmpty()) {
                sb.append(", ");
            }
            sb.append("one of: ").append(String.join(", ", allowedValues));
        }
        if (repeatable > 0) {
            if (!sb.isEmpty()) {
                sb.append(", ");
            }
            sb.append("repeatable, max ").append(repeatable);
        }
        return sb.toString();
    }

    /** Fluent builder used by {@link OperationCatalog}. */
    public static final class Builder {
        private final String name;
        private final ParamType type;
        private boolean required;
        private Object defaultValue;
        private Long min;
        private Long max;
        private Integer maxLength;
        private List<String> allowedValues = List.of();
        private String pattern;
        private String description;
        private int repeatable;

        private Builder(String name, ParamType type) {
            this.name = name;
            this.type = type;
        }

        public Builder required() {
            this.required = true;
            return this;
        }

        public Builder defaultValue(Object value) {
            this.defaultValue = value instanceof Integer i ? Long.valueOf(i) : value;
            return this;
        }

        public Builder range(long min, long max) {
            this.min = min;
            this.max = max;
            return this;
        }

        public Builder maxLength(int maxLength) {
            this.maxLength = maxLength;
            return this;
        }

        public Builder allowedValues(String... values) {
            this.allowedValues = List.of(values);
            return this;
        }

        public Builder pattern(String regex) {
            this.pattern = regex;
            return this;
        }

        public Builder description(String description) {
            this.description = description;
            return this;
        }

        /** Allows a GET query to repeat the parameter up to {@code max} times. */
        public Builder repeatable(int max) {
            if (max < 1) {
                throw new IllegalArgumentException(name + ": repeatable max must be at least 1");
            }
            this.repeatable = max;
            return this;
        }

        public ParamSpec build() {
            return new ParamSpec(name, type, required, defaultValue, min, max, maxLength, allowedValues, pattern,
                    description, repeatable);
        }
    }
}
