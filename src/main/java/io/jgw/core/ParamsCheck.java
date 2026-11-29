package io.jgw.core;

/**
 * Cross-parameter validation hook of an operation (e.g. mutually exclusive {@code logs.get} modes), run by
 * {@link ParamValidator} after every single parameter passed its own {@link ParamSpec} check.
 * Must be pure (no I/O) and throw {@link GatewayException} with {@link ErrorCode#INVALID_ARGUMENT}.
 */
@FunctionalInterface
public interface ParamsCheck {

    /** A check that accepts everything. */
    ParamsCheck NONE = params -> { };

    void check(ValidatedParams params);

    /**
     * At most one of the given parameters may be <i>provided</i> by the client (defaults do not count).
     * The error field is the second provided parameter.
     */
    static ParamsCheck mutuallyExclusive(String... names) {
        return params -> {
            String first = null;
            for (String n : names) {
                if (params.isProvided(n)) {
                    if (first != null) {
                        throw GatewayException.invalidArgument(n,
                                "Parameters '" + first + "' and '" + n + "' cannot be used together.");
                    }
                    first = n;
                }
            }
        };
    }

    /** {@code dependent} may only be provided together with {@code anchor}. */
    static ParamsCheck requires(String dependent, String anchor) {
        return params -> {
            if (params.isProvided(dependent) && !params.isProvided(anchor)) {
                throw GatewayException.invalidArgument(dependent,
                        "Parameter '" + dependent + "' can only be used together with '" + anchor + "'.");
            }
        };
    }

    /** At least one of the given parameters must be <i>provided</i> by the client (defaults do not count). */
    static ParamsCheck requiresOneOf(String... names) {
        return params -> {
            for (String n : names) {
                if (params.isProvided(n)) {
                    return;
                }
            }
            throw GatewayException.invalidArgument(names[0],
                    "One of the parameters '" + String.join("', '", names) + "' is required.");
        };
    }

    /** Runs this check, then {@code next}. */
    default ParamsCheck and(ParamsCheck next) {
        return params -> {
            check(params);
            next.check(params);
        };
    }
}
