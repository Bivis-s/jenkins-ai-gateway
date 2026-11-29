package io.jgw.web.api;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.Limits;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;

/**
 * Strict JSON request body reader for POST operations (AGENTS.md §2, order of checks step 4): at most
 * {@link Limits#JSON_BODY_MAX_BYTES} bytes, nesting depth at most {@link Limits#JSON_MAX_DEPTH}, an object at the
 * root, no duplicate keys (at any level), no trailing tokens, strict JSON syntax (no comments, NaN, single quotes,
 * leading zeros, ...), valid UTF-8. Produces the plain tree {@code ParamValidator.validateJson} expects:
 * {@code Map} (insertion order), {@code List}, {@code String}, {@code Boolean}, {@code Long}/{@code BigInteger}
 * for integers, {@code java.math.BigDecimal} for other numbers, {@code null}.
 *
 * <p>Stateless and thread-safe.
 */
public final class StrictJsonReader {

    // Duplicate keys are detected below (to report the offending field); Jackson's own
    // StreamReadFeature.STRICT_DUPLICATE_DETECTION would fail earlier with a generic message.
    private final JsonFactory factory = JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder()
                    // Jackson counts depth like we do (root object = 1); our own check below is authoritative.
                    .maxNestingDepth(Limits.JSON_MAX_DEPTH + 1)
                    .maxDocumentLength(Limits.JSON_BODY_MAX_BYTES)
                    .build())
            .build();

    /**
     * Reads the body.
     *
     * @param in            request body stream
     * @param contentLength declared length or {@code -1}
     * @throws GatewayException {@link ErrorCode#LIMIT_EXCEEDED} (field {@code body}) for a body over the size limit,
     *                          {@link ErrorCode#INVALID_ARGUMENT} for anything else
     */
    public Map<String, Object> read(InputStream in, long contentLength) throws IOException {
        if (contentLength > Limits.JSON_BODY_MAX_BYTES) {
            throw tooLarge();
        }
        byte[] bytes = in.readNBytes(Limits.JSON_BODY_MAX_BYTES + 1);
        if (bytes.length > Limits.JSON_BODY_MAX_BYTES) {
            throw tooLarge();
        }
        return parse(bytes);
    }

    /** Parses a complete body (already size-checked by the caller). */
    public Map<String, Object> parse(byte[] bytes) {
        if (bytes.length == 0) {
            throw invalid(null, "The request body must be a JSON object; it is empty.");
        }
        requireStrictUtf8(bytes);
        try (JsonParser p = factory.createParser(ObjectReadContext.empty(), bytes)) {
            JsonToken first = p.nextToken();
            if (first != JsonToken.START_OBJECT) {
                throw invalid(null, "The request body must be a JSON object.");
            }
            Map<String, Object> root = readObject(p, 1, "");
            if (p.nextToken() != null) {
                throw invalid(null, "The request body has content after the JSON object.");
            }
            return root;
        } catch (GatewayException e) {
            throw e;
        } catch (JacksonException e) {
            // Jackson's message may quote parts of the input: never echo it.
            throw invalid(null, "The request body is not valid JSON (strict syntax, UTF-8, no duplicate keys).");
        }
    }

    private Map<String, Object> readObject(JsonParser p, int depth, String path) {
        checkDepth(depth);
        Map<String, Object> map = new LinkedHashMap<>();
        while (true) {
            JsonToken t = p.nextToken();
            if (t == JsonToken.END_OBJECT) {
                return Collections.unmodifiableMap(map);
            }
            if (t != JsonToken.PROPERTY_NAME) {
                throw invalid(null, "The request body is not valid JSON.");
            }
            String name = p.currentName();
            String fieldPath = path.isEmpty() ? name : path + "." + name;
            if (map.containsKey(name)) {
                throw invalid(printable(fieldPath), "Duplicate JSON key '" + printable(fieldPath) + "'.");
            }
            map.put(name, readValue(p, p.nextToken(), depth, fieldPath));
        }
    }

    private List<Object> readArray(JsonParser p, int depth, String path) {
        checkDepth(depth);
        List<Object> list = new ArrayList<>();
        while (true) {
            JsonToken t = p.nextToken();
            if (t == JsonToken.END_ARRAY) {
                return Collections.unmodifiableList(list);
            }
            list.add(readValue(p, t, depth, path));
        }
    }

    private Object readValue(JsonParser p, JsonToken t, int depth, String path) {
        if (t == null) {
            throw invalid(null, "The request body is not valid JSON.");
        }
        return switch (t) {
            case START_OBJECT -> readObject(p, depth + 1, path);
            case START_ARRAY -> readArray(p, depth + 1, path);
            case VALUE_STRING -> p.getString();
            case VALUE_TRUE -> Boolean.TRUE;
            case VALUE_FALSE -> Boolean.FALSE;
            case VALUE_NULL -> null;
            case VALUE_NUMBER_INT -> {
                BigInteger big = p.getBigIntegerValue();
                yield big.bitLength() < 64 ? (Object) big.longValue() : big;
            }
            case VALUE_NUMBER_FLOAT -> p.getDecimalValue();
            default -> throw invalid(null, "The request body is not valid JSON.");
        };
    }

    /**
     * The body must be UTF-8 without a byte order mark. Jackson would otherwise auto-detect UTF-16/UTF-32 from the
     * first bytes (and accept a BOM), so the same JSON could be sent in encodings that other components read
     * differently. A raw NUL byte can never occur in UTF-8 JSON (it is what UTF-16/32 text looks like), and the
     * whole body must decode as UTF-8 without malformed sequences.
     */
    static void requireStrictUtf8(byte[] bytes) {
        boolean bom = bytes.length >= 2 && ((bytes[0] == (byte) 0xFE && bytes[1] == (byte) 0xFF)
                || (bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xFE)
                || (bytes.length >= 3 && bytes[0] == (byte) 0xEF && bytes[1] == (byte) 0xBB && bytes[2] == (byte) 0xBF));
        boolean nul = false;
        for (byte b : bytes) {
            if (b == 0) {
                nul = true;
                break;
            }
        }
        if (bom || nul) {
            throw invalid(null, "The request body must be UTF-8 encoded JSON without a byte order mark.");
        }
        try {
            java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes));
        } catch (java.nio.charset.CharacterCodingException e) {
            throw invalid(null, "The request body must be UTF-8 encoded JSON without a byte order mark.");
        }
    }

    private static void checkDepth(int depth) {
        if (depth > Limits.JSON_MAX_DEPTH) {
            throw invalid("body", "The JSON body is nested deeper than " + Limits.JSON_MAX_DEPTH + " levels.");
        }
    }

    private static GatewayException tooLarge() {
        return new GatewayException(ErrorCode.LIMIT_EXCEEDED,
                "The JSON body is larger than " + Limits.JSON_BODY_MAX_BYTES + " bytes.", "body",
                "Send a smaller request body; see GET /api/v1/help/{id}.");
    }

    private static GatewayException invalid(String field, String message) {
        return GatewayException.invalidArgument(field == null ? "body" : field, message);
    }

    private static String printable(String s) {
        String cut = s.length() > 64 ? s.substring(0, 64) + "..." : s;
        StringBuilder sb = new StringBuilder();
        cut.codePoints().forEach(cp -> sb.appendCodePoint(Character.isISOControl(cp) ? '?' : cp));
        return sb.toString();
    }
}
