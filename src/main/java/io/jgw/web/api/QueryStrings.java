package io.jgw.web.api;

import io.jgw.core.GatewayException;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Strict parser of the raw query string ({@code HttpServletRequest#getQueryString()}): form-urlencoded
 * semantics ({@code +} is a space), every value percent-decoded exactly once, invalid escapes and invalid UTF-8
 * rejected. The servlet parameter map is deliberately not used, so request bodies can never contribute parameters.
 */
public final class QueryStrings {

    private QueryStrings() {
    }

    /**
     * @return name to values in order of appearance (empty map for {@code null})
     * @throws GatewayException INVALID_ARGUMENT (field {@code query}) for malformed input
     */
    public static Map<String, List<String>> parse(String rawQuery) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return out;
        }
        for (String pair : rawQuery.split("&", -1)) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String name = decode(eq < 0 ? pair : pair.substring(0, eq));
            String value = eq < 0 ? "" : decode(pair.substring(eq + 1));
            if (name.isEmpty()) {
                throw GatewayException.invalidArgument("query", "The query string contains a parameter without a name.");
            }
            out.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
        }
        return out;
    }

    static String decode(String raw) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '+') {
                bytes.write(' ');
            } else if (c == '%') {
                if (i + 2 >= raw.length()) {
                    throw malformed();
                }
                int hi = Character.digit(raw.charAt(i + 1), 16);
                int lo = Character.digit(raw.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) {
                    throw malformed();
                }
                bytes.write((hi << 4) | lo);
                i += 2;
            } else if (c > 0x7F) {
                // Tomcat hands over raw bytes as ISO-8859-1 chars; a valid request has none.
                throw malformed();
            } else {
                bytes.write(c);
            }
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes.toByteArray()))
                    .toString();
        } catch (CharacterCodingException e) {
            throw malformed();
        }
    }

    private static GatewayException malformed() {
        return GatewayException.invalidArgument("query",
                "The query string is not valid: use UTF-8 and percent-encoding (curl -G --data-urlencode).");
    }
}
