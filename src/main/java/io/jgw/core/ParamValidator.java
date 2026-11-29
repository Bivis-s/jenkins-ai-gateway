package io.jgw.core;

import java.math.BigInteger;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Validates raw request input against an {@link OperationDescriptor}'s parameter schema (AGENTS.md §2, order of checks step 4).
 * Every failure is {@link ErrorCode#INVALID_ARGUMENT} with {@code field} set. Stateless and thread-safe.
 *
 * <h2>Rules</h2>
 * <ul>
 *   <li>Unknown parameters are rejected (the first unknown name in sorted order is reported).</li>
 *   <li>Query: a parameter given more than once is rejected; an <b>empty</b> value ({@code folder=}) is treated
 *       as absent, so it falls back to the default or fails "required".</li>
 *   <li>JSON: an explicit {@code null} is treated as absent. Duplicate JSON keys, body size and nesting depth
 *       must be rejected by the caller's JSON parser <i>before</i> calling this class (see
 *       {@link Limits#JSON_BODY_MAX_BYTES}, {@link Limits#JSON_MAX_DEPTH}); this class receives an already
 *       parsed plain-Java tree: {@code Map}, {@code List}, {@code String}, {@code Boolean}, {@code Number}.</li>
 *   <li>STRING: at most {@link ParamSpec#maxLength()} chars (default {@value #DEFAULT_STRING_MAX_LENGTH}),
 *       no control characters except TAB, must match {@code pattern} and {@code allowedValues} if set.</li>
 *   <li>INT: decimal integer within {@code min..max}; JSON floats are rejected.</li>
 *   <li>BOOL: {@code true}/{@code false} only (JSON boolean in bodies).</li>
 *   <li>OBJECT (JSON only): an object with at most {@code maxLength} (default {@value #DEFAULT_OBJECT_MAX_ENTRIES})
 *       entries; keys 1..255 chars without control characters; values strings (max
 *       {@value Limits#TRIGGER_PARAMETER_MAX_LENGTH} chars) or booleans (converted to {@code "true"/"false"}).
 *       Errors report the field as {@code <param>.<key>}.</li>
 *   <li>JOB: {@link JobName#parse(String, String)}; BUILD: {@link BuildRef#parse(String, String)} or a JSON integer.</li>
 *   <li>Finally the descriptor's {@link OperationDescriptor#check()} runs.</li>
 * </ul>
 */
public final class ParamValidator {

    public static final int DEFAULT_STRING_MAX_LENGTH = 4096;
    public static final int DEFAULT_OBJECT_MAX_ENTRIES = 100;
    public static final int OBJECT_KEY_MAX_LENGTH = 255;
    /** Hard cap of a RUN_LIST; the operation applies its own, usually lower, limit afterwards. */
    public static final int DEFAULT_RUN_LIST_MAX_ENTRIES = 200;
    private static final Set<String> RUN_KEYS = Set.of("job", "run", "parameters");

    private ParamValidator() {
    }

    /** Validates GET query parameters ({@code name -> all values in order of appearance}). */
    public static ValidatedParams validateQuery(OperationDescriptor op, Map<String, List<String>> query) {
        Objects.requireNonNull(op, "op");
        Map<String, List<String>> q = query == null ? Map.of() : query;
        rejectUnknown(op, q.keySet());
        Map<String, Object> values = new LinkedHashMap<>();
        Set<String> provided = new HashSet<>();
        for (ParamSpec spec : op.params()) {
            List<String> raw = q.get(spec.name());
            if (spec.repeatable() > 0) {
                List<Object> list = new java.util.ArrayList<>();
                for (String value : raw == null ? List.<String>of() : raw) {
                    if (value != null && !value.isEmpty()) {
                        list.add(fromText(spec, value));
                    }
                }
                if (list.size() > spec.repeatable()) {
                    throw GatewayException.invalidArgument(spec.name(), "Parameter '" + spec.name()
                            + "' is given more than " + spec.repeatable() + " times.");
                }
                if (!list.isEmpty()) {
                    values.put(spec.name(), List.copyOf(list));
                    provided.add(spec.name());
                }
                continue;
            }
            if (raw != null && raw.size() > 1) {
                throw GatewayException.invalidArgument(spec.name(), "Parameter '" + spec.name() + "' is given more than once.");
            }
            String value = raw == null || raw.isEmpty() ? null : raw.getFirst();
            if (value == null || value.isEmpty()) {
                continue;
            }
            values.put(spec.name(), fromText(spec, value));
            provided.add(spec.name());
        }
        return finish(op, values, provided);
    }

    /** Validates a parsed JSON object body (POST). */
    public static ValidatedParams validateJson(OperationDescriptor op, Map<String, ?> body) {
        Objects.requireNonNull(op, "op");
        if (body == null) {
            throw GatewayException.invalidArgument(null, "The request body must be a JSON object.");
        }
        rejectUnknown(op, body.keySet());
        Map<String, Object> values = new LinkedHashMap<>();
        Set<String> provided = new HashSet<>();
        for (ParamSpec spec : op.params()) {
            Object raw = body.get(spec.name());
            if (raw == null) {
                continue;
            }
            values.put(spec.name(), fromJson(spec, raw));
            provided.add(spec.name());
        }
        return finish(op, values, provided);
    }

    private static void rejectUnknown(OperationDescriptor op, Set<String> names) {
        for (String name : new TreeSet<>(names)) {
            if (op.param(name).isEmpty()) {
                String known = String.join(", ", op.params().stream().map(ParamSpec::name).toList());
                throw GatewayException.invalidArgument(printable(name), "Unknown parameter '" + printable(name) + "' for "
                        + op.id() + ". Known parameters: " + (known.isEmpty() ? "none" : known) + ".");
            }
        }
    }

    private static ValidatedParams finish(OperationDescriptor op, Map<String, Object> values, Set<String> provided) {
        for (ParamSpec spec : op.params()) {
            if (!values.containsKey(spec.name())) {
                if (spec.required()) {
                    throw GatewayException.invalidArgument(spec.name(), "Parameter '" + spec.name() + "' is required.");
                }
                if (spec.defaultValue() != null) {
                    values.put(spec.name(), spec.defaultValue());
                }
            }
        }
        ValidatedParams result = new ValidatedParams(values, provided);
        op.check().check(result);
        return result;
    }

    private static Object fromText(ParamSpec spec, String value) {
        return switch (spec.type()) {
            case STRING -> checkString(spec, value);
            case INT -> {
                if (!value.matches("-?[0-9]{1,18}")) {
                    throw GatewayException.invalidArgument(spec.name(), "Parameter '" + spec.name() + "' must be an integer.");
                }
                yield checkRange(spec, Long.parseLong(value));
            }
            case BOOL -> switch (value) {
                case "true" -> Boolean.TRUE;
                case "false" -> Boolean.FALSE;
                default -> throw GatewayException.invalidArgument(spec.name(),
                        "Parameter '" + spec.name() + "' must be 'true' or 'false'.");
            };
            case OBJECT, RUN_LIST -> throw GatewayException.invalidArgument(spec.name(),
                    "Parameter '" + spec.name() + "' must be sent in a JSON body.");
            case JOB -> JobName.parse(checkLength(spec, value), spec.name());
            case BUILD -> BuildRef.parse(value, spec.name());
        };
    }

    private static Object fromJson(ParamSpec spec, Object raw) {
        String name = spec.name();
        return switch (spec.type()) {
            case STRING -> {
                if (!(raw instanceof String s)) {
                    throw GatewayException.invalidArgument(name, "Field '" + name + "' must be a string.");
                }
                yield checkString(spec, s);
            }
            case INT -> checkRange(spec, integral(name, raw));
            case BOOL -> {
                if (!(raw instanceof Boolean b)) {
                    throw GatewayException.invalidArgument(name, "Field '" + name + "' must be a boolean.");
                }
                yield b;
            }
            case OBJECT -> object(spec, raw);
            case RUN_LIST -> runList(spec, raw);
            case JOB -> {
                if (!(raw instanceof String s)) {
                    throw GatewayException.invalidArgument(name, "Field '" + name + "' must be a string (job full name).");
                }
                yield JobName.parse(checkLength(spec, s), name);
            }
            case BUILD -> {
                if (raw instanceof String s) {
                    yield BuildRef.parse(s, name);
                }
                if (raw instanceof Number) {
                    yield BuildRef.ofNumberForField(integral(name, raw), name);
                }
                throw GatewayException.invalidArgument(name, "Field '" + name + "' must be a build number or alias.");
            }
        };
    }

    private static long integral(String name, Object raw) {
        if (raw instanceof Integer || raw instanceof Long || raw instanceof Short || raw instanceof Byte) {
            return ((Number) raw).longValue();
        }
        if (raw instanceof BigInteger bi && bi.bitLength() < 63) {
            return bi.longValue();
        }
        throw GatewayException.invalidArgument(name, "Field '" + name + "' must be an integer.");
    }

    private static Long checkRange(ParamSpec spec, long v) {
        if ((spec.min() != null && v < spec.min()) || (spec.max() != null && v > spec.max())) {
            throw GatewayException.invalidArgument(spec.name(), "Parameter '" + spec.name() + "' must be between "
                    + (spec.min() == null ? Long.MIN_VALUE : spec.min()) + " and "
                    + (spec.max() == null ? Long.MAX_VALUE : spec.max()) + ".");
        }
        return v;
    }

    private static String checkLength(ParamSpec spec, String s) {
        int max = spec.maxLength() == null ? DEFAULT_STRING_MAX_LENGTH : spec.maxLength();
        if (s.length() > max) {
            throw GatewayException.invalidArgument(spec.name(),
                    "Parameter '" + spec.name() + "' is longer than " + max + " characters.");
        }
        return s;
    }

    private static String checkString(ParamSpec spec, String s) {
        checkLength(spec, s);
        if (hasControlChars(s)) {
            throw GatewayException.invalidArgument(spec.name(),
                    "Parameter '" + spec.name() + "' must not contain control characters.");
        }
        if (!spec.allowedValues().isEmpty() && !spec.allowedValues().contains(s)) {
            throw GatewayException.invalidArgument(spec.name(), "Parameter '" + spec.name() + "' must be one of: "
                    + String.join(", ", spec.allowedValues()) + ".");
        }
        if (spec.pattern() != null && !Pattern.compile(spec.pattern()).matcher(s).matches()) {
            throw GatewayException.invalidArgument(spec.name(), "Parameter '" + spec.name() + "' has an invalid format.");
        }
        return s;
    }

    private static Map<String, String> object(ParamSpec spec, Object raw) {
        return object(spec.name(), spec.maxLength() == null ? DEFAULT_OBJECT_MAX_ENTRIES : spec.maxLength(), raw);
    }

    private static List<RunSpec> runList(ParamSpec spec, Object raw) {
        String name = spec.name();
        if (!(raw instanceof List<?> list)) {
            throw GatewayException.invalidArgument(name, "Field '" + name + "' must be a JSON array of objects.");
        }
        int max = spec.maxLength() == null ? DEFAULT_RUN_LIST_MAX_ENTRIES : spec.maxLength();
        if (list.size() > max) {
            throw GatewayException.invalidArgument(name, "Field '" + name + "' has more than " + max + " entries.");
        }
        List<RunSpec> out = new java.util.ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            String element = name + "[" + i + "]";
            if (!(list.get(i) instanceof Map<?, ?> map)) {
                throw GatewayException.invalidArgument(element, "Element '" + element + "' must be a JSON object.");
            }
            for (Object key : new TreeSet<>(map.keySet().stream().map(String::valueOf).toList())) {
                if (!RUN_KEYS.contains(key)) {
                    throw GatewayException.invalidArgument(element, "Unknown key '" + printable((String) key) + "' in '"
                            + element + "'. Known keys: job, run, parameters.");
                }
            }
            Optional<JobName> job = Optional.empty();
            Object rawJob = map.get("job");
            if (rawJob != null) {
                String field = element + ".job";
                if (!(rawJob instanceof String s)) {
                    throw GatewayException.invalidArgument(field, "Field '" + field + "' must be a string (job full name).");
                }
                if (s.length() > DEFAULT_STRING_MAX_LENGTH) {
                    throw GatewayException.invalidArgument(field,
                            "Field '" + field + "' is longer than " + DEFAULT_STRING_MAX_LENGTH + " characters.");
                }
                job = Optional.of(JobName.parse(s, field));
            }
            OptionalInt run = OptionalInt.empty();
            Object rawRun = map.get("run");
            if (rawRun != null) {
                String field = element + ".run";
                long v = integral(field, rawRun);
                if (v < 1 || v > Limits.MAX_MAX_BATCH_RUNS) {
                    throw GatewayException.invalidArgument(field,
                            "Field '" + field + "' must be between 1 and " + Limits.MAX_MAX_BATCH_RUNS + ".");
                }
                run = OptionalInt.of((int) v);
            }
            Object rawParams = map.get("parameters");
            Map<String, String> parameters = rawParams == null ? Map.of()
                    : object(element + ".parameters", DEFAULT_OBJECT_MAX_ENTRIES, rawParams);
            out.add(new RunSpec(job, run, parameters));
        }
        return List.copyOf(out);
    }

    private static Map<String, String> object(String name, int maxEntries, Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            throw GatewayException.invalidArgument(name, "Field '" + name + "' must be a JSON object.");
        }
        if (map.size() > maxEntries) {
            throw GatewayException.invalidArgument(name, "Field '" + name + "' has more than " + maxEntries + " entries.");
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : map.entrySet()) {
            if (!(e.getKey() instanceof String key) || key.isEmpty() || key.length() > OBJECT_KEY_MAX_LENGTH
                    || hasControlChars(key) || key.contains("\t")) {
                throw GatewayException.invalidArgument(name,
                        "Keys of '" + name + "' must be 1.." + OBJECT_KEY_MAX_LENGTH + " characters without control characters.");
            }
            String field = name + "." + key;
            Object v = e.getValue();
            String value;
            if (v instanceof String s) {
                value = s;
            } else if (v instanceof Boolean b) {
                value = b.toString();
            } else {
                throw GatewayException.invalidArgument(field, "Value of '" + field + "' must be a string or a boolean.");
            }
            if (value.length() > Limits.TRIGGER_PARAMETER_MAX_LENGTH) {
                throw GatewayException.invalidArgument(field,
                        "Value of '" + field + "' is longer than " + Limits.TRIGGER_PARAMETER_MAX_LENGTH + " characters.");
            }
            out.put(key, value);
        }
        return java.util.Collections.unmodifiableMap(out);
    }

    /** ISO control characters except TAB; text parameters with newlines or NUL are rejected. */
    private static boolean hasControlChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\t' && Character.isISOControl(c)) {
                return true;
            }
        }
        return false;
    }

    private static String printable(String s) {
        String cut = s.length() > 64 ? s.substring(0, 64) + "..." : s;
        StringBuilder sb = new StringBuilder();
        cut.codePoints().forEach(cp -> sb.appendCodePoint(Character.isISOControl(cp) ? '?' : cp));
        return sb.toString();
    }
}
