package io.jgw.jenkins;

import io.jgw.core.ParamDefinition;
import io.jgw.core.ParamKind;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * Parses Jenkins parameter definitions ({@code property[parameterDefinitions[...]]}) into {@link ParamDefinition}s.
 * The type labels ({@link ParamKind#label()}) are exactly the strings {@code jobs.get} returns.
 */
final class ParameterDefinitions {

    /** Tree fragment for job JSON requests. */
    static final String TREE = "property[parameterDefinitions[name,type,description,defaultParameterValue[value],choices]]";

    private ParameterDefinitions() {
    }

    static Map<String, ParamDefinition> parse(JsonNode job) {
        Map<String, ParamDefinition> out = new LinkedHashMap<>();
        for (JsonNode prop : Json.array(job, "property")) {
            for (JsonNode def : Json.array(prop, "parameterDefinitions")) {
                String name = Json.text(def, "name");
                if (name == null || name.isEmpty() || out.containsKey(name)) {
                    continue;
                }
                String type = type(Json.text(def, "_class"), Json.text(def, "type"));
                String defaultValue = null;
                if (exposesDefault(type, Json.text(def, "_class"))) {
                    JsonNode dv = Json.object(def, "defaultParameterValue");
                    JsonNode v = dv == null ? null : dv.get("value");
                    if (v != null && v.isString()) {
                        defaultValue = v.stringValue();
                    } else if (v != null && v.isBoolean()) {
                        defaultValue = Boolean.toString(v.asBoolean());
                    } else if (v != null && v.isNumber()) {
                        defaultValue = v.asString();
                    }
                }
                List<String> choices = new ArrayList<>();
                if (type.equals("choice")) {
                    for (JsonNode c : Json.array(def, "choices")) {
                        if (c.isString()) {
                            choices.add(c.stringValue());
                        }
                    }
                }
                out.put(name, new ParamDefinition(name, ParamKind.ofLabel(type), defaultValue, List.copyOf(choices),
                        Json.text(def, "description")));
            }
        }
        return out;
    }

    /** Maps the definition class (or its {@code type}) to the catalog type. */
    static String type(String clazz, String typeField) {
        String c = clazz != null ? clazz : typeField == null ? "" : typeField;
        String simple = c.substring(Math.max(c.lastIndexOf('.'), c.lastIndexOf('$')) + 1);
        return switch (c) {
            case "hudson.model.StringParameterDefinition" -> "string";
            case "hudson.model.TextParameterDefinition" -> "text";
            case "hudson.model.BooleanParameterDefinition" -> "boolean";
            case "hudson.model.ChoiceParameterDefinition" -> "choice";
            case "hudson.model.PasswordParameterDefinition" -> "password";
            case "com.cloudbees.plugins.credentials.CredentialsParameterDefinition" -> "credentials";
            case "hudson.model.FileParameterDefinition" -> "file";
            default -> {
                // only the 'type' field was available (no _class): accept the well-known simple names
                if (clazz == null) {
                    yield switch (simple) {
                        case "StringParameterDefinition" -> "string";
                        case "TextParameterDefinition" -> "text";
                        case "BooleanParameterDefinition" -> "boolean";
                        case "ChoiceParameterDefinition" -> "choice";
                        case "PasswordParameterDefinition" -> "password";
                        case "CredentialsParameterDefinition" -> "credentials";
                        case "FileParameterDefinition" -> "file";
                        default -> fallback(simple);
                    };
                }
                yield fallback(simple);
            }
        };
    }

    private static String fallback(String simple) {
        String s = simple.toLowerCase(Locale.ROOT);
        if (s.contains("password") || s.contains("secret")) {
            return "password";
        }
        if (s.contains("credential")) {
            return "credentials";
        }
        if (s.contains("file")) {
            return "file";
        }
        return "other";
    }

    /** Defaults are exposed only for plain value types and never for anything secret-like. */
    private static boolean exposesDefault(String type, String clazz) {
        if (type.equals("password") || type.equals("credentials") || type.equals("file")) {
            return false;
        }
        String c = clazz == null ? "" : clazz.toLowerCase(Locale.ROOT);
        return !(c.contains("password") || c.contains("secret") || c.contains("credential"));
    }
}
