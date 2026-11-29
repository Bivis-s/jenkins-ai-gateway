package io.jgw.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Pure rules about the parameters the gateway sends when it launches a Jenkins build, shared by {@code builds.trigger}
 * and batch launches.
 */
public final class TriggerParameters {

    /** How the values to send are chosen. */
    public enum Mode {
        /** {@code builds.trigger}: the passed values plus the checked defaults of constrained parameters (B5). */
        PASSED_AND_CONSTRAINED,
        /** Batch launches: every supported parameter is sent explicitly (passed value, else the Jenkins default). */
        ALL_SUPPORTED
    }

    /**
     * Form field names that Jenkins' {@code /buildWithParameters} interprets itself besides the job parameters
     * ({@code delay}: quiet period, {@code token}: remote-trigger token, {@code json}/{@code Submit}: form submission,
     * {@code cause}: cause text). A job parameter with one of these exact names is never sent (decision C17).
     */
    public static final Set<String> REQUEST_CONTROL_NAMES = Set.of("delay", "token", "json", "Submit", "cause");

    /** Text used by {@link #batchBlockers} for a parameter whose name is one of {@link #REQUEST_CONTROL_NAMES}. */
    public static final String RESERVED_NAME_LABEL = "reserved name";

    private TriggerParameters() {
    }

