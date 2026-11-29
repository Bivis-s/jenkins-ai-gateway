package io.jgw.core;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Typed, schema-validated parameters of one request, produced only by {@link ParamValidator}.
 *
 * <p>Contains every parameter that was provided plus the defaults of absent parameters. Java types follow
 * {@link ParamType}: {@code String}, {@code Long}, {@code Boolean}, {@code Map<String,String>},
 * {@link JobName}, {@link BuildRef}. {@link #isProvided(String)} distinguishes explicit values from defaults
 * (needed for mutually exclusive modes).
 */
public final class ValidatedParams {

    private final Map<String, Object> values;
    private final Set<String> provided;

    ValidatedParams(Map<String, Object> values, Set<String> provided) {
        this.values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
        this.provided = Set.copyOf(provided);
    }

    /** For tests and internal callers: builds params directly, all treated as provided. Not validated. */
    public static ValidatedParams ofUnchecked(Map<String, Object> values) {
        return new ValidatedParams(values, values.keySet());
    }

    /** {@code true} if the client explicitly sent the parameter (not just a default). */
    public boolean isProvided(String name) {
        return provided.contains(name);
    }

    /** {@code true} if a value (provided or default) exists. */
    public boolean has(String name) {
        return values.containsKey(name);
    }

    /** All values, including defaults (unmodifiable). */
    public Map<String, Object> asMap() {
        return values;
    }

    public Optional<String> string(String name) {
        return Optional.ofNullable((String) values.get(name));
    }

    public Optional<Long> integer(String name) {
        return Optional.ofNullable((Long) values.get(name));
    }

    /** Boolean value; absent without default reads as {@code false}. */
    public boolean bool(String name) {
        return Boolean.TRUE.equals(values.get(name));
    }

    public Optional<JobName> job(String name) {
        return Optional.ofNullable((JobName) values.get(name));
    }

    public Optional<BuildRef> build(String name) {
        return Optional.ofNullable((BuildRef) values.get(name));
    }

    /** OBJECT value; absent reads as an empty map. */
    @SuppressWarnings("unchecked")
    public Map<String, String> object(String name) {
        Object v = values.get(name);
        return v == null ? Map.of() : (Map<String, String>) v;
    }

    /**
     * Values of a repeatable parameter in the order given ({@code String}, {@code Long} or {@link JobName});
     * absent reads as an empty list. A single non-list value (from {@link #ofUnchecked}) reads as one element.
     */
    @SuppressWarnings("unchecked")
    public <T> List<T> list(String name) {
        Object v = values.get(name);
        if (v == null) {
            return List.of();
        }
        return v instanceof List<?> l ? (List<T>) l : List.of((T) v);
    }

    /** RUN_LIST value; absent reads as an empty list. */
    @SuppressWarnings("unchecked")
    public List<RunSpec> runs(String name) {
        Object v = values.get(name);
        return v == null ? List.of() : (List<RunSpec>) v;
    }

    @Override
    public String toString() {
        // Values may contain trigger parameters (sensitive): never print them.
        return "ValidatedParams" + values.keySet();
    }
}
