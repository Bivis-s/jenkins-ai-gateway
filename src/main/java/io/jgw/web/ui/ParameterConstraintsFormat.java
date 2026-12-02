package io.jgw.web.ui;

import io.jgw.core.GatewayException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Text form of an allowlist rule's parameter constraints on the Agent -> Job access screen.
 *
 * <h2>Syntax</h2>
 * <ul>
 *   <li>One parameter per line: {@code NAME=value1,value2,...}. Blank lines and lines starting with {@code #}
 *       are ignored.</li>
 *   <li>{@code NAME} is everything before the first {@code =}, with surrounding whitespace removed; it must not be
 *       empty and may appear only once.</li>
 *   <li>Values are separated by commas; whitespace around each value is removed. A literal comma inside a value is
 *       written {@code \,}, a literal backslash {@code \\}; any other backslash sequence is an error.</li>
 *   <li>An empty value is allowed and means "the empty string": {@code NAME=} allows only the empty string,
 *       {@code NAME=a,} allows {@code a} and the empty string.</li>
 * </ul>
 * {@link #format} produces exactly this syntax, so a rule round-trips through the edit form unchanged. Counts and
 * lengths are validated by {@link io.jgw.core.AllowRule} itself.
 */
final class ParameterConstraintsFormat {

    static final String FIELD = "parameterConstraints";

    private ParameterConstraintsFormat() {
    }

    /** @throws GatewayException INVALID_ARGUMENT, field {@value #FIELD}, with the line number */
    static Map<String, List<String>> parse(String text) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (text == null || text.isBlank()) {
            return out;
        }
        String[] lines = text.split("\r\n|\r|\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int lineNo = i + 1;
            int eq = line.indexOf('=');
            if (eq < 0) {
                throw error(lineNo, "expected NAME=value1,value2");
            }
            String name = line.substring(0, eq).strip();
            if (name.isEmpty()) {
                throw error(lineNo, "the parameter name is empty");
            }
            if (out.containsKey(name)) {
                throw error(lineNo, "parameter '" + name + "' is listed twice");
            }
            out.put(name, splitValues(line.substring(eq + 1), lineNo));
        }
        return out;
    }

    private static List<String> splitValues(String s, int lineNo) {
        List<String> values = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') {
                if (i + 1 >= s.length()) {
                    throw error(lineNo, "a backslash at the end of the line (write \\\\ for a literal backslash)");
                }
                char n = s.charAt(++i);
                if (n != ',' && n != '\\') {
                    throw error(lineNo, "unknown escape '\\" + n + "' (only \\, and \\\\ are supported)");
                }
                current.append(n);
            } else if (c == ',') {
                values.add(current.toString().strip());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        values.add(current.toString().strip());
        return values;
    }

    /** The text form of {@code constraints} (one line per parameter, insertion order). */
    static String format(Map<String, List<String>> constraints) {
        if (constraints == null || constraints.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, List<String>> e : constraints.entrySet()) {
            if (!sb.isEmpty()) {
                sb.append('\n');
            }
            sb.append(e.getKey()).append('=');
            List<String> values = e.getValue();
            for (int i = 0; i < values.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(values.get(i).replace("\\", "\\\\").replace(",", "\\,"));
            }
        }
        return sb.toString();
    }

    private static GatewayException error(int lineNo, String what) {
        return GatewayException.invalidArgument(FIELD, "Parameter constraints, line " + lineNo + ": " + what + ".");
    }
}
