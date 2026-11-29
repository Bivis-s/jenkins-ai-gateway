package io.jgw.core;

import java.util.List;
import java.util.Objects;

/**
 * One parameter definition of a Jenkins job.
 *
 * @param name         parameter name (non-empty)
 * @param type         classified type
 * @param defaultValue default as text ({@code "true"/"false"} for booleans), or {@code null} if Jenkins has none or
 *                     it must not be exposed (password, credentials, file and other secret-like types)
 * @param choices      choices of a choice parameter in Jenkins order; empty for other types
 * @param description  description from Jenkins (untrusted text) cut to {@link #MAX_DESCRIPTION_LENGTH} characters,
 *                     or {@code null}
 */
public record ParamDefinition(String name, ParamKind type, String defaultValue, List<String> choices,
                              String description) {

    public static final int MAX_DESCRIPTION_LENGTH = 2000;

    public ParamDefinition {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("parameter name is required");
        }
        Objects.requireNonNull(type, "type");
        choices = choices == null ? List.of() : List.copyOf(choices);
        if (description != null && description.length() > MAX_DESCRIPTION_LENGTH) {
            int end = MAX_DESCRIPTION_LENGTH;
            if (Character.isHighSurrogate(description.charAt(end - 1))) {
                end--;
            }
            description = description.substring(0, end);
        }
    }
}
