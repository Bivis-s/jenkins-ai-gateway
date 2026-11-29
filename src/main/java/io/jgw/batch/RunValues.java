package io.jgw.batch;

import io.jgw.core.ParamDefinition;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Decrypted parameter data of one run.
 *
 * @param values      parameter values by name (sorted by name)
 * @param definitions the job's parameter definitions at launch time; {@code null} for runs of a draft that was
 *                    never launched (an agent draft stores the values as passed and no definitions)
 */
public record RunValues(Map<String, String> values, List<ParamDefinition> definitions) {

    public RunValues {
        values = Collections.unmodifiableMap(new TreeMap<>(values == null ? Map.of() : values));
        definitions = definitions == null ? null : List.copyOf(definitions);
    }

    @Override
    public String toString() {
        return "RunValues[" + values.size() + " values]"; // values may be sensitive: never in logs
    }
}