    /**
     * Checks the values to send for one launch against the job's parameter definitions and the matched rule's
     * constraints, and returns the form to POST (in the order: passed values, then added values). Nothing is sent
     * when this throws. The checks, in order (the first failure ends the check):
     * <ol>
     *   <li>every passed name must be a parameter of the job ({@code INVALID_ARGUMENT}) of type string, text, boolean
     *       or choice ({@code UNSUPPORTED_OBJECT}); values at most {@link Limits#TRIGGER_PARAMETER_MAX_LENGTH}
     *       characters, choice values one of the choices, booleans {@code true}/{@code false}
     *       ({@code INVALID_ARGUMENT});</li>
     *   <li>{@link Mode#ALL_SUPPORTED} only: every supported parameter that was not passed is added with its Jenkins
     *       default (string and text without a readable default: empty; boolean: {@code false}; choice: the first
     *       choice), checked like a passed value;</li>
     *   <li>for every parameter in {@code constraintsOrNull} the effective value (passed, else the Jenkins default)
     *       must be allowed, else {@code FORBIDDEN}; a constrained parameter the job does not define, or one without
     *       a readable default, fails closed. The checked default of a constrained parameter is sent explicitly, so
     *       a default changed between the check and the POST cannot slip through;</li>
     *   <li>no name in the form may be one Jenkins reads to control the build request ({@link #REQUEST_CONTROL_NAMES},
     *       decision C17): {@code UNSUPPORTED_OBJECT}.</li>
     * </ol>
     * Error texts never contain values or choices; they name parameters only.
     *
     * @param definitions       the job's parameter definitions
     * @param passed            values given by the caller, by parameter name
     * @param constraintsOrNull the matched rule's parameter constraints, or {@code null} when none apply
     * @param mode              which values are sent
     * @param fieldPrefix       prefix of the error field, e.g. {@code parameters.} or {@code runs[2].parameters.}
     * @return the form fields to send
     * @throws GatewayException INVALID_ARGUMENT, UNSUPPORTED_OBJECT or FORBIDDEN as described above
     */
    public static Map<String, String> check(List<ParamDefinition> definitions, Map<String, String> passed,
                                            Map<String, List<String>> constraintsOrNull, Mode mode, String fieldPrefix) {
        Objects.requireNonNull(mode, "mode");
        Map<String, ParamDefinition> defs = new LinkedHashMap<>();
        for (ParamDefinition d : definitions) {
            defs.putIfAbsent(d.name(), d);
        }
        Map<String, String> values = passed == null ? Map.of() : passed;
        Map<String, String> form = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : values.entrySet()) {
            String name = e.getKey();
            ParamDefinition d = defs.get(name);
            if (d == null) {
                throw GatewayException.invalidArgument(fieldPrefix + name, "The job has no parameter named '" + name + "'.");
            }
            checkValue(d, e.getValue(), fieldPrefix);
            form.put(name, e.getValue());
        }
        if (mode == Mode.ALL_SUPPORTED) {
            for (ParamDefinition d : defs.values()) {
                if (!d.type().supported() || form.containsKey(d.name())) {
                    continue;
                }
                String value = defaultToSend(d);
                if (value == null) {
                    continue; // a choice parameter without choices: Jenkins decides
                }
                checkValue(d, value, fieldPrefix);
                form.put(d.name(), value);
            }
        }
        if (constraintsOrNull != null) {
            for (Map.Entry<String, List<String>> c : constraintsOrNull.entrySet()) {
                String name = c.getKey();
                String field = fieldPrefix + name;
                ParamDefinition d = defs.get(name);
                if (d == null) {
                    throw constraintViolation(field, "Parameter '" + name + "' is restricted by the gateway policy but the job "
                            + "does not define it; the gateway refuses to trigger.");
                }
                String effective = values.containsKey(name) ? values.get(name) : d.defaultValue();
                if (effective == null || !c.getValue().contains(effective)) {
                    throw constraintViolation(field, values.containsKey(name)
                            ? "The value of '" + name + "' is not allowed by the gateway policy."
                            : "The Jenkins default of '" + name + "' is not allowed by the gateway policy; pass an allowed value explicitly.");
                }
                if (!values.containsKey(name) && d.type().supported()) {
                    form.put(name, effective); // pin the checked default
                }
            }
        }
        for (String name : form.keySet()) {
            if (REQUEST_CONTROL_NAMES.contains(name)) {
                // buildWithParameters also reads these form fields itself (quiet period, remote-trigger token, form
                // JSON, cause text): a job parameter with such a name cannot be sent unambiguously
                throw new GatewayException(ErrorCode.UNSUPPORTED_OBJECT, "Parameter '" + name + "' has a name that Jenkins "
                        + "also uses to control the build request; the gateway cannot set it.", fieldPrefix + name,
                        "Omit this parameter so that Jenkins uses its default, or ask the administrator to rename it in the job.");
            }
        }
        return form;
    }

    /** The value a batch sends for a supported parameter nobody set, or {@code null} to leave it to Jenkins. */
    static String defaultToSend(ParamDefinition d) {
        if (d.defaultValue() != null) {
            return d.defaultValue();
        }
        return switch (d.type()) {
            case STRING, TEXT -> "";
            case BOOLEAN -> "false";
            case CHOICE -> d.choices().isEmpty() ? null : d.choices().getFirst();
            default -> null;
        };
    }

    private static void checkValue(ParamDefinition d, String value, String fieldPrefix) {
        String name = d.name();
        String field = fieldPrefix + name;
        if (!d.type().supported()) {
            throw new GatewayException(ErrorCode.UNSUPPORTED_OBJECT,
                    "Parameter '" + name + "' has type " + d.type().label() + "; only string, text, boolean and choice parameters can be set.",
                    field, "Omit this parameter so that Jenkins uses its default.");
        }
        if (value == null || value.length() > Limits.TRIGGER_PARAMETER_MAX_LENGTH) {
            throw GatewayException.invalidArgument(field, "Parameter values are limited to "
                    + Limits.TRIGGER_PARAMETER_MAX_LENGTH + " characters.");
        }
        if (d.type() == ParamKind.CHOICE && !d.choices().contains(value)) {
            // the choices are Jenkins data: not echoed in the error (jobs.get lists them, secret-scanned)
            throw new GatewayException(ErrorCode.INVALID_ARGUMENT, "Value is not one of the choices of '" + name + "'.",
                    field, "Call jobs.get for the job to see the choices of this parameter.");
        }
        if (d.type() == ParamKind.BOOLEAN && !value.equals("true") && !value.equals("false")) {
            throw GatewayException.invalidArgument(field, "Boolean parameter '" + name + "' accepts true or false.");
        }
    }

    private static GatewayException constraintViolation(String field, String message) {
        return new GatewayException(ErrorCode.FORBIDDEN, message, field,
                "See parameterConstraints in jobs.get for the allowed values, or ask the administrator.");
    }

    /**
     * The parameters that keep a job out of batches, as {@code "NAME (type)"} in definition order: every parameter of
     * an unsupported type ({@link ParamKind#supported()} is false: password, credentials, file and unknown plugin
     * types), and every parameter whose name Jenkins reserves for the build request ({@code "NAME (reserved name)"},
     * decision C17). A batch sends every parameter explicitly, so such a job cannot be launched without Jenkins
     * silently using defaults for these parameters. Empty when the job can be launched.
     */
    public static List<String> batchBlockers(List<ParamDefinition> definitions) {
        List<String> out = new ArrayList<>();
        for (ParamDefinition d : definitions) {
            if (!d.type().supported()) {
                out.add(d.name() + " (" + d.type().label() + ")");
            } else if (REQUEST_CONTROL_NAMES.contains(d.name())) {
                out.add(d.name() + " (" + RESERVED_NAME_LABEL + ")");
            }
        }
        return List.copyOf(out);
    }
}
