package io.jgw.jenkins;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Jackson 3 tree-model helpers for reading Jenkins JSON. Results are built only from explicitly read fields. */
final class Json {

    /** Mapper with conservative read constraints (upstream JSON is untrusted). */
    static final JsonMapper MAPPER = JsonMapper.builder(JsonFactory.builder()
                    .streamReadConstraints(StreamReadConstraints.builder()
                            .maxNestingDepth(64)
                            .maxStringLength(8 * 1024 * 1024)
                            .maxNumberLength(64)
                            .build())
                    .build())
            .build();

    private Json() {
    }

    static JsonNode parse(byte[] body) {
        try {
            JsonNode n = MAPPER.readTree(body);
            if (n == null || n.isMissingNode()) {
                throw UpstreamException.of(UpstreamException.Kind.PROTOCOL, "Jenkins returned an empty response.");
            }
            return n;
        } catch (JacksonException e) {
            throw UpstreamException.of(UpstreamException.Kind.PROTOCOL, "Jenkins returned malformed JSON.", 0, e);
        }
    }

    static byte[] toBytes(Object value) {
        return MAPPER.writeValueAsBytes(value);
    }

    /** {@code ?tree=<encoded>} query for Jenkins' remote API. */
    static String tree(String tree) {
        return "?tree=" + URLEncoder.encode(tree, StandardCharsets.UTF_8);
    }

    /** String field or {@code null} (non-string values are ignored). */
    static String text(JsonNode n, String field) {
        if (n == null) {
            return null;
        }
        JsonNode v = n.get(field);
        return v != null && v.isString() ? v.stringValue() : null;
    }

    /** Integral numeric field or {@code null}. */
    static Long integer(JsonNode n, String field) {
        if (n == null) {
            return null;
        }
        JsonNode v = n.get(field);
        return v != null && v.isIntegralNumber() ? v.asLong() : null;
    }

    /** Numeric field (any) or {@code null}. */
    static Double number(JsonNode n, String field) {
        if (n == null) {
            return null;
        }
        JsonNode v = n.get(field);
        return v != null && v.isNumber() ? v.asDouble() : null;
    }

    /** Boolean field; {@code false} if absent or not a boolean. */
    static boolean bool(JsonNode n, String field) {
        if (n == null) {
            return false;
        }
        JsonNode v = n.get(field);
        return v != null && v.isBoolean() && v.asBoolean();
    }

    /** Array field elements, or an empty iterable. */
    static Iterable<JsonNode> array(JsonNode n, String field) {
        if (n == null) {
            return java.util.List.of();
        }
        JsonNode v = n.get(field);
        return v != null && v.isArray() ? v.values() : java.util.List.of();
    }

    /** Object field or {@code null}. */
    static JsonNode object(JsonNode n, String field) {
        if (n == null) {
            return null;
        }
        JsonNode v = n.get(field);
        return v != null && v.isObject() ? v : null;
    }

    /** ISO-8601 UTC timestamp from epoch millis, or {@code null}. */
    static String iso(Long epochMillis) {
        return epochMillis == null || epochMillis <= 0 ? null : Instant.ofEpochMilli(epochMillis).toString();
    }

    /**
     * Caps a Jenkins-supplied string returned to the agent at {@code max} chars: a longer value is cut (without
     * splitting a surrogate pair) and ends with an ellipsis, and {@code cut[0]} is set so the handler can report
     * {@code truncated}. {@code null} stays {@code null}.
     */
    static String cap(String s, int max, boolean[] cut) {
        if (s == null || s.length() <= max) {
            return s;
        }
        cut[0] = true;
        return cut(s, max - 1) + "…";
    }

    /** Cuts {@code s} to at most {@code max} chars without splitting a surrogate pair. */
    static String cut(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        int end = max;
        if (Character.isHighSurrogate(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(0, end);
    }
}
